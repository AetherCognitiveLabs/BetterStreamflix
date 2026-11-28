package android.net;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JVM shadow of android.net.Uri for unit tests. Implements only the
 * accessors providers actually use (host/path/segments/query). Not a full
 * Android Uri — hierarchical parsing via java.net.URI.
 */
public class Uri {

    private final String uriString;
    private final URI parsed;

    private Uri(String uriString) {
        this.uriString = uriString == null ? "" : uriString;
        URI p = null;
        try {
            // java.net.URI chokes on underscores/spaces; fall back to lenient parse.
            p = new URI(this.uriString);
        } catch (Exception ignored) {
            try {
                p = URI.create(this.uriString.replace(" ", "%20"));
            } catch (Exception ignored2) {
                p = null;
            }
        }
        this.parsed = p;
    }

    public static Uri parse(String uriString) {
        return new Uri(uriString);
    }

    /** android.net.Uri.encode — percent-encode keeping URI-safe chars. */
    public static String encode(String s) {
        return encode(s, null);
    }

    public static String encode(String s, String allow) {
        if (s == null) return null;
        StringBuilder out = new StringBuilder();
        for (char c : s.toCharArray()) {
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.'
                    || c == '~' || c == '!' || c == '*' || c == '\'' || c == '('
                    || c == ')' || (allow != null && allow.indexOf(c) >= 0);
            if (safe) {
                out.append(c);
            } else {
                byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) out.append('%').append(String.format("%02X", b));
            }
        }
        return out.toString();
    }

    public static Uri fromParts(String scheme, String ssp, String fragment) {
        return new Uri(scheme + ":" + ssp + (fragment != null ? "#" + fragment : ""));
    }

    public String toString() {
        return uriString;
    }

    public String getScheme() {
        return parsed != null ? parsed.getScheme() : null;
    }

    public String getHost() {
        if (parsed == null) return null;
        String host = parsed.getHost();
        if (host == null) {
            // URI.getHost() is strict; extract authority manually.
            String auth = parsed.getAuthority();
            if (auth == null) return null;
            int at = auth.lastIndexOf('@');
            String hp = at >= 0 ? auth.substring(at + 1) : auth;
            int colon = hp.indexOf(':');
            host = colon >= 0 ? hp.substring(0, colon) : hp;
        }
        return host;
    }

    public int getPort() {
        return parsed != null ? parsed.getPort() : -1;
    }

    public String getPath() {
        return parsed != null ? parsed.getPath() : null;
    }

    public List<String> getPathSegments() {
        String path = getPath();
        if (path == null || path.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String seg : path.split("/")) {
            if (!seg.isEmpty()) out.add(seg);
        }
        return out;
    }

    public String getLastPathSegment() {
        List<String> segs = getPathSegments();
        return segs.isEmpty() ? null : segs.get(segs.size() - 1);
    }

    private Map<String, String> queryMap() {
        Map<String, String> map = new LinkedHashMap<>();
        String raw = parsed != null ? parsed.getRawQuery() : null;
        if (raw == null) {
            int q = uriString.indexOf('?');
            int h = uriString.indexOf('#');
            if (q >= 0) raw = uriString.substring(q + 1, h >= 0 ? h : uriString.length());
        }
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                map.put(URLDecoder.decode(k, StandardCharsets.UTF_8.name()),
                        URLDecoder.decode(v, StandardCharsets.UTF_8.name()));
            } catch (Exception e) {
                map.put(k, v);
            }
        }
        return map;
    }

    public String getQueryParameter(String key) {
        return queryMap().get(key);
    }

    public boolean isHierarchical() {
        return parsed != null;
    }
}
