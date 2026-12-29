// Isles' private EasyTier worker. No TUN, SOCKS server, RPC portal or command-line secrets.
package main

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	et "github.com/easytier/easytier/easytier-go"
	"github.com/easytier/easytier/easytier-go/platform"
)

type config struct {
	name, secret, local string
	peers               []string
	policy
}

var be = binary.BigEndian

func field(r io.Reader) (string, error) {
	var size uint16
	if err := binary.Read(r, be, &size); err != nil {
		return "", err
	}
	v := make([]byte, size)
	_, err := io.ReadFull(r, v)
	return string(v), err
}

func readConfig(r io.Reader) (c config, err error) {
	if c.name, err = field(r); err != nil {
		return
	}
	if c.secret, err = field(r); err != nil {
		return
	}
	if c.local, err = field(r); err != nil {
		return
	}
	var peers string
	peers, err = field(r)
	if err != nil {
		return
	}
	c.peers = strings.Split(peers, "\n")
	c.policy, err = readPolicy(r)
	return
}

func quoted(s string) string { b, _ := json.Marshal(s); return string(b) }

func document(c config) (string, error) {
	// Validate endpoints with the SDK. Use TOML so blank local addresses really use DHCP.
	b := et.NewInstanceConfigBuilder(c.name).NetworkSecret(c.secret).AddPeers(c.peers...)
	addr := "dhcp = true"
	if c.local != "" {
		prefix, err := netip.ParsePrefix(c.local)
		if err != nil {
			return "", err
		}
		if !prefix.Addr().Is4() || invalidHost(prefix) {
			return "", errors.New("invalid node address")
		}
		b.IPv4(prefix)
		addr = "dhcp = false\nipv4 = " + quoted(prefix.String())
	}
	if _, err := b.Build(); err != nil {
		return "", err
	}
	doc := "hostname = \"Isles-Android\"\nlisteners = []\n" + addr +
		"\n[network_identity]\nnetwork_name = " + quoted(c.name) + "\nnetwork_secret = " + quoted(c.secret)
	for _, p := range c.peers {
		doc += "\n[[peer]]\nuri = " + quoted(p)
		if key := c.pins[p]; key != "" {
			doc += "\npeer_public_key = " + quoted(key)
		}
	}
	doc += "\n[flags]\nenable_encryption = true\nenable_ipv6 = true\nrelay_network_whitelist = \"\"\n"
	doc += "disable_p2p = false\nlazy_p2p = false\ndisable_tcp_hole_punching = false\ndisable_udp_hole_punching = false\n"
	return c.policy.appendTo(doc)
}

func start(ctx context.Context, h *et.Host, c config) (*et.Instance, error) {
	doc, err := document(c)
	if err != nil {
		return nil, err
	}
	node, err := h.CreateInstanceTOML(ctx, "Isles", "", doc)
	if err != nil {
		return nil, err
	}
	if err = node.Start(ctx); err != nil {
		return nil, err
	}
	return node, nil
}

type bridge struct {
	node      *et.Instance
	pins      map[string]string
	keys      [64]byte // independent client/server capabilities, only shared over the parent pipe
	active    atomic.Int32
	touched   atomic.Int64
	envMu     sync.Mutex
	addresses string
}

func (b *bridge) updateNetwork(ctx context.Context, addresses string) {
	b.envMu.Lock()
	defer b.envMu.Unlock()
	if addresses != b.addresses && b.node.UpdateEnvironment(ctx, phoneEnvironment(addresses)) == nil {
		b.addresses = addresses
	}
}

type firstHop struct {
	transport string
	micros    uint64
}

// Report the best open link to the next hop separately from the routing
// table's end-to-end estimate. Neither value is a fresh SMB ping.
func neighborLinks(peers []*et.PeerInfo) map[uint32]firstHop {
	result := make(map[uint32]firstHop)
	for _, peer := range peers {
		for _, conn := range peer.GetConns() {
			if conn.GetIsClosed() {
				continue
			}
			id := peer.GetPeerId()
			us := conn.GetStats().GetLatencyUs()
			if prev, ok := result[id]; ok && prev.micros > 0 && (us == 0 || prev.micros <= us) {
				continue
			}
			kind := strings.ToUpper(conn.GetTunnel().GetTunnelType())
			switch kind {
			case "TCP", "UDP", "QUIC", "WG", "WS", "WSS":
			default:
				kind = ""
			}
			result[id] = firstHop{kind, us}
		}
	}
	return result
}

func sendString(w io.Writer, s string) {
	if len(s) > 256 {
		s = ""
	}
	binary.Write(w, be, uint16(len(s)))
	io.WriteString(w, s)
}

func (b *bridge) status(ctx context.Context, conn net.Conn) {
	info, err := b.node.ShowNodeInfo(ctx)
	if err != nil {
		return
	}
	routes, err := b.node.ListRoute(ctx)
	if err != nil {
		return
	}
	peers, err := b.node.ListPeer(ctx)
	if err != nil {
		return
	}
	out := bufio.NewWriter(conn)
	code := b.verifyPeers(peers)
	links := neighborLinks(peers)
	names := make(map[uint32]string)
	for _, r := range routes {
		names[r.GetPeerId()] = r.GetHostname()
	}
	out.WriteByte(code)
	sendString(out, info.GetIpv4Addr())
	sendString(out, info.GetStunInfo().GetUdpNatType().String())
	sendString(out, info.GetStunInfo().GetTcpNatType().String())
	for _, r := range routes {
		if code != 0 {
			break
		}
		ip := r.GetIpv4Addr().GetAddress().GetAddr()
		if ip == 0 || r.GetPeerId() == info.GetPeerId() {
			continue
		}
		binary.Write(out, be, ip)
		sendString(out, r.GetHostname())
		hops := r.GetCost()
		link, live := links[r.GetNextHopPeerId()]
		if hops == 1 && (!live || r.GetNextHopPeerId() != r.GetPeerId()) {
			hops = 0
		}
		binary.Write(out, be, hops)
		binary.Write(out, be, r.GetPathLatency())
		sendString(out, names[r.GetNextHopPeerId()])
		sendString(out, link.transport)
		binary.Write(out, be, int32(min((link.micros+999)/1000, 60000)))
	}
	binary.Write(out, be, uint32(0))
	out.Flush()
}

