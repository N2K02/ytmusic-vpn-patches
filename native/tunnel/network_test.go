package tunnel

import (
	"io"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func TestRetryWait(t *testing.T) {
	for _, c := range []struct {
		failures int
		waiting  bool
		want     time.Duration
	}{
		{0, true, time.Second}, {1, true, 2 * time.Second}, {3, true, 8 * time.Second},
		{4, true, maxRetryWait}, {1000, true, maxRetryWait},
		{0, false, time.Second}, {4, false, 16 * time.Second},
		{9, false, maxIdleRetryWait}, {1000, false, maxIdleRetryWait},
	} {
		if got := retryWait(c.failures, c.waiting); got != c.want {
			t.Errorf("%d %t: %v", c.failures, c.waiting, got)
		}
	}
}

func TestPollWait(t *testing.T) {
	polls := 0
	for waited := time.Duration(0); waited < handshakeTimeout; waited += pollWait(waited) {
		polls++
	}
	if pollWait(0) != handshakePoll || polls > 50 {
		t.Fatalf("%d polls for a server that is down", polls)
	}
}

func TestHasRoute(t *testing.T) {
	// The first ones also exist on a computer without a network.
	for endpoint, want := range map[string]bool{"127.0.0.1:51820": true, "nonsense": true} {
		if hasRoute(endpoint) != want {
			t.Errorf("%s: want %t", endpoint, want)
		}
	}
}

// Only runs where test-on-device.sh turns the network of an emulator on and off.
func TestNetworkOfTheDevice(t *testing.T) {
	want := os.Getenv("ENGINE_NETWORK")
	if want == "" {
		t.Skip("not known whether there is a network")
	}
	for _, endpoint := range []string{"203.0.113.1:51820", "vpn.example.com:51820"} {
		if hasRoute(endpoint) != (want == "on") {
			t.Errorf("%s: the network is %s", endpoint, want)
		}
	}
	if want == "on" {
		// The real website that decides whether a server works has to pass the check of the engine.
		c, err := net.DialTimeout("tcp", ProbeTarget, dialTimeout)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		if err = greet(t.Context(), c, ProbeTarget); err != nil {
			t.Fatal(err)
		}
	}
}

func TestTheProxySendsNoKeepalive(t *testing.T) {
	listener, err := listen()
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	client, err := net.Dial("tcp", listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	accepted, err := listener.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer accepted.Close()
	raw, err := accepted.(*net.TCPConn).SyscallConn()
	if err != nil {
		t.Fatal(err)
	}
	if err = raw.Control(func(fd uintptr) {
		if on, err := syscall.GetsockoptInt(int(fd), syscall.SOL_SOCKET, syscall.SO_KEEPALIVE); err != nil || on != 0 {
			t.Errorf("keepalive %d, %v", on, err)
		}
	}); err != nil {
		t.Fatal(err)
	}
}

// phone is a network that can be turned off. Its datagrams reach the server only while it is on.
type phone struct {
	config *Config
	on     atomic.Bool
	sent   atomic.Int32
}

func newPhone(t *testing.T, conf string) *phone {
	t.Helper()
	p := &phone{config: parse(t, conf)}
	server, err := net.ResolveUDPAddr("udp4", p.config.peers[0].endpoint)
	if err != nil {
		t.Fatal(err)
	}
	relay, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { relay.Close() })
	p.config.peers[0].endpoint = relay.LocalAddr().String()
	go func() {
		var mu sync.Mutex
		upstream := map[string]*net.UDPConn{}
		buffer := make([]byte, 65536)
		for {
			n, from, err := relay.ReadFrom(buffer)
			if err != nil {
				return
			}
			p.sent.Add(1)
			if !p.on.Load() {
				continue
			}
			mu.Lock()
			c := upstream[from.String()]
			if c == nil {
				if c, err = net.DialUDP("udp4", nil, server); err != nil {
					mu.Unlock()
					return
				}
				t.Cleanup(func() { c.Close() })
				upstream[from.String()] = c
				go func() {
					answer := make([]byte, 65536)
					for {
						n, err := c.Read(answer)
						if err != nil {
							return
						}
						if p.on.Load() {
							_, _ = relay.WriteTo(answer[:n], from)
						}
					}
				}()
			}
			mu.Unlock()
			_, _ = c.Write(buffer[:n])
		}
	}()
	return p
}

func (p *phone) start(t *testing.T) *Tunnel {
	t.Helper()
	tunnel, err := launch([]*Config{p.config}, testProbe, "user", "secret", func(string) bool { return p.on.Load() })
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tunnel.Close)
	return tunnel
}

func TestDoesNothingWithoutANetwork(t *testing.T) {
	t.Parallel()
	phone := newPhone(t, fakeServer(t))
	tunnel := phone.start(t)
	time.Sleep(4 * time.Second)
	if sent := phone.sent.Load(); sent != 0 {
		t.Fatalf("sent %d datagrams", sent)
	}
	if status := tunnel.Status(); status != "error: "+errOffline.Error() {
		t.Fatal(status)
	}
	if tunnel.Status() != "error: the phone has no network" {
		t.Fatal("TunnelPolicy.OFFLINE of the app has to be the same")
	}
	tunnel.Use(phone.config)
	time.Sleep(200 * time.Millisecond)
	if status := tunnel.Status(); status != "error: "+errOffline.Error() {
		t.Fatalf("a choice does not help: %s", status)
	}

	phone.on.Store(true)
	began := time.Now()
	tunnel.NetworkChanged()
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	if took := time.Since(began); took > time.Second {
		t.Fatalf("took %v", took)
	}
}

