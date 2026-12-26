package com.n2k02.ytmvpn;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The session of the Proton page that the user signed in on. It is only used for the requests which
 * that page makes to create WireGuard configurations. The password is never seen here.
 * Has no Android code, so that it can be unit tested.
 */
final class ProtonSession {
    static final String LOGIN_URL = "https://account.protonvpn.com/downloads";

    private static final String UID = "x-pm-uid";
    private static final String APP_VERSION = "x-pm-appversion";
    private static final int MAX_BYTES = 48 * 1024 * 1024; // The server list is several megabytes.
    private static final int TIMEOUT_MILLISECONDS = 30_000;
    private static final Pattern ERROR = Pattern.compile("\"Error\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    static final class Response {
        final int code;
        final String body;
        /** The Set-Cookie headers. */
        final List<String> cookies;

        Response(int code, String body) {
            this(code, body, Collections.emptyList());
        }

        Response(int code, String body, List<String> cookies) {
            this.code = code;
            this.body = body;
            this.cookies = cookies;
        }

        boolean isOk() {
            return code >= 200 && code < 300;
        }

        /** The reason that Proton gives, or the status code. */
        String error() {
            Matcher matcher = ERROR.matcher(body);
            if (!matcher.find()) return "error " + code;
            return matcher.group(1).replaceAll("\\\\(.)", "$1");
        }
    }

    /** Address of the API, which ends with a slash. */
    final String api;
    final String uid;
    final String appVersion;
    /** Whether the page asked for something that it mostly needs after signing in. */
    final boolean mayBeSignedIn;

    ProtonSession(String api, String uid, String appVersion, boolean mayBeSignedIn) {
        this.api = api;
        this.uid = uid;
        this.appVersion = appVersion;
        this.mayBeSignedIn = mayBeSignedIn;
    }

    /** @return The session a request of the page belongs to, or null if it is not one to the Proton API. */
    static ProtonSession from(String url, Map<String, String> headers) {
        if (!isProton(url)) return null;
        String path = URI.create(url).getPath();
        String uid = null;
        String appVersion = null;
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (UID.equalsIgnoreCase(header.getKey())) uid = header.getValue();
            if (APP_VERSION.equalsIgnoreCase(header.getKey())) appVersion = header.getValue();
        }
        if (path == null || !path.startsWith("/api/") || isEmpty(uid) || isEmpty(appVersion)) return null;
        return new ProtonSession("https://" + URI.create(url).getHost() + "/api/", uid, appVersion,
                path.contains("/vpn/") || path.endsWith("/users"));
    }

    /** Only https pages of Proton itself, as the sign-in page must not lead anywhere else. */
    static boolean isProton(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            return "https".equals(uri.getScheme()) && host != null && uri.getUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && (host.equals("proton.me") || host.endsWith(".proton.me")
                    || host.equals("protonvpn.com") || host.endsWith(".protonvpn.com"));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** @param body The JSON to send, or null for none. */
    Response request(String method, String path, String body, String cookies, String userAgent) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(api + path).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MILLISECONDS);
            connection.setReadTimeout(TIMEOUT_MILLISECONDS);
            // The session must not follow a redirect to another site.
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "application/vnd.protonmail.v1+json");
            connection.setRequestProperty(UID, uid);
            connection.setRequestProperty(APP_VERSION, appVersion);
            if (!isEmpty(cookies)) connection.setRequestProperty("Cookie", cookies);
            if (!isEmpty(userAgent)) connection.setRequestProperty("User-Agent", userAgent);
            connection.setRequestMethod(method);
            if ("POST".equals(method)) {
                if (body == null) body = "";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                if (!body.isEmpty()) connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(bytes.length);
                connection.getOutputStream().write(bytes);
            }
            int code = connection.getResponseCode();
            List<String> received = new ArrayList<>();
            for (Map.Entry<String, List<String>> header : connection.getHeaderFields().entrySet()) {
                if ("Set-Cookie".equalsIgnoreCase(header.getKey())) received.addAll(header.getValue());
            }
            return new Response(code,
                    read(code < 400 ? connection.getInputStream() : connection.getErrorStream()), received);
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[16 * 1024];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
                if (out.size() > MAX_BYTES) throw new IOException("Response too large");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static boolean isEmpty(String text) {
        return text == null || text.isEmpty();
    }
}
