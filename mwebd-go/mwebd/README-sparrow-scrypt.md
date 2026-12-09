This is github.com/ltcmweb/mwebd v0.1.19 (MIT, see LICENSE) with one change: when a proxy is set,
host names are resolved through it (resolver.go, and the NameResolver line in server.go). Upstream
resolves the DNS seeds with the system resolver even with a proxy. The tests, cmd/ and the separate
sign module are not copied; sign is still taken from upstream. mweb/go.mod points here with a replace.
