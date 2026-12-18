package moe.xldw.mibrowserredirector;

import java.net.IDN;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

final class UrlExtractor {
    private static final int MAX_NESTING = 4;
    private static final Pattern URI_DELIMITERS = Pattern.compile("[:/?#&=]");
    private static final Set<String> URL_KEYS = new HashSet<>(Arrays.asList(
            "url", "u", "uri", "link", "target", "targeturl", "redirect", "redirect_url", "q"
    ));

    private UrlExtractor() {
    }

    static String extract(String dataString) {
        return extract(dataString, 0);
    }

    private static String extract(String candidate, int depth) {
        if (candidate == null || depth > MAX_NESTING) return null;
        String value = candidate.trim();
        if (value.isEmpty() || value.length() > 16_384) return null;

        String decoded = decodeWholeUri(value);
        if (!decoded.equals(value)) return extract(decoded, depth + 1);

        URI wrapper;
        try {
            wrapper = URI.create(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }

        String scheme = wrapper.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            return extractHost(wrapper) == null ? null : value;
        }

        String rawQuery = wrapper.getRawQuery();
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int equals = pair.indexOf('=');
                String rawKey = equals >= 0 ? pair.substring(0, equals) : pair;
                String rawValue = equals >= 0 ? pair.substring(equals + 1) : "";
                String key = decode(rawKey).toLowerCase(Locale.ROOT);
                if (!URL_KEYS.contains(key)) continue;
                String nested = extract(decodeWholeUri(rawValue), depth + 1);
                if (nested != null) return nested;
            }
        }

        return null;
    }

    private static String extractHost(URI uri) {
        try {
            String authority = uri.getRawAuthority();
            if (authority == null || authority.isEmpty()) return null;

            int userInfoEnd = authority.lastIndexOf('@');
            String rawHost = authority.substring(userInfoEnd + 1);
            // Validate the explicit port for both URI hosts and the IDN fallback.
            // Colons inside an IPv6 literal belong to the host.
            int portSeparator = rawHost.lastIndexOf(':');
            if (portSeparator > rawHost.lastIndexOf(']')) {
                String port = rawHost.substring(portSeparator + 1);
                if (port.isEmpty() || !port.chars().allMatch(c -> c >= '0' && c <= '9')) return null;
                int number = Integer.parseInt(port);
                if (number < 1 || number > 65_535) return null;
                rawHost = rawHost.substring(0, portSeparator);
            }

            String host = uri.getHost();
            if (host != null && !host.trim().isEmpty()) return host;
            if (rawHost.isEmpty() || rawHost.charAt(0) == '[') return null;
            String asciiHost = IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES);
            if (asciiHost.isEmpty() || asciiHost.length() > 253) return null;
            return rawHost;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String decodeWholeUri(String value) {
        // Once delimiters are visible, decoding the whole URI could turn
        // keyword=abc%26url%3D... into a new query parameter.
        return value.indexOf('%') >= 0 && !URI_DELIMITERS.matcher(value).find()
                ? decode(value) : value;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8.name());
        } catch (Exception ignored) {
            return value;
        }
    }

    static String displayHost(String url) {
        try {
            URI uri = URI.create(url);
            String host = extractHost(uri);
            return host == null ? "未知站点" : host;
        } catch (IllegalArgumentException ignored) {
            return "未知站点";
        }
    }
}
