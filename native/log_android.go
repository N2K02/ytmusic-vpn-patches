package main

// #cgo LDFLAGS: -llog
// #include <android/log.h>
// #include <stdlib.h>
// static void write_log(const char *text) { __android_log_write(ANDROID_LOG_INFO, "N2K02 VPN", text); }
import "C"

import (
	"unsafe"

	"github.com/N2K02/ytmusic-vpn-patches/native/tunnel"
)

func init() {
	tunnel.Log = func(text string) {
		c := C.CString(text)
		defer C.free(unsafe.Pointer(c))
		C.write_log(c)
	}
}
