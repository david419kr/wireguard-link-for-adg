// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

/** State belongs to one live Binder registration; late replies cannot revive an old peer. */
final class PeerState<T> {
    // A binder may be registered again while callbacks from its previous use are still in flight.
    static final class Registration<T> {
        final T binder;
        private Registration(T binder) { this.binder = binder; }
    }

    private Registration<T> peer;
    private boolean ready, working, querying;

    synchronized Registration<T> attach(T binder) {
        ready = working = querying = false;
        peer = new Registration<>(binder);
        return peer;
    }
    synchronized Registration<T> registration() { return peer; }
    synchronized boolean current(Registration<T> value) { return peer != null && peer == value; }
    synchronized boolean detach(Registration<T> value) {
        if (!current(value)) return false;
        peer = null; ready = working = querying = false;
        return true;
    }
    synchronized boolean beginInitialQuery(Registration<T> value) {
        if (!current(value) || ready || querying) return false;
        querying = true;
        return true;
    }
    synchronized void endInitialQuery(Registration<T> value) {
        if (current(value)) querying = false;
    }
    synchronized boolean update(Registration<T> value, boolean active) {
        if (!current(value)) return false;
        ready = true; working = active;
        return true;
    }
    synchronized boolean ready() { return ready; }
    synchronized boolean working() { return ready && working; }
}