// Wait for the exact virtual node before sending any file service data. The SDK's
// Dial is overlay-only. A peer's default route or proxy CIDR is not sufficient.
func (b *bridge) dial(ctx context.Context, ip uint32, port uint16) (net.Conn, byte) {
	if ip == 0 || port == 0 {
		return nil, 1
	}
	var address [4]byte
	be.PutUint32(address[:], ip)
	target := netip.AddrPortFrom(netip.AddrFrom4(address), port)
	var waiting byte = 1
	for {
		routes, err := b.node.ListRoute(ctx)
		if err != nil {
			return nil, 1
		}
		for _, r := range routes {
			if r.GetIpv4Addr().GetAddress().GetAddr() == ip {
				info, err := b.node.ShowNodeInfo(ctx)
				if err != nil {
					return nil, 1
				}
				if r.GetPeerId() == info.GetPeerId() {
					return nil, 3
				}
				if info.GetIpv4Addr() == "" {
					break
				}
				if code := b.checkEntry(ctx); code != 0 {
					if code == 4 {
						return nil, code
					}
					waiting = code
					break
				}
				c, err := b.node.Dial(ctx, "tcp4", target.String())
				if err != nil {
					return nil, 2
				}
				if code := b.checkEntry(ctx); code != 0 {
					c.Close()
					return nil, code
				}
				return c, 0
			}
		}
		select {
		case <-ctx.Done():
			return nil, waiting
		case <-time.After(250 * time.Millisecond):
		}
	}
}

func (b *bridge) handle(ctx context.Context, c net.Conn) {
	defer c.Close()
	c.SetDeadline(time.Now().Add(4 * time.Second))
	var k [32]byte
	if _, err := io.ReadFull(c, k[:]); err != nil || subtle.ConstantTimeCompare(k[:], b.keys[:32]) != 1 {
		return
	}
	if _, err := c.Write(b.keys[32:]); err != nil {
		return
	}
	var cmd byte
	if binary.Read(c, be, &cmd) != nil {
		return
	}
	b.active.Add(1)
	defer func() { b.touched.Store(time.Now().Unix()); b.active.Add(-1) }()
	deadline := time.Now().Add(18 * time.Second)
	c.SetDeadline(deadline)
	op, cancel := context.WithDeadline(ctx, deadline)
	defer cancel()
	switch cmd {
	case 0:
		b.status(op, c)
	case 2:
		addresses, err := field(c)
		if err != nil {
			return
		}
		b.updateNetwork(op, addresses)
		b.status(op, c)
	case 1:
		var ip uint32
		var port uint16
		if binary.Read(c, be, &ip) != nil || binary.Read(c, be, &port) != nil {
			return
		}
		remote, code := b.dial(op, ip, port)
		if remote == nil {
			c.Write([]byte{code})
			return
		}
		defer remote.Close()
		if _, err := c.Write([]byte{0}); err != nil {
			return
		}
		cancel()
		c.SetDeadline(time.Time{})
		go func() { io.Copy(remote, c); remote.Close() }()
		io.Copy(c, remote)
	}
}

func (b *bridge) serve(ctx context.Context, ln net.Listener) {
	defer ln.Close()
	b.touched.Store(time.Now().Unix())
	go func() {
		ticker := time.NewTicker(15 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				ln.Close()
				return
			case t := <-ticker.C:
				if b.active.Load() == 0 && t.Unix()-b.touched.Load() > 120 {
					ln.Close()
					return
				}
			}
		}
	}()
	slots := make(chan struct{}, 96)
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		select {
		case slots <- struct{}{}:
			go func() { defer func() { <-slots }(); b.handle(ctx, c) }()
		default:
			c.Close()
		}
	}
}

func run() error {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	var b bridge
	if _, err := io.ReadFull(os.Stdin, b.keys[:]); err != nil {
		return err
	}
	cfg, err := readConfig(os.Stdin)
	if err != nil {
		return err
	}
	b.addresses, err = field(os.Stdin)
	if err != nil {
		return err
	}
	dns := &mobileDNS{out: os.Stdout}
	go func() { dns.responses(os.Stdin); cancel() }()
	h, err := et.New(ctx, et.Options{Platform: platform.Services{DNS: dns, Snapshot: phoneEnvironment(b.addresses)}})
	if err != nil {
		return err
	}
	defer h.Close(context.Background())
	b.node, err = start(ctx, h, cfg)
	b.pins = cfg.pins
	if err != nil {
		return err
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	if err := dns.send(be.AppendUint16(nil, uint16(ln.Addr().(*net.TCPAddr).Port))); err != nil {
		ln.Close()
		return err
	}
	b.serve(ctx, ln)
	return nil
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "--import-profile" {
		importProfile(os.Stdin, os.Stdout)
		return
	}
	if err := run(); err != nil && !errors.Is(err, context.Canceled) {
		// Never print the SDK's errors, which may contain the configuration.
		fmt.Fprintln(os.Stderr, "EasyTier startup failed")
		os.Exit(1)
	}
}
