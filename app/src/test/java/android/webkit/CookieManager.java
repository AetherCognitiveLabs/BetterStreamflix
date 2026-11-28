package android.webkit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * JVM unit-test shadow for android.webkit.CookieManager so NetworkClient's
 * CookieJar works under `testDebugUnitTest` (the real class needs WebView).
 * Keeps a trivial in-memory cookie jar keyed by URL.
 */
public final class CookieManager {
    private static final CookieManager INSTANCE = new CookieManager();
    private final Map<String, String> cookies = new ConcurrentHashMap<>();

    private CookieManager() {}

    public static CookieManager getInstance() { return INSTANCE; }

    public String getCookie(String url) { return cookies.get(url); }

    public void setCookie(String url, String value) {
        if (value == null) cookies.remove(url); else cookies.put(url, value);
    }

    public void flush() {}
}
