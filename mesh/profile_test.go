package main

import (
	"bytes"
	"net/netip"
	"testing"
)

const testInbound = `
[[acl.acl_v1.chains]]
name = "Inbound"
chain_type = "Inbound"
enabled = true
default_action = "Drop"
[[acl.acl_v1.chains.rules]]
name = "members"
enabled = true
protocol = "Any"
action = "Allow"
stateful = true
source_groups = ["office"]
[acl.acl_v1.group]
members = ["office"]
[[acl.acl_v1.group.declares]]
group_name = "office"
group_secret = "fixture-group-only"
`

func TestProfileAllowlist(t *testing.T) {
	const doc = `
ipv4="10.42.1.6/24"
listeners=["tcp://0.0.0.0:30000"]
[network_identity]
network_name="test%22!"
network_secret="test-only"
[[peer]]
uri="tcp://host.example:11010"
peer_public_key="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAE="
[[peer]]
uri="udp://other.example:11011"
peer_public_key="AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAI="
[flags]
private_mode=true
[secure_mode]
enabled=true
local_private_key="SHOULD-NOT-BE-IMPORTED"
`
	var out bytes.Buffer
	importProfile(bytes.NewBufferString(doc+testInbound), &out)
	if out.Len() == 0 || out.Next(1)[0] != 0 {
		t.Fatal("valid profile rejected")
	}
	for _, s := range []string{"SHOULD-NOT-BE-IMPORTED", "0.0.0.0", "10.42.1.6", "Inbound"} {
		if bytes.Contains(out.Bytes(), []byte(s)) {
			t.Fatal("nonportable field retained")
		}
	}
	for i := 0; i < 3; i++ {
		if _, e := field(&out); e != nil {
			t.Fatal(e)
		}
	}
	flags, e := out.ReadByte()
	if e != nil || flags != 3 {
		t.Fatal("flags")
	}
	p, e := readPairs(&out)
	if e != nil || len(p) != 2 {
		t.Fatal("pins")
	}
	g, e := readPairs(&out)
	if e != nil || len(g) != 1 || g["office"] != "fixture-group-only" {
		t.Fatal("groups")
	}
	for _, bad := range []string{"not toml", "[network_identity]", doc + "\n[acl.acl_v1.group]\nmembers=[\"notdeclared\"]"} {
		out.Reset()
		importProfile(bytes.NewBufferString(bad), &out)
		if out.Len() != 1 || out.Bytes()[0] == 0 {
			t.Fatal("bad config must not expose secrets or be imported")
		}
	}
}

func TestVirtualAddresses(t *testing.T) {
	for prefix, invalid := range map[string]bool{"10.42.1.0/24": true, "10.42.1.255/24": true, "10.42.1.0/23": false, "10.42.1.7/24": false, "10.42.1.0/31": false} {
		if invalidHost(netip.MustParsePrefix(prefix)) != invalid {
			t.Fatal(prefix)
		}
	}
}

func TestImportNativeSettings(t *testing.T) {
	const base = `
[network_identity]
network_name="fixture"
network_secret="sample-only"
[[peer]]
uri="tcp://127.0.0.1:11010"
[flags]
`
	for _, tc := range []struct {
		doc   string
		flags byte
		mtu   uint16
	}{
		{"", 0, 1380},
		{"enable_kcp_proxy=true\nuse_smoltcp=true\nmtu=1360", 3, 1360},
		{"enable_kcp_proxy=false\nuse_smoltcp=true\nmtu=400", 2, 400},
		{"enable_kcp_proxy=true\nuse_smoltcp=false", 1, 1380},
	} {
		var out bytes.Buffer
		importProfile(bytes.NewBufferString(base+tc.doc), &out)
		b := out.Bytes()
		if len(b) < 4 || b[0] != 0 || b[len(b)-3] != tc.flags || be.Uint16(b[len(b)-2:]) != tc.mtu {
			t.Fatal("incorrect native settings")
		}
	}
	for _, bad := range []string{"mtu=399", "mtu=1381", "mtu=0", "mtu=-1", "mtu=65536", "use_smoltcp=1", "enable_kcp_proxy=\"true\""} {
		var out bytes.Buffer
		importProfile(bytes.NewBufferString(base+bad), &out)
		if out.Len() != 1 || out.Bytes()[0] == 0 {
			t.Fatal("invalid parameters accepted")
		}
	}
}
