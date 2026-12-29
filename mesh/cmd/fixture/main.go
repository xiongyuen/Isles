// Loopback-only test peer. Not part of the Android binary.
package main

import (
	"context"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"os"
	"time"

	et "github.com/easytier/easytier/easytier-go"
)

func check(err error) {
	if err != nil {
		panic(err)
	}
}

func main() {
	ctx := context.Background()
	probe, err := net.Listen("tcp4", "127.0.0.1:0")
	check(err)
	url := "tcp://" + probe.Addr().String()
	probe.Close()
	h, err := et.New(ctx, et.Options{})
	check(err)
	defer h.Close(ctx)
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	check(err)
	doc := fmt.Sprintf(`
hostname="IslesTest"
ipv4="10.123.44.1/24"
listeners=[%q]
stun_servers=[]
stun_servers_v6=[]
[network_identity]
network_name="isles-test"
network_secret="test-only"
[flags]
private_mode=true
disable_p2p=true
enable_encryption=true
[secure_mode]
enabled=true
local_private_key=%q
[[acl.acl_v1.chains]]
name="Inbound"
chain_type="Inbound"
enabled=true
default_action="Drop"
[[acl.acl_v1.chains.rules]]
name="group"
enabled=true
protocol="Any"
action="Allow"
stateful=true
source_groups=["office"]
[acl.acl_v1.group]
members=["office"]
[[acl.acl_v1.group.declares]]
group_name="office"
group_secret="test-group-only"
`, url, base64.StdEncoding.EncodeToString(key.Bytes()))
	n, err := h.CreateInstanceTOML(ctx, "test-peer", "", doc)
	check(err)
	check(n.Start(ctx))
	for _, p := range []string{"15445", "18888"} {
		l, err := n.Listen("tcp4", ":"+p)
		check(err)
		go func(port string) {
			for {
				c, err := l.Accept()
				if err != nil {
					return
				}
				go func() {
					defer c.Close()
					dst, err := net.DialTimeout("tcp4", "127.0.0.1:"+port, 2*time.Second)
					if err != nil {
						return
					}
					defer dst.Close()
					go func() { io.Copy(dst, c); dst.Close() }()
					io.Copy(c, dst)
				}()
			}
		}(p)
	}
	fmt.Println(url)
	fmt.Println(base64.StdEncoding.EncodeToString(key.PublicKey().Bytes()))
	io.Copy(io.Discard, os.Stdin)
}
