package tunnel

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"sync"
	"time"

	"github.com/N2K02/ytmusic-vpn-patches/native/netstack"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

const (
	// Asking through a distant VPN server can take longer than connecting, so answers are kept.
	dnsLifetime = 5 * time.Minute
	// With several addresses, the next one is tried when one takes this long.
	addressTimeout = 6 * time.Second
	maxAddresses   = 3
)

// lookupWaits are the times after which an unanswered question is asked again. A lost one would cost
// the 5 seconds that a DNS client usually waits, right when the app waits for a new server.
var lookupWaits = []time.Duration{time.Second, 2 * time.Second}

// FirstHosts are what the app connects to when it opens. They are looked up while the VPN connects.
var FirstHosts = []string{"music.youtube.com", "youtubei.googleapis.com"}

// session is one running WireGuard device.
type session struct {
	config  *Config
	since   time.Time
	device  *device.Device
	net     *netstack.Net
	ctx     context.Context
	cancel  context.CancelFunc
	checked <-chan error // The result of the first check.

	mu    sync.Mutex
	names map[string]*lookup
}

type lookup struct {
	done      chan struct{}
	addresses []netip.Addr
	err       error
	at        time.Time
}

// establish returns as soon as the server answered, while the first check still runs.
// The session lives until it is closed or life ends.
func establish(ctx, life context.Context, config *Config, probe string) (*session, error) {
	for attempt := range handshakeAttempts {
		s, err := open(ctx, life, config, attempt)
		if err != nil {
			return nil, err
		}
		// These also start the handshake, as WireGuard is silent without traffic.
		s.checked = s.check(probe)
		for _, host := range FirstHosts {
			go func() { _, _ = s.lookup(s.ctx, host) }()
		}
		if s.waitForHandshake(ctx) {
			return s, nil
		}
		s.close()
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
	}
	return nil, errors.New("the server does not answer")
}

