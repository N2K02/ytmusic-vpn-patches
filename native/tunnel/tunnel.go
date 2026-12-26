package tunnel

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

const (
	dialTimeout  = 20 * time.Second
	maxRetryWait = 30 * time.Second
)

// Tunnel is a running WireGuard device and its loopback proxy.
//
// Nothing here ever connects directly: until the tunnel is up, and whenever it is down,
// proxied connections fail instead of leaving through the normal network.
type Tunnel struct {
	config   *Config
	auth     string
	listener net.Listener
	ctx      context.Context
	cancel   context.CancelFunc
	ready    chan struct{} // Closed when the device is up.

	mu      sync.Mutex
	device  *device.Device
	net     *netstack.Net
	lastErr string
}

// Start listens immediately and brings WireGuard up in the background, so the caller can
// configure the app's network stack without blocking on DNS.
func Start(config *Config, user, password string) (*Tunnel, error) {
	if user == "" || password == "" {
		return nil, errors.New("proxy credentials are required")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	t := &Tunnel{
		config:   config,
		auth:     "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+password)),
		listener: listener,
		ctx:      ctx,
		cancel:   cancel,
		ready:    make(chan struct{}),
	}
	go t.connect()
	go t.serve()
	return t, nil
}

// Port is the loopback port of the proxy.
func (t *Tunnel) Port() int { return t.listener.Addr().(*net.TCPAddr).Port }

// Close stops the proxy and the device.
func (t *Tunnel) Close() {
	t.cancel()
	_ = t.listener.Close()
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.device != nil {
		t.device.Close()
		t.device = nil
	}
}

// connect retries, as the app is often opened before the phone has a network.
func (t *Tunnel) connect() {
	for wait := time.Second; ; wait = min(wait*2, maxRetryWait) {
		err := t.up()
		if err == nil {
			return
		}
		t.mu.Lock()
		t.lastErr = err.Error()
		t.mu.Unlock()
		select {
		case <-t.ctx.Done():
			return
		case <-time.After(wait):
		}
	}
}

func (t *Tunnel) up() error {
	settings, err := t.config.uapi(func(endpoint string) (string, error) {
		return resolveEndpoint(t.ctx, endpoint)
	})
	if err != nil {
		return err
	}
	tun, stack, err := netstack.CreateNetTUN(t.config.addresses, t.config.dns, t.config.mtu)
	if err != nil {
		return errors.New("could not create the network stack")
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	if err = dev.IpcSet(settings); err == nil {
		err = dev.Up()
	}
	if err != nil {
		dev.Close()
		return errors.New("could not start WireGuard")
	}

	t.mu.Lock()
	defer t.mu.Unlock()
	if t.ctx.Err() != nil {
		dev.Close()
		return nil
	}
	t.device, t.net, t.lastErr = dev, stack, ""
	close(t.ready)
	return nil
}

func resolveEndpoint(ctx context.Context, endpoint string) (string, error) {
	host, port, err := net.SplitHostPort(endpoint)
	if err != nil {
		return "", errors.New("invalid endpoint")
	}
	ctx, cancel := context.WithTimeout(ctx, dialTimeout)
	defer cancel()
	addresses, err := net.DefaultResolver.LookupNetIP(ctx, "ip", host)
	if err != nil || len(addresses) == 0 {
		return "", errors.New("could not resolve the VPN server")
	}
	best := addresses[0]
	for _, address := range addresses {
		if address.Unmap().Is4() {
			best = address
			break
		}
	}
	return net.JoinHostPort(best.Unmap().String(), port), nil
}

// Status is one of "connected", "connecting" or "error: reason".
// Connected means that a handshake with the server really happened recently.
func (t *Tunnel) Status() string {
	t.mu.Lock()
	dev, lastErr := t.device, t.lastErr
	t.mu.Unlock()
	if t.ctx.Err() != nil {
		return "error: stopped"
	}
	if dev == nil {
		if lastErr != "" {
			return "error: " + lastErr
		}
		return "connecting"
	}
	state, err := dev.IpcGet()
	if err != nil {
		return "error: could not read the WireGuard state"
	}
	if handshakeIsRecent(state, time.Now()) {
		return "connected"
	}
	return "connecting"
}

// handshakeIsRecent uses the 180 seconds after which WireGuard rejects a session.
func handshakeIsRecent(state string, now time.Time) bool {
	for _, line := range strings.Split(state, "\n") {
		if value, ok := strings.CutPrefix(line, "last_handshake_time_sec="); ok {
			seconds, err := strconv.ParseInt(value, 10, 64)
			if err == nil && seconds > 0 && now.Sub(time.Unix(seconds, 0)) < 180*time.Second {
				return true
			}
		}
	}
	return false
}

func (t *Tunnel) serve() {
	for {
		client, err := t.listener.Accept()
		if err != nil {
			if t.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			time.Sleep(100 * time.Millisecond)
			continue
		}
		go t.handle(client)
	}
}

func (t *Tunnel) handle(client net.Conn) {
	defer client.Close()
	stop := context.AfterFunc(t.ctx, func() { _ = client.Close() })
	defer stop()

	_ = client.SetReadDeadline(time.Now().Add(dialTimeout))
	reader := bufio.NewReader(client)
	request, err := http.ReadRequest(reader)
	if err != nil {
		return
	}
	_ = client.SetReadDeadline(time.Time{})

	reply := func(code int) {
		extra := ""
		if code == http.StatusProxyAuthRequired {
			extra = "Proxy-Authenticate: Basic realm=\"vpn\"\r\n"
		}
		fmt.Fprintf(client, "HTTP/1.1 %d %s\r\n%sContent-Length: 0\r\nConnection: close\r\n\r\n",
			code, http.StatusText(code), extra)
	}

	// Any app on the phone can reach a loopback port, so the password is always checked.
	given := request.Header.Get("Proxy-Authorization")
	if subtle.ConstantTimeCompare([]byte(given), []byte(t.auth)) != 1 {
		reply(http.StatusProxyAuthRequired)
		return
	}

	target := request.Host
	plain := request.Method != http.MethodConnect
	if plain {
		if request.URL.Scheme != "http" || request.URL.Host == "" {
			reply(http.StatusBadRequest)
			return
		}
		target = request.URL.Host
		if request.URL.Port() == "" {
			target = net.JoinHostPort(request.URL.Hostname(), "80")
		}
	}

	server, err := t.dial(target)
	if err != nil {
		reply(http.StatusBadGateway)
		return
	}
	defer server.Close()

	if plain {
		request.Header.Del("Proxy-Authorization")
		request.Header.Del("Proxy-Connection")
		request.Close = true
		if request.Write(server) != nil {
			return
		}
		_, _ = io.Copy(client, server)
		return
	}
	if _, err = io.WriteString(client, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
		return
	}

	done := make(chan struct{})
	go func() {
		defer close(done)
		_, _ = io.Copy(server, reader)
		closeWrite(server)
	}()
	_, _ = io.Copy(client, server)
	closeWrite(client)
	// The server is finished, so there is nothing left to wait for.
	_ = client.Close()
	_ = server.Close()
	<-done
}

// dial resolves names with the tunnel's DNS and connects through the tunnel.
func (t *Tunnel) dial(target string) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(t.ctx, dialTimeout)
	defer cancel()
	select {
	case <-t.ready:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	return t.net.DialContext(ctx, "tcp", target)
}

func closeWrite(c net.Conn) {
	if half, ok := c.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
}
