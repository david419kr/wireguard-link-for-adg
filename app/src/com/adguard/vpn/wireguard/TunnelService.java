// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0

package com.adguard.vpn.wireguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import com.wireguard.config.Config;
import com.wireguard.config.InetNetwork;
import com.wireguard.config.Peer;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** A foreground owner for either a real Android TUN or an authenticated local netstack proxy. */
public final class TunnelService extends VpnService {
    private static final String ACTION_DISCONNECT = "com.adguard.vpn.wireguard.DISCONNECT";
    private static final String CHANNEL = "wireguard-tunnel";
    private static final int NOTIFICATION = 4101;
    // Process lifetime only. Read on demand, without timers, disk I/O or profile identifiers.
    private static int serviceCreates, serviceDestroys, startCommands;
    private static final AtomicInteger engineStarts = new AtomicInteger(), engineStops = new AtomicInteger();
    private static final AtomicInteger networkEvents = new AtomicInteger(), rebinds = new AtomicInteger();
    private static final AtomicInteger rebindFailures = new AtomicInteger(), peerTimeouts = new AtomicInteger();
    private static final AtomicInteger reconciles = new AtomicInteger(), notifications = new AtomicInteger();
    private static final AtomicInteger retriesScheduled = new AtomicInteger();

    @Override protected void dump(FileDescriptor fd, PrintWriter out, String[] args) {
        out.println("WireGuard process counters");
        out.println("serviceCreates=" + serviceCreates + " serviceDestroys=" + serviceDestroys + " startCommands=" + startCommands);
        out.println("engineStarts=" + engineStarts + " engineStops=" + engineStops + " retriesScheduled=" + retriesScheduled);
        out.println("reconciles=" + reconciles + " notifications=" + notifications);
        if (engineStarts.get() > 0)
            out.println("tcpFlows=" + NativeEngine.flowCount(false) + " udpFlows=" + NativeEngine.flowCount(true));
        out.println("networkEvents=" + networkEvents + " rebinds=" + rebinds + " rebindFailures=" + rebindFailures);
        out.println("peerTimeouts=" + peerTimeouts);
        IntegrationManager.dump(out);
        BatteryStudy.dump(this, out, args);
    }

    private BatteryStudy study;
    private HandlerThread thread;
    private Handler worker;
    private volatile long handle;
    // A rebind keeps the engine ID. Only the last fully bound route can be measured.
    private volatile Object network = new Object(), boundNetwork = network;
    private volatile String runningProfile;
    private String runningConfig;
    private boolean proxy, foreground;
    private volatile long handoffDeadline;
    private long nextHandoffProbe;
    private int handoffProbes;
    private volatile boolean destroyed, stopping;
    private int networkRetries, peerRetries;
    private String lastTitle, lastText;
    private boolean lastActive, lastEnabled;
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback networks, legacyNetworks;
    private static final int RECONCILE_NOW = 1;
    private final Runnable retry = this::reconcile;
    private final Runnable refreshNetwork = this::refreshNetwork;

    boolean awaitingHandoff() { return handoffDeadline != 0; }

    // Only the tunnel worker schedules probes. A state notification can run
    // reconcile sooner, but cannot extend the deadline or restart the backoff.
    private boolean handoffReady() {
        long now = SystemClock.elapsedRealtime();
        RecoveryPolicy.Handoff action = RecoveryPolicy.handoff(IntegrationManager.isEnabled(),
                IntegrationManager.isInstalled(), IntegrationManager.isAdGuardWorking(), handoffDeadline - now);
        if (action == RecoveryPolicy.Handoff.STOP) {
            TunnelController.setEnabled(this, false);
            stopTunnel();
            return false;
        }
        if (action == RecoveryPolicy.Handoff.PROXY) return true;
        if (now >= nextHandoffProbe) {
            IntegrationManager.refreshForHandoff();
            nextHandoffProbe = now + RecoveryPolicy.retryDelay(handoffProbes++);
        }
        worker.postDelayed(retry, Math.min(nextHandoffProbe, handoffDeadline) - now);
        return false;
    }

