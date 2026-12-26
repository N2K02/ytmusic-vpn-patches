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
	"slices"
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
	maxRetryWait = 10 * time.Second
	probeTimeout = 8 * time.Second
	probeCount   = 3
	suspectPause = 10 * time.Second

	// ProbeTarget is what a VPN has to reach to be useful in this app.
	ProbeTarget = "www.youtube.com:443"
)

// session is one running WireGuard device.
type session struct {
	index  int
	since  time.Time
	device *device.Device
	net    *netstack.Net
}

// Tunnel keeps one of its configurations connected and proxies the app through it.
//
// Nothing here ever connects directly: until a VPN works, and whenever none does,
// proxied connections fail instead of leaving through the normal network.
type Tunnel struct {
	configs  []*Config
	probe    string
	auth     string
	listener net.Listener
	ctx      context.Context
	cancel   context.CancelFunc
	suspect  chan struct{} // Signals that connections through the VPN are failing.
	want     chan int      // The configuration that the user wants to use now.
	done     chan struct{} // Closed when the supervisor has cleaned up.

	mu      sync.Mutex
	session *session
	changed chan struct{} // Closed and replaced whenever session changes.
	lastErr string
}

// Start listens immediately and connects in the background, so the caller can configure the
// app's network stack without blocking. The configurations are tried in the given order.
func Start(configs []*Config, probe, user, password string) (*Tunnel, error) {
	if user == "" || password == "" {
		return nil, errors.New("proxy credentials are required")
	}
	if len(configs) == 0 {
		return nil, errors.New("no configuration")
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	t := &Tunnel{
		configs:  configs,
		probe:    probe,
		auth:     "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+password)),
		listener: listener,
		ctx:      ctx,
		cancel:   cancel,
		suspect:  make(chan struct{}, 1),
		want:     make(chan int, 1),
		done:     make(chan struct{}),
		changed:  make(chan struct{}),
	}
	go t.supervise()
	go t.serve()
	return t, nil
}

// Port is the loopback port of the proxy.
func (t *Tunnel) Port() int { return t.listener.Addr().(*net.TCPAddr).Port }

// Active is the index of the connected configuration, or -1.
func (t *Tunnel) Active() int {
	if s := t.current(); s != nil {
		return s.index
	}
	return -1
}

// Use switches to a configuration, or connects again if it is the one in use. If it does not
// work, the next one is tried as usual.
func (t *Tunnel) Use(index int) {
	select {
	case <-t.want: // Only the last choice counts.
	default:
	}
	select {
	case t.want <- index:
	default:
	}
}

// Close stops the proxy and the VPN.
func (t *Tunnel) Close() {
	t.cancel()
	_ = t.listener.Close()
	<-t.done
}

func (t *Tunnel) current() *session {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.session
}

func (t *Tunnel) publish(s *session, reason string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.session, t.lastErr = s, reason
	close(t.changed)
	t.changed = make(chan struct{})
}

// supervise connects the first configuration that really works, and moves on to the next one
// when it stops working.
func (t *Tunnel) supervise() {
	defer close(t.done)
	wait := time.Second
	for failures, i := 0, 0; t.ctx.Err() == nil; i = (i + 1) % len(t.configs) {
		s, err := open(t.ctx, t.configs[i])
		if err == nil {
			s.index, s.since = i, time.Now()
			if _, err = measure(t.ctx, s.net, t.probe, 1); err == nil {
				failures, wait = 0, time.Second
				t.publish(s, "")
				next := t.watch(s)
				err = errors.New("the VPN server stopped responding")
				if next >= 0 {
					err = errors.New("switching the server")
				}
				t.publish(nil, err.Error())
				if next >= 0 {
					s.device.Close()
					i = next - 1 // The loop adds one.
					continue
				}
			}
			s.device.Close()
		}
		t.mu.Lock()
		t.lastErr = err.Error()
		t.mu.Unlock()

		// Only pause after all of them failed, which mostly means that the phone is offline.
		if failures++; failures%len(t.configs) != 0 {
			continue
		}
		select {
		case <-t.ctx.Done():
		case next := <-t.want:
			i = next - 1
		case <-time.After(wait):
			wait = min(wait*2, maxRetryWait)
		}
	}
}

// watch returns when the session no longer works, or with the index that the user wants instead,
// which is -1 otherwise. A failed connection alone is no proof, as a
// website can be down too, so the VPN is checked before it is given up.
func (t *Tunnel) watch(s *session) int {
	var pause <-chan time.Time
	suspect := t.suspect
	for {
		select {
		case <-t.ctx.Done():
			return -1
		case next := <-t.want:
			return next
		case <-pause:
			pause, suspect = nil, t.suspect
		case <-suspect:
			if _, err := measure(t.ctx, s.net, t.probe, 1); err != nil {
				return -1
			}
			pause, suspect = time.After(suspectPause), nil
		}
	}
}

// open starts a WireGuard device for one configuration.
func open(ctx context.Context, config *Config) (*session, error) {
	settings, err := config.uapi(func(endpoint string) (string, error) {
		return resolveEndpoint(ctx, endpoint)
	})
	if err != nil {
		return nil, err
	}
	tun, stack, err := netstack.CreateNetTUN(config.addresses, config.dns, config.mtu)
	if err != nil {
		return nil, errors.New("could not create the network stack")
	}
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	if err = dev.IpcSet(settings); err == nil {
		err = dev.Up()
	}
	if err != nil {
		dev.Close()
		return nil, errors.New("could not start WireGuard")
	}
	return &session{device: dev, net: stack}, nil
}

// measure returns the median time to connect to target through the VPN.
func measure(ctx context.Context, stack *netstack.Net, target string, count int) (time.Duration, error) {
	times := make([]time.Duration, 0, count)
	// The first connection includes the handshake and DNS, so it only counts when it is the only one.
	for i := 0; i < count+1; i++ {
		dialCtx, cancel := context.WithTimeout(ctx, probeTimeout)
		began := time.Now()
		c, err := stack.DialContext(dialCtx, "tcp", target)
		cancel()
		if err != nil {
			return 0, errors.New("the VPN server does not respond")
		}
		took := time.Since(began)
		_ = c.Close()
		if count == 1 {
			return took, nil
		}
		if i > 0 {
			times = append(times, took)
		}
	}
	slices.Sort(times)
	return times[len(times)/2], nil
}

// Test measures a configuration that is not in use.
func Test(ctx context.Context, config *Config, probe string) (time.Duration, error) {
	s, err := open(ctx, config)
	if err != nil {
		return 0, err
	}
	defer s.device.Close()
	return measure(ctx, s.net, probe, probeCount)
}

// Test measures one of the tunnel's configurations. The one in use is measured through the
// running session, because a second device with its key would take over the connection.
func (t *Tunnel) Test(index int) (time.Duration, error) {
	if s := t.current(); s != nil && s.index == index {
		return measure(t.ctx, s.net, t.probe, probeCount)
	}
	return Test(t.ctx, t.configs[index], t.probe)
}

// Find returns the index of a configuration of the tunnel, or -1.
func (t *Tunnel) Find(config *Config) int {
	return slices.IndexFunc(t.configs, func(c *Config) bool {
		// One key can be used with several servers.
		return c.privateKey == config.privateKey && c.peers[0].endpoint == config.peers[0].endpoint
	})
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

// Status is one of "connected", "idle", "connecting" or "error: reason".
// Connected means that a handshake with the server really happened recently.
func (t *Tunnel) Status() string {
	t.mu.Lock()
	s, lastErr := t.session, t.lastErr
	t.mu.Unlock()
	if t.ctx.Err() != nil {
		return "error: stopped"
	}
	if s == nil {
		if lastErr != "" {
			return "error: " + lastErr
		}
		return "connecting"
	}
	state, err := s.device.IpcGet()
	if err != nil {
		return "error: could not read the WireGuard state"
	}
	if handshakeIsRecent(state, time.Now()) {
		return "connected"
	}
	// It worked before, and WireGuard is silent while the app does not use the network.
	return "idle"
}

// Details describes the current connection as lines of key=value, or is empty without one:
// server (address), since and handshake (seconds ago), received and sent (bytes).
func (t *Tunnel) Details() string {
	s := t.current()
	if s == nil {
		return ""
	}
	state, err := s.device.IpcGet()
	if err != nil {
		return ""
	}
	return details(state, s.since, time.Now())
}

func details(state string, since, now time.Time) string {
	var received, sent, handshake int64
	server := ""
	for _, line := range strings.Split(state, "\n") {
		key, value, _ := strings.Cut(line, "=")
		number, _ := strconv.ParseInt(value, 10, 64)
		switch key {
		case "endpoint":
			server = value
		case "rx_bytes":
			received += number
		case "tx_bytes":
			sent += number
		case "last_handshake_time_sec":
			handshake = max(handshake, number)
		}
	}
	text := fmt.Sprintf("server=%s\nsince=%d\nreceived=%d\nsent=%d\n",
		server, int64(now.Sub(since).Seconds()), received, sent)
	if handshake > 0 {
		text += fmt.Sprintf("handshake=%d\n", max(0, now.Unix()-handshake))
	}
	return text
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

// dial resolves names with the VPN's DNS and connects through the VPN.
func (t *Tunnel) dial(target string) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(t.ctx, dialTimeout)
	defer cancel()
	for {
		t.mu.Lock()
		s, changed := t.session, t.changed
		t.mu.Unlock()
		if s == nil {
			select {
			case <-changed:
				continue
			case <-ctx.Done():
				return nil, ctx.Err()
			}
		}
		c, err := s.net.DialContext(ctx, "tcp", target)
		if err != nil {
			select {
			case t.suspect <- struct{}{}:
			default:
			}
		}
		return c, err
	}
}

func closeWrite(c net.Conn) {
	if half, ok := c.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
}
