package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	et "github.com/easytier/easytier/easytier-go"
	"github.com/pelletier/go-toml/v2"
	"io"
	"net/netip"
	"net/url"
	"strings"
)

// The imported instance identity, private key, routes, listeners, RPC, web
// management and service rules never cross into Isles' configuration.
type sourceProfile struct {
	Identity struct {
		Name   string `toml:"network_name"`
		Secret string `toml:"network_secret"`
	} `toml:"network_identity"`
	Secure struct {
		Enabled bool `toml:"enabled"`
	} `toml:"secure_mode"`
	Flags struct {
		Private bool    `toml:"private_mode"`
		KCP     bool    `toml:"enable_kcp_proxy"`
		SmolTCP bool    `toml:"use_smoltcp"`
		MTU     *uint32 `toml:"mtu"`
	} `toml:"flags"`
	Peers []struct {
		URI string `toml:"uri"`
		Pin string `toml:"peer_public_key"`
	} `toml:"peer"`
	ACL struct {
		V1 struct {
			Group struct {
				Members  []string `toml:"members"`
				Declares []struct {
					Name   string `toml:"group_name"`
					Secret string `toml:"group_secret"`
				} `toml:"declares"`
			} `toml:"group"`
		} `toml:"acl_v1"`
	} `toml:"acl"`
}

type policy struct {
	secure, private bool
	identity        [32]byte
	pins, groups    map[string]string
}

func invalidHost(prefix netip.Prefix) bool {
	if prefix.Bits() < 1 || prefix.Bits() > 31 {
		return true
	}
	if prefix.Bits() == 31 {
		return false
	}
	addr := prefix.Addr().As4()
	mask := uint32(0xffffffff) >> prefix.Bits()
	id := be.Uint32(addr[:]) & mask
	return id == 0 || id == mask
}

func validPin(value string) bool {
	key, err := base64.StdEncoding.DecodeString(value)
	return err == nil && len(key) == 32
}

func canonicalSeed(uri string) string {
	scheme, addr, found := strings.Cut(strings.TrimSuffix(uri, "/"), "://")
	if !found {
		return uri
	}
	if ip, err := netip.ParseAddrPort(addr); err == nil {
		return scheme + "://" + ip.String()
	}
	return uri
}

// An authenticated network alone is not enough for a pinned seed. Check the
// live transport before exposing routes and before handing a stream to Android.
func (b *bridge) checkEntry(ctx context.Context) byte {
	if len(b.pins) == 0 {
		return 0
	}
	peers, err := b.node.ListPeer(ctx)
	if err != nil {
		return 5
	}
	return b.verifyPeers(peers)
}

func (b *bridge) verifyPeers(peers []*et.PeerInfo) byte {
	if len(b.pins) == 0 {
		return 0
	}
	verified := false
	for _, p := range peers {
		for _, c := range p.GetConns() {
			if c.GetIsClosed() || !c.GetIsClient() {
				continue
			}
			tunnel := c.GetTunnel()
			for _, endpoint := range []string{tunnel.GetRemoteAddr().GetUrl(), tunnel.GetResolvedRemoteAddr().GetUrl()} {
				for seed, pin := range b.pins {
					if canonicalSeed(seed) != canonicalSeed(endpoint) {
						continue
					}
					expected, err := base64.StdEncoding.DecodeString(pin)
					if err != nil || len(expected) != 32 || !bytes.Equal(expected, c.GetNoiseRemoteStaticPubkey()) {
						return 4
					}
					verified = true
				}
			}
		}
	}
	if !verified {
		return 5
	}
	return 0
}

func (p policy) appendTo(doc string) (string, error) {
	doc += fmt.Sprintf("private_mode = %t\n", p.private)
	if p.secure {
		if p.identity == [32]byte{} {
			return "", errors.New("missing local identity")
		}
		// EasyTier derives and verifies the corresponding public key.
		doc += "\n[secure_mode]\nenabled = true\nlocal_private_key = " + quoted(base64.StdEncoding.EncodeToString(p.identity[:])) + "\n"
	} else if len(p.pins) != 0 {
		return "", errors.New("pinned endpoint requires secure mode")
	}
	for _, pin := range p.pins {
		if !validPin(pin) {
			return "", errors.New("invalid peer key")
		}
	}
	if len(p.groups) > 0 {
		names := make([]string, 0, len(p.groups))
		var declarations strings.Builder
		for name, secret := range p.groups {
			if name == "" || secret == "" {
				return "", errors.New("invalid member")
			}
			names = append(names, quoted(name))
			declarations.WriteString("\n[[acl.acl_v1.group.declares]]\ngroup_name = " + quoted(name) + "\ngroup_secret = " + quoted(secret) + "\n")
		}
		doc += "\n[acl.acl_v1.group]\nmembers = [" + strings.Join(names, ", ") + "]\n" + declarations.String()
	}
	return doc, nil
}

