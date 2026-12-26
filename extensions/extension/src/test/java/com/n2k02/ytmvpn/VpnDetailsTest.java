package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VpnDetailsTest {
    private static final String DETAILS =
            "server=192.0.2.1:51820\nsince=754\nreceived=12300000\nsent=812000\nhandshake=42\n";

    @Test
    public void explainsTheConnection() {
        assertEquals("{Server=Proton JP-FREE#14, Server address=192.0.2.1, Connected for=12 min, "
                        + "Response time=240 ms (good), Downloaded=12.3 MB, Uploaded=812 KB, "
                        + "Security keys renewed=42 s ago, Encryption=WireGuard (ChaCha20)}",
                VpnDetails.parse(DETAILS, "Proton JP-FREE#14", 240).toString());
    }

    @Test
    public void leavesOutWhatIsNotKnown() {
        assertTrue(VpnDetails.parse("", "Proton JP-FREE#14", 1).isEmpty());
        assertTrue(VpnDetails.parse(null, null, 0).isEmpty());
        String rows = VpnDetails.parse("server=[2001:db8::1]:51820\nsince=x\n", null, VpnList.FAILED).toString();
        assertTrue(rows, rows.contains("Server address=2001:db8::1"));
        for (String part : new String[]{"Server=", "Response", "Security"}) assertFalse(rows, rows.contains(part));
    }

    @Test
    public void onlyTellsTheCountryOfProtonServers() {
        assertEquals("Netherlands", VpnDetails.country("Proton NL-FREE#235"));
        assertEquals("United States", VpnDetails.country("Proton US-CA#12"));
        assertEquals("Japan", VpnDetails.place("Proton JP-FREE#14"));
        assertEquals("Home", VpnDetails.place("Home"));
        assertEquals("United Kingdom", VpnDetails.country("Proton UK#3"));
        for (String name : new String[]{"My VPN", "NL-FREE#1", "Proton", ""}) {
            assertNull(name, VpnDetails.country(name));
            assertNull(name, VpnDetails.flag(name));
        }
        assertEquals("\uD83C\uDDEF\uD83C\uDDF5", VpnDetails.flag("Proton JP-FREE#14"));
    }

    @Test
    public void tellsIfTheAddressIsHidden() {
        String hidden = VpnDetails.explainAddress("192.0.2.1 JP", "198.51.100.7 MU");
        assertTrue(hidden, hidden.startsWith("Your address is hidden."));
        assertTrue(hidden, hidden.contains("192.0.2.1 in Japan") && hidden.contains("198.51.100.7 in Mauritius"));
        assertTrue(VpnDetails.explainAddress("192.0.2.1 JP", "192.0.2.1 JP").startsWith("Not hidden."));
        assertFalse(VpnDetails.explainAddress("192.0.2.1 JP", null).contains("hidden"));
        assertTrue(VpnDetails.explainAddress("error: no answer", "192.0.2.1 MU").contains("failed: no answer"));
        assertTrue(VpnDetails.explainAddress(null, null).contains("failed"));
        assertEquals("192.0.2.1 JP", VpnDetails.parseTrace("fl=1\nip=192.0.2.1\nloc=JP\n"));
        assertNull(VpnDetails.parseTrace("<html>"));
    }

    @Test
    public void formats() {
        assertEquals("59 s", VpnDetails.duration(59));
        assertEquals("1 min", VpnDetails.duration(60));
        assertEquals("2 h 5 min", VpnDetails.duration(7500));
        assertEquals("1 d 1 h", VpnDetails.duration(90000));
        assertEquals("999 B", VpnDetails.size(999));
        assertEquals("1.0 MB", VpnDetails.size(1_000_000));
        assertEquals("2.50 GB", VpnDetails.size(2_500_000_000L));
        assertEquals("fast", VpnDetails.rate(149));
        assertEquals("slow", VpnDetails.rate(400));
    }
}
