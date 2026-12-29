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
	"sync/atomic"
	"time"
)

const (
	dialTimeout = 20 * time.Second
	// How long to wait before all servers are tried again. Without a connection that waits for the
	// VPN there is no hurry, and trying costs battery. A new connection or network ends the wait.
	maxRetryWait     = 10 * time.Second
	maxIdleRetryWait = 5 * time.Minute
	// WireGuard only repeats a lost handshake after 5 seconds, so a new device is used sooner.
	handshakeTimeout  = 3 * time.Second
	handshakeAttempts = 4
	handshakePoll     = 20 * time.Millisecond
	handshakeSoon     = 400 * time.Millisecond // Most servers answered by then.
	slowHandshakePoll = 100 * time.Millisecond
	probeTimeout      = 8 * time.Second
	probeCount        = 3
	suspectPause      = 10 * time.Second
	slowDial          = 4 * time.Second // When to check the VPN, without giving up the connection.

	// Up to this many bytes are no answer to the start of a secure connection, but at most a refusal.
	refusalSize = 7

	// ProbeTarget is what a VPN has to reach to be useful in this app. The app asks it for everything
	// it shows, so its name is one of FirstHosts, which are looked up anyway.
	ProbeTarget = "youtubei.googleapis.com:443"
)

// Log receives what the engine does. It never gets keys, addresses or websites.
var Log = func(string) {}

var (
	errSwitched = errors.New("another server was chosen")
	errOffline  = errors.New("the phone has no network")
	errRefused  = errors.New("the server closes secure connections")
)

// Tunnel keeps one of its configurations connected and proxies the app through it.
//
// Nothing here ever connects directly: until a VPN works, and whenever none does,
// proxied connections fail instead of leaving through the normal network.
type Tunnel struct {
	probe    string
	auth     string
	hasRoute func(endpoint string) bool // Whether the phone has a network that leads there.
	listener net.Listener
	ctx      context.Context
	cancel   context.CancelFunc
	suspect  chan struct{} // Signals that connections through the VPN are failing.
	wake     chan struct{} // Signals that wanted or configs changed.
	demand   chan struct{} // Signals that a connection waits for the VPN.
	moved    chan struct{} // Signals that the phone has another network.
	done     chan struct{} // Closed when the supervisor has cleaned up.

	mu       sync.Mutex
	configs  []*Config // Best first.
	wanted   *Config   // What the user chose, until it was tried.
	choices  int       // Counts how often the user chose, to notice a new choice.
	session  *session
	changed  chan struct{} // Closed and replaced whenever session changes.
	lastErr  string
	failures int // How often in a row no server worked.
	waiting  int // Connections that wait for the VPN.
	open     int // Connections that use the VPN.
	refused  int // Connections that were closed instead of answered, since the last check.
}

// Start listens immediately and connects in the background, so the caller can configure the
// app's network stack without blocking. The configurations are tried in the given order.
func Start(configs []*Config, probe, user, password string) (*Tunnel, error) {
	return launch(configs, probe, user, password, hasRoute)
}

func launch(configs []*Config, probe, user, password string, hasRoute func(string) bool) (*Tunnel, error) {
	if user == "" || password == "" {
		return nil, errors.New("proxy credentials are required")
	}
	if len(configs) == 0 {
		return nil, errors.New("no configuration")
	}
	listener, err := listen()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithCancel(context.Background())
	t := &Tunnel{
		configs:  configs,
		probe:    probe,
		auth:     "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+password)),
		hasRoute: hasRoute,
		listener: listener,
		ctx:      ctx,
		cancel:   cancel,
		suspect:  make(chan struct{}, 1),
		wake:     make(chan struct{}, 1),
		demand:   make(chan struct{}, 1),
		moved:    make(chan struct{}, 1),
		done:     make(chan struct{}),
		changed:  make(chan struct{}),
	}
	go t.supervise()
	go t.serve()
	return t, nil
}

// listen turns off the keepalive that Go sends every 15 seconds. The app is on the same phone.
func listen() (net.Listener, error) {
	local := net.ListenConfig{KeepAlive: -1}
	return local.Listen(context.Background(), "tcp4", "127.0.0.1:0")
}

// Port is the loopback port of the proxy.
func (t *Tunnel) Port() int { return t.listener.Addr().(*net.TCPAddr).Port }

