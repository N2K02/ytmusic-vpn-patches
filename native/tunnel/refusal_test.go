package tunnel

import (
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/netip"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// refusingServer answers WireGuard and accepts connections, but closes the secure ones, like the
// server that made this necessary.
func refusingServer(t *testing.T) (*Config, *atomic.Bool) {
	t.Helper()
	refuses := new(atomic.Bool)
	refuses.Store(true)
	conf, _, _ := serverThat(t, refuses)
	return parse(t, conf), refuses
}

func collectLog(t *testing.T) func() string {
	t.Helper()
	var mu sync.Mutex
	var lines []string
	before := Log
	Log = func(line string) { mu.Lock(); defer mu.Unlock(); lines = append(lines, line) }
	t.Cleanup(func() { Log = before })
	return func() string { mu.Lock(); defer mu.Unlock(); return strings.Join(lines, "\n") }
}

func TestSkipsAServerThatClosesSecureConnections(t *testing.T) {
	log := collectLog(t)
	refusing, _ := refusingServer(t)
	good := parse(t, fakeServer(t))
	began := time.Now()
	tunnel := startAll(t, refusing, good)
	waitFor(t, "the good one", func() bool { return tunnel.IsActive(good) && strings.Contains(log(), "Server 2 of 2 works") })
	if took := time.Since(began); took > 3*time.Second {
		t.Fatal(took)
	}
	if want := "Server 1 of 2: " + errRefused.Error(); !strings.Contains(log(), want) {
		t.Fatalf("missing %q in %q", want, log())
	}
	tunnel.Close()
}

func TestChoosingAServerThatClosesSecureConnectionsGoesBack(t *testing.T) {
	refusing, _ := refusingServer(t)
	other, worked := parse(t, fakeServer(t)), parse(t, fakeServer(t))
	tunnel := startAll(t, other, refusing, worked)
	tunnel.Use(worked)
	waitFor(t, "worked", func() bool { return tunnel.Status() == "connected" && tunnel.IsActive(worked) })
	tunnel.Use(refusing)
	// The app saves the server that is active as soon as nothing is switching any more.
	waitFor(t, "the end of the switch", func() bool { return tunnel.Status() == "connected" })
	if !tunnel.IsActive(worked) {
		t.Fatalf("active %d", tunnel.Active())
	}
}

// The server worked when it was chosen, and the app's own connections show that it no longer does.
func TestLeavesAServerThatStartsToCloseSecureConnections(t *testing.T) {
	t.Parallel()
	first, refuses := refusingServer(t)
	refuses.Store(false)
	second := parse(t, fakeServer(t))
	tunnel := startAll(t, first, second)
	waitFor(t, "first", func() bool { return tunnel.Status() == "connected" && tunnel.IsActive(first) })
	time.Sleep(500 * time.Millisecond) // Let the first check finish.
	refuses.Store(true)
	began := time.Now()
	c, r, code := connect(t, tunnel, testProbe, "secret")
	if code != 200 {
		t.Fatal(code)
	}
	secure := tls.Client(readerConn{c, r}, &tls.Config{InsecureSkipVerify: true})
	if err := secure.Handshake(); err == nil {
		t.Fatal("not refused")
	}
	waitFor(t, "second", func() bool { return tunnel.IsActive(second) })
	if took := time.Since(began); took > suspectPause+2*time.Second {
		t.Fatal(took)
	}
	c, r, _ = connect(t, tunnel, testProbe, "secret")
	secure = tls.Client(readerConn{c, r}, &tls.Config{InsecureSkipVerify: true})
	if err := secure.Handshake(); err != nil {
		t.Fatal(err)
	}
}

// One website that closes its connections is no reason to leave a server that works.
func TestStaysWhenOnlyOneWebsiteClosesConnections(t *testing.T) {
	t.Parallel()
	conf, _, inside := server(t)
	closing, err := inside.ListenTCP(netip.AddrPortFrom(netip.Addr{}, 444))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := closing.Accept()
			if err != nil {
				return
			}
			go func() { _, _ = c.Read(make([]byte, 100)); c.Close() }()
		}
	}()
	config := parse(t, conf)
	tunnel := startAll(t, config, parse(t, fakeServer(t)))
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	before := tunnel.current()
	for until := time.Now().Add(suspectPause + 2*time.Second); time.Now().Before(until); time.Sleep(300 * time.Millisecond) {
		c, r, _ := connect(t, tunnel, "10.9.0.1:444", "secret")
		_, _ = io.WriteString(c, "\x16hello")
		_, _ = r.ReadByte()
		c.Close()
	}
	if tunnel.current() != before {
		t.Fatal("left a server that works")
	}
}

