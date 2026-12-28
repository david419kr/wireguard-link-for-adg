// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0
package main

import (
	"net/netip"
	"testing"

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
	ms := device.measure(server, func(request []byte) (int, error) {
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
	if ms < 1 || sink.writes != 2 || device.pending.Load() != nil {
		t.Fatal("lost early reply, failed forwarding or pending probe leaked")
	}
}