    @Override public void onCreate() {
        super.onCreate();
        serviceCreates++;
        thread = new HandlerThread("wireguard-tunnel"); thread.start();
        worker = new Handler(thread.getLooper(), message -> {
            if (message.what != RECONCILE_NOW) return false;
            reconcile();
            return true;
        });
        TunnelController.init(this);
        IntegrationManager.init(this);
        TunnelController.attach(this);
        study = BatteryStudy.start(this, worker);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, UiText.t(this, "WireGuard 연결"), NotificationManager.IMPORTANCE_LOW));
        connectivity = getSystemService(ConnectivityManager.class);
        NetworkRequest physical = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
        Handler callbacks = new Handler(getMainLooper());
        RouteMonitor monitor = new RouteMonitor(this::rebindSoon);
        try {
            if (Build.VERSION.SDK_INT >= 31)
                connectivity.registerBestMatchingNetworkCallback(physical, monitor, callbacks);
            else connectivity.registerDefaultNetworkCallback(monitor, callbacks);
            networks = monitor;
        } catch (RuntimeException unavailable) {
            android.util.Log.w("WireGuardTunnel", "Best network callback unavailable");
        }
        // Before Android 12 the app default can be a VPN, hiding the physical route.
        if (Build.VERSION.SDK_INT < 31 || networks == null) {
            legacyNetworks = monitor.physicalFallback();
            try { connectivity.registerNetworkCallback(physical, legacyNetworks, callbacks); }
            catch (RuntimeException unavailable) { legacyNetworks = null; }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startCommands++;
        stopping = false;
        if (intent != null && ACTION_DISCONNECT.equals(intent.getAction()))
            TunnelController.setEnabled(this, false);
        showNotification();
        reconcileSoon();
        return TunnelController.isEnabled() ? START_STICKY : START_NOT_STICKY;
    }

    void reconcileSoon() {
        if (destroyed || worker == null) return;
        worker.removeMessages(RECONCILE_NOW);
        worker.sendEmptyMessage(RECONCILE_NOW);
    }
    private void retryLater(int failures) {
        if (!destroyed && TunnelController.isEnabled()) {
            // Never remove a new selection or state change queued during this attempt.
            worker.removeCallbacks(retry);
            retriesScheduled.incrementAndGet();
            worker.postDelayed(retry, RecoveryPolicy.retryDelay(failures));
        }
    }

    private void reconcile() {
        if (destroyed || stopping) return;
        worker.removeCallbacks(retry);
        reconciles.incrementAndGet();
        if (!TunnelController.isEnabled()) { stopTunnel(); return; }
        if (awaitingHandoff() && !handoffReady()) return;
        try {
            WireGuardProfile profile = TunnelController.selectedProfile();
            if (profile == null) { permanentFailure(); return; }
            if (!awaitingHandoff() && RecoveryPolicy.waitForPeer(IntegrationManager.isEnabled(), IntegrationManager.isInstalled(), IntegrationManager.isPeerReady())) {
                // A missing Binder does not revoke an established Android VPN.
                // Keep forwarding while waiting for confirmed AdG protection.
                if (RecoveryPolicy.keepStandalone(handle != 0, proxy, awaitingHandoff(), matchesRunningProfile(profile))) {
                    IntegrationManager.ensureConnection(false);
                    showNotification(profile);
                    retryLater(peerRetries++);
                    return;
                }
                closeEngine();
                IntegrationManager.ensureConnection(peerRetries == 0);
                if (peerRetries == 0) {
                    TunnelController.update(false, "AdG 연동 상태 확인 중", "AdG 통합");
                }
                showNotification(profile);
                IntegrationManager.awaitInitialState(1500);
                if (destroyed || worker.hasMessages(RECONCILE_NOW)) return;
                if (!IntegrationManager.isPeerReady()) {
                    peerTimeouts.incrementAndGet();
                    TunnelController.update(false, "AdG를 열거나 연동을 꺼주세요", "AdG 통합");
                    showNotification(profile);
                    retryLater(peerRetries++);
                    return;
                }
            }
            peerRetries = 0;
            boolean wantedProxy = TunnelController.integrated();
            if (!TunnelController.isEnabled()) { stopTunnel(); return; }
            // Protection may change again while the profile is being read.
            if (awaitingHandoff() && !wantedProxy) { reconcileSoon(); return; }
            String mode = wantedProxy ? "AdG 통합" : "WireGuard VPN";
            if (handle != 0 && proxy == wantedProxy && matchesRunningProfile(profile)) {
                networkRetries = 0;
                showNotification(profile); return;
            }
            closeEngine();
            TunnelController.update(false, "연결 중", mode);
            showNotification(profile);
            if (!wantedProxy && VpnService.prepare(this) != null) {
                TunnelController.update(false, "VPN 권한이 필요합니다 · 앱을 열어 주세요", mode);
                showNotification(profile);
                return;
            }
            Config cfg;
            try { cfg = profile.parsed(); }
            catch (Exception invalid) { permanentFailure(); return; }
            String uapi = EndpointResolver.userspace(cfg);
            if (!TunnelController.isEnabled()) { stopTunnel(); return; }
            if (destroyed || worker.hasMessages(RECONCILE_NOW)) return;
            if (RecoveryPolicy.waitForPeer(IntegrationManager.isEnabled(), IntegrationManager.isInstalled(), IntegrationManager.isPeerReady())
                    || wantedProxy != TunnelController.integrated()) { reconcileSoon(); return; }
            List<String> local = new ArrayList<>(), dns = new ArrayList<>(), routes = new ArrayList<>();
            for (InetNetwork address : cfg.getInterface().getAddresses()) local.add(address.getAddress().getHostAddress());
            for (InetAddress server : cfg.getInterface().getDnsServers()) dns.add(server.getHostAddress());
            for (Peer peer : cfg.getPeers()) for (InetNetwork route : peer.getAllowedIps()) routes.add(route.toString());
            int mtu = cfg.getInterface().getMtu().orElse(1280);
            // Load JNI before transferring ownership of an Android descriptor.
            NativeEngine.sockets(0);
            int fd = -1;
            if (!wantedProxy) {
                ParcelFileDescriptor tun = buildTun(profile, cfg, mtu);
                if (tun == null) throw new IllegalStateException("VPN interface unavailable");
                fd = tun.detachFd();
            }
            boundNetwork = network;
            handle = NativeEngine.start(uapi, String.join(",", local), String.join(",", dns), mtu, fd);
            if (handle == 0) throw new IllegalStateException("Native tunnel unavailable");
            engineStarts.incrementAndGet();
            proxy = wantedProxy;
            if (!proxy) protectSockets();
            if (proxy) {
                boolean listening = false;
                for (int attempt = 0; attempt < 3; attempt++) {
                    String error = NativeEngine.startSocks(handle, "127.0.0.1", TunnelController.proxyPort(),
                            TunnelController.proxyUsername(), TunnelController.proxyPassword(), String.join(",", routes));
                    if (error == null || error.isEmpty()) { listening = true; break; }
                    TunnelController.changeProxyPort();
                }
                if (!listening) throw new IllegalStateException("Local proxy unavailable");
            }
            runningProfile = profile.id;
            runningConfig = profile.config;
            networkRetries = 0;
            if (proxy) handoffDeadline = 0;
            if (study != null) study.mode(proxy ? "adg" : "vpn");
            TunnelController.update(true, "연결됨", mode);
            showNotification(profile);
        } catch (LinkageError unavailable) {
            permanentFailure();
        } catch (Exception failure) {
            closeEngine();
            // Native/parser errors may contain configuration values; expose no exception text.
            android.util.Log.w("WireGuardTunnel", "Tunnel start failed: " + failure.getClass().getSimpleName());
            TunnelController.update(false, "재연결 중", TunnelController.modeKey());
            showNotification();
            retryLater(networkRetries++);
        }
    }
    private boolean matchesRunningProfile(WireGuardProfile profile) {
        return profile.id.equals(runningProfile) && profile.config.equals(runningConfig);
    }

    private void permanentFailure() {
        closeEngine();
        TunnelController.failure("연결하지 못했습니다 · 설정과 네트워크를 확인해 주세요");
        showNotification();
        stopForeground(STOP_FOREGROUND_DETACH);
        foreground = false;
        stopSelf();
    }

    private ParcelFileDescriptor buildTun(WireGuardProfile profile, Config config, int mtu) throws Exception {
        Builder builder = new Builder().setSession(profile.name).setMtu(mtu).setMetered(false);
        for (InetNetwork address : config.getInterface().getAddresses()) builder.addAddress(address.getAddress(), address.getMask());
        for (Peer peer : config.getPeers()) for (InetNetwork route : peer.getAllowedIps()) builder.addRoute(route.getAddress(), route.getMask());
        for (InetAddress dns : config.getInterface().getDnsServers()) builder.addDnsServer(dns);
        if (config.getInterface().getIncludedApplications().isEmpty()) {
            builder.addDisallowedApplication(getPackageName());
            for (String pkg : config.getInterface().getExcludedApplications()) {
                if (getPackageName().equals(pkg)) continue;
                try { builder.addDisallowedApplication(pkg); } catch (PackageManager.NameNotFoundException removed) { }
            }
        } else {
            int included = 0;
            for (String pkg : config.getInterface().getIncludedApplications()) {
                if (getPackageName().equals(pkg)) continue;
                try { builder.addAllowedApplication(pkg); included++; } catch (PackageManager.NameNotFoundException removed) { }
            }
            if (included == 0) throw new IllegalStateException("No included applications are installed");
        }
        return builder.establish();
    }

    private void rebindSoon() {
        networkEvents.incrementAndGet();
        if (destroyed || worker == null) return;
        network = new Object();
        worker.removeCallbacks(refreshNetwork);
        worker.postDelayed(refreshNetwork, 250);
    }
    private void refreshNetwork() {
        if (destroyed || !TunnelController.isEnabled()) return;
        networkRetries = 0;
        if (handle == 0) {
            // Radio changes cannot supply a missing Binder reply. Keep the scheduled
            // peer retry; a registration or state change already requests an immediate sync.
            if (peerRetries == 0 || IntegrationManager.isPeerReady()) reconcileSoon();
            return;
        }
        try {
            Object targetNetwork = network;
            rebinds.incrementAndGet();
            if (!NativeEngine.networkChanged(handle)) throw new IllegalStateException("Socket rebind failed");
            if (!proxy) protectSockets();
            WireGuardProfile profile = TunnelController.selectedProfile();
            if (profile == null || !profile.id.equals(runningProfile)) { reconcileSoon(); return; }
            if (!NativeEngine.updateEndpoints(handle, EndpointResolver.endpoints(profile.parsed())))
                throw new IllegalStateException("Endpoint update failed");
            boundNetwork = targetNetwork;
        } catch (LinkageError unavailable) {
            permanentFailure();
        } catch (Exception failure) {
            rebindFailures.incrementAndGet();
            closeEngine();
            TunnelController.update(false, "재연결 중", TunnelController.modeKey());
            showNotification();
            retryLater(networkRetries++);
        }
    }
    private void protectSockets() {
        for (int fd : NativeEngine.sockets(handle)) {
            if (fd >= 0 && !protect(fd)) throw new IllegalStateException("Socket protection unavailable");
        }
    }
    long engineId() { return handle; }
    Object pingRoute() {
        Object current = network;
        return current == boundNetwork ? current : null;
    }
    String statistics() {
        long current = handle;
        if (current == 0) return "";
        try { String value = NativeEngine.statistics(current); return value == null ? "" : value; }
        catch (RuntimeException | LinkageError stopped) { return ""; }
    }
    String runningProfileId() { return runningProfile; }
    private void closeEngine() {
        long previous = handle; handle = 0;
        if (previous != 0) {
            if (study != null) study.mode("off");
            engineStops.incrementAndGet();
            try { NativeEngine.stop(previous); } catch (RuntimeException | LinkageError stopped) { }
        }
        runningProfile = runningConfig = null;
    }
    private void stopTunnel() {
        stopping = true;
        networkRetries = peerRetries = 0;
        worker.removeMessages(RECONCILE_NOW);
        worker.removeCallbacks(retry);
        worker.removeCallbacks(refreshNetwork);
        handoffDeadline = 0;
        closeEngine();
        TunnelController.update(false, "연결 해제됨", TunnelController.modeKey());
        // Keep a dismissible reconnect action without keeping the service in the foreground.
        if (foreground) { stopForeground(STOP_FOREGROUND_DETACH); foreground = false; }
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(false, TunnelController.displayProfile()));
        notifications.incrementAndGet();
        stopSelf();
    }
    private void showNotification() { showNotification(TunnelController.displayProfile()); }

    private synchronized void showNotification(WireGuardProfile profile) {
        if (destroyed) return;
        Notification next = notification(foreground, profile);
        if (next == null) return;
        startForeground(NOTIFICATION, next);
        notifications.incrementAndGet();
        foreground = true;
    }
    private Notification notification(boolean skipUnchanged, WireGuardProfile profile) {
        boolean connected = ConnectionVisuals.active(TunnelController.isConnected(),
                profile == null ? null : profile.id, TunnelController.connectedId());
        boolean enabled = TunnelController.isEnabled();
        String title = TunnelController.status();
        String text = profile == null ? TunnelController.mode() : profile.name + " · " + TunnelController.mode();
        if (skipUnchanged && connected == lastActive && enabled == lastEnabled
                && title.equals(lastTitle) && text.equals(lastText)) return null;
        lastActive = connected;
        lastEnabled = enabled;
        lastTitle = title;
        lastText = text;
        Intent open = new Intent().setClassName(this, "com.adguard.vpn.wireguard.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent action = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        int icon = getResources().getIdentifier(connected ? "ic_shield_status" : "ic_shield_inactive", "drawable", getPackageName());
        if (icon == 0) icon = android.R.drawable.ic_lock_lock;
        Bundle iconPolicy = new Bundle();
        // One UI must use the stateful small icon instead of the neutral application fallback.
        iconPolicy.putBoolean("android.showSmallIcon", true);
        PendingIntent control;
        if (enabled) {
            Intent disconnect = new Intent(this, TunnelService.class).setAction(ACTION_DISCONNECT);
            control = PendingIntent.getForegroundService(this, 1, disconnect,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        } else {
            control = PendingIntent.getActivity(this, 2, new Intent(this, NotificationConnectActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(icon)
                .addExtras(iconPolicy)
                .setColor(connected ? 0xff76a645 : 0xffa4a7b0)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(action).setOngoing(enabled)
                .addAction(new Notification.Action.Builder(null, enabled ? UiText.t(this, "연결 해제") : UiText.t(this, "연결"), control).build())
                .setCategory(Notification.CATEGORY_SERVICE).setOnlyAlertOnce(true).build();
    }
    static void refreshPostedNotification(Context context) {
        if (TunnelController.isEnabled()) return;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        for (StatusBarNotification posted : manager.getActiveNotifications()) {
            if (posted.getId() != NOTIFICATION) continue;
            Bundle policy = new Bundle(); policy.putBoolean("android.showSmallIcon", true);
            Notification updated = Notification.Builder.recoverBuilder(context, posted.getNotification())
                    .setSmallIcon(com.adguard.vpn.R.drawable.ic_shield_inactive)
                    .addExtras(policy).setColor(0xffa4a7b0).setOnlyAlertOnce(true).build();
            manager.notify(NOTIFICATION, updated);
            notifications.incrementAndGet();
        }
    }
    @Override public void onRevoke() {
        if (worker == null || destroyed) return;
        long deadline = SystemClock.elapsedRealtime() + RecoveryPolicy.HANDOFF_MS;
        worker.postAtFrontOfQueue(() -> {
            if (destroyed || stopping || awaitingHandoff() || (proxy && handle != 0)) return;
            handoffDeadline = deadline;
            nextHandoffProbe = 0;
            handoffProbes = 0;
            closeEngine();
            if (TunnelController.isEnabled() && IntegrationManager.isEnabled() && IntegrationManager.isInstalled()) {
                TunnelController.update(false, "AdG 연동 상태 확인 중", "AdG 통합");
                showNotification();
            }
            reconcileSoon();
        });
    }
    @Override public void onDestroy() {
        serviceDestroys++;
        destroyed = true;
        if (networks != null) try { connectivity.unregisterNetworkCallback(networks); } catch (RuntimeException ignored) { }
        if (legacyNetworks != null) try { connectivity.unregisterNetworkCallback(legacyNetworks); } catch (RuntimeException ignored) { }
        TunnelController.detach(this);
        if (worker != null) {
            worker.removeCallbacksAndMessages(null);
            worker.post(() -> {
                closeEngine();
                if (study != null) study.stop();
                thread.quitSafely();
            });
        }
        // A new user connect request can arrive after stopSelf but before onDestroy.
        // It belongs to the next service, never to the retiring tunnel worker.
        if (stopping && TunnelController.isEnabled()) TunnelController.requestSync();
        else TunnelController.update(false, TunnelController.isEnabled() ? "연결이 중단되었습니다" : TunnelController.statusKey(), TunnelController.modeKey());
        super.onDestroy();
    }
}
