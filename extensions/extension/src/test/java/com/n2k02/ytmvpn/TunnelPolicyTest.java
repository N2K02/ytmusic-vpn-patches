package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TunnelPolicyTest {
    @Test
    public void offLeavesTheNetworkAlone() {
        assertEquals(TunnelPolicy.DIRECT, TunnelPolicy.proxyPort(false, true, 4000));
        assertEquals(TunnelPolicy.DIRECT, TunnelPolicy.proxyPort(false, false, 0));
    }

    @Test
    public void onUsesTheTunnel() {
        assertEquals(4000, TunnelPolicy.proxyPort(true, true, 4000));
    }

    @Test
    public void failuresBlockInsteadOfLeaking() {
        assertEquals(TunnelPolicy.BLOCKED_PORT, TunnelPolicy.proxyPort(true, true, 0));
        assertEquals(TunnelPolicy.BLOCKED_PORT, TunnelPolicy.proxyPort(true, true, 70000));
        assertEquals(TunnelPolicy.BLOCKED_PORT, TunnelPolicy.proxyPort(true, false, 4000));
    }

    private static TunnelPolicy.Status describe(boolean enabled, boolean hasConfig, boolean applied, String status) {
        return TunnelPolicy.describe(enabled, hasConfig, applied, status);
    }

    @Test
    public void onlyAWorkingVpnIsShownAsConnected() {
        for (String status : new String[]{"connected", "idle"}) {
            assertEquals("Connected", describe(true, true, true, status).title);
            assertEquals(TunnelPolicy.Level.GOOD, describe(true, true, true, status).level);
        }
        for (String status : new String[]{"connecting", "error: x", "", null}) {
            assertTrue(describe(true, true, true, status).level != TunnelPolicy.Level.GOOD);
            assertTrue(describe(true, true, true, status).text.contains("offline"));
        }
        assertTrue(describe(true, true, true, "error: no route").text.contains("no route"));
    }

    @Test
    public void explainsWhatIsMissing() {
        assertEquals("Not set up", describe(false, false, false, null).title);
        assertTrue(describe(true, true, false, null).text.contains("VPN on"));
        assertTrue(describe(false, true, true, "connected").text.contains("VPN off"));
        // The configuration was removed while the tunnel was running.
        assertTrue(describe(false, false, true, "connected").text.contains("VPN off"));
        assertEquals("Off", describe(false, true, false, null).title);
    }
}
