// The JNI entry points of the WireGuard engine. Built as libn2k02vpn.so by build-android.sh.
package main

import "C"

import (
	"context"
	"strings"
	"sync"
	"time"

	"github.com/N2K02/ytmusic-vpn-patches/native/proton"
	"github.com/N2K02/ytmusic-vpn-patches/native/tunnel"
)

// separator is the ASCII record separator, which no configuration contains.
const separator = "\x1e"

// field is the ASCII unit separator, for the parts of a record.
const field = "\x1f"

var (
	mu      sync.Mutex
	current *tunnel.Tunnel
)

// goValidate returns an empty string if the configuration can be used, or else the reason.
//
//export goValidate
func goValidate(config *C.char) *C.char {
	if _, err := tunnel.Parse(C.GoString(config)); err != nil {
		return C.CString(err.Error())
	}
	return C.CString("")
}

// goStart takes configurations separated by separator, best first. It returns the loopback port,
// or 0 on failure. Calling it again returns the same port.
//
//export goStart
func goStart(configs, user, password *C.char) C.int {
	mu.Lock()
	defer mu.Unlock()
	if current != nil {
		return C.int(current.Port())
	}
	started, err := tunnel.Start(parse(C.GoString(configs)), tunnel.ProbeTarget, C.GoString(user), C.GoString(password))
	if err != nil {
		return 0
	}
	current = started
	return C.int(current.Port())
}

// goUpdate replaces the configurations of the running VPN. It returns 0 if it is not running.
//
//export goUpdate
func goUpdate(configs *C.char) C.int {
	running := get()
	if running == nil {
		return 0
	}
	running.Update(parse(C.GoString(configs)))
	return 1
}

func parse(configs string) (parsed []*tunnel.Config) {
	for _, text := range strings.Split(configs, separator) {
		if config, err := tunnel.Parse(text); err == nil {
			parsed = append(parsed, config)
		}
	}
	return
}

// goTest returns the response time in milliseconds, or -1 if the VPN does not work.
//
//export goTest
func goTest(text *C.char) C.int {
	config, err := tunnel.Parse(C.GoString(text))
	if err != nil {
		return -1
	}
	running := get()
	var took time.Duration
	if running != nil {
		took, err = running.Test(config)
	} else {
		took, err = tunnel.Test(context.Background(), config, tunnel.ProbeTarget)
	}
	if err != nil {
		return -1
	}
	return C.int(max(1, took.Milliseconds()))
}

// goUse switches to a configuration without a restart. It returns 0 if the VPN is not running.
//
//export goUse
func goUse(text *C.char) C.int {
	config, err := tunnel.Parse(C.GoString(text))
	if err != nil {
		return 0
	}
	if running := get(); running != nil && running.Use(config) {
		return 1
	}
	return 0
}

// goIsActive tells if this configuration is the one in use.
//
//export goIsActive
func goIsActive(text *C.char) C.int {
	config, err := tunnel.Parse(C.GoString(text))
	if err != nil {
		return 0
	}
	if running := get(); running != nil && running.IsActive(config) {
		return 1
	}
	return 0
}

// goProton returns records of a name, the body of the request that registers the key, and the
// configuration. It returns "error: reason" on failure.
//
//export goProton
func goProton(account, logicals *C.char) *C.char {
	plans, err := proton.Prepare(C.GoString(account), C.GoString(logicals))
	if err != nil {
		return C.CString("error: " + err.Error())
	}
	var text strings.Builder
	for _, plan := range plans {
		text.WriteString(plan.Name + field + plan.Body + field + plan.Config + separator)
	}
	return C.CString(text.String())
}

// goAddress returns the address and country that websites see through the VPN, separated by a
// space, or "error: reason".
//
//export goAddress
func goAddress() *C.char {
	running := get()
	if running == nil {
		return C.CString("error: the VPN is not running")
	}
	ip, country, err := running.Address(tunnel.AddressURL)
	if err != nil {
		return C.CString("error: " + err.Error())
	}
	return C.CString(ip + " " + country)
}

// goDetails returns lines of key=value about the connection, or an empty string.
//
//export goDetails
func goDetails() *C.char {
	running := get()
	if running == nil {
		return C.CString("")
	}
	return C.CString(running.Details())
}

//export goStatus
func goStatus() *C.char {
	running := get()
	if running == nil {
		return C.CString("error: not running")
	}
	return C.CString(running.Status())
}

func get() *tunnel.Tunnel {
	mu.Lock()
	defer mu.Unlock()
	return current
}

func main() {}
