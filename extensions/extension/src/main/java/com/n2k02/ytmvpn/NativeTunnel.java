package com.n2k02.ytmvpn;

/** The WireGuard engine in native/. */
final class NativeTunnel {
    static {
        System.loadLibrary("n2k02vpn");
    }

    private NativeTunnel() {
    }

    /** @return An empty string if the configuration is usable, or else the reason it is not. */
    static native String validate(String config);

    /** @return The loopback port of the proxy, or 0 on failure. */
    static native int start(String config, String user, String password);

    /** @return "connected", "connecting" or "error: reason". */
    static native String status();
}
