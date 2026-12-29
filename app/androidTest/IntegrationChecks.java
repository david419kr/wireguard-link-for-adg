// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.test.mock.MockPackageManager;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipException;

/** Runs on an empty emulator. No AdGuard app, real keys or remote peers required. */
public final class IntegrationChecks extends Instrumentation {
    private static final String APP = IntegrationManager.ADGUARD;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static class Peer extends Binder {
        final CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        final Semaphore signals = new Semaphore(0);
        final AtomicInteger calls = new AtomicInteger();
        final int blockAt;

        Peer(int blockAt) { this.blockAt = blockAt; }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            data.enforceInterface("com.adguard.kit.integration.MegazordListener");
            byte query = data.readByte();
            reply.writeNoException();
            if (code == 1) {
                Bundle result = query == 0 ? settings() : new Bundle();
                if (query == 1) {
                    int n = calls.incrementAndGet();
                    if (n == blockAt) {
                        started.countDown();
                        try { check(release.await(10, TimeUnit.SECONDS), "stuck test peer"); }
                        catch (InterruptedException e) { throw new AssertionError(e); }
                    }
                    result = response(n);
                }
                reply.writeInt(1);
                result.writeToParcel(reply, 0);
            } else if (code == 2 && query == 0) signals.release();
            else if (code == 3) reply.writeInt(0);
            return true;
        }

        Bundle settings() { return new Bundle(); }

        Bundle response(int n) {
            // Empty before the delayed response, inactive when delayed, active afterward.
            Bundle result = new Bundle();
            if (n >= blockAt) result.putBoolean("is_core_functionality_working", n != blockAt);
            return result;
        }

