// Copyright 2026 david419kr
// SPDX-License-Identifier: Apache-2.0

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

type engine struct {
	mu          sync.Mutex
	dev         *device.Device
	bind        *conn.StdNetBind
	stack       *netstack.Net
	socks       *socksServer
	dns         []netip.Addr
	ping        *pingTUN
	pingTargets []netip.Addr
	closed      bool
}

var registry = struct {
	sync.Mutex
	next    uint64
	engines map[uint64]*engine
	last    string
}{engines: make(map[uint64]*engine)}

func fail(message string) uint64 {
	registry.Lock()
	registry.last = message
	registry.Unlock()
	return 0
}

func addresses(csv string) ([]netip.Addr, error) {
	var result []netip.Addr
	for _, item := range strings.Split(csv, ",") {
		item = strings.TrimSpace(item)
		if item == "" {
			continue
		}
		var addr netip.Addr
		var err error
		if strings.Contains(item, "/") {
			var prefix netip.Prefix
			prefix, err = netip.ParsePrefix(item)
			addr = prefix.Addr()
		} else {
			addr, err = netip.ParseAddr(item)
		}
		if err != nil || !addr.IsValid() {
			return nil, errors.New("invalid address")
		}
		result = append(result, addr.Unmap())
	}
	return result, nil
}

func startEngine(uapi, local, dns string, mtu, fd int) uint64 {
	defer func() {
		if fd >= 0 {
			releaseFD(fd)
		}
	}()
	if mtu < 576 || mtu > 65535 {
		return fail("Invalid tunnel MTU")
	}
	ips, err := addresses(local)
	if err != nil || len(ips) == 0 {
		return fail("Invalid tunnel addresses")
	}
	servers, err := addresses(dns)
	if err != nil {
		return fail("Invalid DNS addresses")
	}
	var t tun.Device
	var network *netstack.Net
	if fd < 0 {
		t, network, err = netstack.CreateNetTUN(ips, servers, mtu)
	} else {
		t, err = ownedTUN(fd, mtu)
		fd = -1 // ownedTUN consumes the descriptor even when construction fails.
	}
	if err != nil {
		return fail("Cannot create tunnel interface")
	}
	var ping *pingTUN
	if network != nil {
		ping = &pingTUN{Device: t, local: ips}
		t = ping
	}
	bind := conn.NewStdNetBind().(*conn.StdNetBind)
	d := device.NewDevice(t, bind, device.NewLogger(device.LogLevelSilent, ""))
	if d.IpcSet(uapi) != nil {
		d.Close()
		return fail("WireGuard configuration rejected")
	}
	if d.Up() != nil {
		d.Close()
		return fail("Cannot activate WireGuard")
	}
	e := &engine{dev: d, bind: bind, stack: network, dns: servers, ping: ping}
	registry.Lock()
	registry.next++
	id := registry.next
	registry.engines[id] = e
	registry.last = ""
	registry.Unlock()
	return id
}

