package tunnel

import (
	"bufio"
	"bytes"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/N2K02/ytmusic-vpn-patches/native/netstack"
	"golang.org/x/net/dns/dnsmessage"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

const (
	testProbe    = "10.9.0.1:443"
	tlsHandshake = 0x16 // The first byte of a secure connection.
)

// readerConn is a connection that was already read from.
type readerConn struct {
	net.Conn
	r io.Reader
}

func (c readerConn) Read(b []byte) (int, error) { return c.r.Read(b) }

func certificate(t *testing.T, address string) tls.Certificate {
	t.Helper()
	private, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		NotAfter:     time.Now().Add(time.Hour),
		IPAddresses:  []net.IP{net.ParseIP(address)},
	}
	signed, err := x509.CreateCertificate(rand.Reader, template, template, private.Public(), private)
	if err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{signed}, PrivateKey: private}
}

func key(t *testing.T) *ecdh.PrivateKey {
	t.Helper()
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	return k
}

func b64(b []byte) string { return base64.StdEncoding.EncodeToString(b) }

func sample(t *testing.T) string {
	return fmt.Sprintf("[Interface]\r\n# comment\r\nPrivateKey = %s\r\nAddress = 10.2.0.2/32, fd00::2\r\n"+
		"DNS = 10.2.0.1, corp.example\r\nTable = off\r\n\r\n[Peer]\r\nPublicKey = %s\r\nAllowedIPs = 0.0.0.0/0, ::/0\r\n"+
		"Endpoint = 192.0.2.1:51820\r\nPersistentKeepalive = 25\r\n", b64(key(t).Bytes()), b64(key(t).PublicKey().Bytes()))
}

func TestParse(t *testing.T) {
	c, err := Parse(sample(t))
	if err != nil {
		t.Fatal(err)
	}
	if len(c.addresses) != 2 || len(c.dns) != 1 || c.mtu != defaultMTU {
		t.Fatalf("unexpected config: %d %d %d", len(c.addresses), len(c.dns), c.mtu)
	}
	out, err := c.uapi(func(e string) (string, error) { return e, nil })
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(out, "keepalive") {
		t.Error("would keep the radio awake")
	}
	for _, want := range []string{"endpoint=192.0.2.1:51820\n", "allowed_ip=0.0.0.0/0\n", "allowed_ip=::/0\n"} {
		if !strings.Contains(out, want) {
			t.Errorf("missing %q", want)
		}
	}
}

func TestParseDefaultsDNS(t *testing.T) {
	c, err := Parse(strings.Replace(sample(t), "DNS = 10.2.0.1, corp.example", "", 1))
	if err != nil || len(c.dns) != 1 || c.dns[0] != defaultDNS {
		t.Fatalf("dns=%v err=%v", c, err)
	}
}

func TestParseRejects(t *testing.T) {
	good := sample(t)
	secret := strings.TrimSpace(strings.SplitN(strings.Split(good, "\r\n")[2], "=", 2)[1])
	cases := map[string]string{
		"empty":         "",
		"openvpn":       "client\ndev tun\nremote a 1194",
		"no section":    "a = b",
		"bad key":       strings.Replace(good, secret, secret[:20], 1),
		"no key":        strings.Replace(good, "PrivateKey", "Ignored", 1),
		"no address":    strings.Replace(good, "Address", "Ignored", 1),
		"bad address":   strings.Replace(good, "10.2.0.2/32", "nope", 1),
		"no endpoint":   strings.Replace(good, "Endpoint", "Ignored", 1),
		"bad port":      strings.Replace(good, ":51820", ":99999", 1),
		"no allowed":    strings.Replace(good, "AllowedIPs", "Ignored", 1),
		"no peer":       strings.Split(good, "[Peer]")[0],
		"mtu too small": strings.Replace(good, "Table = off", "MTU = 10", 1),
	}
	for name, text := range cases {
		_, err := Parse(text)
		if err == nil {
			t.Errorf("%s: accepted", name)
		} else if strings.Contains(err.Error(), secret[:20]) {
			t.Errorf("%s: error leaks the key", name)
		}
	}
}

func TestHandshakeIsRecent(t *testing.T) {
	now := time.Unix(10000, 0)
	for state, want := range map[string]bool{
		"last_handshake_time_sec=0": false, "last_handshake_time_sec=9900": true,
		"last_handshake_time_sec=9000": false, "": false,
	} {
		if handshakeIsRecent(state, now) != want {
			t.Errorf("%q: want %v", state, want)
		}
	}
}

