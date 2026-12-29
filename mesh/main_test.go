package main

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	et "github.com/easytier/easytier/easytier-go"
)

func TestPrivateBridge(t *testing.T) {
	for _, network := range []string{"tcp4", "udp4", "tcp6", "udp6"} {
		t.Run(network, func(t *testing.T) { testTransport(t, network, false) })
		t.Run("secure-"+network, func(t *testing.T) { testTransport(t, network, true) })
	}
}

func testTransport(t *testing.T, network string, secure bool) {
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()
	h, err := et.New(ctx, et.Options{})
	if err != nil {
		t.Fatal(err)
	}
	defer h.Close(context.Background())
	addr := "127.0.0.1:0"
	if network[3] == '6' {
		addr = "[::1]:0"
	}
	var peer string
	if network[:3] == "tcp" {
		probe, err := net.Listen(network, addr)
		if err != nil {
			t.Fatal(err)
		}
		peer = "tcp://" + probe.Addr().String()
		probe.Close()
	} else {
		probe, err := net.ListenPacket(network, addr)
		if err != nil {
			t.Fatal(err)
		}
		peer = "udp://" + probe.LocalAddr().String()
		probe.Close()
	}
	cfg, err := et.NewInstanceConfigBuilder("isles-test").NetworkSecret("test-only").
		IPv4(netip.MustParsePrefix("10.123.44.1/24")).AddListeners(peer).Encryption(true).
		STUNServers().STUNServersV6().P2P(et.P2PPolicy{Disable: true}).Build()
	if err != nil {
		t.Fatal(err)
	}
	var server *et.Instance
	var auth policy
	if secure {
		serverKey, e := ecdh.X25519().GenerateKey(rand.Reader)
		if e != nil {
			t.Fatal(e)
		}
		auth = policy{secure: true, private: true, pins: map[string]string{peer: base64.StdEncoding.EncodeToString(serverKey.PublicKey().Bytes())}, groups: map[string]string{"office": "fixture-group-only"}}
		rand.Read(auth.identity[:])
		doc := "ipv4 = \"10.123.44.1/24\"\nlisteners = [" + quoted(peer) + "]\nstun_servers = []\nstun_servers_v6 = []\n[network_identity]\nnetwork_name = \"isles-test\"\nnetwork_secret = \"test-only\"\n[flags]\nprivate_mode = true\ndisable_p2p = true\nenable_encryption = true\n[secure_mode]\nenabled = true\nlocal_private_key = " + quoted(base64.StdEncoding.EncodeToString(serverKey.Bytes())) + testInbound
		server, err = h.CreateInstanceTOML(ctx, "secure-test", "", doc)
	} else {
		server, err = h.CreateInstance(ctx, cfg)
	}
	if err != nil {
		t.Fatal(err)
	}
	if err = server.Start(ctx); err != nil {
		t.Fatal(err)
	}
	echo, err := server.Listen("tcp4", ":8888")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	go func() {
		for {
			c, e := echo.Accept()
			if e != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	if secure && network == "tcp4" {
		// A different test node's public key must not silently disable pinning.
		t.Run("mismatched-peer", func(t *testing.T) {
			other, e := ecdh.X25519().GenerateKey(rand.Reader)
			if e != nil {
				t.Fatal(e)
			}
			bad := auth
			rand.Read(bad.identity[:])
			bad.pins = map[string]string{peer: base64.StdEncoding.EncodeToString(other.PublicKey().Bytes())}
			node, e := start(ctx, h, config{name: "isles-test", secret: "test-only", local: "10.123.44.5/24", peers: []string{peer}, policy: bad})
			if e != nil {
				t.Fatal(e)
			}
			defer node.Close(context.Background())
			short, stop := context.WithTimeout(ctx, 2100*time.Millisecond)
			defer stop()
			conn, code := (&bridge{node: node, pins: bad.pins}).dial(short, 0x0a7b2c01, 8888)
			if conn != nil || (code != 4 && code != 1) {
				t.Fatal("mismatched key allowed a file connection")
			}
		})
	}
	for _, local := range []string{"10.123.44.3/24", ""} {
		t.Run("local-"+local, func(t *testing.T) {
			node, e := start(ctx, h, config{name: "isles-test", secret: "test-only", local: local, peers: []string{peer}, policy: auth})
			if e != nil {
				t.Fatal(e)
			}
			defer node.Close(context.Background())
			b := bridge{node: node, pins: auth.pins}
			rand.Read(b.keys[:])
			ln, e := net.Listen("tcp4", "127.0.0.1:0")
			if e != nil {
				t.Fatal(e)
			}
			defer ln.Close()
			go b.serve(ctx, ln)
			open := func() net.Conn {
				c, e := net.Dial("tcp4", ln.Addr().String())
				if e != nil {
					t.Fatal(e)
				}
				c.SetDeadline(time.Now().Add(24 * time.Second))
				t.Cleanup(func() { c.Close() })
				return c
			}
			fake := open()
			fake.Write(make([]byte, 32))
			if _, e = fake.Read(make([]byte, 1)); e == nil {
				t.Fatal("unguarded bridge")
			}
			c := open()
			c.Write(b.keys[:32])
			var proof [32]byte
			if _, e = io.ReadFull(c, proof[:]); e != nil || !bytes.Equal(proof[:], b.keys[32:]) {
				t.Fatal("server identity", e)
			}
			c.Write([]byte{1, 10, 123, 44, 1, 0x22, 0xb8})
			var answer [1]byte
			if _, e = io.ReadFull(c, answer[:]); e != nil || answer[0] != 0 {
				info, _ := node.ShowNodeInfo(ctx)
				routes, _ := node.ListRoute(ctx)
				t.Fatalf("open %d err=%v ip=%s routes=%d", answer[0], e, info.GetIpv4Addr(), len(routes))
			}
			data := make([]byte, 512*1024)
			rand.Read(data)
			go c.Write(data)
			reply := make([]byte, len(data))
			if _, e = io.ReadFull(c, reply); e != nil || !bytes.Equal(data, reply) {
				t.Fatal("transfer", e)
			}
			short, stop := context.WithTimeout(ctx, 150*time.Millisecond)
			defer stop()
			if x, _ := b.dial(short, 0x7f000001, 8888); x != nil {
				t.Fatal("absent overlay route fell through")
			}
			c.Close()
		})
	}
}
