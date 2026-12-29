package com.n2k02.ytmvpn;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ProtonTest {
    private static final String PLANS =
            "Proton A\u001f{a}\u001fconfig a\u001f\u001eProton B\u001f{b}\u001fconfig b\u001f\u001e";

    private static Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-PM-UID", "uid");
        headers.put("x-pm-appversion", "web@1");
        return headers;
    }

    @Test
    public void onlyRealProtonPagesAreTrusted() {
        assertTrue(ProtonSession.isProton(ProtonSession.LOGIN_URL));
        assertTrue(ProtonSession.isProton("https://account.proton.me/login"));
        for (String url : new String[]{
                "http://account.protonvpn.com/", "https://protonvpn.com.evil.example/",
                "https://evilprotonvpn.com/", "https://evilproton.me/", "https://account.protonvpn.com@evil.example/",
                "https://x@account.protonvpn.com/", "https://account.protonvpn.com:8443/", "javascript:alert(1)",
                "about:blank", "", "https://a b/"}) {
            assertFalse(url, ProtonSession.isProton(url));
        }
    }

    @Test
    public void findsTheSessionOfThePage() {
        ProtonSession session = ProtonSession.from("https://account.protonvpn.com/api/vpn/v2?x=1", headers());
        assertEquals("https://account.protonvpn.com/api/", session.api);
        assertEquals("uid", session.uid);
        assertTrue(session.mayBeSignedIn);
        assertTrue(ProtonSession.from("https://account.protonvpn.com/api/core/v4/users", headers()).mayBeSignedIn);
        assertFalse(ProtonSession.from("https://account.protonvpn.com/api/core/v4/auth/info", headers()).mayBeSignedIn);
        assertNull(ProtonSession.from("https://account.protonvpn.com/assets/a.js", headers()));
        assertNull(ProtonSession.from("https://evil.example/api/vpn/v2", headers()));
        assertNull(ProtonSession.from("https://account.protonvpn.com/api/vpn/v2", Collections.emptyMap()));
    }

    @Test
    public void readsTheReasonOfAnError() {
        assertEquals("Limit \"5\" reached", new ProtonSession.Response(422,
                "{\"Code\":1,\"Error\":\"Limit \\\"5\\\" reached\"}").error());
        assertEquals("error 500", new ProtonSession.Response(500, "<html>").error());
    }

    private static String serve(String answer, String path, String body, int[] code) throws Exception {
        StringBuilder seen = new StringBuilder();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread thread = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    int length = 0;
                    for (String line; !(line = in.readLine()).isEmpty(); ) {
                        seen.append(line).append('\n');
                        if (line.toLowerCase().startsWith("content-length:")) {
                            length = Integer.parseInt(line.substring(15).trim());
                        }
                    }
                    for (int i = 0; i < length; i++) seen.append((char) in.read());
                    socket.getOutputStream().write(answer.getBytes(StandardCharsets.UTF_8));
                } catch (Exception ex) {
                    seen.append(ex);
                }
            });
            thread.start();
            ProtonSession.Response response = new ProtonSession(
                    "http://127.0.0.1:" + server.getLocalPort() + "/api/", "uid", "web@1", true)
                    .request(body == null ? "GET" : "POST", path, body, "AUTH-uid=secret", "agent");
            code[0] = response.code;
            thread.join();
            return seen + "|" + response.body + response.cookies;
        }
    }

    @Test
    public void sendsTheSession() throws Exception {
        int[] code = new int[1];
        String seen = serve("HTTP/1.1 200 OK\r\nSet-Cookie: a=1; Path=/\r\nContent-Length: 2\r\n\r\nok", "vpn/v1/certificate", "{\"a\":1}", code);
        assertEquals(200, code[0]);
        for (String part : new String[]{"POST /api/vpn/v1/certificate HTTP/1.1", "x-pm-uid: uid",
                "x-pm-appversion: web@1", "Cookie: AUTH-uid=secret", "User-Agent: agent", "{\"a\":1}|ok[a=1; Path=/]"}) {
            assertTrue(part + " in " + seen, seen.contains(part));
        }
    }

    @Test
    public void doesNotFollowRedirects() throws Exception {
        int[] code = new int[1];
        serve("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/\r\nContent-Length: 0\r\n\r\n", "vpn/v2", null, code);
        assertEquals(302, code[0]);
    }

    private static ProtonSetup setup(List<String> requests, int account, int firstKey, int secondKey, String plans) {
        return new ProtonSetup((path, body) -> {
            requests.add(path + (body == null ? "" : body));
            int code = path.equals("vpn/v2") ? account : "{a}".equals(body) ? firstKey
                    : "{b}".equals(body) ? secondKey : 200;
            return new ProtonSession.Response(code, "{\"Error\":\"refused\"}");
        }, (a, l, what, held) -> {
            requests.add(what + ":" + held);
            return plans;
        });
    }

    @Test
    public void setsUpEveryServer() throws Exception {
        List<String> requests = new ArrayList<>();
        List<ProtonSetup.Server> servers = setup(requests, 200, 200, 200, PLANS).setUp(new VpnList());
        assertEquals("[vpn/v2, vpn/v1/logicals?WithIpV6=1, setup:, vpn/v1/certificate{a}, vpn/v1/certificate{b}]",
                requests.toString());
        VpnList list = new VpnList();
        list.add("Home", "home");
        ProtonSetup.apply(servers, list);
        assertEquals("config a\u001econfig b\u001ehome", list.configs());
    }

    @Test
    public void signingInAgainKeepsTheServers() throws Exception {
        VpnList list = new VpnList();
        list.add("Proton JP-FREE#1", "jp");
        list.add("Proton US-FREE#1", "us");
        list.setFavourite("us");
        List<String> requests = new ArrayList<>();
        List<ProtonSetup.Server> servers = setup(requests, 200, 200, 200,
                "Proton US-FREE#2\u001f{a}\u001fnew\u001fProton US-FREE#1\u001e").setUp(list);
        assertTrue(requests.toString(), requests.get(2).startsWith("refresh:Proton US-FREE#1"));
        ProtonSetup.apply(servers, list);
        assertEquals("new\u001ejp", list.configs());
        assertEquals("Proton US-FREE#2", list.favourite().name);
        // Usually there is nothing to do.
        assertTrue(setup(requests, 200, 200, 200, "").refresh(list).isEmpty());
    }

    @Test
    public void listsCountriesOnceAndAddsOne() throws Exception {
        List<String> requests = new ArrayList<>();
        ProtonSetup setup = setup(requests, 200, 200, 200, "JP NL US");
        assertEquals("[JP, NL, US]", setup.countries().toString());
        setup.countries();
        assertEquals("[vpn/v2, vpn/v1/logicals?WithIpV6=1, countries:, countries:]", requests.toString());
        requests.clear();
        assertEquals(1, setup(requests, 200, 200, 200, "Proton NL-FREE#1\u001f{a}\u001fnl\u001f\u001e")
                .add("NL", new VpnList()).size());
        assertTrue(requests.contains("NL:"));
    }

    @Test
    public void keepsWhatWorked() throws Exception {
        assertEquals(1, setup(new ArrayList<>(), 200, 200, 422, PLANS).setUp(new VpnList()).size());
    }

    @Test
    public void tellsWhyItFailed() {
        List<String> requests = new ArrayList<>();
        for (Object[] failure : new Object[][]{{500, 200, PLANS, "refused"}, {200, 422, PLANS, "refused"},
                {200, 200, "error: no server", "no server"}, {200, 200, null, "out of memory"}}) {
            try {
                setup(requests, (int) failure[0], (int) failure[1], 200, (String) failure[2]).setUp(new VpnList());
                fail();
            } catch (ProtonSetup.SetupException ex) {
                assertEquals(failure[3], ex.getMessage());
            } catch (java.io.IOException ex) {
                fail();
            }
        }
        // The second key is not requested after the first one was refused.
        assertFalse(requests.toString().contains("{b}"));
    }

    @Test
    public void updatesOnceADayOrWhenNothingWorks() {
        long now = 100 * ProtonSetup.DAY;
        assertFalse(ProtonSetup.isDue(now, now - ProtonSetup.DAY + 1, 0, false));
        assertTrue(ProtonSetup.isDue(now, now - ProtonSetup.DAY, 0, false));
        // A failed update is not repeated all the time.
        assertFalse(ProtonSetup.isDue(now, 0, now - ProtonSetup.HOUR + 1, false));
        assertTrue(ProtonSetup.isDue(now, 0, now - ProtonSetup.HOUR, false));
        assertFalse(ProtonSetup.isDue(now, now, now - 9 * ProtonSetup.MINUTE, true));
        assertTrue(ProtonSetup.isDue(now, now, now - 10 * ProtonSetup.MINUTE, true));
        assertTrue(ProtonSetup.isDue(now, now + 1, 0, false));

        // Often enough to be on time, and quick when nothing works.
        assertEquals(15 * ProtonSetup.MINUTE, ProtonSetup.nextCheck(false));
        assertEquals(ProtonSetup.MINUTE, ProtonSetup.nextCheck(true));

        assertEquals("not updated yet", ProtonSetup.describeUpdate(now, 0));
        assertEquals("updated just now", ProtonSetup.describeUpdate(now, now));
        assertEquals("updated 5 h ago", ProtonSetup.describeUpdate(now, now - 5 * ProtonSetup.HOUR));
        assertEquals("updated 1 day ago", ProtonSetup.describeUpdate(now, now - ProtonSetup.DAY));
        assertEquals("updated 3 days ago", ProtonSetup.describeUpdate(now, now - 3 * ProtonSetup.DAY));
    }
}