// fakeServer is a real WireGuard peer with a web server that exists only inside the tunnel.
func fakeServer(t *testing.T) string {
	conf, _, _ := server(t)
	return conf
}

func stoppableServer(t *testing.T) (conf string, stop func()) {
	conf, stop, _ = server(t)
	return
}

func server(t *testing.T) (conf string, stop func(), inside *netstack.Net) {
	t.Helper()
	return serverThat(t, new(atomic.Bool))
}

// serverThat closes every secure connection without an answer while refuses is set.
func serverThat(t *testing.T, refuses *atomic.Bool) (conf string, stop func(), inside *netstack.Net) {
	t.Helper()
	secure := &tls.Config{Certificates: []tls.Certificate{certificate(t, "10.9.0.1")}}
	serverKey, clientKey := key(t), key(t)
	addr := netip.MustParseAddr("10.9.0.1")
	tun, stack, err := netstack.CreateNetTUN([]netip.Addr{addr}, nil, defaultMTU)
	if err != nil {
		t.Fatal(err)
	}
	probe, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := probe.LocalAddr().(*net.UDPAddr).Port
	probe.Close()
	dev := device.NewDevice(tun, conn.NewDefaultBind(), device.NewLogger(device.LogLevelSilent, ""))
	t.Cleanup(dev.Close)
	if err = dev.IpcSet(fmt.Sprintf("private_key=%s\nlisten_port=%d\npublic_key=%s\nallowed_ip=10.9.0.2/32\n",
		hex.EncodeToString(serverKey.Bytes()), port, hex.EncodeToString(clientKey.PublicKey().Bytes()))); err != nil {
		t.Fatal(err)
	}
	if err = dev.Up(); err != nil {
		t.Fatal(err)
	}
	web, err := stack.ListenTCP(netip.AddrPortFrom(netip.Addr{}, 80))
	if err != nil {
		t.Fatal(err)
	}
	go http.Serve(web, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Proxy-Authorization") != "" {
			t.Error("proxy password reached the server")
		}
		if r.URL.Path == "/trace" {
			fmt.Fprintf(w, "fl=1\nip=%s\nloc=JP\n", strings.Split(r.RemoteAddr, ":")[0])
			return
		}
		body, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, "%s from %s", bytes.ToUpper(body), strings.Split(r.RemoteAddr, ":")[0])
	}))
	echo, err := stack.ListenTCP(netip.AddrPortFrom(netip.Addr{}, 443))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				r := bufio.NewReader(c)
				if first, err := r.Peek(1); err != nil || first[0] != tlsHandshake {
					io.Copy(c, r)
				} else if !refuses.Load() {
					_ = tls.Server(readerConn{c, r}, secure).Handshake()
				}
			}()
		}
	}()
	return fmt.Sprintf("[Interface]\nPrivateKey=%s\nAddress=10.9.0.2/32\n[Peer]\nPublicKey=%s\nEndpoint=127.0.0.1:%d\nAllowedIPs=0.0.0.0/0\n",
		b64(clientKey.Bytes()), b64(serverKey.PublicKey().Bytes()), port), dev.Close, stack
}

func start(t *testing.T, conf string) *Tunnel {
	t.Helper()
	c, err := Parse(conf)
	if err != nil {
		t.Fatal(err)
	}
	tunnel, err := Start([]*Config{c}, testProbe, "user", "secret")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tunnel.Close)
	return tunnel
}

func connect(t *testing.T, tunnel *Tunnel, target, password string) (net.Conn, *bufio.Reader, int) {
	t.Helper()
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", tunnel.Port()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	fmt.Fprintf(c, "CONNECT %s HTTP/1.1\r\nHost: %s\r\nProxy-Authorization: Basic %s\r\n\r\n",
		target, target, b64([]byte("user:"+password)))
	r := bufio.NewReader(c)
	response, err := http.ReadResponse(r, &http.Request{Method: "CONNECT"})
	if err != nil {
		t.Fatal(err)
	}
	return c, r, response.StatusCode
}

