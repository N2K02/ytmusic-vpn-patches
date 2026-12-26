package tunnel

import (
	"bufio"
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
	"testing"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun/netstack"
)

const testProbe = "10.9.0.1:443"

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
	if len(c.addresses) != 2 || len(c.dns) != 1 || c.mtu != defaultMTU || c.peers[0].keepalive != 25 {
		t.Fatalf("unexpected config: %d %d %d", len(c.addresses), len(c.dns), c.mtu)
	}
	out, err := c.uapi(func(e string) (string, error) { return e, nil })
	if err != nil {
		t.Fatal(err)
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
	conf, _ := stoppableServer(t)
	return conf
}

func stoppableServer(t *testing.T) (conf string, stop func()) {
	t.Helper()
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
	web, err := stack.ListenTCP(&net.TCPAddr{Port: 80})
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
	echo, err := stack.ListenTCP(&net.TCPAddr{Port: 443})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); io.Copy(c, c) }()
		}
	}()
	return fmt.Sprintf("[Interface]\nPrivateKey=%s\nAddress=10.9.0.2/32\n[Peer]\nPublicKey=%s\nEndpoint=127.0.0.1:%d\nAllowedIPs=0.0.0.0/0\n",
		b64(clientKey.Bytes()), b64(serverKey.PublicKey().Bytes()), port), dev.Close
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
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 || tunnel.Active() != 0 {
		t.Fatalf("code %d active %d", code, tunnel.Active())
	}
	stop()
	deadline := time.Now().Add(60 * time.Second)
	for time.Now().Before(deadline) {
		if _, _, code := connect(t, tunnel, testProbe, "secret"); code == 200 && tunnel.Active() == 1 {
			return
		}
	}
	t.Fatalf("did not switch, status %q", tunnel.Status())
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
	if tunnel.Find(config) != 0 || tunnel.Find(deadConfig(t)) != -1 {
		t.Fatal("find")
	}
	if _, err := tunnel.Test(0); err != nil {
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
	tunnel := startAll(t, parse(t, fakeServer(t)), parse(t, fakeServer(t)))
	waitFor(t, "first", func() bool { return tunnel.Active() == 0 })
	tunnel.Use(1)
	waitFor(t, "second", func() bool { return tunnel.Active() == 1 })
	if _, _, code := connect(t, tunnel, testProbe, "secret"); code != 200 {
		t.Fatal(code)
	}
	tunnel.Use(0)
	waitFor(t, "first again", func() bool { return tunnel.Active() == 0 })

	// Using the same one connects again.
	before := tunnel.current()
	tunnel.Use(0)
	waitFor(t, "a new session", func() bool { s := tunnel.current(); return s != nil && s != before && s.index == 0 })
}

func TestSwitchingToADeadVPNFallsBack(t *testing.T) {
	tunnel := startAll(t, parse(t, fakeServer(t)), deadConfig(t))
	waitFor(t, "first", func() bool { return tunnel.Active() == 0 })
	tunnel.Use(1)
	waitFor(t, "disconnect", func() bool { return tunnel.Active() == -1 })
	waitFor(t, "fall back", func() bool { return tunnel.Active() == 0 })
}