// Active is the position of the connected configuration, or -1.
func (t *Tunnel) Active() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.session == nil {
		return -1
	}
	return slices.IndexFunc(t.configs, t.session.config.same)
}

// IsActive tells if this is the connected configuration.
func (t *Tunnel) IsActive(config *Config) bool {
	s := t.current()
	return s != nil && s.config.same(config)
}

// Use switches to one of the configurations, or connects again if it is the one in use. If it does
// not work, the one that worked before is used again. It returns false for an unknown one.
func (t *Tunnel) Use(config *Config) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	known := find(t.configs, config)
	if known == nil {
		return false
	}
	t.wanted = known
	t.choices++
	t.failures = 0
	signal(t.wake)
	return true
}

// Update replaces the configurations while running. The connection is kept if it is still one of them.
func (t *Tunnel) Update(configs []*Config) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.configs = configs
	if t.wanted != nil {
		t.wanted = find(configs, t.wanted)
	}
	t.failures = 0
	signal(t.wake)
}

// NetworkChanged has to be called when the phone gets a network, or changes to another one. The VPN
// then connects at once, or finds out whether its connection still works.
func (t *Tunnel) NetworkChanged() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.failures = 0
	signal(t.moved)
	signal(t.wake)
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
	t.session, t.lastErr, t.refused = s, reason, 0
	close(t.changed)
	t.changed = make(chan struct{})
}

// queue returns what to try, in this order: the choice of the user, the one that worked last,
// the others, and at the end the one that just failed. It also returns the number of choices.
func (t *Tunnel) queue(worked, failed *Config) ([]*Config, int) {
	t.mu.Lock()
	defer t.mu.Unlock()
	var first, others, last []*Config
	if t.wanted != nil {
		first = append(first, t.wanted)
	}
	for _, c := range t.configs {
		switch {
		case t.wanted != nil && c.same(t.wanted):
		case failed != nil && c.same(failed):
			last = append(last, c)
		case worked != nil && c.same(worked):
			first = append(first, c)
		default:
			others = append(others, c)
		}
	}
	return slices.Concat(first, others, last), t.choices
}

// tried forgets the choice of the user after it was tried, unless there is a new one by now.
func (t *Tunnel) tried(config *Config, choice int, reason string) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.choices == choice && config.same(t.wanted) {
		t.wanted = nil
	}
	if reason != "" {
		t.lastErr = reason
	}
}

// outdated tells if the user chose again or removed this configuration.
func (t *Tunnel) outdated(config *Config, choice int) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.choices != choice || find(t.configs, config) == nil
}

func (t *Tunnel) describe(config *Config) string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return fmt.Sprintf("Server %d of %d", slices.IndexFunc(t.configs, config.same)+1, len(t.configs))
}

// supervise connects the first configuration that really works, and moves on to the next one
// when it stops working.
func (t *Tunnel) supervise() {
	defer close(t.done)
	var worked, failed *Config
	for t.ctx.Err() == nil {
		drain(t.wake) // What was signalled before is part of the queue.
		queue, choice := t.queue(worked, failed)
		if !slices.ContainsFunc(queue, t.reachable) {
			if t.fail(errOffline) {
				Log("Waiting, as " + errOffline.Error())
			}
			t.rest()
			continue
		}
		again := false
		for _, config := range queue {
			name := t.describe(config)
			began := time.Now()
			s, err := t.connect(config, choice)
			verified := false
			if err == nil {
				Log(fmt.Sprintf("%s answered after %d ms", name, time.Since(began).Milliseconds()))
				drain(t.suspect) // From connections of the previous one.
				t.publish(s, "")
				verified, err = t.watch(s, choice)
				t.publish(nil, err.Error())
				s.close()
			}
			if verified {
				worked, failed = config, nil
				t.recovered()
			}
			if errors.Is(err, errSwitched) {
				again = true
				break
			}
			if t.ctx.Err() != nil {
				return
			}
			Log(name + ": " + err.Error())
			t.tried(config, choice, err.Error())
			failed = config
			if worked == config {
				worked = nil
			}
			if verified {
				again = true
				break
			}
		}
		if again {
			continue
		}
		// None of them works, which mostly means that the network has no internet.
		t.rest()
	}
}

func (t *Tunnel) reachable(config *Config) bool { return t.hasRoute(config.peers[0].endpoint) }

