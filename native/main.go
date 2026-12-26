// The JNI entry points of the WireGuard engine. Built as libn2k02vpn.so by build-android.sh.
package main

import "C"

import (
	"sync"

	"github.com/N2K02/ytmusic-vpn-patches/native/tunnel"
)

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

// goStart returns the loopback port, or 0 on failure. Calling it again returns the same port.
//
//export goStart
func goStart(config, user, password *C.char) C.int {
	mu.Lock()
	defer mu.Unlock()
	if current != nil {
		return C.int(current.Port())
	}
	parsed, err := tunnel.Parse(C.GoString(config))
	if err != nil {
		return 0
	}
	if current, err = tunnel.Start(parsed, C.GoString(user), C.GoString(password)); err != nil {
		current = nil
		return 0
	}
	return C.int(current.Port())
}

//export goStatus
func goStatus() *C.char {
	mu.Lock()
	defer mu.Unlock()
	if current == nil {
		return C.CString("error: not running")
	}
	return C.CString(current.Status())
}

func main() {}
