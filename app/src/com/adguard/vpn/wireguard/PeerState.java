// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

/** State belongs to one live Binder registration; late replies cannot revive an old peer. */
final class PeerState<T> {
    // A binder may be registered again while callbacks from its previous use are still in flight.
    static final class Registration<T> {
        final T binder;
        private long issued, applied;
        Registration(T binder) { this.binder = binder; }
    }

    private Registration<T> peer;
    private boolean ready, working, querying;

    synchronized Registration<T> attach(Registration<T> next) {
        ready = working = querying = false;
        peer = next;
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
    enum Update { STALE, UNCHANGED, CHANGED }

    synchronized long beginRequest(Registration<T> value) {
        return current(value) ? ++value.issued : 0;
    }
    synchronized boolean currentReply(Registration<T> value, long sequence) {
        return current(value) && (sequence == 0 || sequence >= value.applied);
    }
    synchronized Update update(Registration<T> value, long sequence, boolean active) {
        if (!current(value) || sequence <= value.applied) return Update.STALE;
        value.applied = sequence;
        boolean changed = !ready || working != active;
        ready = true;
        working = active;
        return changed ? Update.CHANGED : Update.UNCHANGED;
    }
    synchronized boolean querying() { return querying; }
    synchronized boolean ready() { return ready; }
    synchronized boolean working() { return ready && working; }
}
