package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
    public void aMissingNetworkIsNotAFaultOfTheVpn() {
        TunnelPolicy.Status status = describe(true, true, true, TunnelPolicy.OFFLINE);
        assertEquals("No network", status.title);
        assertEquals(TunnelPolicy.Level.WAITING, status.level);
        // Only a VPN that does not work is a reason to ask Proton for other servers.
        assertFalse(TunnelPolicy.isDown(TunnelPolicy.OFFLINE));
        assertTrue(TunnelPolicy.isDown("error: the server does not answer"));
        for (String working : new String[]{"connected", "idle", "connecting", "switching"}) {
            assertFalse(TunnelPolicy.isDown(working));
        }
    }

    @Test
    public void noticesAFailedSwitch() {
        TunnelPolicy.Status good = describe(true, true, true, "connected");
        TunnelPolicy.Status switching = describe(true, true, true, "switching");
        assertEquals("Switching…", switching.title);
        assertEquals(TunnelPolicy.Level.WAITING, switching.level);
        assertTrue(TunnelPolicy.switchFailed("us", "jp", good));
        assertFalse(TunnelPolicy.switchFailed("us", "us", good));
        // Not decided yet.
        assertFalse(TunnelPolicy.switchFailed("us", "jp", switching));
        assertFalse(TunnelPolicy.switchFailed("us", null, good));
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