// Only connections that asked for something and got nothing count, not those that the app closed.
func TestCountsOnlyRefusedConnections(t *testing.T) {
	refusing, refuses := refusingServer(t)
	refuses.Store(false)
	tunnel := startAll(t, refusing)
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	time.Sleep(300 * time.Millisecond)
	count := func() int { tunnel.mu.Lock(); defer tunnel.mu.Unlock(); return tunnel.refused }

	answered, r, _ := connect(t, tunnel, testProbe, "secret")
	_, _ = io.WriteString(answered, "a real answer")
	if _, err := io.ReadFull(r, make([]byte, 13)); err != nil {
		t.Fatal(err)
	}
	answered.Close()
	unused, _, _ := connect(t, tunnel, testProbe, "secret")
	unused.Close()
	waitFor(t, "both to end", func() bool { tunnel.mu.Lock(); defer tunnel.mu.Unlock(); return tunnel.open == 0 })
	if n := count(); n != 0 {
		t.Fatalf("counted %d", n)
	}

	refuses.Store(true)
	c, r, _ := connect(t, tunnel, testProbe, "secret")
	_, _ = c.Write([]byte{tlsHandshake})
	if _, err := r.ReadByte(); err == nil {
		t.Fatal("not refused")
	}
	waitFor(t, "the refused one", func() bool { return count() == 1 })
	if tunnel.takeRefused() != 1 || count() != 0 {
		t.Fatal("not taken")
	}
}

// Such a server must not look like the fastest one in the list.
func TestDoesNotMeasureAServerThatClosesSecureConnections(t *testing.T) {
	refusing, refuses := refusingServer(t)
	if _, err := Test(t.Context(), refusing, testProbe); !errors.Is(err, errRefused) {
		t.Fatal(err)
	}
	refuses.Store(false)
	if took, err := Test(t.Context(), refusing, testProbe); err != nil || took <= 0 {
		t.Fatal(took, err)
	}
}

func TestGreetExpectsTheRightName(t *testing.T) {
	config := &tls.Config{Certificates: []tls.Certificate{certificate(t, "10.9.0.1")}}
	for target, want := range map[string]bool{"10.9.0.1:443": true, "10.9.0.3:443": false, "music.test:443": false} {
		client, server := net.Pipe()
		go func() { _ = tls.Server(server, config).Handshake() }()
		if err := greet(t.Context(), client, target); (err == nil) != want {
			t.Errorf("%s: %v", target, err)
		}
		client.Close()
		server.Close()
	}
}

func TestTheProbeIsLookedUpAnyway(t *testing.T) {
	host, port, err := net.SplitHostPort(ProbeTarget)
	if err != nil || port != "443" || !slices.Contains(FirstHosts, host) {
		t.Fatal(ProbeTarget, err)
	}
}