func TestTrafficGoesThroughTheTunnel(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	proxy := &url.URL{Scheme: "http", Host: fmt.Sprintf("127.0.0.1:%d", tunnel.Port()), User: url.UserPassword("user", "secret")}
	client := &http.Client{Timeout: 15 * time.Second, Transport: &http.Transport{Proxy: http.ProxyURL(proxy)}}
	response, err := client.Post("http://10.9.0.1/", "text/plain", strings.NewReader("hello"))
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(response.Body)
	if string(body) != "HELLO from 10.9.0.2" {
		t.Fatalf("got %d %q", response.StatusCode, body)
	}
	if status := tunnel.Status(); status != "connected" {
		t.Fatalf("status %q", status)
	}
}

func TestConnectCarriesLargeData(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	c, r, code := connect(t, tunnel, "10.9.0.1:443", "secret")
	if code != 200 {
		t.Fatalf("code %d", code)
	}
	sent := make([]byte, 4<<20)
	rand.Read(sent)
	sent[0] = 'x' // Not the start of a secure connection.
	go func() { c.Write(sent); c.(*net.TCPConn).CloseWrite() }()
	c.SetReadDeadline(time.Now().Add(30 * time.Second))
	got, err := io.ReadAll(r)
	if err != nil || !bytes.Equal(got, sent) {
		t.Fatalf("got %d bytes, err %v", len(got), err)
	}
}

func TestWrongPasswordIsRejected(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	if _, _, code := connect(t, tunnel, "10.9.0.1:443", "wrong"); code != 407 {
		t.Fatalf("code %d", code)
	}
}

// A server on the real network must stay unreachable when the VPN server does not answer.
func TestNeverConnectsDirectly(t *testing.T) {
	real, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer real.Close()
	reached := make(chan struct{}, 1)
	go func() {
		if c, err := real.Accept(); err == nil {
			c.Close()
			reached <- struct{}{}
		}
	}()
	tunnel := start(t, strings.Replace(sample(t), "192.0.2.1:51820", "127.0.0.1:9", 1))
	c, err := net.Dial("tcp", fmt.Sprintf("127.0.0.1:%d", tunnel.Port()))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	fmt.Fprintf(c, "CONNECT %s HTTP/1.1\r\nHost: x\r\nProxy-Authorization: Basic %s\r\n\r\n", real.Addr(), b64([]byte("user:secret")))
	select {
	case <-reached:
		t.Fatal("connected outside the tunnel")
	case <-time.After(3 * time.Second):
	}
	if status := tunnel.Status(); status == "connected" {
		t.Fatal("reported connected without a handshake")
	}
}

func TestCloseStopsTheProxy(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	address := fmt.Sprintf("127.0.0.1:%d", tunnel.Port())
	tunnel.Close()
	if c, err := net.DialTimeout("tcp", address, time.Second); err == nil {
		c.Close()
		t.Fatal("still listening")
	}
	if tunnel.Status() != "error: stopped" {
		t.Fatal(tunnel.Status())
	}
}

func parse(t *testing.T, conf string) *Config {
	t.Helper()
	c, err := Parse(conf)
	if err != nil {
		t.Fatal(err)
	}
	return c
}

func deadConfig(t *testing.T) *Config {
	return parse(t, strings.Replace(sample(t), "192.0.2.1:51820", "127.0.0.1:9", 1))
}

func startAll(t *testing.T, configs ...*Config) *Tunnel {
	t.Helper()
	tunnel, err := Start(configs, testProbe, "user", "secret")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(tunnel.Close)
	return tunnel
}

func TestSkipsAVPNThatDoesNotWork(t *testing.T) {
	tunnel := startAll(t, deadConfig(t), parse(t, fakeServer(t)))
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatalf("code %d", code)
	}
	if tunnel.Active() != 1 {
		t.Fatalf("active %d", tunnel.Active())
	}
}

func TestSwitchesWhenTheVPNDies(t *testing.T) {
	first, stop := stoppableServer(t)
	tunnel := startAll(t, parse(t, first), parse(t, fakeServer(t)))
	waitFor(t, "first", func() bool { return tunnel.Status() == "connected" && tunnel.Active() == 0 })
	time.Sleep(200 * time.Millisecond) // Let the first check finish.
	stop()
	// The connection that notices it is not lost, but continues with the next server.
	began := time.Now()
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 || tunnel.Active() != 1 {
		t.Fatalf("code %d active %d", code, tunnel.Active())
	}
	if took := time.Since(began); took > slowDial+suspectPause+probeTimeout {
		t.Fatal(took)
	}
}

