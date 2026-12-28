// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package main

import (
	"net/netip"
	"strings"
	"testing"
	"time"

	"golang.zx2c4.com/wireguard/tun"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

type echoSink struct {
	tun.Device
	writes int
}

func (s *echoSink) Write(bufs [][]byte, offset int) (int, error) {
	s.writes += len(bufs)
	return len(bufs), nil
}

func TestPingReplyBeforeSendReturns(t *testing.T) {
	local := netip.MustParseAddr("2001:db8::1")
	server := netip.MustParseAddr("2001:db8::2")
	sink := &echoSink{}
	device := &pingTUN{Device: sink, local: []netip.Addr{local}}
	probe := device.sendProbe(server, func(request []byte) (int, error) {
		packet := make([]byte, header.IPv6MinimumSize+len(request))
		ip := header.IPv6(packet)
		packet[0] = 0x60
		ip.SetPayloadLength(uint16(len(request)))
		ip.SetNextHeader(uint8(header.ICMPv6ProtocolNumber))
		copy(ip.SourceAddressSlice(), server.AsSlice())
		copy(ip.DestinationAddressSlice(), local.AsSlice())
		reply := header.ICMPv6(ip.Payload())
		copy(reply, request)
		reply.SetType(header.ICMPv6EchoReply)
		// A late reply from an earlier probe must not satisfy this one.
		reply[8] ^= 1
		reply.SetChecksum(header.ICMPv6Checksum(header.ICMPv6ChecksumParams{Header: reply, Src: ip.SourceAddress(), Dst: ip.DestinationAddress()}))
		device.Write([][]byte{packet}, 0)
		if len(device.pending.Load().received) != 0 {
			t.Fatal("unrelated echo accepted")
		}
		reply[8] ^= 1
		reply.SetChecksum(header.ICMPv6Checksum(header.ICMPv6ChecksumParams{Header: reply, Src: ip.SourceAddress(), Dst: ip.DestinationAddress()}))
		device.Write([][]byte{packet}, 0)
		return len(request), nil
	})
	if probe == nil || device.wait(probe) < 1 || sink.writes != 2 || device.pending.Load() != nil {
		t.Fatal("lost early reply, failed forwarding or pending probe leaked")
	}
}

func TestPingBusyAndStopWhileWaiting(t *testing.T) {
	id := startEngine("private_key="+strings.Repeat("1", 64)+"\n", "192.0.2.1/32", "192.0.2.2", 1280, -1)
	e := getEngine(id)
	if e == nil {
		t.Fatal("failed to start test engine")
	}
	defer stopEngine(id)
	// No peer is configured, so the echo stays in flight until shutdown.
	e.pingTargets = e.dns
	done := make(chan int, 1)
	go func() { done <- pingDNS(id) }()
	deadline := time.Now().Add(time.Second)
	for e.ping.pending.Load() == nil {
		if time.Now().After(deadline) {
			t.Fatal("ping never started")
		}
		time.Sleep(time.Millisecond)
	}
	busy := make(chan int, 1)
	go func() { busy <- pingDNS(id) }()
	select {
	case ms := <-busy:
		if ms != -3 {
			t.Fatalf("concurrent ping returned %d", ms)
		}
	case <-time.After(time.Second):
		t.Fatal("reply wait holds the engine lock")
	}
	stopEngine(id)
	select {
	case ms := <-done:
		if ms != -2 || e.ping.pending.Load() != nil {
			t.Fatal("stopped probe not retired")
		}
	case <-time.After(time.Second):
		t.Fatal("shutdown did not cancel ping")
	}
}
