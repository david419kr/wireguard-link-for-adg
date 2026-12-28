// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0

package com.adguard.vpn.wireguard;

public final class ConnectionVisualsTest {
    public static void main(String[] args) {
        check(!ConnectionVisuals.active(false, "home", "home"));
        check(ConnectionVisuals.active(true, "home", "home"));
        check(!ConnectionVisuals.active(true, "new", "old"));
        check(!ConnectionVisuals.active(true, null, "home"));
        check(!ConnectionVisuals.active(true, "home", null));
        check(!ConnectionVisuals.active(false, null, null));
        TrafficSample first = new TrafficSample(null, 1, 1000, 300, 100, 0);
        TrafficSample next = new TrafficSample(first, 1, 2500, 1200, 400, 1);
        if (first.down != -1 || next.down != 600 || next.up != 200
                || new TrafficSample(next, 2, 3500, 1600, 800, 1).up != -1
                || new TrafficSample(next, 1, 3500, 0, 0, 0).down != -1)
            throw new AssertionError("Traffic sampling across delays and restarts");
        System.out.println("Connected shield and traffic sampling checks passed");
    }
    private static void check(boolean value) { if (!value) throw new AssertionError("Wrong connected shield state"); }
}
