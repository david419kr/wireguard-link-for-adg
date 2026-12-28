// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

final class TrafficSample {
    final long engine, elapsed, received, sent, handshake;
    final long down, up;

    TrafficSample(TrafficSample previous, long engine, long elapsed, long received, long sent, long handshake) {
        this.engine = engine;
        this.elapsed = elapsed;
        this.received = received;
        this.sent = sent;
        this.handshake = handshake;
        if (previous == null || previous.engine != engine || elapsed <= previous.elapsed
                || received < previous.received || sent < previous.sent) {
            down = up = -1;
        } else {
            long interval = elapsed - previous.elapsed;
            down = Math.round((received - previous.received) * 1000.0 / interval);
            up = Math.round((sent - previous.sent) * 1000.0 / interval);
        }
    }
}
