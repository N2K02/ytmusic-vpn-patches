package com.n2k02.ytmvpn;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A Proton account that stays signed in, by renewing the session in the way the Proton website does.
 * Only used for the server list and for registering VPN keys. Can be unit tested.
 */
final class ProtonAccount implements ProtonSetup.Api {
    /** Proton ended the session, so the user has to sign in again. */
    static final class SignedOutException extends IOException {
        SignedOutException(String message) {
            super(message);
        }
    }

    /** Sends one request. {@link ProtonSession#request} except in tests. */
    interface Transport {
        ProtonSession.Response send(ProtonSession session, String method, String path, String body,
                                    String cookies, String userAgent) throws IOException;
    }

    interface Listener {
        /** The session was renewed. The previous one does not work any more, so it has to be saved now. */
        void onRenewed(ProtonAccount account);
    }

    static final Transport HTTP = ProtonSession::request;
    private static final String FIELD = "\u001f";
    private static final String REFRESH_PATH = "auth/refresh";
    private static final String REFRESH_COOKIE = "REFRESH-";
    /** Proton does not accept the version of its website any more that the user signed in with. */
    private static final String OUTDATED = "\"Code\":5003";

    private final ProtonSession session;
    private final String userAgent;
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private final Transport transport;
    private Listener listener = account -> {
    };

    /** @param cookies The cookies of the path that renews the session, which includes all others. */
    ProtonAccount(ProtonSession session, String userAgent, String cookies, Transport transport) {
        this.session = session;
        this.userAgent = userAgent;
        this.transport = transport;
        if (cookies != null) for (String cookie : cookies.split(";")) store(cookie);
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    /** @return The account, or null if the text is not one. */
    static ProtonAccount parse(String stored, Transport transport) {
        String[] fields = stored.split(FIELD, -1);
        if (fields.length != 5 || !ProtonSession.isProton(fields[0])) return null;
        return new ProtonAccount(new ProtonSession(fields[0], fields[1], fields[2], true),
                fields[3], fields[4], transport);
    }

    String serialize() {
        return session.api + FIELD + session.uid + FIELD + session.appVersion + FIELD + userAgent + FIELD
                + cookiesFor(REFRESH_PATH);
    }

    /** @return Whether the session can be renewed, and not only used for a while. */
    boolean canStaySignedIn() {
        for (String name : cookies.keySet()) if (name.startsWith(REFRESH_COOKIE)) return true;
        return false;
    }

    /** Asks without renewing the session, for a page on which the user may not have signed in yet. */
    ProtonSession.Response requestOnce(String path, String body) throws IOException {
        return send(body == null ? "GET" : "POST", path, body);
    }

    @Override
    public ProtonSession.Response request(String path, String body) throws IOException {
        ProtonSession.Response response = requestOnce(path, body);
        if (response.code == 401) {
            renew();
            response = requestOnce(path, body);
            if (response.code == 401) throw new SignedOutException("the session is not accepted");
        }
        return response;
    }

    private void renew() throws IOException {
        ProtonSession.Response response = send("POST", REFRESH_PATH, null);
        // With other errors, such as 429 or 500, the session is still fine.
        if (response.code == 400 || response.code == 401 || response.code == 422) {
            throw new SignedOutException(response.error());
        }
        if (!response.isOk()) throw new IOException("Could not renew the session: " + response.error());
        listener.onRenewed(this);
    }

    /** Ends the session at Proton. The registered VPN keys are not affected. */
    void signOut() throws IOException {
        send("DELETE", "core/v4/auth", null);
    }

    private ProtonSession.Response send(String method, String path, String body) throws IOException {
        ProtonSession.Response response =
                transport.send(session, method, path, body, cookiesFor(path), userAgent);
        for (String cookie : response.cookies) store(cookie);
        if (response.body.replace(" ", "").contains(OUTDATED)) throw new SignedOutException(response.error());
        return response;
    }

    private void store(String cookie) {
        String[] pair = cookie.split(";", 2)[0].split("=", 2);
        String name = pair[0].trim();
        if (pair.length != 2 || name.isEmpty()) return;
        String value = pair[1].trim();
        if (value.isEmpty() || value.equals("deleted")) cookies.remove(name);
        else cookies.put(name, value);
    }

    /** Like a browser, only sends the cookie that renews the session where it belongs. */
    private String cookiesFor(String path) {
        StringBuilder text = new StringBuilder();
        for (Map.Entry<String, String> cookie : cookies.entrySet()) {
            if (cookie.getKey().startsWith(REFRESH_COOKIE) && !path.equals(REFRESH_PATH)) continue;
            if (text.length() > 0) text.append("; ");
            text.append(cookie.getKey()).append('=').append(cookie.getValue());
        }
        return text.toString();
    }
}
