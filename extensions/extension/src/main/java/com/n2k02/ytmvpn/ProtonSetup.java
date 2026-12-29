package com.n2k02.ytmvpn;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Creates and updates the WireGuard configurations of a Proton account. Can be unit tested. */
final class ProtonSetup {
    /** The requests with the session of the user. */
    interface Api {
        /** @param body The JSON to post, or null for a GET request. */
        ProtonSession.Response request(String path, String body) throws IOException;
    }

    /** {@link NativeTunnel#proton}. */
    interface Planner {
        String plan(String account, String logicals, String what, String held);
    }

    static final class SetupException extends Exception {
        SetupException(String message) {
            super(message);
        }
    }

    static final class Server {
        final VpnList.Vpn vpn;
        /** The name of the server that this one replaces, or an empty string. */
        final String replaces;

        Server(VpnList.Vpn vpn, String replaces) {
            this.vpn = vpn;
            this.replaces = replaces;
        }
    }

    static final long DAY = 24 * 60 * 60 * 1000L;
    static final long HOUR = 60 * 60 * 1000L;
    static final long MINUTE = 60 * 1000L;
    private static final String ERROR = "error: ";

    private final Api api;
    private final Planner planner;
    private String account;
    private String logicals;

    ProtonSetup(Api api, Planner planner) {
        this.api = api;
        this.planner = planner;
    }

    /** @return The first servers, or replacements if there are Proton servers already. */
    List<Server> setUp(VpnList list) throws IOException, SetupException {
        return list.countProton() == 0 ? register(plan("setup", "")) : refresh(list);
    }

    /** @return Replacements for the servers that cannot be used any more, which mostly are none. */
    List<Server> refresh(VpnList list) throws IOException, SetupException {
        return register(plan("refresh", list.held()));
    }

    List<Server> add(String country, VpnList list) throws IOException, SetupException {
        return register(plan(country, list.held()));
    }

    /** @return The codes of the countries that the account can use. */
    List<String> countries() throws IOException, SetupException {
        String codes = plan("countries", "");
        return codes.isEmpty() ? Collections.emptyList() : Arrays.asList(codes.split(" "));
    }

    private String plan(String what, String held) throws IOException, SetupException {
        if (account == null) account = ask("vpn/v2");
        if (logicals == null) logicals = ask("vpn/v1/logicals?WithIpV6=1");
        String plan = planner.plan(account, logicals, what, held);
        if (plan == null) throw new SetupException("out of memory");
        if (plan.startsWith(ERROR)) throw new SetupException(plan.substring(ERROR.length()));
        return plan;
    }

    private String ask(String path) throws IOException, SetupException {
        ProtonSession.Response response = api.request(path, null);
        if (!response.isOk()) throw new SetupException(response.error());
        return response.body;
    }

    private List<Server> register(String plan) throws IOException, SetupException {
        List<Server> created = new ArrayList<>();
        for (String record : plan.split("\u001e")) {
            String[] fields = record.split("\u001f", -1);
            if (fields.length != 4) continue;
            ProtonSession.Response response = api.request("vpn/v1/certificate", fields[1]);
            if (!response.isOk()) {
                if (created.isEmpty()) throw new SetupException(response.error());
                break; // Proton limits these, so it is not asked again.
            }
            created.add(new Server(new VpnList.Vpn(fields[0], fields[2], VpnList.NOT_TESTED), fields[3]));
        }
        return created;
    }

    static void apply(List<Server> servers, VpnList list) {
        List<VpnList.Vpn> added = new ArrayList<>();
        for (Server server : servers) {
            if (server.replaces.isEmpty()) added.add(server.vpn);
            else list.replace(server.replaces, server.vpn);
        }
        list.addProton(added);
    }

    /**
     * @param updated When the servers were last updated.
     * @param tried   When that was last tried.
     * @param down    Whether no server works right now.
     */
    static boolean isDue(long now, long updated, long tried, boolean down) {
        if (updated > now || tried > now) return true; // The clock was changed.
        if (down) return now - tried >= 10 * MINUTE;
        return now - updated >= DAY && now - tried >= HOUR;
    }

    /**
     * There is mostly nothing to do for a day, so the phone is not kept busy with looking.
     *
     * @param down Whether no server works right now.
     * @return Milliseconds until {@link #isDue} is asked again.
     */
    static long nextCheck(boolean down) {
        return down ? MINUTE : 15 * MINUTE;
    }

    /** @param updated 0 for never. */
    static String describeUpdate(long now, long updated) {
        if (updated <= 0) return "not updated yet";
        long age = Math.max(0, now - updated);
        if (age < HOUR) return "updated just now";
        if (age < DAY) return "updated " + age / HOUR + " h ago";
        return "updated " + age / DAY + (age / DAY == 1 ? " day ago" : " days ago");
    }
}
