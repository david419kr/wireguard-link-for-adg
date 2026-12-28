// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package main

import (
	"bytes"
	"crypto/rand"
	"net/netip"
	"slices"
	"sync/atomic"
	"time"

	"golang.zx2c4.com/wireguard/tun"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

// The pinned PingConn.ReadFrom waits for a new edge even when the reply is
// already queued. Arm a one-shot receiver before Write, on the decrypted
// side of the integrated TUN. Always pass packets on to the original stack.
type pingTUN struct {
	tun.Device
	local   []netip.Addr
	pending atomic.Pointer[echoProbe]
}
type echoProbe struct {
	target   netip.Addr
	token    [8]byte
	received chan time.Time
	started  time.Time
	stopped  chan struct{}
}

func (t *pingTUN) Write(bufs [][]byte, offset int) (int, error) {
	if probe := t.pending.Load(); probe != nil {
		for _, b := range bufs {
			if probe.matches(b[offset:], t.local) {
				select {
				case probe.received <- time.Now():
				default:
				}
			}
		}
	}
	return t.Device.Write(bufs, offset)
}

func (p *echoProbe) matches(packet []byte, local []netip.Addr) bool {
	var body, src, dst []byte
	if p.target.Is4() {
		ip := header.IPv4(packet)
		if !ip.IsValid(len(packet)) || ip.TransportProtocol() != header.ICMPv4ProtocolNumber ||
			ip.More() || ip.FragmentOffset() != 0 || !ip.IsChecksumValid() {
			return false
		}
		reply := header.ICMPv4(ip.Payload())
		if len(reply) != 16 || reply.Type() != header.ICMPv4EchoReply || reply.Checksum() != header.ICMPv4Checksum(reply, 0) {
			return false
		}
		body, src, dst = reply, ip.SourceAddressSlice(), ip.DestinationAddressSlice()
	} else {
		ip := header.IPv6(packet)
		if !ip.IsValid(len(packet)) || ip.TransportProtocol() != header.ICMPv6ProtocolNumber {
			return false
		}
		reply := header.ICMPv6(ip.Payload())
		if len(reply) != 16 || reply.Type() != header.ICMPv6EchoReply ||
			reply.Checksum() != header.ICMPv6Checksum(header.ICMPv6ChecksumParams{Header: reply, Src: ip.SourceAddress(), Dst: ip.DestinationAddress()}) {
			return false
		}
		body, src, dst = reply, ip.SourceAddressSlice(), ip.DestinationAddressSlice()
	}
	to, _ := netip.AddrFromSlice(dst)
	return body[1] == 0 && bytes.Equal(body[8:], p.token[:]) && bytes.Equal(src, p.target.AsSlice()) && slices.Contains(local, to)
}

// A failed local dial/write can use the next eligible DNS server. After a
// successful send, wait for that one measurement without sending retries.
func pingDNS(id uint64) int {
	e := getEngine(id)
	if e == nil {
		return -2
	}
	e.mu.Lock()
	if e.closed || e.ping == nil || len(e.pingTargets) == 0 {
		e.mu.Unlock()
		return -2
	}
	// Hold the same lock as stopEngine through the netstack write callback.
	// The reply path uses only the atomic pointer and never needs e.mu.
	if e.ping.pending.Load() != nil {
		e.mu.Unlock()
		return -3
	}
	for _, target := range e.pingTargets {
		conn, err := e.stack.DialPingAddr(netip.Addr{}, target)
		if err != nil {
			continue
		}
		probe := e.ping.sendProbe(target, conn.Write)
		if probe == nil {
			conn.Close()
			continue
		}
		e.mu.Unlock()
		defer conn.Close()
		return e.ping.wait(probe)
	}
	e.mu.Unlock()
	return -1
}

// Caller serializes senders with e.mu. Arm before send for synchronous replies.
func (t *pingTUN) sendProbe(target netip.Addr, send func([]byte) (int, error)) *echoProbe {
	p := &echoProbe{target: target, received: make(chan time.Time, 1), stopped: make(chan struct{})}
	rand.Read(p.token[:])
	request := [16]byte{8, 0, 0, 0, 0, 0, 0, 1}
	if target.Is6() {
		request[0] = 128
	}
	copy(request[8:], p.token[:])
	p.started = time.Now()
	t.pending.Store(p)
	if _, err := send(request[:]); err != nil {
		t.pending.Store(nil)
		return nil
	}
	return p
}

func (t *pingTUN) wait(p *echoProbe) int {
	defer t.pending.Store(nil)
	select {
	case at := <-p.received:
		return max(1, int(at.Sub(p.started).Round(time.Millisecond).Milliseconds()))
	case <-p.stopped:
		return -2
	case <-time.After(3 * time.Second):
		return -1
	}
}
