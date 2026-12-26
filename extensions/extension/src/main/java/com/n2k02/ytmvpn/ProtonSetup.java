package com.n2k02.ytmvpn;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Creates WireGuard configurations for a signed in Proton account. Can be unit tested. */
final class ProtonSetup {
    /** The requests with the session of the user. */
    interface Api {
        /** @param body The JSON to post, or null for a GET request. */
        ProtonSession.Response request(String path, String body) throws IOException;
    }

    /** {@link NativeTunnel#proton}. */
    interface Planner {
        String plan(String account, String logicals);
    }

    static final class SetupException extends Exception {
        SetupException(String message) {
            super(message);
        }
    }

    private static final String ERROR = "error: ";

    private ProtonSetup() {
    }

    /** @return The new VPNs, best first, or null if the user has not signed in yet. */
    static List<VpnList.Vpn> run(Api api, Planner planner) throws IOException, SetupException {
        ProtonSession.Response account = api.request("vpn/v2", null);
        // A page that is not signed in has a session too, which may not see the account.
        if (account.code == 401 || account.code == 403) return null;
        if (!account.isOk()) throw new SetupException(account.error());

        ProtonSession.Response logicals = api.request("vpn/v1/logicals?WithIpV6=1", null);
        if (!logicals.isOk()) throw new SetupException(logicals.error());

        String plans = planner.plan(account.body, logicals.body);
        if (plans == null || plans.startsWith(ERROR)) {
            throw new SetupException(plans == null ? "out of memory" : plans.substring(ERROR.length()));
        }

        List<VpnList.Vpn> created = new ArrayList<>();
        String problem = "no server is available for this account";
        for (String record : plans.split("\u001e")) {
            String[] fields = record.split("\u001f", -1);
            if (fields.length != 3) continue;
            ProtonSession.Response certificate = api.request("vpn/v1/certificate", fields[1]);
            if (!certificate.isOk()) {
                problem = certificate.error();
                break; // Proton limits these, so it is not asked again.
            }
            created.add(new VpnList.Vpn(fields[0], fields[2], VpnList.NOT_TESTED));
        }
        if (created.isEmpty()) throw new SetupException(problem);
        return created;
    }
}
