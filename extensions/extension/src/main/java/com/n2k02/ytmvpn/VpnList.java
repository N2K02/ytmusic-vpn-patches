package com.n2k02.ytmvpn;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The imported VPNs, best first. The first one is used, and the next ones when it stops working.
 * Has no Android code, so that it can be unit tested.
 */
final class VpnList {
    static final int NOT_TESTED = 0;
    static final int FAILED = -1;

    // ASCII separators, which are removed from everything that is added.
    private static final String FIELD = "\u001f";
    private static final String RECORD = "\u001e";

    static final class Vpn {
        final String name;
        final String config;
        /** Milliseconds, {@link #NOT_TESTED} or {@link #FAILED}. */
        final int speed;

        Vpn(String name, String config, int speed) {
            this.name = name;
            this.config = config;
            this.speed = speed;
        }
    }

    private final List<Vpn> vpns = new ArrayList<>();

    static VpnList parse(String stored) {
        VpnList list = new VpnList();
        for (String record : stored.split(RECORD)) {
            String[] fields = record.split(FIELD, -1);
            if (fields.length != 3) continue;
            try {
                list.vpns.add(new Vpn(fields[0], fields[2], Integer.parseInt(fields[1])));
            } catch (NumberFormatException ignored) {
                // Skip only the damaged entry.
            }
        }
        return list;
    }

    String serialize() {
        StringBuilder text = new StringBuilder();
        for (Vpn vpn : vpns) {
            text.append(vpn.name).append(FIELD).append(vpn.speed).append(FIELD)
                    .append(vpn.config).append(RECORD);
        }
        return text.toString();
    }

    /** The configurations for {@link NativeTunnel#start}. */
    String configs() {
        StringBuilder text = new StringBuilder();
        for (Vpn vpn : vpns) {
            if (text.length() > 0) text.append(RECORD);
            text.append(vpn.config);
        }
        return text.toString();
    }

    List<Vpn> all() {
        return new ArrayList<>(vpns);
    }

    boolean isEmpty() {
        return vpns.isEmpty();
    }

    /** Adds a VPN at the end. Importing the same configuration again only renames it. */
    void add(String fileName, String config) {
        String name = clean(fileName).replaceAll("(?i)\\.conf$", "").trim();
        Vpn added = new Vpn(name.isEmpty() ? "VPN" : name, clean(config), NOT_TESTED);
        for (int i = 0; i < vpns.size(); i++) {
            if (vpns.get(i).config.equals(added.config)) {
                vpns.set(i, new Vpn(added.name, added.config, vpns.get(i).speed));
                return;
            }
        }
        vpns.add(added);
    }

    /** Puts new Proton servers on top, in this order. They replace the previous ones. */
    void setProton(List<Vpn> servers) {
        removeProton();
        for (Vpn vpn : servers) vpns.removeIf(old -> old.name.equals(vpn.name));
        vpns.addAll(0, servers);
    }

    void remove(String config) {
        vpns.removeIf(vpn -> vpn.config.equals(config));
    }

    /** Makes this VPN the one to use. */
    void prefer(String config) {
        for (int i = 0; i < vpns.size(); i++) {
            if (vpns.get(i).config.equals(config)) {
                vpns.add(0, vpns.remove(i));
                return;
            }
        }
    }

    void setSpeed(String config, int speed) {
        vpns.replaceAll(vpn -> vpn.config.equals(config) ? new Vpn(vpn.name, vpn.config, speed) : vpn);
    }

    /** Sorts by response time. VPNs that failed go last, but are kept, as they can be down for a while. */
    void sortBest() {
        vpns.sort(Comparator.comparingInt(vpn -> vpn.speed > 0 ? vpn.speed
                : vpn.speed == NOT_TESTED ? Integer.MAX_VALUE - 1 : Integer.MAX_VALUE));
    }

    boolean hasWorking() {
        for (Vpn vpn : vpns) if (vpn.speed > 0) return true;
        return false;
    }

    /** Removes everything that signing in to Proton added. */
    void removeProton() {
        vpns.removeIf(vpn -> VpnDetails.isProton(vpn.name));
    }

    int countProton() {
        int count = 0;
        for (Vpn vpn : vpns) if (VpnDetails.isProton(vpn.name)) count++;
        return count;
    }

    static String describe(Vpn vpn, boolean active) {
        String speed = vpn.speed > 0 ? vpn.speed + " ms" : vpn.speed == NOT_TESTED ? "" : "Did not respond";
        if (!active) return speed.isEmpty() ? "Not tested yet" : speed;
        return speed.isEmpty() ? "In use" : "In use · " + speed;
    }

    private static String clean(String text) {
        return text.replace(FIELD, "").replace(RECORD, "");
    }
}