// hasRoute tells if the phone has a network at all for this address, without sending anything.
func hasRoute(endpoint string) bool {
	host, _, err := net.SplitHostPort(endpoint)
	if err != nil {
		return true // Not a question of the network.
	}
	hosts := []string{host}
	if net.ParseIP(host) == nil {
		// Looking up the name would take long without a network. These are for documentation only.
		hosts = []string{"192.0.2.1", "2001:db8::1"}
	}
	for _, host := range hosts {
		// For UDP, this only chooses the network.
		if c, err := net.Dial("udp", net.JoinHostPort(host, "9")); err == nil {
			_ = c.Close()
			return true
		}
	}
	return false
}

// fail remembers why there is no connection. It returns whether that is new.
func (t *Tunnel) fail(reason error) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	known := t.lastErr == reason.Error()
	t.lastErr = reason.Error()
	return !known
}

func (t *Tunnel) recovered() {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.failures = 0
}

// retryWait is how long to wait after so many failures in a row.
func retryWait(failures int, waiting bool) time.Duration {
	limit := maxIdleRetryWait
	if waiting {
		limit = maxRetryWait
	}
	return min(time.Second<<min(failures, 20), limit)
}

// rest waits before the next try. It ends early for a choice of the user or another network, and
// gets shorter as soon as a connection waits for the VPN.
func (t *Tunnel) rest() {
	began := time.Now()
	for {
		t.mu.Lock()
		left := retryWait(t.failures, t.waiting > 0) - time.Since(began)
		if left <= 0 {
			t.failures++
			t.mu.Unlock()
			return
		}
		t.mu.Unlock()
		timer := time.NewTimer(left)
		select {
		case <-t.ctx.Done():
			timer.Stop()
			return
		case <-t.wake:
			timer.Stop()
			return
		case <-t.demand:
		case <-timer.C:
		}
		timer.Stop()
	}
}

// connect stops early if the user chooses another configuration.
func (t *Tunnel) connect(config *Config, choice int) (*session, error) {
	ctx, cancel := context.WithCancel(t.ctx)
	defer cancel()
	type result struct {
		session *session
		err     error
	}
	results := make(chan result, 1)
	go func() {
		s, err := establish(ctx, t.ctx, config, t.probe)
		results <- result{s, err}
	}()
	for {
		select {
		case r := <-results:
			return r.session, r.err
		case <-t.wake:
			if !t.outdated(config, choice) {
				continue
			}
			cancel()
			if r := <-results; r.session != nil {
				r.session.close()
			}
			return nil, errSwitched
		}
	}
}

// watch returns when the session no longer works, and whether it ever did. A failed connection
// alone is no proof, as a website can be down too, so the VPN is checked before it is given up.
//
// While the phone has no network the session is kept, because WireGuard goes on with the next one.
func (t *Tunnel) watch(s *session, choice int) (verified bool, err error) {
	var pause <-chan time.Time
	var suspect chan struct{}
	checked := s.checked // The first check runs since the device was started.
	moved := false       // Whether the network changed during the check.
	for {
		select {
		case <-t.ctx.Done():
			return verified, t.ctx.Err()
		case <-t.wake:
			if t.outdated(s.config, choice) {
				return verified, errSwitched
			}
		case <-t.moved:
			if checked != nil {
				moved = true
			} else if t.inUse() {
				pause, suspect, checked = nil, nil, s.check(t.probe)
			}
		case err := <-checked:
			if err != nil && moved {
				moved, checked = false, s.check(t.probe) // The old network may be the reason.
				continue
			}
			offline := err != nil && !t.reachable(s.config)
			if err != nil && !(verified && offline) {
				if offline {
					return false, errOffline
				}
				if errors.Is(err, errRefused) {
					return verified, err
				}
				if verified {
					return true, errors.New("the server stopped responding")
				}
				return false, errors.New("the server answers, but has no internet access")
			}
			if !verified {
				verified = true
				t.tried(s.config, choice, "")
				Log(t.describe(s.config) + " works")
			}
			moved, checked, pause = false, nil, time.After(suspectPause)
		case <-pause:
			pause, suspect = nil, t.suspect
		case <-suspect:
			suspect = nil
			if closed := t.takeRefused(); closed > 0 {
				Log(fmt.Sprintf("%s: checking it, as %d connections were closed", t.describe(s.config), closed))
			}
			if t.reachable(s.config) {
				checked = s.check(t.probe)
			} else {
				pause = time.After(suspectPause)
			}
		}
	}
}