        void drain() throws Exception {
            IntegrationManager.peerDataChanged(IntegrationManager.VPN, (byte) 0);
            check(signals.tryAcquire(4, TimeUnit.SECONDS), "event queue blocked");
        }
    }

    private static void reversedReplies(int blockAt) throws Exception {
        Peer peer = new Peer(blockAt);
        check(IntegrationManager.register(APP, peer), "register");
        try {
            if (blockAt == 2) {
                peer.drain();
                IntegrationManager.ensureConnection(false);
            }
            check(peer.started.await(4, TimeUnit.SECONDS), "state query missing");
            for (int i = 0; i < 5; i++) IntegrationManager.ensureConnection(false);
            IntegrationManager.peerBundle(APP, (byte) 1, true);
            check(IntegrationManager.isAdGuardWorking(), "newer state missing");
            peer.release.countDown();
            peer.drain();
            check(IntegrationManager.isAdGuardWorking(), "stale state replaced newer response");
            check(peer.calls.get() == blockAt + 1, "duplicate state queries");
        } finally {
            peer.release.countDown();
            IntegrationManager.unregister(APP, peer);
        }
    }

    private static void failedChange() throws Exception {
        CountDownLatch recovered = new CountDownLatch(1);
        Peer peer = new Peer(0) {
            @Override Bundle response(int n) {
                if (n == 2) return new Bundle();
                Bundle result = new Bundle();
                if (n == 3) result.putString("is_core_functionality_working", "invalid");
                else result.putBoolean("is_core_functionality_working", n == 1);
                if (n == 4) recovered.countDown();
                return result;
            }
        };
        check(IntegrationManager.register(APP, peer), "change listener");
        try {
            peer.drain();
            check(IntegrationManager.isAdGuardWorking(), "initial active state");
            IntegrationManager.peerDataChanged(APP, (byte) 1);
            peer.drain();
            check(IntegrationManager.isAdGuardWorking(), "invalid reply changed the active mode");
            check(recovered.await(7, TimeUnit.SECONDS), "no autonomous refresh");
            peer.drain();
            check(!IntegrationManager.isAdGuardWorking(), "new protection state missing");
            IntegrationManager.ensureConnection(false);
            peer.drain();
            check(peer.calls.get() == 4, "unnecessary refresh after recovery");
        } finally { IntegrationManager.unregister(APP, peer); }
    }

    private static void overlappingFirstResponse() throws Exception {
        CountDownLatch refreshed = new CountDownLatch(1);
        Peer peer = new Peer(1) {
            @Override Bundle response(int n) {
                if (n == 2) return new Bundle();
                if (n == 3) refreshed.countDown();
                return super.response(n);
            }
        };
        check(IntegrationManager.register(APP, peer), "overlapping registration");
        try {
            check(peer.started.await(4, TimeUnit.SECONDS), "no first request");
            IntegrationManager.peerBundle(APP, (byte) 1, true);
            peer.release.countDown();
            check(refreshed.await(5, TimeUnit.SECONDS), "missing newer response forgotten");
            peer.drain();
            check(peer.calls.get() == 3 && IntegrationManager.isAdGuardWorking(), "stale initial state");
        } finally {
            peer.release.countDown();
            IntegrationManager.unregister(APP, peer);
        }
    }

    private static void remoteEnable() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean enable = new java.util.concurrent.atomic.AtomicBoolean();
        Peer peer = new Peer(0) {
            @Override Bundle response(int n) {
                Bundle reply = new Bundle();
                if (n != 2) reply.putBoolean("is_core_functionality_working", n == 1);
                return reply;
            }
            @Override Bundle settings() {
                Bundle reply = new Bundle();
                if (enable.get()) {
                    reply.putLong("integration_sync_last_time", System.currentTimeMillis() + 1);
                    reply.putBoolean("integration_enabled", true);
                }
                return reply;
            }
        };
        check(IntegrationManager.register(APP, peer), "remote enable registration");
        try {
            peer.drain();
            IntegrationManager.setEnabled(false);
            peer.drain();
            IntegrationManager.peerDataChanged(APP, (byte) 1);
            peer.drain();
            check(peer.calls.get() == 2 && IntegrationManager.isAdGuardWorking(), "missed change while off");
            enable.set(true);
            IntegrationManager.peerBundle(APP, (byte) 0, true);
            peer.drain();
            check(IntegrationManager.isEnabled() && !IntegrationManager.isAdGuardWorking()
                    && peer.calls.get() == 3, "settings-only enable left stale protection");
        } finally {
            IntegrationManager.unregister(APP, peer);
            IntegrationManager.setEnabled(true);
        }
    }

    private static void replacement() throws Exception {
        Peer old = new Peer(1), next = new Peer(0);
        check(IntegrationManager.register(APP, old), "first registration");
        try {
            check(old.started.await(4, TimeUnit.SECONDS), "first call missing");
            check(IntegrationManager.register(APP, next), "replacement");
            next.drain();
            check(next.calls.get() == 1 && IntegrationManager.isAdGuardWorking(), "blocked replacement");
            IBinder dead = (IBinder) Proxy.newProxyInstance(IntegrationChecks.class.getClassLoader(),
                    new Class<?>[]{IBinder.class}, (proxy, method, args) -> {
                        if (method.getName().equals("linkToDeath")) throw new RemoteException("gone");
                        if (method.getName().equals("equals")) return proxy == args[0];
                        throw new AssertionError(method.getName());
                    });
            check(!IntegrationManager.register(APP, dead), "accepted dead listener");
            check(IntegrationManager.isAdGuardWorking(), "lost active state");
            check(IntegrationManager.unregister(APP, next), "lost active registration");
        } finally { old.release.countDown(); }
    }

    private List<WireGuardProfile> load(ProfileStore store, String name) throws Exception {
        File input = new File(getTargetContext().getCacheDir(), name);
        try (InputStream source = getContext().getAssets().open(name)) {
            Files.copy(source, input.toPath());
            return store.importUri(Uri.fromFile(input), false);
        } finally { Files.deleteIfExists(input.toPath()); }
    }

    private void imports() throws Exception {
        ProfileStore store = new ProfileStore(getTargetContext());
        check(store.list().isEmpty(), "expected empty test store");
        check(load(store, "stored.zip").size() == 1, "stored ZIP");
        try (InputStream in = getContext().getAssets().open("descriptor.zip")) {
            try {
                ProfileStore.decodeImport(in.readAllBytes(), "descriptor.zip");
                throw new AssertionError("fixture did not exercise JNI recovery");
            } catch (ZipException expected) { }
        }
        check(load(store, "descriptor.zip").size() == 1, "stored descriptor ZIP");
        check(load(store, "mixed.zip").size() == 2, "mixed ZIP");
        check(load(store, "mac.zip").size() == 1, "macOS metadata");
        WireGuardProfile p = store.list().get(0);
        String raw = "# local edit\n" + p.config;
        store.update(p.id, p.name, raw);
        check(load(store, "same.conf").isEmpty(), "edited profile duplicated");
        for (String name : new String[]{"invalid.conf", "unknown.conf", "partial.zip"}) {
            try { load(store, name); throw new AssertionError("accepted " + name); }
            catch (InvalidProfile expected) {
                check(!expected.getMessage().contains("private-test-text"), "raw values in import error");
            }
        }
        List<WireGuardProfile> saved = new ProfileStore(getTargetContext()).list();
        check(saved.size() == 5 && saved.get(0).config.equals(raw), "failure changed stored profiles");

        // Simulate a previously accepted profile that the current parser cannot read.
        java.lang.reflect.Method read = ProfileStore.class.getDeclaredMethod("read");
        java.lang.reflect.Method write = ProfileStore.class.getDeclaredMethod("write", org.json.JSONObject.class);
        read.setAccessible(true);
        write.setAccessible(true);
        org.json.JSONObject snapshot = (org.json.JSONObject) read.invoke(store);
        String legacy = "[Interface]\nUnknownLegacyOption = old";
        snapshot.getJSONArray("profiles").getJSONObject(0).put("config", legacy);
        write.invoke(store, snapshot);
        check(load(store, "stored.zip").size() == 1, "legacy profile blocked new import");
        saved = new ProfileStore(getTargetContext()).list();
        check(saved.size() == 6 && saved.get(0).id.equals(p.id) && saved.get(0).config.equals(legacy),
                "legacy profile was overwritten");
        check(load(store, "same.conf").isEmpty(), "duplicate check lost after legacy import");
    }

    private static void await(BooleanSupplier condition, String failure) throws Exception {
        long end = SystemClock.elapsedRealtime() + 8000;
        while (!condition.getAsBoolean() && SystemClock.elapsedRealtime() < end) Thread.sleep(30);
        check(condition.getAsBoolean(), failure);
    }

    private void delayedHandoff() throws Exception {
        Context app = getTargetContext();
        // Only IntegrationManager sees the mock installation. Use a real local TUN
        // with a documentation-only route and no remote endpoint.
        java.lang.reflect.Field context = IntegrationManager.class.getDeclaredField("context");
        context.setAccessible(true);
        Context original = (Context) context.get(null);
        PackageManager packages = new MockPackageManager() {
            @Override public ApplicationInfo getApplicationInfo(String name, int flags) {
                ApplicationInfo info = new ApplicationInfo();
                info.metaData = new Bundle();
                info.metaData.putInt("com.adguard.integration.version", 3);
                return info;
            }
        };
        AtomicBoolean protection = new AtomicBoolean(false);
        Peer peer = new Peer(0) {
            @Override Bundle response(int n) {
                Bundle reply = new Bundle();
                reply.putBoolean("is_core_functionality_working", protection.get());
                return reply;
            }
        };
        ProfileStore store = new ProfileStore(app);
        String config = "[Interface]\nPrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE=\n"
                + "Address = 10.121.0.2/32\n[Peer]\nPublicKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAI=\n"
                + "AllowedIPs = 192.0.2.0/24\n";
        store.select(store.importText("Handoff", config).get(0).id);
        Activity screen = startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            context.set(null, new ContextWrapper(original) {
                @Override public PackageManager getPackageManager() { return packages; }
            });
            check(IntegrationManager.register(APP, peer), "inactive peer");
            peer.drain();
            runOnMainSync(() -> TunnelController.setEnabled(app, true));
            await(() -> TunnelController.engineId() != 0, "standalone tunnel not started");
            java.lang.reflect.Field owner = TunnelController.class.getDeclaredField("service");
            owner.setAccessible(true);
            TunnelService service = (TunnelService) owner.get(null);
            for (boolean notify : new boolean[]{true, false}) {
                long tun = TunnelController.engineId();
                service.onRevoke();
                await(() -> TunnelController.engineId() == 0, "revoked TUN still open");
                Thread.sleep(4800); // Observed gap between revocation and AdG activation.
                check(TunnelController.isEnabled() && !TunnelController.isConnected(), "lost handoff intent");
                check(!TunnelController.needsVpnPermission(app), "VPN consent requested while waiting");
                protection.set(true);
                if (notify) IntegrationManager.peerDataChanged(APP, (byte) 1);
                await(() -> TunnelController.isConnected() && TunnelController.integrated()
                        && TunnelController.engineId() != tun, "proxy did not start");
                long proxy = TunnelController.engineId();
                protection.set(false);
                IntegrationManager.peerDataChanged(APP, (byte) 1);
                await(() -> TunnelController.isConnected() && !TunnelController.integrated()
                        && TunnelController.engineId() != proxy, "standalone tunnel not restored");
            }
            service.onRevoke();
            await(service::awaitingHandoff, "no pending handoff");
            runOnMainSync(() -> TunnelController.setEnabled(app, false));
            protection.set(true);
            IntegrationManager.peerDataChanged(APP, (byte) 1);
            peer.drain();
            await(() -> !service.awaitingHandoff(), "handoff not cancelled");
            check(!TunnelController.isEnabled() && !TunnelController.isConnected(), "disconnect ignored");
        } finally {
            runOnMainSync(() -> TunnelController.setEnabled(app, false));
            context.set(null, original);
            IntegrationManager.unregister(APP, peer);
            runOnMainSync(screen::finish);
        }
    }

    private void batteryBuild() throws Exception {
        android.content.Context app = getTargetContext();
        boolean enabled = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName.endsWith("-battery");
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        BatteryStudy study = BatteryStudy.start(app, handler);
        check((study != null) == enabled, "battery recording build gate");
        if (!enabled) return;
        runOnMainSync(() -> {
            study.mode("adg");
            study.mode("off");
            study.stop();
        });
        java.io.StringWriter records = new java.io.StringWriter();
        BatteryStudy.dump(app, new java.io.PrintWriter(records), new String[]{"battery-study"});
        check(records.toString().contains(",adg\n") && records.toString().contains(",off\n"), "field samples missing");
    }

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            reversedReplies(1);
            reversedReplies(2);
            failedChange();
            overlappingFirstResponse();
            remoteEnable();
            replacement();
            result.putString("binder", "passed");
            batteryBuild();
            result.putString("batteryBuild", "passed");
            imports();
            result.putString("imports", "passed");
            delayedHandoff();
            result.putString("handoff", "passed");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable e) {
            result.putString("error", android.util.Log.getStackTraceString(e));
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
