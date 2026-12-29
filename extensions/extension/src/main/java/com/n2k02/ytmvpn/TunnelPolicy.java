package com.n2k02.ytmvpn;

/** Decides how the app may reach the network. Has no Android code, so that it can be unit tested. */
final class TunnelPolicy {
    /** Leave the network of the app as it is. */
    static final int DIRECT = -1;
    /** Port 9 (discard). Nothing listens there, so every request fails instead of leaking. */
    static final int BLOCKED_PORT = 9;

    /** What the engine says without a network. */
    static final String OFFLINE = "error: the phone has no network";

    enum Level { OFF, GOOD, WAITING, BAD }

    static final class Status {
        final Level level;
        final String title;
        final String text;

        Status(Level level, String title, String text) {
            this.level = level;
            this.title = title;
            this.text = text;
        }
    }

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

    /**
     * @param wanted The VPN that the user switched to.
     * @param active The VPN in use, or null.
     * @return Whether the switch did not work, so that another VPN is used instead.
     */
    static boolean switchFailed(String wanted, String active, Status status) {
        return status.level == Level.GOOD && active != null && !active.equals(wanted);
    }

    /** @return Whether no server works, though the phone has a network. */
    static boolean isDown(String nativeStatus) {
        return nativeStatus.startsWith("error") && !OFFLINE.equals(nativeStatus);
    }

    /** @param applied Whether the app was started with the VPN on. */
    static Status describe(boolean enabled, boolean hasConfig, boolean applied, String nativeStatus) {
        if (enabled != applied) {
            return new Status(Level.WAITING, "Restart needed",
                    "Restart the app to turn the VPN " + (enabled ? "on." : "off."));
        }
        if (!hasConfig) {
            return new Status(Level.OFF, "Not set up", "Sign in to Proton for a free VPN. The rest is automatic.");
        }
        if (!enabled) {
            return new Status(Level.OFF, "Off", "YouTube Music uses your normal connection.");
        }
        if ("connected".equals(nativeStatus) || "idle".equals(nativeStatus)) {
            return new Status(Level.GOOD, "Connected", "YouTube Music is using the VPN.");
        }
        if ("switching".equals(nativeStatus)) {
            return new Status(Level.WAITING, "Switching…", "Music can pause for a moment.");
        }
        if ("connecting".equals(nativeStatus)) {
            return new Status(Level.WAITING, "Connecting…", "YouTube Music stays offline until the VPN is up.");
        }
        if (OFFLINE.equals(nativeStatus)) {
            return new Status(Level.WAITING, "No network", "The VPN connects when your phone is online again.");
        }
        String reason = nativeStatus != null && nativeStatus.startsWith("error: ")
                ? nativeStatus.substring("error: ".length()) : "could not start";
        return new Status(Level.BAD, "Not connected", "Trying again: " + reason
                + ". YouTube Music stays offline, so your real address is not shown.");
    }
}