// inUse tells if the app has connections, so that the VPN stays silent for an app that does nothing.
func (t *Tunnel) inUse() bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.open > 0 || t.waiting > 0
}

// Test measures a configuration. The one in use is measured through the running session, because
// a second device with its key would take over the connection.
func (t *Tunnel) Test(config *Config) (time.Duration, error) {
	if s := t.current(); s != nil && s.config.same(config) {
		return s.measure(t.ctx, t.probe, probeCount)
	}
	return Test(t.ctx, config, t.probe)
}

// Test measures a configuration that is not in use.
func Test(ctx context.Context, config *Config, probe string) (time.Duration, error) {
	s, err := establish(ctx, ctx, config, probe)
	if err != nil {
		return 0, err
	}
	defer s.close()
	return s.measure(ctx, probe, probeCount)
}

func find(configs []*Config, config *Config) *Config {
	for _, c := range configs {
		if c.same(config) {
			return c
		}
	}
	return nil
}

// signal and drain are for channels with room for one signal, where only its presence counts.
func signal(c chan struct{}) {
	select {
	case c <- struct{}{}:
	default:
	}
}

func drain(c chan struct{}) {
	select {
	case <-c:
	default:
	}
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

// Status is one of "connected", "idle", "connecting", "switching" or "error: reason".
// Connected means that a handshake with the server really happened recently.
func (t *Tunnel) Status() string {
	t.mu.Lock()
	s, lastErr := t.session, t.lastErr
	// Without a network, a choice of the user is kept for later.
	switching := t.wanted != nil && (s != nil || lastErr != errOffline.Error())
	t.mu.Unlock()
	if t.ctx.Err() != nil {
		return "error: stopped"
	}
	if switching {
		return "switching"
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
	t.count(&t.open, 1)
	defer t.count(&t.open, -1)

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
	var asked, left atomic.Bool // Whether the app sent something, and whether it finished first.
	go func() {
		defer close(done)
		_, _ = io.Copy(noticing{server, &asked}, reader)
		left.Store(true)
		closeWrite(server)
	}()
	answered, _ := io.Copy(client, server)
	if answered <= refusalSize && asked.Load() && !left.Load() {
		// One website can do that, or a VPN server that lets nothing through. The check finds out.
		t.count(&t.refused, 1)
		signal(t.suspect)
	}
	closeWrite(client)
	// The server is finished, so there is nothing left to wait for.
	_ = client.Close()
	_ = server.Close()
	<-done
}

// noticing is a writer that remembers whether anything was written.
type noticing struct {
	io.Writer
	used *atomic.Bool
}

func (n noticing) Write(data []byte) (int, error) {
	n.used.Store(true)
	return n.Writer.Write(data)
}

func (t *Tunnel) takeRefused() int {
	t.mu.Lock()
	defer t.mu.Unlock()
	refused := t.refused
	t.refused = 0
	return refused
}

func (t *Tunnel) count(connections *int, change int) {
	t.mu.Lock()
	defer t.mu.Unlock()
	*connections += change
}

// dial resolves names with the VPN's DNS and connects through the VPN.
func (t *Tunnel) dial(target string) (net.Conn, error) {
	ctx, cancel := context.WithTimeout(t.ctx, dialTimeout)
	defer cancel()
	for {
		t.mu.Lock()
		s, changed := t.session, t.changed
		if s == nil {
			t.waiting++
		}
		t.mu.Unlock()
		if s == nil {
			signal(t.demand)
			select {
			case <-changed:
			case <-ctx.Done():
			}
			t.count(&t.waiting, -1)
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			continue
		}
		attempt, stop := context.WithCancel(ctx)
		unlink := context.AfterFunc(s.ctx, stop)
		slow := time.AfterFunc(slowDial, func() { signal(t.suspect) })
		c, err := s.dial(attempt, target)
		slow.Stop()
		unlink()
		stop()
		if err != nil && s.ctx.Err() != nil && ctx.Err() == nil {
			continue // The server was changed meanwhile, so the new one is used.
		}
		if err != nil {
			signal(t.suspect)
		}
		return c, err
	}
}

func closeWrite(c net.Conn) {
	if half, ok := c.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
}
