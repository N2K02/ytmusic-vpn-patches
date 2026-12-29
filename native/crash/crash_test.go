package crash

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const sample = `panic: send on closed channel

goroutine 1234 [running]:
golang.zx2c4.com/wireguard/tun/netstack.(*netTun).WriteNotify(0xc00adb0500)
	/root/go/pkg/mod/golang.zx2c4.com/wireguard/tun/netstack/tun.go:166 +0x118
gvisor.dev/gvisor/pkg/tcpip/link/channel.(*queue).Write(0xc00014d6c0, {0x1, 0x2})
	/root/channel.go:102 +0x1a8
created by golang.zx2c4.com/wireguard/device.(*Peer).Start in goroutine 62
	/root/peer.go:209 +0x4aa

goroutine 5 [select]:
main.other()
	/root/other.go:1 +0x1
`

func TestSummary(t *testing.T) {
	want := "panic: send on closed channel in netstack.(*netTun).WriteNotify < channel.(*queue).Write < device.(*Peer).Start"
	if got := Summary(sample); got != want {
		t.Errorf("got  %s\nwant %s", got, want)
	}
	if got := Summary("nothing known"); got != "unknown reason" {
		t.Error(got)
	}
	long := Summary("panic: " + strings.Repeat("a b ", 200))
	if len([]rune(long)) > maxReason+1 {
		t.Errorf("%d characters", len(long))
	}
}

func TestSummaryHasNoSecrets(t *testing.T) {
	for _, secret := range []string{
		"203.0.113.7:51820", "203.0.113.7", "2001:db8::7", "[2001:db8::7]:443",
		"yAnz5TF+lXXJte14tji3zlMNq+hd2rYUIgJBgB3fBmk=", "0xc00adb0500", "51820",
	} {
		if got := Summary("panic: could not use " + secret + " here"); strings.Contains(got, strings.Trim(secret, "[]")) ||
			strings.Contains(got, "2001") || !strings.Contains(got, "could not use") {
			t.Errorf("%s: %s", secret, got)
		}
	}
}

func TestRemembersACrash(t *testing.T) {
	path := filepath.Join(t.TempDir(), "crash")
	if os.Getenv("CRASH_FILE") != "" {
		Watch(os.Getenv("CRASH_FILE"), time.Now())
		done := make(chan struct{})
		go func() { close(done); close(done) }()
		time.Sleep(time.Minute)
	}
	if got := Watch(path, time.Now()); got != "" {
		t.Fatalf("there was no crash: %s", got)
	}
	command := exec.Command(os.Args[0], "-test.run=TestRemembersACrash")
	command.Env = append(os.Environ(), "CRASH_FILE="+path)
	if command.Run() == nil {
		t.Fatal("did not crash")
	}
	// Also after opening the app several times.
	for range 2 {
		got := Watch(path, time.Now())
		if !strings.Contains(got, "panic: close of closed channel in crash.TestRemembersACrash") {
			t.Fatal(got)
		}
	}
	if got := Watch(path, time.Now().Add(keep+time.Hour)); got != "" {
		t.Errorf("remembered for too long: %s", got)
	}
	if got := Watch("", time.Now()); got != "" {
		t.Error(got)
	}
}