func TestAskAgain(t *testing.T) {
	waits := []time.Duration{50 * time.Millisecond, 100 * time.Millisecond}
	lost := func(ctx context.Context) ([]string, error) { <-ctx.Done(); return nil, ctx.Err() }
	missing := &net.DNSError{Err: "no such host", IsNotFound: true}
	broken := errors.New("broken")
	for name, test := range map[string]struct {
		asks []func(context.Context) ([]string, error) // The last one is used for all that follow.
		want error
		most int32
		took time.Duration // At least.
	}{
		"answered at once": {[]func(context.Context) ([]string, error){
			func(context.Context) ([]string, error) { return []string{"a"}, nil }}, nil, 1, 0},
		"the first is lost": {[]func(context.Context) ([]string, error){
			lost, func(context.Context) ([]string, error) { return []string{"a"}, nil }}, nil, 2, waits[0]},
		"two are lost": {[]func(context.Context) ([]string, error){
			lost, lost, func(context.Context) ([]string, error) { return []string{"a"}, nil }}, nil, 3, waits[0] + waits[1]},
		"no such name": {[]func(context.Context) ([]string, error){
			func(context.Context) ([]string, error) { return nil, missing }}, missing, 1, 0},
		"always broken": {[]func(context.Context) ([]string, error){
			func(context.Context) ([]string, error) { return nil, broken }}, broken, 3, waits[0] + waits[1]},
	} {
		var asked atomic.Int32
		began := time.Now()
		found, err := askAgain(t.Context(), waits, func(ctx context.Context) ([]string, error) {
			return test.asks[min(int(asked.Add(1)), len(test.asks))-1](ctx)
		})
		if !errors.Is(err, test.want) || (err == nil) != slices.Equal(found, []string{"a"}) {
			t.Errorf("%s: %v %v", name, found, err)
		}
		if asked.Load() != test.most || time.Since(began) < test.took {
			t.Errorf("%s: asked %d times in %v", name, asked.Load(), time.Since(began))
		}
	}

	// It ends with its context.
	ctx, cancel := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer cancel()
	began := time.Now()
	if _, err := askAgain(ctx, []time.Duration{time.Hour}, lost); err == nil || time.Since(began) > time.Second {
		t.Fatal(err, time.Since(began))
	}
}

// The switch on the phone that took almost 6 seconds: the first question for a name got lost.
func TestALostQuestionForANameIsRepeatedQuickly(t *testing.T) {
	conf, _, stack := server(t)
	dns, err := stack.ListenUDP(netip.AddrPortFrom(netip.Addr{}, 53))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		seen := map[string]bool{}
		buffer := make([]byte, 1500)
		for {
			n, from, err := dns.ReadFrom(buffer)
			if err != nil {
				return
			}
			var m dnsmessage.Message
			if m.Unpack(buffer[:n]) != nil || len(m.Questions) != 1 {
				continue
			}
			q := m.Questions[0]
			if !seen[q.Name.String()] {
				seen[q.Name.String()] = true
				continue
			}
			m.Response, m.Additionals = true, nil
			m.Answers = []dnsmessage.Resource{{
				Header: dnsmessage.ResourceHeader{Name: q.Name, Type: q.Type, Class: q.Class, TTL: 60},
				Body:   &dnsmessage.AResource{A: [4]byte{10, 9, 0, 1}},
			}}
			if answer, err := m.Pack(); err == nil {
				_, _ = dns.WriteTo(answer, from)
			}
		}
	}()
	tunnel := start(t, strings.Replace(conf, "[Peer]", "DNS=10.9.0.1\n[Peer]", 1))
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	began := time.Now()
	if _, _, code := connect(t, tunnel, "echo.test:443", "secret"); code != 200 {
		t.Fatal(code)
	}
	if took := time.Since(began); took < lookupWaits[0]-100*time.Millisecond || took > lookupWaits[0]+time.Second {
		t.Fatal(took)
	}
}

// Rules out the engine: many secure connections at once, right after each of several switches.
func TestSecureConnectionsSurviveSwitches(t *testing.T) {
	t.Parallel()
	first, second := parse(t, fakeServer(t)), parse(t, fakeServer(t))
	tunnel := startAll(t, first, second)
	for i := range 10 {
		tunnel.Use([]*Config{first, second}[i%2])
		waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
		var all sync.WaitGroup
		for range 20 {
			all.Go(func() {
				c, err := tunnel.dial(testProbe)
				if err != nil {
					t.Error(err)
					return
				}
				defer c.Close()
				if err = greet(t.Context(), c, testProbe); err != nil {
					t.Error(err)
				}
			})
		}
		all.Wait()
	}
}