func TestMeasures(t *testing.T) {
	good := parse(t, fakeServer(t))
	if took, err := Test(t.Context(), good, testProbe); err != nil || took <= 0 {
		t.Fatalf("took %v err %v", took, err)
	}
	if _, err := Test(t.Context(), deadConfig(t), testProbe); err == nil {
		t.Fatal("a dead VPN was measured")
	}
}

func TestMeasuringTheActiveVPNKeepsItConnected(t *testing.T) {
	config := parse(t, fakeServer(t))
	tunnel := startAll(t, config)
	c, r, _ := connect(t, tunnel, testProbe, "secret")
	if !tunnel.IsActive(config) || tunnel.IsActive(deadConfig(t)) {
		t.Fatal("active")
	}
	if _, err := tunnel.Test(config); err != nil {
		t.Fatal(err)
	}
	fmt.Fprint(c, "x")
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	if b, err := r.ReadByte(); err != nil || b != 'x' {
		t.Fatalf("connection was lost: %v", err)
	}
}

func TestStartNeedsAConfiguration(t *testing.T) {
	if _, err := Start(nil, testProbe, "user", "secret"); err == nil {
		t.Fatal("started without a configuration")
	}
}

func TestDetails(t *testing.T) {
	now := time.Unix(10000, 0)
	state := "private_key=secret\nendpoint=192.0.2.1:51820\nlast_handshake_time_sec=9970\nrx_bytes=50\ntx_bytes=7\n"
	want := "server=192.0.2.1:51820\nsince=60\nreceived=50\nsent=7\nhandshake=30\n"
	if got := details(state, now.Add(-time.Minute), now); got != want {
		t.Fatalf("got %q", got)
	}
	if got := details("last_handshake_time_sec=0", now, now); strings.Contains(got, "handshake") {
		t.Fatalf("got %q", got)
	}
}

func TestDetailsOfARealConnection(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatal(code)
	}
	got := tunnel.Details()
	if !strings.Contains(got, "server=127.0.0.1:") || strings.Contains(got, "received=0\n") || strings.Contains(got, "private") {
		t.Fatalf("got %q", got)
	}
}

func TestAddressIsTheOneOfTheVPN(t *testing.T) {
	tunnel := start(t, fakeServer(t))
	if _, _, err := start(t, strings.Replace(sample(t), "192.0.2.1:51820", "127.0.0.1:9", 1)).Address("http://10.9.0.1/trace"); err == nil {
		t.Fatal("answered without a VPN")
	}
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatal(code)
	}
	ip, country, err := tunnel.Address("http://10.9.0.1/trace")
	if err != nil || ip != "10.9.0.2" || country != "JP" {
		t.Fatalf("%q %q %v", ip, country, err)
	}
	if _, _, err = parseTrace("<html>"); err == nil {
		t.Fatal("accepted an unexpected answer")
	}
}

func waitFor(t *testing.T, what string, done func() bool) {
	t.Helper()
	for deadline := time.Now().Add(20 * time.Second); time.Now().Before(deadline); time.Sleep(20 * time.Millisecond) {
		if done() {
			return
		}
	}
	t.Fatal("timed out: " + what)
}

func TestSwitchesWhenTheUserWants(t *testing.T) {
	first, second := parse(t, fakeServer(t)), parse(t, fakeServer(t))
	tunnel := startAll(t, first, second)
	waitFor(t, "first", func() bool { return tunnel.Status() == "connected" && tunnel.Active() == 0 })
	if !tunnel.Use(second) || tunnel.Status() != "switching" {
		t.Fatal(tunnel.Status())
	}
	waitFor(t, "second", func() bool { return tunnel.Status() == "connected" && tunnel.Active() == 1 })
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatal(code)
	}
	tunnel.Use(first)
	waitFor(t, "first again", func() bool { return tunnel.Active() == 0 })

	// Using the same one connects again.
	before := tunnel.current()
	tunnel.Use(first)
	waitFor(t, "a new session", func() bool { s := tunnel.current(); return s != nil && s != before && s.config == first })
	if tunnel.Use(deadConfig(t)) {
		t.Fatal("accepted an unknown one")
	}
}

func TestSwitchingToADeadVPNGoesBack(t *testing.T) {
	other, worked, dead := parse(t, fakeServer(t)), parse(t, fakeServer(t)), deadConfig(t)
	tunnel := startAll(t, other, worked, dead)
	tunnel.Use(worked)
	waitFor(t, "worked", func() bool { return tunnel.Status() == "connected" && tunnel.Active() == 1 })
	tunnel.Use(dead)
	waitFor(t, "switching", func() bool { return tunnel.Active() == -1 && tunnel.Status() == "switching" })
	// Not to the first in the list, but to the one that was in use.
	waitFor(t, "going back", func() bool { return tunnel.Active() >= 0 })
	if tunnel.Active() != 1 {
		t.Fatal(tunnel.Active())
	}
}