// open starts a WireGuard device.
func open(ctx, life context.Context, config *Config, attempt int) (*session, error) {
	settings, err := config.uapi(func(endpoint string) (string, error) {
		return resolveEndpoint(ctx, config.endpointFor(attempt, endpoint))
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
	s := &session{config: config, since: time.Now(), device: dev, net: stack, names: map[string]*lookup{}}
	s.ctx, s.cancel = context.WithCancel(life)
	return s, nil
}

func (s *session) close() {
	s.cancel()
	s.device.Close()
}

func (s *session) waitForHandshake(ctx context.Context) bool {
	began := time.Now()
	timeout := time.After(handshakeTimeout)
	for {
		if state, err := s.device.IpcGet(); err == nil && handshakeIsRecent(state, time.Now()) {
			return true
		}
		select {
		case <-ctx.Done():
			return false
		case <-timeout:
			return false
		case <-time.After(pollWait(time.Since(began))):
		}
	}
}

// pollWait notices a quick answer at once, without asking 50 times a second for a server that is down.
func pollWait(waited time.Duration) time.Duration {
	if waited < handshakeSoon {
		return handshakePoll
	}
	return slowHandshakePoll
}

// check tells whether secure connections to the internet are possible through the VPN.
func (s *session) check(probe string) <-chan error {
	result := make(chan error, 1)
	go func() {
		_, err := s.measure(s.ctx, probe, 0)
		result <- err
	}()
	return result
}

// secure makes a whole secure connection, as some servers accept connections and then close them.
// Another try shows that it was not a single one that got lost.
func (s *session) secure(ctx context.Context, target string) error {
	for attempt := range 2 {
		dialCtx, stop := context.WithTimeout(ctx, probeTimeout)
		c, err := s.dial(dialCtx, target)
		stop()
		if err != nil {
			break
		}
		limited, cancel := context.WithTimeout(ctx, probeTimeout)
		err = greet(limited, c, target)
		late := limited.Err() != nil
		cancel()
		_ = c.Close()
		if err == nil {
			return nil
		}
		if late {
			break
		}
		if attempt == 1 {
			return errRefused
		}
	}
	return errors.New("the VPN server does not respond")
}

// greet is a TLS handshake that expects a certificate for the name of target. Nothing is sent or used
// after it, so who signed the certificate does not matter. The app checks that for its connections.
func greet(ctx context.Context, c net.Conn, target string) error {
	host, _, err := net.SplitHostPort(target)
	if err != nil {
		return err
	}
	return tls.Client(c, &tls.Config{
		ServerName:         host,
		InsecureSkipVerify: true,
		VerifyConnection: func(state tls.ConnectionState) error {
			return state.PeerCertificates[0].VerifyHostname(host)
		},
	}).HandshakeContext(ctx)
}

// measure returns the median time to connect to target through the VPN, which has to allow secure
// connections. That is all it finds out with a count of 0.
func (s *session) measure(ctx context.Context, target string, count int) (time.Duration, error) {
	// This one also looks up the name, so it is not measured.
	first, stop := context.WithTimeout(ctx, 2*probeTimeout)
	defer stop()
	if err := s.secure(first, target); err != nil || count == 0 {
		return 0, err
	}
	times := make([]time.Duration, 0, count)
	for range count {
		dialCtx, cancel := context.WithTimeout(ctx, probeTimeout)
		began := time.Now()
		c, err := s.dial(dialCtx, target)
		cancel()
		if err != nil {
			return 0, errors.New("the VPN server does not respond")
		}
		times = append(times, time.Since(began))
		_ = c.Close()
	}
	slices.Sort(times)
	return times[len(times)/2], nil
}

// dial connects through the VPN, and looks up names with the DNS of the VPN.
func (s *session) dial(ctx context.Context, target string) (net.Conn, error) {
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := strconv.ParseUint(portText, 10, 16)
	if err != nil {
		return nil, err
	}
	if address, err := netip.ParseAddr(host); err == nil {
		return s.net.DialContextTCPAddrPort(ctx, netip.AddrPortFrom(address, uint16(port)))
	}

	addresses, err := s.lookup(ctx, host)
	if err != nil {
		return nil, err
	}
	addresses = addresses[:min(len(addresses), maxAddresses)]
	for i, address := range addresses {
		attempt, cancel := ctx, context.CancelFunc(func() {})
		if i < len(addresses)-1 {
			attempt, cancel = context.WithTimeout(ctx, addressTimeout)
		}
		var c net.Conn
		c, err = s.net.DialContextTCPAddrPort(attempt, netip.AddrPortFrom(address, uint16(port)))
		cancel()
		if err == nil {
			return c, nil
		}
		if ctx.Err() != nil {
			break
		}
	}
	s.forget(host)
	return nil, err
}

// lookup asks once for connections that need the same name at the same time.
func (s *session) lookup(ctx context.Context, host string) ([]netip.Addr, error) {
	s.mu.Lock()
	entry := s.names[host]
	if entry == nil || entry.expired() {
		entry = &lookup{done: make(chan struct{})}
		s.names[host] = entry
		go s.resolve(host, entry)
	}
	s.mu.Unlock()
	select {
	case <-entry.done:
		return entry.addresses, entry.err
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (l *lookup) expired() bool {
	select {
	case <-l.done:
		return l.err != nil || time.Since(l.at) > dnsLifetime
	default:
		return false
	}
}

func (s *session) resolve(host string, entry *lookup) {
	defer close(entry.done)
	ctx, cancel := context.WithTimeout(s.ctx, dialTimeout)
	defer cancel()
	found, err := askAgain(ctx, lookupWaits, func(ctx context.Context) ([]string, error) {
		return s.net.LookupContextHost(ctx, host)
	})
	for _, text := range found {
		if address, parseErr := netip.ParseAddr(text); parseErr == nil {
			entry.addresses = append(entry.addresses, address)
		}
	}
	if err == nil && len(entry.addresses) == 0 {
		err = errors.New("the name has no address")
	}
	entry.err, entry.at = err, time.Now()
}

// askAgain asks once more after each wait without an answer, and uses the first answer to any of them.
// A failure counts when nothing else is left to wait for, and at once if the name does not exist.
func askAgain(ctx context.Context, waits []time.Duration, ask func(context.Context) ([]string, error)) ([]string, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type answer struct {
		found []string
		err   error
	}
	answers := make(chan answer, len(waits)+1)
	open := 0
	for {
		open++
		go func() {
			found, err := ask(ctx)
			answers <- answer{found, err}
		}()
		var again <-chan time.Time
		var timer *time.Timer
		if len(waits) > 0 {
			timer = time.NewTimer(waits[0])
			again, waits = timer.C, waits[1:]
		}
		for waiting := true; waiting; {
			select {
			case a := <-answers:
				open--
				var failure *net.DNSError
				missing := errors.As(a.err, &failure) && failure.IsNotFound
				if a.err == nil || missing || ctx.Err() != nil || (open == 0 && again == nil) {
					if timer != nil {
						timer.Stop()
					}
					return a.found, a.err
				}
			case <-again:
				waiting = false
			}
		}
	}
}

func (s *session) forget(host string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.names, host)
}
