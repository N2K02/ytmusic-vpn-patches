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

    /**
     * @param configs Configurations as {@link VpnList#configs()} returns them, best first.
     * @param crashes A file that remembers why the engine crashed. The next start logs it.
     * @return The loopback port of the proxy, or 0 on failure.
     */
    static native int start(String configs, String user, String password, String crashes);

    /** Tells the engine that the phone got a network, or changed to another one. */
    static native void networkChanged();

    /** @return "connected", "idle", "connecting", "switching" or "error: reason". */
    static native String status();

    /** Blocks for up to about 30 seconds. @return Milliseconds, or -1 if the VPN does not work. */
    static native int test(String config);

    static native boolean isActive(String config);

    /**
     * @param account  The answer of Proton's vpn/v2.
     * @param logicals The answer of Proton's vpn/v1/logicals.
     * @param what     "setup", "refresh", "countries", or the code of a country to add a server in.
     * @param held     {@link VpnList#held()}
     * @return Records of a name, a request body, a configuration and the name of the replaced server.
     * For "countries", codes separated by spaces. On failure "error: reason".
     */
    static native String proton(String account, String logicals, String what, String held);

    /** @return What {@link VpnDetails#parse} reads, or an empty string without a connection. */
    static native String details();

    /** Blocks. @return The address and country that websites see through the VPN, or "error: reason". */
    static native String address();

    /** Switches to this VPN, or connects again. @return False if the VPN is not running. */
    static native boolean use(String config);

    /**
     * Replaces the VPNs while running. The connection is kept if its VPN is still included.
     *
     * @param configs As for {@link #start}.
     * @return False if the VPN is not running.
     */
    static native boolean update(String configs);
}