func TestANewChoiceDoesNotWaitForADeadVPN(t *testing.T) {
	good, dead := parse(t, fakeServer(t)), deadConfig(t)
	tunnel := startAll(t, dead, good)
	time.Sleep(200 * time.Millisecond)
	began := time.Now()
	tunnel.Use(good)
	waitFor(t, "good", func() bool { return tunnel.Active() == 1 })
	if took := time.Since(began); took > handshakeTimeout {
		t.Fatal(took)
	}
}

func TestUpdateWhileRunning(t *testing.T) {
	first, second := parse(t, fakeServer(t)), parse(t, fakeServer(t))
	tunnel := startAll(t, first)
	waitFor(t, "first", func() bool { return tunnel.Status() == "connected" })
	before := tunnel.current()
	tunnel.Update([]*Config{second, first})
	time.Sleep(300 * time.Millisecond)
	if tunnel.current() != before || tunnel.Active() != 1 {
		t.Fatal("the connection was not kept")
	}
	if !tunnel.Use(second) {
		t.Fatal("the new one is unknown")
	}
	waitFor(t, "second", func() bool { return tunnel.IsActive(second) && tunnel.Status() == "connected" })
	tunnel.Update([]*Config{first})
	waitFor(t, "the removed one is left", func() bool { return tunnel.IsActive(first) })
	tunnel.Update(nil)
	waitFor(t, "disconnected", func() bool { return tunnel.Active() == -1 && tunnel.current() == nil })
}

// The first packet can get lost, which must not cost the 5 seconds that WireGuard waits.
func TestALostHandshakeIsRepeatedQuickly(t *testing.T) {
	conf := fakeServer(t)
	real := parse(t, conf).peers[0].endpoint
	relay, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer relay.Close()
	go func() {
		upstream := map[string]net.Conn{}
		buffer := make([]byte, 2048)
		lost := ""
		for {
			n, from, err := relay.ReadFrom(buffer)
			if err != nil {
				return
			}
			if lost == "" {
				lost = from.String()
			}
			if from.String() == lost {
				continue // Everything of the first device gets lost.
			}
			c := upstream[from.String()]
			if c == nil {
				if c, err = net.Dial("udp4", real); err != nil {
					return
				}
				upstream[from.String()] = c
				go func() {
					answer := make([]byte, 2048)
					for {
						n, err := c.Read(answer)
						if err != nil {
							return
						}
						_, _ = relay.WriteTo(answer[:n], from)
					}
				}()
			}
			_, _ = c.Write(buffer[:n])
		}
	}()
	began := time.Now()
	tunnel := start(t, strings.Replace(conf, real, relay.LocalAddr().String(), 1))
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	if took := time.Since(began); took < handshakeTimeout || took > handshakeTimeout+time.Second {
		t.Fatal(took)
	}
}

func TestNamesAreAskedOnce(t *testing.T) {
	var asked atomic.Int32
	conf := fakeServerWithDNS(t, &asked)
	tunnel := start(t, conf)
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	for range 3 {
		if _, _, code := connect(t, tunnel, "echo.test:443", "secret"); code != 200 {
			t.Fatal(code)
		}
	}
	if n := asked.Load(); n != 1 {
		t.Fatalf("asked %d times", n)
	}
	// An address that stopped working is asked for again.
	if _, _, code := connect(t, tunnel, "echo.test:81", "secret"); code != 502 {
		t.Fatal(code)
	}
	if _, _, code := connect(t, tunnel, "echo.test:443", "secret"); code != 200 {
		t.Fatal(code)
	}
	if n := asked.Load(); n != 2 {
		t.Fatalf("asked %d times", n)
	}
}