func getEngine(id uint64) *engine {
	registry.Lock()
	defer registry.Unlock()
	return registry.engines[id]
}
func rebindEngine(id uint64) bool {
	e := getEngine(id)
	if e == nil {
		return false
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return !e.closed && e.dev.BindUpdate() == nil
}
func updateEngineEndpoints(id uint64, uapi string) bool {
	e := getEngine(id)
	if e == nil {
		return false
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return !e.closed && e.dev.IpcSet(uapi) == nil
}
func stopEngine(id uint64) {
	registry.Lock()
	e := registry.engines[id]
	delete(registry.engines, id)
	registry.Unlock()
	if e == nil {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.closed = true
	if e.ping != nil {
		if p := e.ping.pending.Load(); p != nil {
			close(p.stopped)
		}
	}
	if e.socks != nil {
		e.socks.close()
	}
	e.dev.Close()
}

func startProxy(id uint64, host string, port int, user, password, allowed string) string {
	e := getEngine(id)
	if e == nil {
		return "Tunnel is not running"
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.closed || e.stack == nil {
		return "SOCKS requires integrated tunnel mode"
	}
	if e.socks != nil {
		return "SOCKS is already running"
	}
	ip, err := netip.ParseAddr(host)
	if err != nil || !ip.IsLoopback() || port < 1 || port > 65535 || len(user) == 0 || len(user) > 255 || len(password) == 0 || len(password) > 255 {
		return "Invalid local proxy settings"
	}
	var prefixes []netip.Prefix
	for _, item := range strings.Split(allowed, ",") {
		if strings.TrimSpace(item) == "" {
			continue
		}
		p, err := netip.ParsePrefix(strings.TrimSpace(item))
		if err != nil {
			return "Invalid tunnel routes"
		}
		prefixes = append(prefixes, p.Masked())
	}
	if len(prefixes) == 0 {
		return "Tunnel has no routes"
	}
	s, err := listenSocks(net.JoinHostPort(host, strconv.Itoa(port)), user, password, func(ctx context.Context, network, host string, port uint16) (net.Conn, error) {
		ip, err := netip.ParseAddr(host)
		if err != nil {
			var ips []string
			if len(e.dns) > 0 {
				ips, err = e.stack.LookupContextHost(ctx, host)
			} else {
				ips, err = net.DefaultResolver.LookupHost(ctx, host)
			}
			if err != nil || len(ips) == 0 {
				return nil, errors.New("DNS failed")
			}
			ip, err = netip.ParseAddr(ips[0])
			if err != nil {
				return nil, errors.New("DNS failed")
			}
		}
		ip = ip.Unmap()
		target := netip.AddrPortFrom(ip, port)
		for _, p := range prefixes {
			if p.Contains(ip) {
				return e.stack.DialContext(ctx, network, target.String())
			}
		}
		return (&net.Dialer{}).DialContext(ctx, network, target.String())
	})
	if err != nil {
		return "Cannot bind local SOCKS port"
	}
	e.socks = s
	e.pingTargets = routedDNS(e.ping.local, e.dns, prefixes)
	return ""
}

func routedDNS(local, servers []netip.Addr, routes []netip.Prefix) []netip.Addr {
	var targets []netip.Addr
	for _, server := range servers {
		if !server.IsGlobalUnicast() || slices.Contains(local, server) ||
			!slices.ContainsFunc(local, func(ip netip.Addr) bool { return ip.Is4() == server.Is4() }) {
			continue
		}
		for _, route := range routes {
			if route.Contains(server) {
				targets = append(targets, server)
				break
			}
		}
	}
	return targets
}

func stats(id uint64) string {
	e := getEngine(id)
	if e == nil {
		return ""
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.closed {
		return ""
	}
	var result tunnelCounters
	if e.dev.IpcGetOperation(&result) != nil {
		return ""
	}
	encoded, _ := json.Marshal(&result)
	return string(encoded)
}

type tunnelCounters struct {
	RX      uint64 `json:"rx_bytes"`
	TX      uint64 `json:"tx_bytes"`
	Seconds uint64 `json:"last_handshake_time_sec"`
	Nanos   uint64 `json:"last_handshake_time_nsec"`
}

// The pinned device writes a complete UAPI snapshot in one call. Read only
// counters from its buffer without copying keys, endpoints or the route list.
func (c *tunnelCounters) Write(data []byte) (int, error) {
	var seconds uint64
	for line := range bytes.SplitSeq(data, []byte("\n")) {
		key, value, ok := bytes.Cut(line, []byte("="))
		if !ok {
			continue
		}
		switch string(key) {
		case "rx_bytes":
			n, _ := strconv.ParseUint(string(value), 10, 64)
			c.RX += n
		case "tx_bytes":
			n, _ := strconv.ParseUint(string(value), 10, 64)
			c.TX += n
		case "last_handshake_time_sec":
			seconds, _ = strconv.ParseUint(string(value), 10, 64)
		case "last_handshake_time_nsec":
			nanos, _ := strconv.ParseUint(string(value), 10, 64)
			if seconds > c.Seconds || seconds == c.Seconds && nanos > c.Nanos {
				c.Seconds, c.Nanos = seconds, nanos
			}
		}
	}
	return len(data), nil
}

func main() {}
