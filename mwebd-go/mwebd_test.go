package mwebd

import (
	"net/url"
	"testing"

	"golang.org/x/net/proxy"
)

// The app passes its proxy as "host:port". mwebd parses it as a URL, so it has to
// reach mwebd with a scheme or the daemon does not start.
func TestProxyReachesMwebdAsAURL(t *testing.T) {
	for in, want := range map[string]string{
		"":                        "",
		"127.0.0.1:9050":          "socks5://127.0.0.1:9050",
		"localhost:9050":          "socks5://localhost:9050",
		"socks5://127.0.0.1:9050": "socks5://127.0.0.1:9050",
	} {
		got := proxyURL(in)
		if got != want {
			t.Fatalf("%q became %q", in, got)
		}
		if got == "" {
			continue
		}
		u, err := url.Parse(got)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = proxy.FromURL(u, proxy.Direct); err != nil {
			t.Fatal(err)
		}
	}
}
