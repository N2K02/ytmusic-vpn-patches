package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VpnListTest {
    private static VpnList list(String... names) {
        VpnList list = new VpnList();
        for (String name : names) list.add(name, "config " + name);
        return list;
    }

    private static String names(VpnList list) {
        StringBuilder text = new StringBuilder();
        for (VpnList.Vpn vpn : list.all()) text.append(vpn.name).append(' ');
        return text.toString().trim();
    }

    @Test
    public void survivesStorage() {
        VpnList list = list("a", "b");
        list.add("multi.conf", "[Interface]\nPrivateKey = x=\n[Peer]\n");
        list.setSpeed("config b", 42);
        VpnList loaded = VpnList.parse(list.serialize());
        assertEquals(list.serialize(), loaded.serialize());
        assertEquals("a b multi", names(loaded));
        assertEquals(42, loaded.all().get(1).speed);
        assertTrue(loaded.all().get(2).config.contains("\n[Peer]\n"));
    }

    @Test
    public void ignoresDamagedStorage() {
        assertTrue(VpnList.parse("").isEmpty());
        assertTrue(VpnList.parse("nonsense").isEmpty());
        assertEquals("b", names(VpnList.parse("a\u001fx\u001fc\u001eb\u001f1\u001fc\u001e")));
    }

    @Test
    public void separatorsInAFileCannotAddVpns() {
        VpnList list = new VpnList();
        list.add("a\u001eb\u001f.conf", "x\u001ey\u001fz");
        assertEquals(1, VpnList.parse(list.serialize()).all().size());
        assertEquals("xyz", list.configs());
    }

    @Test
    public void namesComeFromTheFile() {
        VpnList list = new VpnList();
        list.add("NL-FREE.CONF", "1");
        list.add(".conf", "2");
        assertEquals("NL-FREE VPN", names(list));
    }

    @Test
    public void importingAgainDoesNotDuplicate() {
        VpnList list = list("a");
        list.setSpeed("config a", 5);
        list.add("renamed", "config a");
        assertEquals("renamed", names(list));
        assertEquals(5, list.all().get(0).speed);
    }

    @Test
    public void fastestIsFirstAndFailedIsLast() {
        VpnList list = list("failed", "slow", "untested", "fast");
        list.setSpeed("config failed", VpnList.FAILED);
        list.setSpeed("config slow", 300);
        list.setSpeed("config fast", 20);
        list.sortBest();
        assertEquals("fast slow untested failed", names(list));
        assertTrue(list.hasWorking());
        assertFalse(list("a").hasWorking());
    }

    @Test
    public void preferAndRemove() {
        VpnList list = list("a", "b", "c");
        list.prefer("config c");
        assertEquals("c a b", names(list));
        list.remove("config a");
        assertEquals("c b", names(list));
        assertEquals("config c\u001econfig b", list.configs());
        list.prefer("missing");
        list.remove("missing");
        assertEquals("c b", names(list));
    }

    @Test
    public void newProtonServersReplaceTheOldOnes() {
        VpnList list = list("Home", "Proton US-FREE#1", "Proton JP-FREE#1");
        list.setProton(java.util.Arrays.asList(
                new VpnList.Vpn("Proton NL-FREE#2", "new nl", VpnList.NOT_TESTED),
                new VpnList.Vpn("Proton JP-FREE#1", "new jp", VpnList.NOT_TESTED)));
        assertEquals("Proton NL-FREE#2 Proton JP-FREE#1 Home", names(list));
        assertEquals("new nl\u001enew jp\u001econfig Home", list.configs());
    }

    @Test
    public void protonCanBeRemovedAlone() {
        VpnList list = list("Proton NL-FREE#1", "Home", "Proton JP-FREE#2");
        assertEquals(2, list.countProton());
        list.removeProton();
        assertEquals("Home", names(list));
        assertEquals(0, list.countProton());
    }

    private static String describe(int speed, boolean active) {
        return VpnList.describe(new VpnList.Vpn("a", "c", speed), active);
    }

    @Test
    public void describes() {
        assertEquals("Not tested yet", describe(VpnList.NOT_TESTED, false));
        assertEquals("In use", describe(VpnList.NOT_TESTED, true));
        assertEquals("In use · 42 ms", describe(42, true));
        assertEquals("Did not respond", describe(VpnList.FAILED, false));
    }
}