// Without the news of a network, it still has to be found.
func TestFindsANetworkByItself(t *testing.T) {
	t.Parallel()
	phone := newPhone(t, fakeServer(t))
	tunnel := phone.start(t)
	time.Sleep(500 * time.Millisecond)
	phone.on.Store(true)
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatalf("code %d", code)
	}
}

func TestAConnectionEndsALongRest(t *testing.T) {
	t.Parallel()
	phone := newPhone(t, fakeServer(t))
	tunnel := phone.start(t)
	time.Sleep(200 * time.Millisecond)
	tunnel.mu.Lock()
	tunnel.failures = 20 // As after hours without any use.
	tunnel.mu.Unlock()
	time.Sleep(2 * time.Second) // The rest that was running ends, and a long one begins.
	phone.on.Store(true)
	time.Sleep(3 * time.Second)
	if tunnel.current() != nil {
		t.Fatal("did not rest")
	}
	began := time.Now()
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatalf("code %d", code)
	}
	if took := time.Since(began); took > maxRetryWait {
		t.Fatalf("took %v", took)
	}
}

func TestKeepsTheConnectionWithoutANetwork(t *testing.T) {
	t.Parallel()
	phone := newPhone(t, fakeServer(t))
	phone.on.Store(true)
	tunnel := phone.start(t)
	c, r, code := connect(t, tunnel, testProbe, "secret")
	if code != 200 {
		t.Fatalf("code %d", code)
	}
	waitFor(t, "checked", func() bool { return tunnel.current() != nil && tunnel.Status() == "connected" })
	before := tunnel.current()
	time.Sleep(time.Second)

	phone.on.Store(false)
	tunnel.NetworkChanged() // The connection is in use, so this checks the VPN, which fails.
	time.Sleep(2*probeTimeout + 2*time.Second)
	if tunnel.current() != before {
		t.Fatal("gave up the connection")
	}
	phone.on.Store(true)
	tunnel.NetworkChanged()
	if _, err := io.WriteString(c, "still here"); err != nil {
		t.Fatal(err)
	}
	answer := make([]byte, 10)
	_ = c.SetReadDeadline(time.Now().Add(20 * time.Second))
	if _, err := io.ReadFull(r, answer); err != nil || string(answer) != "still here" {
		t.Fatalf("%q %v", answer, err)
	}
	if tunnel.current() != before {
		t.Fatal("connected again")
	}
}

func TestANewNetworkFindsADeadServer(t *testing.T) {
	t.Parallel()
	conf, stop := stoppableServer(t)
	other := parse(t, fakeServer(t))
	tunnel := startAll(t, parse(t, conf), other)
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatalf("code %d", code)
	}
	waitFor(t, "checked", func() bool { return tunnel.Status() == "connected" })
	time.Sleep(500 * time.Millisecond)
	stop()
	tunnel.NetworkChanged()
	waitFor(t, "the other server", func() bool { return tunnel.IsActive(other) })
}

func TestANewNetworkLeavesAnIdleVPNAlone(t *testing.T) {
	t.Parallel()
	phone := newPhone(t, fakeServerWithDNS(t, new(atomic.Int32))) // Unanswered names are asked for again.
	phone.on.Store(true)
	tunnel := phone.start(t)
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	time.Sleep(2 * time.Second)
	before := phone.sent.Load()
	for range 5 {
		tunnel.NetworkChanged()
		time.Sleep(200 * time.Millisecond)
	}
	if sent := phone.sent.Load() - before; sent > 1 { // One can be a late acknowledgement.
		t.Fatalf("sent %d datagrams for an app that does nothing", sent)
	}
}

// What crashed on the phone: the connection is replaced while music still arrives.
func TestReplacingAConnectionInFullUse(t *testing.T) {
	t.Parallel()
	conf, _, inside := server(t)
	music, err := inside.ListenTCP(netip.AddrPortFrom(netip.Addr{}, 8000))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := music.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				for data := make([]byte, 32<<10); ; {
					if _, err := c.Write(data); err != nil {
						return
					}
				}
			}()
		}
	}()
	config := parse(t, conf)
	tunnel := startAll(t, config)
	var received atomic.Int64
	for range 4 {
		go func() {
			for t.Context().Err() == nil {
				if c, err := tunnel.dial("10.9.0.1:8000"); err == nil {
					n, _ := io.Copy(io.Discard, c)
					received.Add(n)
					c.Close()
				}
			}
		}()
	}
	for range 40 {
		waitFor(t, "connected", func() bool { return tunnel.current() != nil && tunnel.Status() != "switching" })
		time.Sleep(50 * time.Millisecond)
		tunnel.Use(config)
		time.Sleep(20 * time.Millisecond)
	}
	if received.Load() == 0 {
		t.Fatal("nothing arrived")
	}
}
