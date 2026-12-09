package mwebd

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

// Tor answers a resolve request with one address. A DNS seed is asked this many
// times, each on its own circuit, to gather enough peers to start from.
const proxyLookups = 12

// proxyResolver looks host names up through the proxy with Tor's SOCKS resolve
// extension, so a name is never given to the system resolver while a proxy is
// set. A SOCKS proxy that is not Tor does not know the extension: the lookup
// then fails and no address is returned, in place of falling back to the system
// resolver.
func proxyResolver(proxyAddr string) func(string) ([]net.IP, error) {
	return func(host string) ([]net.IP, error) {
		if ip := net.ParseIP(host); ip != nil {
			return []net.IP{ip}, nil
		}

		var (
			wg      sync.WaitGroup
			mu      sync.Mutex
			seen    = map[string]struct{}{}
			ips     []net.IP
			lastErr error
		)
		for i := 0; i < proxyLookups; i++ {
			wg.Add(1)
			go func() {
				defer wg.Done()
				ip, err := torResolve(proxyAddr, host)
				mu.Lock()
				defer mu.Unlock()
				if err != nil {
					lastErr = err
				} else if _, ok := seen[ip.String()]; !ok {
					seen[ip.String()] = struct{}{}
					ips = append(ips, ip)
				}
			}()
		}
		wg.Wait()

		if len(ips) == 0 {
			if lastErr == nil {
				lastErr = errors.New("no address")
			}
			return nil, fmt.Errorf("lookup %s through the proxy: %w", host, lastErr)
		}
		return ips, nil
	}
}

// torResolve sends one resolve request (SOCKS command 0xF0). It signs in with a
// random name, which Tor uses to keep the request on a circuit of its own.
func torResolve(proxyAddr, host string) (net.IP, error) {
	if len(host) > 255 {
		return nil, errors.New("host name too long")
	}
	conn, err := net.DialTimeout("tcp", proxyAddr, 10*time.Second)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(45 * time.Second))

	buf := make([]byte, 16)
	if _, err = conn.Write([]byte{5, 2, 0, 2}); err != nil {
		return nil, err
	}
	if _, err = io.ReadFull(conn, buf[:2]); err != nil {
		return nil, err
	}
	switch {
	case buf[0] != 5:
		return nil, errors.New("not a SOCKS5 proxy")
	case buf[1] == 2:
		name := make([]byte, 8)
		if _, err = rand.Read(name); err != nil {
			return nil, err
		}
		user := hex.EncodeToString(name)
		auth := append([]byte{1, byte(len(user))}, user...)
		auth = append(auth, 1, 'x')
		if _, err = conn.Write(auth); err != nil {
			return nil, err
		}
		if _, err = io.ReadFull(conn, buf[:2]); err != nil {
			return nil, err
		}
		if buf[1] != 0 {
			return nil, errors.New("the proxy refused the sign-in")
		}
	case buf[1] != 0:
		return nil, errors.New("the proxy offers no usable sign-in method")
	}

	req := append([]byte{5, 0xF0, 0, 3, byte(len(host))}, host...)
	req = append(req, 0, 0)
	if _, err = conn.Write(req); err != nil {
		return nil, err
	}
	if _, err = io.ReadFull(conn, buf[:4]); err != nil {
		return nil, err
	}
	if buf[1] != 0 {
		return nil, fmt.Errorf("the proxy answered the resolve request with error %d", buf[1])
	}
	size := 0
	switch buf[3] {
	case 1:
		size = net.IPv4len
	case 4:
		size = net.IPv6len
	default:
		return nil, errors.New("the proxy answered with no address")
	}
	if _, err = io.ReadFull(conn, buf[:size]); err != nil {
		return nil, err
	}
	return append(net.IP(nil), buf[:size]...), nil
}
