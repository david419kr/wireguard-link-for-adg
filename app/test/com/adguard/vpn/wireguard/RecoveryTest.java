// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package com.adguard.vpn.wireguard;

import com.adguard.vpn.wireguard.PeerState.Update;
import com.wireguard.config.Config;
import java.io.BufferedReader;
import java.io.StringReader;
import java.net.InetAddress;
import java.net.UnknownHostException;

public final class RecoveryTest {
    private static int checks;
    private static void check(boolean value) { checks++; if (!value) throw new AssertionError("Recovery check " + checks); }
    public static void main(String[] args) throws Exception {
        check(RecoveryPolicy.retryDelay(0) == 1000);
        check(RecoveryPolicy.retryDelay(1) == 2000);
        check(RecoveryPolicy.retryDelay(6) == 60000);
        check(RecoveryPolicy.retryDelay(Integer.MAX_VALUE) == 60000);
        check(RecoveryPolicy.retryDelay(-1) == 1000);
        check(RecoveryPolicy.retrySession(0) && RecoveryPolicy.retrySession(5));
        check(!RecoveryPolicy.retrySession(6) && !RecoveryPolicy.retrySession(Integer.MAX_VALUE));
        check(RecoveryPolicy.waitForPeer(true, true, false));
        check(!RecoveryPolicy.waitForPeer(false, true, false));
        check(!RecoveryPolicy.waitForPeer(true, false, false));
        check(!RecoveryPolicy.waitForPeer(true, true, true));
        // Losing the AdG listener preserves only an unchanged, running standalone TUN.
        check(RecoveryPolicy.keepStandalone(true, false, false, true));
        check(!RecoveryPolicy.keepStandalone(false, false, false, true));
        check(!RecoveryPolicy.keepStandalone(true, true, false, true));
        check(!RecoveryPolicy.keepStandalone(true, false, true, true));
        check(!RecoveryPolicy.keepStandalone(true, false, false, false));
        check(RecoveryPolicy.handoff(false, true, true, 10000) == RecoveryPolicy.Handoff.STOP);
        check(RecoveryPolicy.handoff(true, false, true, 10000) == RecoveryPolicy.Handoff.STOP);
        check(RecoveryPolicy.handoff(true, true, false, 10000) == RecoveryPolicy.Handoff.WAIT);
        check(RecoveryPolicy.handoff(true, true, false, 1) == RecoveryPolicy.Handoff.WAIT);
        check(RecoveryPolicy.handoff(true, true, true, 5200) == RecoveryPolicy.Handoff.PROXY);
        check(RecoveryPolicy.handoff(true, true, false, 0) == RecoveryPolicy.Handoff.STOP);
        check(RecoveryPolicy.handoff(true, true, true, -1) == RecoveryPolicy.Handoff.STOP);
        PeerState<Object> peer = new PeerState<>();
        Object binder = new Object();
        check(!peer.ready() && !peer.working());
        PeerState.Registration<Object> oldPeer = peer.attach(new PeerState.Registration<>(binder));
        check(!peer.ready());
        check(peer.beginQuery(oldPeer));
        check(!peer.beginQuery(oldPeer));
        peer.endQuery(oldPeer); // Empty or incomplete reply leaves readiness unknown.
        check(!peer.ready() && peer.beginQuery(oldPeer));
        check(peer.update(oldPeer, peer.beginRequest(oldPeer), true) == Update.CHANGED && peer.ready() && peer.working());
        peer.endQuery(oldPeer);
        check(!peer.beginQuery(oldPeer));
        check(peer.detach(oldPeer) && !peer.ready() && !peer.working());
        check(peer.update(oldPeer, 2, true) == Update.STALE);
        PeerState.Registration<Object> nextPeer = peer.attach(new PeerState.Registration<>(new Object()));
        check(peer.beginQuery(nextPeer));
        peer.endQuery(oldPeer);
        check(!peer.beginQuery(nextPeer));
        check(!peer.detach(oldPeer));
        check(peer.update(oldPeer, 2, false) == Update.STALE && !peer.ready());
        check(peer.update(nextPeer, peer.beginRequest(nextPeer), false) == Update.CHANGED && peer.ready() && !peer.working());
        // Unregister and re-register the same Binder while its first query is blocked.
        for (boolean stale : new boolean[]{false, true}) {
            PeerState.Registration<Object> first = peer.attach(new PeerState.Registration<>(binder));
            check(peer.beginQuery(first));
            long pending = peer.beginRequest(first);
            check(peer.detach(first));
            PeerState.Registration<Object> second = peer.attach(new PeerState.Registration<>(binder));
            check(peer.beginQuery(second));
            check(peer.update(first, pending, stale) == Update.STALE && !peer.ready() && !peer.working());
            peer.endQuery(first);
            check(!peer.beginQuery(second));
            check(!peer.detach(first) && peer.current(second));
            check(peer.update(second, peer.beginRequest(second), !stale) == Update.CHANGED && peer.ready() && peer.working() == !stale);
            peer.endQuery(second);
            check(peer.update(first, pending, stale) == Update.STALE && peer.working() == !stale);
        }
        // A late first response or retry cannot overwrite a newer valid state.
        for (boolean retry : new boolean[]{false, true}) {
            PeerState.Registration<Object> active = peer.attach(new PeerState.Registration<>(binder));
            if (retry) peer.beginRequest(active); // Incomplete response.
            long earlier = peer.beginRequest(active);
            long later = peer.beginRequest(active);
            check(peer.update(active, later, true) == Update.CHANGED);
            check(peer.update(active, earlier, false) == Update.STALE && peer.working());
            long pending = peer.beginRequest(active);
            check(peer.update(active, peer.beginRequest(active), true) == Update.UNCHANGED);
            check(peer.update(active, pending, false) == Update.STALE && peer.working());
        }
        PeerState.Registration<Object> live = peer.attach(new PeerState.Registration<>(binder));
        peer.update(live, peer.beginRequest(live), true);
        long older = peer.beginRequest(live);
        check(peer.missedUpdate(live, peer.beginRequest(live)));
        check(peer.ready() && peer.working() && peer.needsQuery());
        check(peer.update(live, older, true) == Update.UNCHANGED && peer.needsQuery());
        check(peer.beginQuery(live) && !peer.beginQuery(live));
        check(peer.update(live, peer.beginRequest(live), false) == Update.CHANGED);
        peer.endQuery(live);
        check(!peer.needsQuery() && !peer.working() && !peer.missedUpdate(live, older));
        PeerState.Registration<Object> overlap = peer.attach(new PeerState.Registration<>(binder));
        long firstQuery = peer.beginRequest(overlap);
        check(peer.missedUpdate(overlap, peer.beginRequest(overlap)) && !peer.ready());
        check(peer.update(overlap, firstQuery, false) == Update.CHANGED && peer.needsQuery());
        check(peer.update(overlap, peer.beginRequest(overlap), true) == Update.CHANGED);
        check(peer.working() && !peer.needsQuery());
        String key = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=";
        Config config = Config.parse(new BufferedReader(new StringReader("[Interface]\nPrivateKey = " + key
                + "\nAddress = 10.99.0.2/32\n[Peer]\nPublicKey = " + key
                + "\nPresharedKey = " + key + "\nAllowedIPs = 0.0.0.0/0\nPersistentKeepalive = 15\nEndpoint = example.invalid:51820\n")));
        try { EndpointResolver.resolved(config, host -> { throw new UnknownHostException(); }); throw new AssertionError("DNS failure silently accepted"); }
        catch (UnknownHostException expected) { check(true); }
        Config first = EndpointResolver.resolved(config, host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte)192,0,2,1})});
        Config second = EndpointResolver.resolved(config, host -> new InetAddress[]{InetAddress.getByAddress(new byte[]{(byte)192,0,2,2})});
        check(first.toWgUserspaceString().contains("endpoint=192.0.2.1:51820"));
        check(second.toWgUserspaceString().contains("endpoint=192.0.2.2:51820"));
        check(config.getPeers().get(0).getEndpoint().get().getHost().equals("example.invalid"));
        check(first.getPeers().get(0).getPreSharedKey().equals(config.getPeers().get(0).getPreSharedKey()));
        check(first.getPeers().get(0).getPersistentKeepalive().get() == 15);
        check(first.getPeers().get(0).getAllowedIps().equals(config.getPeers().get(0).getAllowedIps()));
        check(first.getInterface() == config.getInterface());
        System.out.println("Network recovery, peer lifetime and endpoint checks passed: " + checks);
    }
}
