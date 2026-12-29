// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0

package com.adguard.vpn.wireguard;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import com.adguard.vpn.wireguard.PeerState.Registration;
import java.util.LinkedHashSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Independent implementation of the observed version-3 AdGuard Binder wire contract. */
public final class IntegrationManager {
    public static final String ADGUARD = "com.adguard.android";
    public static final String VPN = "com.adguard.vpn";
    private static final String LISTENER = "com.adguard.kit.integration.MegazordListener";
    // One serial drain per registration. One stalled old Binder can occupy a worker
    // without blocking its replacement. Only the current registration may queue.
    private static final ThreadPoolExecutor EVENTS = new ThreadPoolExecutor(2, 2, 0L,
            TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
    private enum Event { REGISTER, RETRY, SETTINGS, STATE, SIGNAL_SETTINGS, SIGNAL_STATE }
    private static final LinkedHashSet<Event> pending = new LinkedHashSet<>();
    private static Runnable drain;
    private static Runnable refreshRetry;
    private static int refreshAttempts;
    private static final int MAX_REFRESH_RETRIES = 3;
    private static final Object READY = new Object();
    private static Context context;
    private static SharedPreferences preferences;
    private static IBinder.DeathRecipient listenerDeath;
    private static final PeerState<IBinder> PEER = new PeerState<>();
    private static Handler STARTUP;
    private static boolean serverBinding, startupPending;
    private static final AtomicInteger syncRequests = new AtomicInteger();
    private static final AtomicInteger peerQueries = new AtomicInteger(), peerQueryFailures = new AtomicInteger();
    private static final AtomicInteger listenerRegistrations = new AtomicInteger(), listenerDeaths = new AtomicInteger();

    static void dump(java.io.PrintWriter out) {
        out.println("syncRequests=" + syncRequests + " peerQueries=" + peerQueries + " peerQueryFailures=" + peerQueryFailures);
        out.println("listenerRegistrations=" + listenerRegistrations + " listenerDeaths=" + listenerDeaths);
    }
    private static final ServiceConnection SERVER = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            android.util.Log.i("WireGuardIntegration", "Local integration service ready");
            notifyAdGuard();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            synchronized (IntegrationManager.class) { serverBinding = false; }
            ensureConnection();
        }
        @Override public void onBindingDied(ComponentName name) {
            try { context.unbindService(this); } catch (RuntimeException ignored) {}
            synchronized (IntegrationManager.class) { serverBinding = false; }
            ensureConnection();
        }
    };

    private IntegrationManager() {}

    public static synchronized void init(Context ctx) {
        if (context != null) return;
        context = ctx.getApplicationContext();
        STARTUP = new Handler(Looper.getMainLooper());
        preferences = context.getSharedPreferences("adguard-integration", Context.MODE_PRIVATE);
        BroadcastReceiver synchronizeReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent intent) {
                if (intent != null && "synchronize".equals(intent.getAction())) {
                    ensureConnection();
                    enqueue(Event.SETTINGS);
                    enqueue(Event.STATE);
                }
            }
        };
        IntentFilter filter = new IntentFilter("synchronize");
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(synchronizeReceiver, filter, Context.RECEIVER_EXPORTED);
        else context.registerReceiver(synchronizeReceiver, filter);
        ensureConnection();
    }

    /** Start the broker before asking AdG to bind; the original app performs the same initialization. */
    public static void ensureConnection() { ensureConnection(true); }

    static void ensureConnection(boolean initialBurst) {
        synchronized (IntegrationManager.class) {
            if (context == null || !isEnabled()) return;
            // A registered listener ignores wake-up broadcasts. Retry its missing
            // first state on the service's backoff, even during a startup burst.
            Registration<IBinder> current = listener();
            if (current != null && (!initialBurst || (PEER.ready() && PEER.needsQuery()))) {
                enqueue(Event.RETRY);
                return;
            }
            if (startupPending || !installed()) return;
            startupPending = true;
        }
        STARTUP.post(() -> {
            try {
                if (!serverBinding) {
                    Intent service = new Intent("com.adguard.kit.integration.Megazord")
                            .setClassName(VPN, "com.adguard.vpn.service.megazord.MegazordService");
                    serverBinding = context.bindService(service, SERVER, Context.BIND_AUTO_CREATE);
                }
                // A package-scoped, data-free wake-up. Credentials stay inside authenticated Binder calls.
                notifyAdGuard();
                if (initialBurst) {
                    STARTUP.postDelayed(IntegrationManager::notifyAdGuard, 700);
                    STARTUP.postDelayed(IntegrationManager::notifyAdGuard, 2000);
                }
            } catch (RuntimeException unavailable) {
                android.util.Log.w("WireGuardIntegration", "Integration startup failed: " + unavailable.getClass().getSimpleName());
            }
            STARTUP.postDelayed(() -> { synchronized (IntegrationManager.class) { startupPending = false; } }, 3000);
        });
    }

    static synchronized void refreshForHandoff() {
        if (!isEnabled()) return;
        // A cached OFF answer is valid for normal operation, but may predate this handoff.
        if (listener() != null) enqueue(Event.STATE);
        else ensureConnection(false);
    }

    public static void onServerCreated() { STARTUP.post(IntegrationManager::notifyAdGuard); }

    private static void notifyAdGuard() {
        if (context == null || !isEnabled() || listener() != null) return;
        syncRequests.incrementAndGet();
        context.sendBroadcast(new Intent("synchronize").setPackage(ADGUARD));
        android.util.Log.i("WireGuardIntegration", "Requested AdG integration synchronization");
    }

    public static boolean isEnabled() {
        return preferences != null && preferences.getBoolean("enabled", true);
    }

    public static boolean isAdGuardWorking() {
        return PEER.working();
    }

    public static boolean isInstalled() { return installed(); }

    /** Missing initial peer data is unknown, not proof that AdGuard protection is off. */
    public static boolean isPeerReady() {
        return !isEnabled() || !installed() || PEER.ready();
    }

    /** Controller worker only; never call while holding a Binder/UI lock. */
    public static boolean awaitInitialState(long timeoutMs) {
        long end = android.os.SystemClock.uptimeMillis() + Math.max(0, Math.min(5000, timeoutMs));
        synchronized (READY) {
            while (!isPeerReady()) {
                long remaining = end - android.os.SystemClock.uptimeMillis();
                if (remaining <= 0) return false;
                try { READY.wait(remaining); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return false; }
            }
        }
        return true;
    }

    public static void setEnabled(boolean enabled) {
        synchronized (IntegrationManager.class) {
            if (preferences == null) return;
            preferences.edit().putBoolean("enabled", enabled).putLong("changed", System.currentTimeMillis()).apply();
            if (!enabled) cancelRefresh();
        }
        if (enabled) ensureConnection();
        synchronized (READY) { READY.notifyAll(); }
        TunnelController.onIntegrationChanged();
        enqueue(Event.SETTINGS);
        enqueue(Event.SIGNAL_STATE);
    }

    public static String status() {
        if (!installed()) return UiText.t(context, "AdG 미설치");
        if (!isEnabled()) return UiText.t(context, "AdG 연동 꺼짐");
        if (!PEER.ready()) return UiText.t(context, "AdG 연결 대기");
        return PEER.working() ? UiText.t(context, "AdG 통합") : UiText.t(context, "AdG 대기 · 단독 VPN");
    }

    public static void notifyStateChanged() {
        if (context == null) return;
        enqueue(Event.SIGNAL_STATE);
    }

    /** Called only after MegazordService has checked the caller UID. */
    public static boolean register(String caller, IBinder binder) {
        if (binder == null) return false;
        if (VPN.equals(caller)) return true; // This process supplies its own bundle directly.
        if (!ADGUARD.equals(caller)) return false;
        synchronized (IntegrationManager.class) {
            Registration<IBinder> current = listener();
            if (current != null && binder.equals(current.binder)) return true;
            // Keep the current registration intact until the replacement can be monitored.
            Registration<IBinder> next = new Registration<>(binder);
            IBinder.DeathRecipient death = () -> peerGone(next, true, 0);
            try { binder.linkToDeath(death, 0); }
            catch (RemoteException gone) { return false; }
            IBinder.DeathRecipient previousDeath = listenerDeath;
            discardQueuedEvents();
            PEER.attach(next);
            listenerRegistrations.incrementAndGet();
            listenerDeath = death;
            unlink(current, previousDeath);
            enqueue(Event.REGISTER);
        }
        TunnelController.onIntegrationChanged();
        android.util.Log.i("WireGuardIntegration", "AdG listener registered");
        return true;
    }

    private static synchronized void enqueue(Event event) {
        Registration<IBinder> expected = listener();
        if (expected == null) return;
        if (event == Event.STATE) cancelRefresh();
        if (event == Event.RETRY && (!PEER.needsQuery() || pending.contains(Event.STATE)
                || pending.contains(Event.REGISTER) || (!PEER.ready() && PEER.querying()))) return;
        pending.add(event);
        if (drain != null) return;
        drain = () -> drainEvents(expected);
        EVENTS.execute(drain);
    }

    // Called under the manager monitor. Initial readiness is retried by the
    // service. A failed refresh of a running tunnel has its own bounded budget.
    private static synchronized void missedState(Registration<IBinder> expected, long sequence) {
        if (PEER.missedUpdate(expected, sequence)) scheduleRefresh(expected);
    }

    private static void scheduleRefresh(Registration<IBinder> expected) {
        if (!PEER.ready() || !isEnabled() || refreshRetry != null
                || refreshAttempts >= MAX_REFRESH_RETRIES || pending.contains(Event.STATE)) return;
        refreshRetry = new Runnable() {
            @Override public void run() {
                synchronized (IntegrationManager.class) {
                    if (refreshRetry != this) return;
                    refreshRetry = null;
                    if (PEER.current(expected) && isEnabled()) enqueue(Event.RETRY);
                }
            }
        };
        STARTUP.postDelayed(refreshRetry, RecoveryPolicy.retryDelay(refreshAttempts++));
    }

    private static void cancelRefresh() {
        if (refreshRetry != null) STARTUP.removeCallbacks(refreshRetry);
        refreshRetry = null;
        refreshAttempts = 0;
        pending.remove(Event.RETRY);
    }

    private static void discardQueuedEvents() {
        cancelRefresh();
        if (drain != null) EVENTS.remove(drain);
        drain = null;
        pending.clear();
    }

    private static void drainEvents(Registration<IBinder> expected) {
        while (true) {
            Event event;
            boolean querying;
            synchronized (IntegrationManager.class) {
                if (!PEER.current(expected)) return;
                if (pending.isEmpty()) { drain = null; return; }
                event = pending.iterator().next();
                pending.remove(event);
                querying = (event == Event.REGISTER || event == Event.RETRY) && PEER.beginQuery(expected);
                // A synchronous callback may already have supplied state. Registration
                // still needs to synchronize preferences in that case.
                if (event == Event.RETRY && !querying) continue;
            }
            try {
                switch (event) {
                    case REGISTER:
                        synchronize(expected, (byte) 0);
                        if (!PEER.ready()) synchronize(expected, (byte) 1);
                        break;
                    case RETRY:
                        if (isEnabled() && PEER.needsQuery()) synchronize(expected, (byte) 1);
                        break;
                    case SETTINGS: synchronize(expected, (byte) 0); break;
                    case STATE: synchronize(expected, (byte) 1); break;
                    case SIGNAL_SETTINGS: signalPeer(expected, (byte) 0); break;
                    case SIGNAL_STATE: signalPeer(expected, (byte) 1); break;
                }
            } catch (RuntimeException failure) {
                android.util.Log.w("WireGuardIntegration", "Peer event failed: " + failure.getClass().getSimpleName());
            } finally {
                if (querying) PEER.endQuery(expected);
            }
        }
    }

    public static boolean unregister(String caller, IBinder binder) {
        if (VPN.equals(caller)) return true;
        synchronized (IntegrationManager.class) {
            Registration<IBinder> current = listener();
            if (!ADGUARD.equals(caller) || current == null || !current.binder.equals(binder)) return false;
            clearListener();
        }
        TunnelController.onIntegrationChanged();
        ensureConnection();
        return true;
    }

    public static Bundle peerBundle(String caller, byte query, boolean synchronizedQuery) {
        if (!known(query)) return new Bundle();
        if (ADGUARD.equals(caller) && !synchronizedQuery) return localBundle(query);
        Bundle remote = synchronizedQuery ? synchronize(query) : requestPeer(query);
        return VPN.equals(caller) ? remote : localBundle(query);
    }

    public static void peerDataChanged(String caller, byte query) {
        if (!known(query)) return;
        if (VPN.equals(caller)) {
            enqueue(query == 0 ? Event.SIGNAL_SETTINGS : Event.SIGNAL_STATE);
        } else if (ADGUARD.equals(caller)) {
            enqueue(query == 0 ? Event.SETTINGS : Event.STATE);
        }
    }

    private static boolean known(byte query) { return query == 0 || query == 1; }

    private static synchronized Registration<IBinder> listener() { return PEER.registration(); }

    private static boolean installed() {
        if (context == null) return false;
        try {
            return context.getPackageManager().getApplicationInfo(ADGUARD, 128).metaData
                    .getInt("com.adguard.integration.version", -1) == 3;
        } catch (Exception missing) { return false; }
    }

    private static void peerGone(Registration<IBinder> expected, boolean death, long sequence) {
        synchronized (IntegrationManager.class) {
            if (!PEER.currentReply(expected, sequence)) return;
            if (death) listenerDeaths.incrementAndGet();
            clearListener();
        }
        TunnelController.onIntegrationChanged();
        ensureConnection();
    }

    private static void clearListener() {
        Registration<IBinder> current = listener();
        if (!PEER.detach(current)) return;
        discardQueuedEvents();
        unlink(current, listenerDeath);
        listenerDeath = null;
    }

    private static void unlink(Registration<IBinder> peer, IBinder.DeathRecipient death) {
        if (peer == null || death == null) return;
        try { peer.binder.unlinkToDeath(death, 0); } catch (RuntimeException ignored) {}
    }

    private static Bundle localBundle(byte query) {
        Bundle result = new Bundle();
        result.putString("package_name", VPN);
        result.putBoolean("integration_enabled", isEnabled());
        result.putLong("integration_sync_last_time", preferences == null ? 0 : preferences.getLong("changed", 0));
        if (query == 1) {
            result.putBoolean("is_core_functionality_working", TunnelController.isConnected());
            result.putInt("proxy_port", TunnelController.proxyPort());
            result.putString("proxy_username", TunnelController.proxyUsername());
            result.putString("proxy_password", TunnelController.proxyPassword());
            result.putInt("work_state", workState(isEnabled(), PEER.working(), TunnelController.isConnected()));
        }
        return result;
    }

    static int workState(boolean integrated, boolean adGuard, boolean vpn) {
        if (!integrated) return 0;
        if (adGuard && vpn) return 4;
        if (adGuard) return 2;
        return vpn ? 3 : 1;
    }

    static boolean mergeEnabled(boolean local, long localTime, boolean remote, long remoteTime) {
        return remoteTime > localTime ? remote : localTime > remoteTime ? local : local || remote;
    }

    /** No manager monitor is held across a remote callback: AdGuard may synchronously call back. */
    private static Bundle synchronize(byte query) {
        return synchronize(listener(), query);
    }

    private static Bundle synchronize(Registration<IBinder> expected, byte query) {
        if (!PEER.current(expected)) return new Bundle();
        long sequence = query == 1 ? PEER.beginRequest(expected) : 0;
        Bundle remote = requestPeer(expected, query, sequence);
        boolean hasState = query == 1 && remote.get("is_core_functionality_working") instanceof Boolean;
        if (query == 1 && !hasState) missedState(expected, sequence);
        if (remote.isEmpty() || !PEER.currentReply(expected, sequence)) return new Bundle();
        Bundle local = localBundle(query);
        boolean changed = false;
        synchronized (IntegrationManager.class) {
            if (!PEER.currentReply(expected, sequence)) return new Bundle();
            if (hasState) {
                PeerState.Update update = PEER.update(expected, sequence, remote.getBoolean("is_core_functionality_working"));
                if (update == PeerState.Update.STALE) return new Bundle();
                // A newer incomplete query may have finished before this first valid reply.
                if (PEER.needsQuery()) scheduleRefresh(expected);
                else cancelRefresh();
                changed = update == PeerState.Update.CHANGED;
            }
            if (remote.containsKey("integration_sync_last_time")) {
                long remoteTime = remote.getLong("integration_sync_last_time", 0);
                long localTime = preferences.getLong("changed", 0);
                boolean enabled = mergeEnabled(isEnabled(), localTime,
                        remote.getBoolean("integration_enabled", true), remoteTime);
                long stamp = Math.max(remoteTime, localTime);
                if (stamp == 0) stamp = System.currentTimeMillis();
                boolean wasEnabled = isEnabled();
                changed |= wasEnabled != enabled;
                preferences.edit().putBoolean("enabled", enabled).putLong("changed", stamp).apply();
                if (!enabled) cancelRefresh();
                else if (!wasEnabled && PEER.needsQuery()) enqueue(Event.RETRY);
                local.putBoolean("integration_enabled", enabled);
                local.putLong("integration_sync_last_time", stamp);
                remote.putBoolean("integration_enabled", enabled);
                remote.putLong("integration_sync_last_time", stamp);
            }
            if (hasState) {
                int state = workState(isEnabled(), PEER.working(), TunnelController.isConnected());
                local.putInt("work_state", state);
                remote.putInt("work_state", state);
            }
        }
        if (hasState) synchronized (READY) { READY.notifyAll(); }
        if (changed) TunnelController.onIntegrationChanged();
        if (!PEER.currentReply(expected, sequence)) return new Bundle();
        sendPeerBundle(expected, query, local, sequence);
        return PEER.currentReply(expected, sequence) ? remote : new Bundle();
    }

    private static Bundle requestPeer(byte query) {
        return requestPeer(listener(), query, 0);
    }
    private static Bundle requestPeer(Registration<IBinder> peer, byte query, long sequence) {
        if (peer == null) return new Bundle();
        boolean validState = false;
        if (query == 1) peerQueries.incrementAndGet();
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(LISTENER);
            request.writeByte(query);
            if (!peer.binder.transact(1, request, reply, 0)) return new Bundle();
            reply.readException();
            Bundle result = reply.readInt() != 0 ? Bundle.CREATOR.createFromParcel(reply) : new Bundle();
            result.setClassLoader(IntegrationManager.class.getClassLoader());
            validState = query == 1 && result.get("is_core_functionality_working") instanceof Boolean;
            return PEER.current(peer) ? result : new Bundle();
        } catch (Exception failed) {
            peerGone(peer, false, sequence);
            return new Bundle();
        } finally {
            if (query == 1 && !validState) peerQueryFailures.incrementAndGet();
            request.recycle();
            reply.recycle();
        }
    }

    private static void signalPeer(Registration<IBinder> peer, byte query) {
        if (!PEER.current(peer)) return;
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(LISTENER);
            request.writeByte(query);
            peer.binder.transact(2, request, reply, 0);
            reply.readException();
        } catch (Exception failed) { peerGone(peer, false, 0); }
        finally { request.recycle(); reply.recycle(); }
    }

    private static void sendPeerBundle(Registration<IBinder> peer, byte query, Bundle local, long sequence) {
        Parcel request = Parcel.obtain(), reply = Parcel.obtain();
        try {
            request.writeInterfaceToken(LISTENER);
            request.writeByte(query);
            request.writeInt(1);
            local.writeToParcel(request, 0);
            peer.binder.transact(3, request, reply, 0);
            reply.readException();
            if (reply.readInt() != 0) local.readFromParcel(reply);
        } catch (Exception failed) { peerGone(peer, false, sequence); }
        finally { request.recycle(); reply.recycle(); }
    }
}
