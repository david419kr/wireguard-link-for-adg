// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

final class RecoveryPolicy {
    static long retryDelay(int failures) { return Math.min(60000L, 1000L << Math.min(6, Math.max(0, failures))); }
    static boolean retrySession(int failures) { return failures < 6; }
    static boolean waitForPeer(boolean enabled, boolean installed, boolean ready) { return enabled && installed && !ready; }
    static boolean keepStandalone(boolean running, boolean proxy, boolean revoked, boolean sameProfile) {
        return running && !proxy && !revoked && sameProfile;
    }
    static final long HANDOFF_MS = 10_000;
    enum Handoff { WAIT, PROXY, STOP }

    static Handoff handoff(boolean integration, boolean installed, boolean working, long remainingMs) {
        if (!integration || !installed || remainingMs <= 0) return Handoff.STOP;
        // Android can revoke the TUN before AdG sends its protection-on notification.
        return working ? Handoff.PROXY : Handoff.WAIT;
    }
    private RecoveryPolicy() {}
}
