package com.n2k02.ytmvpn;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Explains the connection in plain words. Has no Android code, so that it can be unit tested. */
final class VpnDetails {
    /** Proton names a server after the country it is in, such as "NL-FREE#235", "US-CA#12" or "CH#5". */
    private static final Pattern PROTON_SERVER = Pattern.compile("^Proton ([A-Z]{2})(?:-[A-Z0-9]+)*#\\d+$");

    private VpnDetails() {
    }

    static boolean isProton(String name) {
        return PROTON_SERVER.matcher(name).matches();
    }

    /** @return The country of a Proton server, or null if the name does not tell. */
    static String country(String name) {
        Matcher matcher = PROTON_SERVER.matcher(name);
        return matcher.matches() ? countryOfCode(matcher.group(1)) : null;
    }

    static String countryOfCode(String code) {
        if ("UK".equals(code)) code = "GB";
        String country = new Locale("", code).getDisplayCountry(Locale.ENGLISH);
        // Codes that do not exist are given back as they are, or named as unknown.
        return country.isEmpty() || country.equals(code) || country.startsWith("Unknown") ? null : country;
    }

    /** @return The flag of a Proton server as an emoji, or null if the country is not known. */
    static String flag(String name) {
        if (country(name) == null) return null;
        return flagOfCode(name.substring("Proton ".length(), "Proton ".length() + 2));
    }

    static String flagOfCode(String code) {
        if ("UK".equals(code)) code = "GB";
        StringBuilder flag = new StringBuilder();
        for (char letter : code.toCharArray()) flag.appendCodePoint(0x1F1E6 + letter - 'A');
        return flag.toString();
    }

    /**
     * @param details What {@link NativeTunnel#details} returned.
     * @param name    The VPN in use, or null.
     * @param ping    Milliseconds, {@link VpnList#NOT_TESTED} or {@link VpnList#FAILED}.
     * @return Labels and values in the order to show them, or nothing without a connection.
     */
    static Map<String, String> parse(String details, String name, int ping) {
        Map<String, String> rows = new LinkedHashMap<>();
        if (details == null || details.isEmpty()) return rows;
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : details.split("\n")) {
            int at = line.indexOf('=');
            if (at > 0) values.put(line.substring(0, at), line.substring(at + 1));
        }

        if (name != null) rows.put("Server", name);
        String server = values.get("server");
        if (server != null && !server.isEmpty()) rows.put("Server address", withoutPort(server));
        rows.put("Connected for", duration(number(values, "since")));
        if (ping > 0) rows.put("Response time", ping + " ms (" + rate(ping) + ")");
        rows.put("Downloaded", size(number(values, "received")));
        rows.put("Uploaded", size(number(values, "sent")));
        if (values.containsKey("handshake")) {
            rows.put("Security keys renewed", duration(number(values, "handshake")) + " ago");
        }
        rows.put("Encryption", "WireGuard (ChaCha20)");
        return rows;
    }

    /**
     * Compares what websites see with and without the VPN.
     *
     * @param vpn    What {@link NativeTunnel#address} returned.
     * @param direct The address and country without the VPN, or null if it could not be checked.
     */
    static String explainAddress(String vpn, String direct) {
        if (vpn == null || vpn.startsWith("error: ")) {
            return "The check failed: " + (vpn == null ? "no answer" : vpn.substring("error: ".length())) + ".";
        }
        String seen = "Websites see " + addressPlace(vpn) + ".";
        if (direct == null) return seen + "\n\nYour real address could not be checked, so they were not compared.";
        if (vpn.split(" ")[0].equals(direct.split(" ")[0])) {
            return "Not hidden. " + seen + "\n\nThis is also your address without this VPN.";
        }
        return "Your address is hidden.\n\n" + seen + "\n\nWithout the VPN they would see " + addressPlace(direct) + ".";
    }

    /** @return The country of a Proton server, or the name of another VPN. */
    static String place(String name) {
        String country = country(name);
        return country == null ? name : country;
    }

    private static String addressPlace(String address) {
        String[] parts = address.split(" ");
        String country = parts.length > 1 ? countryOfCode(parts[1]) : null;
        return parts[0] + (country == null ? "" : " in " + country);
    }

    /** Reads the answer of the address check. @return The address and country, or null. */
    static String parseTrace(String body) {
        String ip = null;
        String country = "";
        for (String line : body.split("\n")) {
            if (line.startsWith("ip=")) ip = line.substring(3).trim();
            if (line.startsWith("loc=")) country = line.substring(4).trim();
        }
        return ip == null || ip.isEmpty() ? null : (ip + " " + country).trim();
    }

    /** Music is buffered, so even slow answers only delay the start of a song. */
    static String rate(int ping) {
        return ping < 150 ? "fast" : ping < 400 ? "good" : "slow";
    }

    static String duration(long seconds) {
        if (seconds < 60) return seconds + " s";
        if (seconds < 3600) return seconds / 60 + " min";
        if (seconds < 86400) return seconds / 3600 + " h " + seconds % 3600 / 60 + " min";
        return seconds / 86400 + " d " + seconds % 86400 / 3600 + " h";
    }

    static String size(long bytes) {
        if (bytes < 1000) return bytes + " B";
        if (bytes < 1_000_000) return bytes / 1000 + " KB";
        if (bytes < 1_000_000_000) return String.format(Locale.ENGLISH, "%.1f MB", bytes / 1e6);
        return String.format(Locale.ENGLISH, "%.2f GB", bytes / 1e9);
    }

    private static String withoutPort(String server) {
        return server.replaceFirst(":\\d+$", "").replaceAll("[\\[\\]]", "");
    }

    private static long number(Map<String, String> values, String key) {
        try {
            String value = values.get(key);
            return value == null ? 0 : Math.max(0, Long.parseLong(value));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
