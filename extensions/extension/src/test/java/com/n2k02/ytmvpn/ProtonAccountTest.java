package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class ProtonAccountTest {
    private static final ProtonSession SESSION =
            new ProtonSession("https://account.protonvpn.com/api/", "uid", "web@1", true);

    private final List<String> sent = new ArrayList<>();
    private final List<String> saved = new ArrayList<>();
    private int refreshCode = 200;
    private String validToken = "new";

    /** Accepts one token, and hands it out when the session is renewed. */
    private ProtonSession.Response proton(ProtonSession session, String method, String path, String body,
                                          String cookies, String userAgent) {
        sent.add(method + " " + path + " [" + cookies + "]");
        if (path.equals("auth/refresh")) {
            return refreshCode != 200 ? new ProtonSession.Response(refreshCode, "{\"Error\":\"no\"}")
                    : new ProtonSession.Response(200, "{}", Arrays.asList(
                    "AUTH-uid=new; Path=/api/; HttpOnly", "REFRESH-uid=r2; Path=/api/auth/refresh", "Old=; Max-Age=0"));
        }
        return new ProtonSession.Response(cookies.contains("AUTH-uid=" + validToken) ? 200 : 401, "{}");
    }

    private ProtonAccount account() {
        ProtonAccount account = new ProtonAccount(SESSION, "agent", "AUTH-uid=old; REFRESH-uid=r1; Old=x", this::proton);
        account.setListener(renewed -> saved.add(renewed.serialize()));
        return account;
    }

    @Test
    public void renewsTheSessionByItself() throws Exception {
        assertEquals(200, account().request("vpn/v2", null).code);
        assertEquals("[GET vpn/v2 [AUTH-uid=old; Old=x], "
                + "POST auth/refresh [AUTH-uid=old; REFRESH-uid=r1; Old=x], "
                + "GET vpn/v2 [AUTH-uid=new]]", sent.toString());
        // The old token is used up, so the new one must survive a restart.
        assertEquals(1, saved.size());
        ProtonAccount loaded = ProtonAccount.parse(saved.get(0), this::proton);
        sent.clear();
        assertEquals(200, loaded.request("vpn/v1/certificate", "{}").code);
        assertEquals("[POST vpn/v1/certificate [AUTH-uid=new]]", sent.toString());
        assertTrue(loaded.canStaySignedIn());
    }

    @Test
    public void noticesWhenProtonEndedTheSession() throws Exception {
        for (int code : new int[]{400, 401, 422}) {
            refreshCode = code;
            try {
                account().request("vpn/v2", null);
                fail();
            } catch (ProtonAccount.SignedOutException expected) {
                assertTrue(saved.isEmpty());
            }
        }
        refreshCode = 200;
        validToken = "other";
        try {
            account().request("vpn/v2", null);
            fail();
        } catch (ProtonAccount.SignedOutException expected) {
            assertEquals(1, saved.size());
        }
    }

    @Test
    public void aBusyServerDoesNotSignOut() throws Exception {
        for (int code : new int[]{409, 429, 500, 503}) {
            refreshCode = code;
            try {
                account().request("vpn/v2", null);
                fail();
            } catch (ProtonAccount.SignedOutException ex) {
                fail("signed out by " + code);
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("renew"));
            }
        }
    }

    @Test
    public void anOutdatedWebsiteVersionNeedsANewSignIn() throws Exception {
        ProtonAccount account = new ProtonAccount(SESSION, "agent", "AUTH-uid=a",
                (session, method, path, body, cookies, agent) ->
                        new ProtonSession.Response(400, "{\"Code\": 5003, \"Error\": \"outdated\"}"));
        assertFalse(account.canStaySignedIn());
        try {
            account.request("vpn/v2", null);
            fail();
        } catch (ProtonAccount.SignedOutException expected) {
            assertEquals("outdated", expected.getMessage());
        }
    }

    @Test
    public void looksAtAPageWithoutRenewing() throws Exception {
        assertEquals(401, account().requestOnce("vpn/v2", null).code);
        assertEquals(1, sent.size());
        account().signOut();
        assertEquals("DELETE core/v4/auth [AUTH-uid=old; Old=x]", sent.get(1));
    }

    @Test
    public void onlyReadsAccountsOfProton() {
        assertNull(ProtonAccount.parse("", this::proton));
        assertNull(ProtonAccount.parse(account().serialize().replace("protonvpn.com", "evil.example"), this::proton));
    }
}
