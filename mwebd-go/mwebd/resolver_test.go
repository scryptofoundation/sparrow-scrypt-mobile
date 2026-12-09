package mwebd

import (
	"io"
	"net"
	"sync"
	"testing"
)

// A stand-in for Tor's SOCKS port. It answers each resolve request (command
// 0xF0) with the next address of 203.0.113.0/24, or with the given error, and
// records the names it was asked for and the names the clients signed in with.
type fakeTor struct {
	addr  string
	mu    sync.Mutex
	asked []string
	users map[string]struct{}
	notF0 int
}

func newFakeTor(t *testing.T, reply byte) *fakeTor {
	lis, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { lis.Close() })
	f := &fakeTor{addr: lis.Addr().String(), users: map[string]struct{}{}}
	go func() {
		for {
			conn, err := lis.Accept()
			if err != nil {
				return
			}
			go f.serve(conn, reply)
		}
	}()
	return f
}

func (f *fakeTor) serve(conn net.Conn, reply byte) {
	defer conn.Close()
	head := make([]byte, 2)
	if _, err := io.ReadFull(conn, head); err != nil {
		return
	}
	methods := make([]byte, head[1])
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	conn.Write([]byte{5, 2})
	if _, err := io.ReadFull(conn, head); err != nil {
		return
	}
	user := make([]byte, head[1])
	io.ReadFull(conn, user)
	io.ReadFull(conn, head[:1])
	io.ReadFull(conn, make([]byte, head[0]))
	conn.Write([]byte{1, 0})

	req := make([]byte, 5)
	if _, err := io.ReadFull(conn, req); err != nil {
		return
	}
	name := make([]byte, int(req[4])+2)
	if _, err := io.ReadFull(conn, name); err != nil {
		return
	}
	f.mu.Lock()
	if req[1] != 0xF0 {
		f.notF0++
	}
	f.asked = append(f.asked, string(name[:len(name)-2]))
	f.users[string(user)] = struct{}{}
	n := byte(len(f.asked))
	f.mu.Unlock()
	conn.Write([]byte{5, reply, 0, 1, 203, 0, 113, n, 0, 0})
}

func TestNamesAreResolvedThroughTheProxy(t *testing.T) {
	tor := newFakeTor(t, 0)
	ips, err := proxyResolver(tor.addr)("dnsseed.example.org")
	if err != nil {
		t.Fatal(err)
	}
	if len(tor.asked) != proxyLookups || tor.notF0 != 0 {
		t.Fatalf("%d resolve requests, %d other requests", len(tor.asked), tor.notF0)
	}
	for _, name := range tor.asked {
		if name != "dnsseed.example.org" {
			t.Fatalf("the proxy was asked for %q", name)
		}
	}
	// Each request signs in with its own name, which is what puts it on its own circuit
	if len(tor.users) != proxyLookups {
		t.Fatalf("%d sign-in names for %d requests", len(tor.users), proxyLookups)
	}
	if len(ips) != proxyLookups {
		t.Fatalf("resolved to %v", ips)
	}
	for _, ip := range ips {
		if !(&net.IPNet{IP: net.IPv4(203, 0, 113, 0), Mask: net.CIDRMask(24, 32)}).Contains(ip) {
			t.Fatalf("resolved to %v", ip)
		}
	}
}

// A proxy that refuses the resolve gives no address: there is no second try
// with the system resolver, where "localhost" would resolve.
func TestNoFallbackToTheSystemResolver(t *testing.T) {
	tor := newFakeTor(t, 7)
	ips, err := proxyResolver(tor.addr)("localhost")
	if err == nil || len(ips) != 0 {
		t.Fatalf("resolved to %v without the proxy", ips)
	}
}

// Nor with no proxy listening at all
func TestNoFallbackWhenTheProxyIsDown(t *testing.T) {
	lis, _ := net.Listen("tcp", "127.0.0.1:0")
	addr := lis.Addr().String()
	lis.Close()
	ips, err := proxyResolver(addr)("localhost")
	if err == nil || len(ips) != 0 {
		t.Fatalf("resolved to %v without the proxy", ips)
	}
}

func TestAnAddressIsNotLookedUp(t *testing.T) {
	ips, err := proxyResolver("127.0.0.1:1")("192.0.2.9")
	if err != nil || len(ips) != 1 || !ips[0].Equal(net.IPv4(192, 0, 2, 9)) {
		t.Fatalf("%v %v", ips, err)
	}
}
