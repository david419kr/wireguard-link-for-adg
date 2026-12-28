// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.net.TrafficStats;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;

/** Local field build only. No wake locks, alarms, network uploads or profile data. */
public final class BatteryStudy extends BroadcastReceiver implements Runnable {
    private static final long WINDOW = 52L * 60 * 60 * 1000;
    private final Context context;
    private final Handler worker;
    private final long installed;
    private final File file;
    private String mode = "off";
    private boolean stopped;

    private BatteryStudy(Context context, Handler worker, long installed) {
        this.context = context;
        this.worker = worker;
        this.installed = installed;
        file = logFile(context);
    }

    private static File logFile(Context context) {
        return new File(context.getNoBackupFilesDir(), "battery-study.csv");
    }

    static BatteryStudy start(Context service, Handler worker) {
        try {
            Context context = service.getApplicationContext();
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (!info.versionName.endsWith("-battery") || System.currentTimeMillis() >= info.lastUpdateTime + WINDOW)
                return null;
            BatteryStudy study = new BatteryStudy(context, worker, info.lastUpdateTime);
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(study, filter, null, worker, Context.RECEIVER_NOT_EXPORTED);
            else context.registerReceiver(study, filter, null, worker);
            worker.post(study);
            return study;
        } catch (Exception unavailable) { return null; }
    }

    @Override public void onReceive(Context ignored, Intent intent) { sample(); }

    @Override public void run() {
        sample();
        if (!stopped) worker.postDelayed(this, 15 * 60 * 1000L);
    }

    void mode(String next) {
        if (mode.equals(next)) return;
        mode = next;
        sample();
    }

    void stop() {
        if (stopped) return;
        stopped = true;
        worker.removeCallbacks(this);
        context.unregisterReceiver(this);
    }

    private void sample() {
        if (stopped) return;
        long now = System.currentTimeMillis();
        if (now >= installed + WINDOW || file.length() >= 512 * 1024) { stop(); return; }
        try {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery == null) return;
            int uid = Process.myUid();
            int charge = context.getSystemService(BatteryManager.class).getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            boolean screen = context.getSystemService(PowerManager.class).isInteractive();
            String line = installed + "," + now + "," + SystemClock.elapsedRealtime() + "," + Process.myPid()
                    + "," + Process.getElapsedCpuTime() + "," + battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    + "," + charge + "," + battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) + "," + (screen ? 1 : 0)
                    + "," + TrafficStats.getUidRxBytes(uid) + "," + TrafficStats.getUidTxBytes(uid) + "," + mode;
            try (FileWriter writer = new FileWriter(file, true)) { writer.write(line + "\n"); }
        } catch (IOException | RuntimeException unavailable) {
            // Diagnostics must never interrupt a running tunnel.
        }
    }

    public static void dump(Context service, PrintWriter out, String[] args) {
        if (args == null || !java.util.Arrays.asList(args).contains("battery-study")) return;
        try (BufferedReader reader = new BufferedReader(new FileReader(logFile(service)))) {
            String line;
            while ((line = reader.readLine()) != null) out.println("WGSample " + line);
        } catch (IOException ignored) { }
    }
}
