package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"testing"
	"time"

	et "github.com/easytier/easytier/easytier-go"
	"github.com/easytier/easytier/easytier-go/platform"
	"github.com/easytier/easytier/easytier-go/platform/netstd"
)

// The core ignores loopback as a direct candidate. Advertise a documentation
// address inside the test network and terminate all its sockets on loopback.
type fixtureSockets struct {
	netstd.SocketFactory
	desktop int
	ready   <-chan struct{}
}

func (s fixtureSockets) ConnectTCP(ctx context.Context, opts platform.TCPConnectOptions) (net.Conn, error) {
	addr := *opts.RemoteAddr
	// The SDK can also use the advertised address as its outbound source.
	if opts.Bind.LocalAddr != nil {
		a := *opts.Bind.LocalAddr
		a.IP = net.IPv4(127, 0, 0, 1)
		opts.Bind.LocalAddr = &a
	}
	if addr.IP.String() == "192.0.2.14" && addr.Port == s.desktop {
		select {
		case <-s.ready:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
		addr.IP = net.IPv4(127, 0, 0, 1)
	}
	if !addr.IP.IsLoopback() {
		return nil, errors.New("test network only")
	}
	opts.RemoteAddr = &addr
	return s.SocketFactory.ConnectTCP(ctx, opts)
}
func (s fixtureSockets) ListenTCP(ctx context.Context, opts platform.TCPListenOptions) (net.Listener, error) {
	addr := *opts.Bind.LocalAddr
	addr.IP = net.IPv4(127, 0, 0, 1)
	opts.Bind.LocalAddr = &addr
	return s.SocketFactory.ListenTCP(ctx, opts)
}

func TestForegroundRouteConvergesBeforeFileAccess(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	reserve := func() int {
		ln, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		return ln.Addr().(*net.TCPAddr).Port
	}
	hub, pc := reserve(), reserve()
	ready := make(chan struct{})
	services := platform.Services{Sockets: fixtureSockets{desktop: pc, ready: ready}}
	host := func(desktop bool) *et.Host {
		opts := services
		if desktop {
			opts.Snapshot = phoneEnvironment("192.0.2.14")
			opts.Snapshot.MappedListeners = []string{fmt.Sprintf("tcp://192.0.2.14:%d", pc)}
		}
		h, err := et.New(ctx, et.Options{Platform: opts})
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { h.Close(context.Background()) })
		return h
	}
	launch := func(h *et.Host, name, doc string) *et.Instance {
		n, err := h.CreateInstanceTOML(ctx, name, "", doc)
		if err != nil {
			t.Fatal(err)
		}
		if err = n.Start(ctx); err != nil {
			t.Fatal(err)
		}
		return n
	}
	seed := fmt.Sprintf("tcp://127.0.0.1:%d", hub)
	const isolated = "stun_servers=[]\ntcp_stun_servers=[]\nstun_servers_v6=[]\n"
	const netConfig = "[network_identity]\nnetwork_name=\"topology\"\nnetwork_secret=\"fixture-only\"\n"
	launch(host(false), "hub", isolated+"hostname=\"hub\"\nipv4=\"10.49.1.1/24\"\nlisteners=["+quoted(seed)+"]\n"+netConfig+"[flags]\ndisable_p2p=true\n")
	launch(host(true), "pc", isolated+"hostname=\"desktop\"\nipv4=\"10.49.1.4/24\"\nlisteners=["+
		quoted(fmt.Sprintf("tcp://127.0.0.1:%d", pc))+"]\n"+netConfig+"[[peer]]\nuri="+quoted(seed)+"\n[flags]\ndisable_udp_hole_punching=true\ndisable_tcp_hole_punching=true\n")
	doc, err := document(config{name: "topology", secret: "fixture-only", local: "10.49.1.6/24", peers: []string{seed}})
	if err != nil {
		t.Fatal(err)
	}
	n := launch(host(false), "phone", isolated+doc)
	relay := false
	for ctx.Err() == nil {
		routes, err := n.ListRoute(ctx)
		if err != nil {
			break
		}
		for _, route := range routes {
			if route.GetHostname() != "desktop" {
				continue
			}
			if route.GetCost() > 1 && !relay {
				t.Log("desktop initially reachable through hub")
				relay = true
				close(ready)
			}
			if route.GetCost() == 1 && relay && route.GetNextHopPeerId() == route.GetPeerId() {
				peers, e := n.ListPeer(ctx)
				if e == nil && neighborLinks(peers)[route.GetPeerId()].transport == "TCP" {
					t.Log("direct socket established without file traffic")
					return
				}
			}
		}
		time.Sleep(75 * time.Millisecond)
	}
	t.Fatalf("direct path did not converge, saw relay=%t", relay)
}
