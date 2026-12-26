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

    @Test
    public void onlyAWorkingVpnIsShownAsConnected() {
        assertEquals("Connected", TunnelPolicy.describe(true, true, true, "connected"));
        assertEquals("Connected, idle", TunnelPolicy.describe(true, true, true, "idle"));
        for (String status : new String[]{"connecting", "error: x", "", null}) {
            assertTrue(TunnelPolicy.describe(true, true, true, status).contains("blocked"));
        }
        assertTrue(TunnelPolicy.describe(true, true, true, "error: no route").contains("no route"));
    }

    @Test
    public void explainsWhatIsMissing() {
        assertTrue(TunnelPolicy.describe(false, false, false, null).contains("Not set up"));
        assertTrue(TunnelPolicy.describe(true, true, false, null).contains("turn the VPN on"));
        assertTrue(TunnelPolicy.describe(false, true, true, "connected").contains("turn the VPN off"));
        // The configuration was removed while the tunnel was running.
        assertTrue(TunnelPolicy.describe(false, false, true, "connected").contains("turn the VPN off"));
        assertEquals("Off", TunnelPolicy.describe(false, true, false, null));
    }
}
