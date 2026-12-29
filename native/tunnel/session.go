package tunnel

import (
	"context"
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

// check tells whether the internet can be reached through the VPN.
func (s *session) check(probe string) <-chan error {
	result := make(chan error, 1)
	go func() {
		_, err := s.measure(s.ctx, probe, 1)
		result <- err
	}()
	return result
}

// measure returns the median time to connect to target through the VPN.
func (s *session) measure(ctx context.Context, target string, count int) (time.Duration, error) {
	times := make([]time.Duration, 0, count)
	for i := range count + 1 {
		dialCtx, cancel := context.WithTimeout(ctx, probeTimeout)
		began := time.Now()
		c, err := s.dial(dialCtx, target)
		cancel()
		if err != nil {
			return 0, errors.New("the VPN server does not respond")
		}
		took := time.Since(began)
		_ = c.Close()
		if count == 1 {
			return took, nil
		}
		// The first one includes the lookup of the name.
		if i > 0 {
			times = append(times, took)
		}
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
	found, err := s.net.LookupContextHost(ctx, host)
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

func (s *session) forget(host string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.names, host)
}