func fakeServerWithDNS(t *testing.T, asked *atomic.Int32) string {
	t.Helper()
	conf, _, stack := server(t)
	dns, err := stack.ListenUDP(netip.AddrPortFrom(netip.Addr{}, 53))
	if err != nil {
		t.Fatal(err)
	}
	go func() {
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
			m.Response = true
			m.Additionals = nil
			if q.Name.String() == "echo.test." && q.Type == dnsmessage.TypeA {
				asked.Add(1)
				m.Answers = []dnsmessage.Resource{{
					Header: dnsmessage.ResourceHeader{Name: q.Name, Type: q.Type, Class: q.Class, TTL: 60},
					Body:   &dnsmessage.AResource{A: [4]byte{10, 9, 0, 1}},
				}}
			} else {
				m.RCode = dnsmessage.RCodeNameError
			}
			if answer, err := m.Pack(); err == nil {
				_, _ = dns.WriteTo(answer, from)
			}
		}
	}()
	return strings.Replace(conf, "[Peer]", "DNS=10.9.0.1\n[Peer]", 1)
}

func TestLogsReasonsWithoutSecrets(t *testing.T) {
	var mu sync.Mutex
	var lines []string
	before := Log
	Log = func(line string) { mu.Lock(); defer mu.Unlock(); lines = append(lines, line) }
	conf := fakeServer(t)
	tunnel := startAll(t, deadConfig(t), parse(t, conf))
	waitFor(t, "connected", func() bool { return tunnel.Status() == "connected" })
	tunnel.Close()
	Log = before
	mu.Lock()
	defer mu.Unlock()
	text := strings.Join(lines, "\n")
	for _, want := range []string{"Server 1 of 2: the server does not answer", "Server 2 of 2 answered after", "Server 2 of 2 works"} {
		if !strings.Contains(text, want) {
			t.Errorf("missing %q in %q", want, text)
		}
	}
	if strings.Contains(text, "127.0.0.1") || strings.Contains(text, "10.9.") {
		t.Errorf("logs an address: %q", text)
	}
}

// Every round trip to a distant server is noticed when the app opens. The handshake, the lookup
// of the name and the connection need 3, and nothing may be added to that.
func TestOpensQuicklyWithADistantServer(t *testing.T) {
	const oneWay = 150 * time.Millisecond
	var asked atomic.Int32
	conf := fakeServerWithDNS(t, &asked)
	real := parse(t, conf).peers[0].endpoint
	relay, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer relay.Close()
	upstream, err := net.Dial("udp4", real)
	if err != nil {
		t.Fatal(err)
	}
	defer upstream.Close()
	var client atomic.Value
	later := func(data []byte, send func([]byte)) {
		data = bytes.Clone(data)
		time.AfterFunc(oneWay, func() { send(data) })
	}
	go func() {
		buffer := make([]byte, 2048)
		for {
			n, from, err := relay.ReadFrom(buffer)
			if err != nil {
				return
			}
			client.Store(from)
			later(buffer[:n], func(d []byte) { _, _ = upstream.Write(d) })
		}
	}()
	go func() {
		buffer := make([]byte, 2048)
		for {
			n, err := upstream.Read(buffer)
			if err != nil {
				return
			}
			later(buffer[:n], func(d []byte) { _, _ = relay.WriteTo(d, client.Load().(net.Addr)) })
		}
	}()

	began := time.Now()
	tunnel := start(t, strings.Replace(conf, real, relay.LocalAddr().String(), 1))
	if _, _, code := connect(t, tunnel, "echo.test:443", "secret"); code != 200 {
		t.Fatal(code)
	}
	first := time.Since(began)
	began = time.Now()
	if _, _, code := connect(t, tunnel, "echo.test:443", "secret"); code != 200 {
		t.Fatal(code)
	}
	second := time.Since(began)
	t.Logf("first %v, second %v", first, second)
	if first > 7*oneWay+oneWay/2 || second > 3*oneWay {
		t.Fatalf("first %v, second %v", first, second)
	}
}

func TestTriesOtherPortsOfProton(t *testing.T) {
	proton := parse(t, sample(t)) // Has the address that Proton uses.
	var ports []string
	for attempt := range handshakeAttempts {
		_, port, _ := net.SplitHostPort(proton.endpointFor(attempt, proton.peers[0].endpoint))
		ports = append(ports, port)
	}
	if got := strings.Join(ports, " "); got != "51820 443 51820 1224" {
		t.Fatal(got)
	}
	if proton.endpointFor(1, "192.0.2.1:1234") != "192.0.2.1:1234" {
		t.Fatal("changed a port that was chosen on purpose")
	}
	other := parse(t, strings.Replace(sample(t), "10.2.0.2/32", "10.5.0.2/32", 1))
	if other.endpointFor(1, "192.0.2.1:51820") != "192.0.2.1:51820" {
		t.Fatal("changed the port of another provider")
	}
}
