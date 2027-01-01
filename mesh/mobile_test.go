package main

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	et "github.com/easytier/easytier/easytier-go"
	"github.com/easytier/easytier/easytier-go/platform"
)

// Emulate Android's address and raw TXT responses, including a rewritten
// transaction ID. No test query leaves the process.
func TestPhoneDNS(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	child, parent := net.Pipe()
	defer child.Close()
	defer parent.Close()
	m := &mobileDNS{out: child}
	go m.responses(child)
	go func() {
		for {
			var header [7]byte
			if _, err := io.ReadFull(parent, header[:]); err != nil || be.Uint16(header[:]) != 0 {
				return
			}
			payload, err := field(parent)
			if err != nil {
				return
			}
			answer := []byte("192.0.2.10\n2001:db8::10")
			if header[2] == 2 {
				// Keep the original question and replace any OPT records.
				end := 12
				for end < len(payload) && payload[end] != 0 {
					end += 1 + int(payload[end])
				}
				end += 5
				if end > len(payload) {
					return
				}
				answer = []byte(payload[:end])
				be.PutUint16(answer, 17)
				be.PutUint16(answer[2:], 0x8180)
				be.PutUint16(answer[6:], 1)
				be.PutUint32(answer[8:], 0)
				data := "stun.test:3478"
				answer = append(answer, 0xc0, 12, 0, 16, 0, 1, 0, 0, 0, 10, 0, byte(len(data)+1), byte(len(data)))
				answer = append(answer, data...)
			}
			reply := be.AppendUint16(header[3:7], uint16(len(answer)))
			if _, err = parent.Write(append(reply, answer...)); err != nil {
				return
			}
		}
	}()
	for _, v := range []uint8{4, 6} {
		ips, err := m.LookupIP(ctx, platform.DNSQuery{Host: "stun.test", IPVersion: v})
		if err != nil || len(ips) != 1 || ips[0].Is4() != (v == 4) {
			t.Fatalf("IP version %d: %v", v, err)
		}
	}
	txt, err := m.LookupTXT(ctx, platform.DNSQuery{Host: "example.test"})
	if err != nil || txt != "stun.test:3478" {
		t.Fatalf("TXT failed: %q %v", txt, err)
	}
	if _, err := m.LookupIP(ctx, platform.DNSQuery{Host: "127.0.0.1"}); err != nil {
		t.Fatal(err)
	}
}

func TestPhoneEnvironment(t *testing.T) {
	s := phoneEnvironment("127.0.0.1\n192.168.0.2\nfe80::1%3\n::1\n2001:db8::123\ninvalid\n224.0.0.1")
	if len(s.InterfaceIPv4s) != 1 || len(s.InterfaceIPv6s) != 1 || len(s.LocalIPs) != 2 || s.PublicIPv4 != nil || s.PublicIPv6 != nil {
		t.Fatal("unexpected network environment")
	}
}

// Verify that the embedded core actually delegates its default STUN discovery
// to the host, even before any SMB, WebDAV or sync activity.
func TestCoreRequestsDiscoveryRecords(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	child, parent := net.Pipe()
	defer child.Close()
	defer parent.Close()
	m := &mobileDNS{out: child}
	go m.responses(child)
	seen := make(chan byte, 64)
	go func() {
		for {
			var prefix [3]byte
			if _, err := io.ReadFull(parent, prefix[:]); err != nil {
				return
			}
			var id uint32
			if binary.Read(parent, be, &id) != nil {
				return
			}
			if _, err := field(parent); err != nil {
				return
			}
			select {
			case seen <- prefix[2]:
			default:
			}
			reply := be.AppendUint32(nil, id)
			if _, err := parent.Write(append(reply, 0, 0)); err != nil {
				return
			}
		}
	}()
	h, err := et.New(ctx, et.Options{Platform: platform.Services{DNS: m}})
	if err != nil {
		t.Fatal(err)
	}
	defer h.Close(context.Background())
	node, err := start(ctx, h, config{name: "test", secret: "test-only", local: "10.44.1.6/24", peers: []string{"tcp://127.0.0.1:1"}})
	if err != nil {
		t.Fatal(err)
	}
	defer node.Close(context.Background())
	var ip, txt bool
	for !ip || !txt {
		select {
		case v := <-seen:
			ip = ip || v == 1
			txt = txt || v == 2
		case <-ctx.Done():
			t.Fatalf("STUN lookup delegation ip=%v txt=%v", ip, txt)
		}
	}
	if err := node.UpdateEnvironment(ctx, phoneEnvironment("192.168.100.1")); err != nil && !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
}
