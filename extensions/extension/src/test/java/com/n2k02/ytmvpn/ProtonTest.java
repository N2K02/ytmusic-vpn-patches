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
    private static final String PLANS = "Proton A\u001f{a}\u001fconfig a\u001eProton B\u001f{b}\u001fconfig b\u001e";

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
                    .request(path, body, "AUTH-uid=secret", "agent");
            code[0] = response.code;
            thread.join();
            return seen + "|" + response.body;
        }
    }

    @Test
    public void sendsTheSession() throws Exception {
        int[] code = new int[1];
        String seen = serve("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok", "vpn/v1/certificate", "{\"a\":1}", code);
        assertEquals(200, code[0]);
        for (String part : new String[]{"POST /api/vpn/v1/certificate HTTP/1.1", "x-pm-uid: uid",
                "x-pm-appversion: web@1", "Cookie: AUTH-uid=secret", "User-Agent: agent", "{\"a\":1}|ok"}) {
            assertTrue(part + " in " + seen, seen.contains(part));
        }
    }

    @Test
    public void doesNotFollowRedirects() throws Exception {
        int[] code = new int[1];
        serve("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:1/\r\nContent-Length: 0\r\n\r\n", "vpn/v2", null, code);
        assertEquals(302, code[0]);
    }

    private static List<VpnList.Vpn> run(List<String> requests, int account, int firstKey, int secondKey, String plans)
            throws Exception {
        return ProtonSetup.run((path, body) -> {
            requests.add(path + (body == null ? "" : body));
            int code = path.equals("vpn/v2") ? account : "{a}".equals(body) ? firstKey
                    : "{b}".equals(body) ? secondKey : 200;
            return new ProtonSession.Response(code, "{\"Error\":\"refused\"}");
        }, (a, l) -> plans);
    }

    @Test
    public void setsUpEveryServer() throws Exception {
        List<String> requests = new ArrayList<>();
        List<VpnList.Vpn> vpns = run(requests, 200, 200, 200, PLANS);
        assertEquals(2, vpns.size());
        assertEquals("Proton A", vpns.get(0).name);
        assertEquals("config a", vpns.get(0).config);
        assertEquals("[vpn/v2, vpn/v1/logicals?WithIpV6=1, vpn/v1/certificate{a}, vpn/v1/certificate{b}]",
                requests.toString());
    }

    @Test
    public void waitsForTheSignIn() throws Exception {
        List<String> requests = new ArrayList<>();
        assertNull(run(requests, 401, 200, 200, PLANS));
        assertNull(run(requests, 403, 200, 200, PLANS));
        assertEquals("[vpn/v2, vpn/v2]", requests.toString());
    }

    @Test
    public void keepsWhatWorked() throws Exception {
        assertEquals(1, run(new ArrayList<>(), 200, 200, 422, PLANS).size());
    }

    @Test
    public void tellsWhyItFailed() throws Exception {
        List<String> requests = new ArrayList<>();
        for (Object[] failure : new Object[][]{{500, 200, PLANS, "refused"}, {200, 422, PLANS, "refused"},
                {200, 200, "error: no server", "no server"}, {200, 200, "", "no server is available for this account"}}) {
            try {
                run(requests, (int) failure[0], (int) failure[1], 200, (String) failure[2]);
                fail();
            } catch (ProtonSetup.SetupException ex) {
                assertEquals(failure[3], ex.getMessage());
            }
        }
        // The second key is not requested after the first one was refused.
        assertFalse(requests.toString().contains("{b}"));
    }
}
