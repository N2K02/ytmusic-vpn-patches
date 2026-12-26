package com.n2k02.ytmvpn;

/** Decides how the app may reach the network. Has no Android code, so that it can be unit tested. */
final class TunnelPolicy {
    /** Leave the network of the app as it is. */
    static final int DIRECT = -1;
    /** Port 9 (discard). Nothing listens there, so every request fails instead of leaking. */
    static final int BLOCKED_PORT = 9;

    private TunnelPolicy() {
    }

    /**
     * @param mainProcess Two processes sharing a WireGuard key would keep disconnecting each other,
     *                    so only the main process runs the tunnel.
     * @param port        The port of the running tunnel, or 0 if it could not be started.
     * @return {@link #DIRECT} only if the VPN is off. Otherwise the proxy port to use.
     */
    static int proxyPort(boolean enabled, boolean mainProcess, int port) {
        if (!enabled) return DIRECT;
        return mainProcess && port > 0 && port <= 65535 ? port : BLOCKED_PORT;
    }

    /** @param applied Whether the app was started with the VPN on. */
    static String describe(boolean enabled, boolean hasConfig, boolean applied, String nativeStatus) {
        if (enabled != applied) return "Restart the app to turn the VPN " + (enabled ? "on." : "off.");
        if (!hasConfig) return "Not set up. Sign in to Proton, or import a WireGuard file.";
        if (!enabled) return "Off";
        if ("connected".equals(nativeStatus)) return "Connected";
        if ("idle".equals(nativeStatus)) return "Connected, idle";
        if ("connecting".equals(nativeStatus)) return "Connecting. Traffic is blocked until the VPN is up.";
        String reason = nativeStatus != null && nativeStatus.startsWith("error: ")
                ? nativeStatus.substring("error: ".length()) : "could not start";
        return "Not connected: " + reason + ". Traffic is blocked.";
    }
}
