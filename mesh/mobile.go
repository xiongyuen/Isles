package main

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"github.com/easytier/easytier/easytier-go/platform"
	"github.com/easytier/easytier/easytier-go/platform/netstd"
)

// The Android executable is built without libc. Delegate core DNS to the
// parent's system resolver over the same private pipes as startup. The stream
// reader also detects parent death, even when no DNS request is outstanding.
type mobileDNS struct {
	out     io.Writer
	writeMu sync.Mutex
	mu      sync.Mutex
	seq     uint32
	pending map[uint32]chan []byte
}

func (m *mobileDNS) send(buf []byte) error {
	m.writeMu.Lock()
	defer m.writeMu.Unlock()
	_, err := m.out.Write(buf)
	return err
}

func (m *mobileDNS) responses(r io.Reader) {
	for {
		var id uint32
		if binary.Read(r, be, &id) != nil {
			return
		}
		answer, err := field(r)
		if err != nil {
			return
		}
		m.mu.Lock()
		ch := m.pending[id]
		delete(m.pending, id)
		m.mu.Unlock()
		if ch != nil {
			ch <- []byte(answer)
		}
	}
}

func (m *mobileDNS) query(ctx context.Context, kind byte, payload []byte) ([]byte, error) {
	if len(payload) == 0 || len(payload) > 4096 {
		return nil, errors.New("invalid resolver request")
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	ch := make(chan []byte, 1)
	m.mu.Lock()
	if m.pending == nil {
		m.pending = make(map[uint32]chan []byte)
	}
	if len(m.pending) >= 48 {
		m.mu.Unlock()
		return nil, errors.New("resolver busy")
	}
	m.seq++
	id := m.seq
	m.pending[id] = ch
	m.mu.Unlock()
	defer func() { m.mu.Lock(); delete(m.pending, id); m.mu.Unlock() }()

	// A zero port introduces a resolver frame. A nonzero port announces readiness.
	frame := make([]byte, 9+len(payload))
	frame[2] = kind
	be.PutUint32(frame[3:], id)
	be.PutUint16(frame[7:], uint16(len(payload)))
	copy(frame[9:], payload)
	if err := m.send(frame); err != nil {
		return nil, err
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case data := <-ch:
		if len(data) == 0 {
			return nil, errors.New("no system DNS answer")
		}
		return data, nil
	}
}

func (m *mobileDNS) LookupIP(ctx context.Context, q platform.DNSQuery) ([]netip.Addr, error) {
	if ip, err := netip.ParseAddr(q.Host); err == nil {
		return []netip.Addr{ip.Unmap()}, nil
	}
	data, err := m.query(ctx, 1, []byte(q.Host))
	if err != nil {
		return nil, err
	}
	var ips []netip.Addr
	for _, text := range strings.Fields(string(data)) {
		ip, e := netip.ParseAddr(text)
		if e != nil {
			continue
		}
		ip = ip.Unmap()
		if q.IPVersion == 4 && !ip.Is4() || q.IPVersion == 6 && !ip.Is6() {
			continue
		}
		ips = append(ips, ip)
	}
	if len(ips) == 0 {
		return nil, errors.New("no matching DNS address")
	}
	return ips, nil
}

// Go handles DNS encoding, compression and parsing for discovery records.
// net.Pipe exposes stream framing locally. No system or public DNS port is opened.
func (m *mobileDNS) recordResolver() netstd.DNSResolver {
	return netstd.DNSResolver{Resolver: &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
		client, proxy := net.Pipe()
		go func() {
			defer proxy.Close()
			proxy.SetDeadline(time.Now().Add(6 * time.Second))
			packet, err := field(proxy)
			if err != nil {
				return
			}
			answer, err := m.query(ctx, 2, []byte(packet))
			if err != nil || len(answer) < 12 || len(packet) < 12 {
				return
			}
			// The platform may replace the transaction ID.
			copy(answer[:2], packet[:2])
			proxy.Write(append(be.AppendUint16(nil, uint16(len(answer))), answer...))
		}()
		return client, nil
	}}}
}

func (m *mobileDNS) LookupTXT(ctx context.Context, q platform.DNSQuery) (string, error) {
	return m.recordResolver().LookupTXT(ctx, q)
}
func (m *mobileDNS) LookupSRV(ctx context.Context, q platform.DNSQuery) ([]*net.SRV, error) {
	return m.recordResolver().LookupSRV(ctx, q)
}

func phoneEnvironment(raw string) platform.EnvironmentSnapshot {
	var s platform.EnvironmentSnapshot
	for _, field := range strings.Fields(raw) {
		ip, err := netip.ParseAddr(field)
		if err != nil || !ip.IsGlobalUnicast() || ip.Zone() != "" {
			continue
		}
		ip = ip.Unmap()
		s.LocalIPs = append(s.LocalIPs, ip)
		if ip.Is4() {
			s.InterfaceIPv4s = append(s.InterfaceIPv4s, ip)
		} else {
			s.InterfaceIPv6s = append(s.InterfaceIPv6s, ip)
		}
	}
	return s
}
