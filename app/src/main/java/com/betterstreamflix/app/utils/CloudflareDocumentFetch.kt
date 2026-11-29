package com.betterstreamflix.app.utils

import android.webkit.CookieManager
import androidx.core.net.toUri
import com.betterstreamflix.app.BetterStreamflixApp
import com.betterstreamflix.app.providers.ProviderSmoke
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.concurrent.TimeUnit

/**
 * Shared Cloudflare-aware document fetcher for scraper providers.
 *
 * Tries a plain OkHttp+Jsoup fetch first. If the response looks like a
 * Cloudflare challenge (or 403/503), falls back to [WebViewResolver], which
 * renders the page in a real WebView until the challenge clears
 * (cf_clearance cookie) or usable content appears. WebView calls are
 * serialized per fetcher instance and capped at the search timeout so a
 * cancelled job cannot hold the resolver for two minutes.
 *
 * Usage:
 *   private val fetcher = CloudflareDocumentFetch(host = "movy.sx")
 *   val doc = fetcher.get("https://movy.sx/movie/123")
 */
class CloudflareDocumentFetch(
    private val host: String,
    private val userAgent: String = BROWSER_UA,
    private val extraChallengeHosts: List<String> = emptyList(),
    private val timeoutMs: Long = ProviderSmoke.SEARCH_TIMEOUT_MS + 5_000L,
    private val hasUsableContent: (String) -> Boolean = ::defaultUsableContent,
) {

    companion object {
        const val BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun defaultUsableContent(html: String): Boolean =
            html.contains("class=\"", ignoreCase = true) &&
                html.length > 20_000
    }

    private val mutex = Mutex()

    @Volatile
    private var resolver: WebViewResolver? = null

    private val cookieJar = WebViewCookieJar

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .cookieJar(cookieJar)
        .build()

    private fun getResolver(): WebViewResolver {
        resolver?.let { return it }
        val app = runCatching { BetterStreamflixApp.instance }.getOrNull()
            ?: throw Exception("Cloudflare WebView bypass unavailable: no Application context (JVM test)")
        return WebViewResolver(app).also { resolver = it }
    }

    fun requiresClearance(html: String): Boolean {
        if (hasUsableContent(html)) return false
        return html.contains("Just a moment", ignoreCase = true) ||
            html.contains("cf-browser-verification", ignoreCase = true) ||
            html.contains("Checking your browser", ignoreCase = true) ||
            html.contains("cf-mitigated", ignoreCase = true) ||
            html.contains("/cdn-cgi/challenge", ignoreCase = true) ||
            html.contains("challenge-platform", ignoreCase = true) ||
            html.contains("Überprüfung Ihrer Menschlichkeit", ignoreCase = true) ||
            html.contains("Verify you are human", ignoreCase = true)
    }

    private fun isProviderUrl(url: String): Boolean {
        val u = runCatching { url.toUri().host.orEmpty().lowercase() }
            .getOrDefault("")
        val h = host.lowercase().removePrefix("www.")
        return u == h || u.endsWith(".$h")
    }

    private fun isChallengeUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("/cdn-cgi/") ||
            u.contains("challenges.cloudflare.com") ||
            u.contains("turnstile") ||
            u.contains("r2.dev") ||
            extraChallengeHosts.any { u.contains(it.lowercase()) }
    }

    private suspend fun okhttpDoc(url: String): Document = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept-Language", "en-US,en;q=0.9")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw CloudflareHttpException(response.code, body)
            }
            Jsoup.parse(body, url)
        }
    }

    class CloudflareHttpException(val code: Int, val body: String) :
        Exception("HTTP $code")

    /**
     * Fetch [url] as a Jsoup [Document], solving a Cloudflare challenge via
     * WebView when necessary. Throws when even the bypass produced no
     * usable page.
     */
    suspend fun get(url: String): Document {
        try {
            val doc = okhttpDoc(url)
            if (isProviderUrl(url) && requiresClearance(doc.outerHtml())) {
                throw CloudflareHttpException(403, "cf challenge html")
            }
            return doc
        } catch (e: Exception) {
            if (!isProviderUrl(url)) throw e
            val needsWebView = when (e) {
                is CloudflareHttpException ->
                    e.code == 403 || e.code == 503 || requiresClearance(e.body)
                else -> requiresClearance(e.message.orEmpty())
            }
            if (!needsWebView) throw e

            val result = withTimeoutOrNull(timeoutMs) {
                mutex.withLock {
                    getResolver().getResult(
                        url = url,
                        headers = mapOf(
                            "User-Agent" to userAgent,
                            "Accept-Language" to "en-US,en;q=0.9",
                        ),
                        completion = { _, htmlText, cookies ->
                            val cleared = cookies.contains("cf_clearance=", ignoreCase = true)
                            (!requiresClearance(htmlText) && hasUsableContent(htmlText)) || cleared
                        },
                        shouldAllowNavigation = { targetUrl, _ ->
                            isProviderUrl(targetUrl) || isChallengeUrl(targetUrl)
                        },
                        timeoutMs = timeoutMs,
                    )
                }
            } ?: throw Exception("Cloudflare WebView bypass timed out for $url")

            flushCookies()

            // Cookies are synced: retry plain OkHttp once — a cf_clearance
            // lets OkHttp through without the WebView.
            runCatching {
                val retried = okhttpDoc(url)
                if (!requiresClearance(retried.outerHtml()) || hasUsableContent(retried.outerHtml())) {
                    return retried
                }
            }

            val parsed = Jsoup.parse(result.html, result.finalUrl ?: url)
            if (requiresClearance(parsed.outerHtml()) && !hasUsableContent(parsed.outerHtml())) {
                throw Exception("Cloudflare challenge is still active for $url")
            }
            return parsed
        }
    }

    /** CookieManager.flush() must run on a thread with a Looper. */
    private fun flushCookies() {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            runCatching { manager.flush() }
        } else {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { manager.flush() }
            }
        }
    }
}

/**
 * Bridges Android WebView cookies (incl. cf_clearance) into OkHttp so requests
 * after a WebView bypass pass Cloudflare without rendering again, and stores
 * response cookies back for the WebView to pick up. Providers can attach this
 * to their own clients so API/XHR calls share the cleared session.
 */
object WebViewCookieJar : CookieJar {
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull()
            ?: return emptyList()
        val header = manager.getCookie(url.toString()) ?: return emptyList()
        return header.split(';').mapNotNull { part ->
            val pair = part.trim().split('=', limit = 2)
            if (pair.size != 2 || pair[0].isBlank()) return@mapNotNull null
            Cookie.Builder()
                .name(pair[0].trim())
                .value(pair[1].trim())
                .domain(url.host)
                .build()
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        cookies.forEach { cookie ->
            runCatching { manager.setCookie(url.toString(), "${cookie.name}=${cookie.value}") }
        }
    }
}
