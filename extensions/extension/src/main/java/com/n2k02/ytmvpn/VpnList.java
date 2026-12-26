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
    /** The configuration of the favourite, or null. It is always the first one. */
    private String favourite;

    static VpnList parse(String stored) {
        VpnList list = new VpnList();
        for (String record : stored.split(RECORD)) {
            String[] fields = record.split(FIELD, -1);
            // The favourite was added later.
            if (fields.length != 3 && fields.length != 4) continue;
            try {
                list.vpns.add(new Vpn(fields[0], fields[2], Integer.parseInt(fields[1])));
                if (fields.length == 4 && "1".equals(fields[3])) list.favourite = fields[2];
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
                    .append(vpn.config).append(FIELD).append(isFavourite(vpn) ? "1" : "0").append(RECORD);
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

    boolean isFavourite(Vpn vpn) {
        return vpn.config.equals(favourite);
    }

    /** @return The favourite, or null. */
    Vpn favourite() {
        for (Vpn vpn : vpns) if (isFavourite(vpn)) return vpn;
        return null;
    }

    /** @param config The new favourite, or null for none. */
    void setFavourite(String config) {
        favourite = config;
        favouriteFirst();
    }

    private void favouriteFirst() {
        Vpn first = favourite();
        if (first == null) {
            favourite = null;
            return;
        }
        vpns.remove(first);
        vpns.add(0, first);
    }

    /** Puts the first Proton servers of a new user on top. */
    void addProton(List<Vpn> servers) {
        for (Vpn vpn : servers) vpns.removeIf(old -> old.name.equals(vpn.name));
        vpns.addAll(0, servers);
        favouriteFirst();
    }

    /** Puts a server in the place of another one, which also passes on being the favourite. */
    void replace(String oldName, Vpn replacement) {
        for (int i = 0; i < vpns.size(); i++) {
            Vpn old = vpns.get(i);
            if (!old.name.equals(oldName)) continue;
            vpns.set(i, replacement);
            if (old.config.equals(favourite)) favourite = replacement.config;
            return;
        }
    }

    /** The Proton servers, as {@link NativeTunnel#proton} expects them. */
    String held() {
        StringBuilder text = new StringBuilder();
        for (Vpn vpn : vpns) {
            if (!VpnDetails.isProton(vpn.name)) continue;
            text.append(vpn.name).append(FIELD).append(vpn.config).append(FIELD)
                    .append(vpn.speed == FAILED ? "1" : "0").append(RECORD);
        }
        return text.toString();
    }

    void remove(String config) {
        vpns.removeIf(vpn -> vpn.config.equals(config));
        favouriteFirst();
    }

    /** Makes this VPN the one to use, or the next one after the favourite. */
    void prefer(String config) {
        for (int i = 0; i < vpns.size(); i++) {
            if (vpns.get(i).config.equals(config)) {
                vpns.add(0, vpns.remove(i));
                break;
            }
        }
        favouriteFirst();
    }

    void setSpeed(String config, int speed) {
        vpns.replaceAll(vpn -> vpn.config.equals(config) ? new Vpn(vpn.name, vpn.config, speed) : vpn);
    }

    /**
     * Sorts by response time, with the favourite first. VPNs that failed go last, but are kept, as
     * they can be down for a while. If all of them failed, the phone was most likely offline, so
     * that says nothing about them.
     */
    void finishTest() {
        if (!hasWorking()) {
            vpns.replaceAll(vpn -> new Vpn(vpn.name, vpn.config, NOT_TESTED));
            return;
        }
        vpns.sort(Comparator.comparingInt(VpnList::rank));
        favouriteFirst();
    }

    private static int rank(Vpn vpn) {
        return vpn.speed > 0 ? vpn.speed : vpn.speed == NOT_TESTED ? Integer.MAX_VALUE - 1 : Integer.MAX_VALUE;
    }

    /** @return The one with the best response time, or null if none works. */
    Vpn fastest() {
        Vpn best = null;
        for (Vpn vpn : vpns) if (vpn.speed > 0 && (best == null || vpn.speed < best.speed)) best = vpn;
        return best;
    }

    /** @return What to use after a test: the favourite if it works, or else the fastest one. */
    Vpn bestChoice() {
        Vpn first = favourite();
        return first != null && first.speed > 0 ? first : fastest();
    }

    boolean hasWorking() {
        for (Vpn vpn : vpns) if (vpn.speed > 0) return true;
        return false;
    }

    /** Removes everything that signing in to Proton added. */
    void removeProton() {
        vpns.removeIf(vpn -> VpnDetails.isProton(vpn.name));
        favouriteFirst();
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
