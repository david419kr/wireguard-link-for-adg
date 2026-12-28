// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

import android.net.ConnectivityManager.NetworkCallback;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.util.HashMap;
import java.util.Map;

/** Both callbacks run on the same handler. Android 8+ supplies capabilities after availability. */
final class RouteMonitor extends NetworkCallback {
    private final Runnable changed;
    private Network selected;
    private boolean validated;

    RouteMonitor(Runnable changed) { this.changed = changed; }

    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            selected = null;
            return;
        }
        boolean valid = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (network.equals(selected) && valid == validated) return;
        selected = network;
        validated = valid;
        changed.run();
    }

    @Override public void onLost(Network network) {
        if (!network.equals(selected)) return;
        selected = null;
        changed.run();
    }

    NetworkCallback physicalFallback() {
        return new NetworkCallback() {
            private final Map<Network, Boolean> known = new HashMap<>();

            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                boolean valid = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                Boolean previous = known.put(network, valid);
                if (selected == null && (previous == null || previous != valid)) changed.run();
            }

            @Override public void onLost(Network network) {
                if (known.remove(network) != null && selected == null) changed.run();
            }
        };
    }
}