func readPairs(r io.Reader) (map[string]string, error) {
	var count byte
	if err := binary.Read(r, be, &count); err != nil {
		return nil, err
	}
	if count > 64 {
		return nil, errors.New("too many settings")
	}
	pairs := make(map[string]string)
	for n := 0; n < int(count); n++ {
		key, err := field(r)
		if err != nil {
			return nil, err
		}
		value, err := field(r)
		if err != nil {
			return nil, err
		}
		if _, found := pairs[key]; found {
			return nil, errors.New("duplicate entry")
		}
		pairs[key] = value
	}
	return pairs, nil
}

func readPolicy(r io.Reader) (p policy, err error) {
	var flags byte
	if err = binary.Read(r, be, &flags); err != nil {
		return
	}
	if flags > 3 {
		return p, errors.New("unsupported flags")
	}
	p.secure = flags&1 != 0
	p.private = flags&2 != 0
	if p.secure {
		if _, err = io.ReadFull(r, p.identity[:]); err != nil {
			return
		}
	}
	if p.pins, err = readPairs(r); err != nil {
		return
	}
	p.groups, err = readPairs(r)
	return
}

// Import is an offline mode. No network instance is created. Return small
// error codes only: parser diagnostics could contain private configuration.
func importProfile(r io.Reader, w io.Writer) {
	const max = 256 * 1024
	raw, err := io.ReadAll(io.LimitReader(r, max+1))
	var src sourceProfile
	fail := func(n byte) { w.Write([]byte{n}) }
	if err != nil || len(raw) > max || toml.Unmarshal(bytes.TrimPrefix(raw, []byte{0xef, 0xbb, 0xbf}), &src) != nil {
		fail(1)
		return
	}
	if src.Identity.Name == "" || src.Identity.Secret == "" || len(src.Identity.Name) > 512 || len(src.Identity.Secret) > 2048 {
		fail(2)
		return
	}
	if len(src.Peers) == 0 || len(src.Peers) > 8 {
		fail(3)
		return
	}
	// Match EasyTier's mobile editor. Reject an invalid value instead of
	// importing a profile that cannot establish a VPN.
	mtu := uint32(1380)
	if src.Flags.MTU != nil {
		mtu = *src.Flags.MTU
		if mtu < 400 || mtu > 1380 {
			fail(6)
			return
		}
	}
	var peers []string
	pins := map[string]string{}
	for _, p := range src.Peers {
		u, e := url.Parse(p.URI)
		if e != nil || u.Hostname() == "" || u.Port() == "" || u.User != nil || u.RawQuery != "" || u.Fragment != "" ||
			(u.Path != "" && u.Path != "/") || (u.Scheme != "tcp" && u.Scheme != "udp") || len(p.URI) > 512 {
			fail(3)
			return
		}
		for _, old := range peers {
			if old == p.URI {
				fail(3)
				return
			}
		}
		peers = append(peers, p.URI)
		if p.Pin != "" {
			if !src.Secure.Enabled || !validPin(p.Pin) {
				fail(4)
				return
			}
			pins[p.URI] = p.Pin
		}
	}
	g := src.ACL.V1.Group
	if len(g.Members) > 32 {
		fail(5)
		return
	}
	groups := map[string]string{}
	for _, member := range g.Members {
		for _, d := range g.Declares {
			if member == d.Name {
				if _, exists := groups[member]; exists {
					fail(5)
					return
				}
				groups[member] = d.Secret
			}
		}
		if member == "" || len(member) > 512 || groups[member] == "" || len(groups[member]) > 2048 {
			fail(5)
			return
		}
	}
	var out bytes.Buffer
	put := func(s string) { binary.Write(&out, be, uint16(len(s))); out.WriteString(s) }
	out.WriteByte(0)
	put(src.Identity.Name)
	put(src.Identity.Secret)
	put(strings.Join(peers, "\n"))
	var flags byte
	if src.Secure.Enabled {
		flags |= 1
	}
	if src.Flags.Private {
		flags |= 2
	}
	out.WriteByte(flags)
	for _, pairs := range []map[string]string{pins, groups} {
		out.WriteByte(byte(len(pairs)))
		for k, v := range pairs {
			put(k)
			put(v)
		}
	}
	// Only the offline importer returns this trailer. The lightweight worker
	// continues to use the existing, independent policy wire format.
	var options byte
	if src.Flags.KCP {
		options |= 1
	}
	if src.Flags.SmolTCP {
		options |= 2
	}
	out.WriteByte(options)
	binary.Write(&out, be, uint16(mtu))
	out.WriteTo(w)
}
