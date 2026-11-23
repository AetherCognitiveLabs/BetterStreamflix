package com.betterstreamflix.app.providers

import androidx.core.net.toUri
import androidx.core.view.isEmpty
import androidx.core.view.isNotEmpty
import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.extractors.Extractor
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.Season
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Generic provider for Cloudflare/anti-bot protected streaming sites whose
 * markup cannot be probed statically: every document goes through
 * [CloudflareDocumentFetch], i.e. OkHttp+Jsoup first and a fully rendered
 * WebView page (incl. JS redirects, challenge cookies, human-beacon scripts)
 * as fallback. Item/detail/stream discovery is intentionally broad — card
 * selectors, embed iframes and data-* embed attributes across the common
 * WP/DLE/custom layouts — because each target's markup differs.
 *
 * Instances are registered for sites verified reachable-but-challenged;
 * parser heuristics degrade gracefully (empty lists) rather than crashing.
 */
open class CfGenericProvider(
    override val name: String,
    override val language: String,
    override val baseUrl: String,
    private val host: String,
    override val logo: String = "$baseUrl/favicon.ico",
    private val seriesUrlHints: List<String> = listOf("/series/", "/serie/", "/tv/", "/show/", "/episode/"),
    private val extraNavHosts: List<String> = emptyList(),
) : Provider {

    private val fetcher = CloudflareDocumentFetch(
        host = host,
        extraChallengeHosts = extraNavHosts,
    )

    private suspend fun doc(url: String): Document = fetcher.get(url)

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun hostOf(url: String): String =
        runCatching { url.toUri().host.orEmpty().lowercase() }
            .getOrDefault("")

    private fun isInternal(url: String): Boolean {
        val h = hostOf(url).removePrefix("www.")
        val base = host.removePrefix("www.")
        return h == base || h.endsWith(".$base")
    }

    private fun isAsset(url: String): Boolean =
        url.contains(".css") || url.contains(".js") ||
            url.matches(Regex(""".*\.(png|jpe?g|webp|gif|svg|ico|woff2?|mp4)(\?.*)?$""", RegexOption.IGNORE_CASE))

    // ---- catalog -------------------------------------------------------

    private val cardSelectors =
        ".entry-box, .TPost, .Small--Box, .poster, article, .item, .post, " +
            ".movie-item, .serie-item, .card, .ml-item, .film-item, " +
            "div[class*=movie], div[class*=serie], li[class*=item]"

    private fun isDetailHref(href: String): Boolean {
        if (!href.startsWith("http") || !isInternal(href) || isAsset(href)) return false
        val path = runCatching { href.toUri().path.orEmpty() }.getOrDefault("")
        if (path.isBlank() || path == "/" || path.count { it == '/' } < 2) return false
        return !path.contains("/category") && !path.contains("/genre") &&
            !path.contains("/page/") && !path.contains("/tag") &&
            !path.contains("/search") && !path.contains("/login") &&
            !path.contains("/register") && !path.contains("/cdn-cgi")
    }

    private fun titleOf(a: Element, href: String): String? =
        a.attr("title").takeIf { it.isNotBlank() }
            ?: a.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: a.parent()?.selectFirst("h1,h2,h3,.title,.name")?.text()?.takeIf { it.isNotBlank() }
            ?: a.text().takeIf { it.isNotBlank() && it.length < 150 }
            ?: runCatching { href.toUri().lastPathSegment }
                .getOrNull()?.replace('-', ' ')?.takeIf { it.isNotBlank() }

    private fun posterOf(a: Element): String? {
        val scopes = listOfNotNull(a, a.parent(), a.parent()?.parent())
        for (scope in scopes) {
            val img = scope.selectFirst("img[data-src], img[data-lazy-src], img[src]")
            val src = (img?.attr("data-src") ?: img?.attr("data-lazy-src") ?: img?.attr("src"))
                ?.takeIf { it.isNotBlank() && !it.contains("placeholder") && !it.contains("data:") }
            if (src != null) return absolute(src)
        }
        return null
    }

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        val seen = mutableSetOf<String>()
        doc.select("$cardSelectors a[href], a[href]").forEach { a ->
            val href = a.attr("abs:href")
            if (!isDetailHref(href) || !seen.add(href)) return@forEach
            val title = titleOf(a, href) ?: return@forEach
            val poster = posterOf(a)
            if (seriesUrlHints.any { href.contains(it, ignoreCase = true) }) {
                out.add(TvShow(id = href, title = title, poster = poster, banner = poster))
            } else {
                out.add(Movie(id = href, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(doc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val items = itemsAt("/")
        return if (items.isEmpty()) emptyList()
        else listOf(Category(name = "Latest", list = items))
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        for (url in listOf(
            "$baseUrl/?s=$q",
            "$baseUrl/search?q=$q",
            "$baseUrl/search/$q",
            "$baseUrl/?q=$q",
        )) {
            val items = runCatching { parseItems(doc(url)) }.getOrDefault(emptyList())
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/?page=$page").filterIsInstance<TvShow>()

    private fun metaOf(d: Document, vararg selectors: String): String? {
        for (sel in selectors) {
            val el = d.selectFirst(sel) ?: continue
            val v = el.attr("content").ifBlank { el.text() }
            if (v.isNotBlank()) return v
        }
        return null
    }

    override suspend fun getMovie(id: String): Movie {
        val d = doc(id)
        val title = metaOf(d, "h1", "meta[property='og:title']", "title")
            ?.substringBefore(" - ")?.substringBefore(" | ")?.trim().orEmpty()
        val poster = metaOf(d, "meta[property='og:image']", ".poster img", "img.cover")
            ?.let(::absolute)
        val overview = metaOf(d, "meta[name=description]", ".description", ".story", ".synopsis")
        return Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val d = doc(id)
        val title = metaOf(d, "h1", "meta[property='og:title']", "title")
            ?.substringBefore(" - ")?.substringBefore(" | ")?.trim().orEmpty()
        val poster = metaOf(d, "meta[property='og:image']", ".poster img")
            ?.let(::absolute)
        // Episode links share the show's URL prefix on most layouts.
        val episodes = d.select("a[href]")
            .mapNotNull { a ->
                val href = a.attr("abs:href")
                if (!isInternal(href) || isAsset(href)) return@mapNotNull null
                if (!href.contains("episode", ignoreCase = true) &&
                    !Regex("""/\d+x\d+|episode[-/]?\d+|ep[-_]?\d+""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(href)
                ) return@mapNotNull null
                val num = Regex("""(\d+)x(\d+)|ep(?:isode)?[-_/]?(\d+)""", RegexOption.IGNORE_CASE)
                    .find(href)
                Episode(
                    id = href,
                    title = a.attr("title").ifBlank { a.text() }.takeIf { it.isNotBlank() },
                    number = num?.groupValues?.lastOrNull { it.isNotBlank() }?.toIntOrNull() ?: 0,
                )
            }
            .distinctBy { it.id }
            .sortedBy { it.number }
        val eps = if (episodes.isEmpty()) {
            listOf(Episode(id = id, title = title, number = 1, poster = poster))
        } else episodes
        val season = Season(id = "$id|s1", number = 1, episodes = eps)
        val show = TvShow(
            id = id,
            title = title,
            overview = metaOf(d, "meta[name=description]", ".description", ".story"),
            poster = poster,
            banner = poster,
            seasons = listOf(season),
        )
        season.tvShow = show
        eps.forEach { it.tvShow = show; it.season = season }
        return show
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("|s")
        return getTvShow(showId).seasons.firstOrNull { it.id == seasonId }?.episodes
            ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val items = itemsAt("${id.substringAfter(baseUrl).trimEnd('/')}?page=$page")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    // ---- streams --------------------------------------------------------

    /** External embed candidates from a rendered page. */
    private fun embedsOf(doc: Document): List<String> {
        val out = LinkedHashSet<String>()
        doc.select("iframe[src]").forEach { f ->
            val src = f.attr("src")
            if (src.startsWith("http") && !isInternal(src) && !isAsset(src) &&
                !src.contains("youtube") && !src.contains("google") &&
                !src.contains("facebook") && !src.contains("twitter") &&
                !src.contains("/cdn-cgi/")
            ) out.add(src)
        }
        doc.select("[data-url],[data-src],[data-embed],[data-link],[data-href]").forEach { el ->
            listOf("data-url", "data-src", "data-embed", "data-link", "data-href").forEach { attr ->
                val v = el.attr(attr)
                if (v.startsWith("http") && !isInternal(v) && !isAsset(v) &&
                    !v.contains("youtube") && !v.contains("google") &&
                    !v.contains("facebook")
                ) out.add(v)
            }
        }
        // Hoster redirect links are collected raw and resolved lazily in
        // getVideo where a suspend context is available.
        doc.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            if (href.contains("/out/") || href.contains("/redirect") ||
                href.contains("/go/") || href.contains("/link/")
            ) out.add(href)
        }
        return out.toList()
    }

    private fun isRedirectUrl(url: String): Boolean =
        url.contains("/out/") || url.contains("/redirect") ||
            url.contains("/go/") || url.contains("/link/")

    private suspend fun resolveRedirect(url: String): String? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val client = okhttp3.OkHttpClient.Builder()
                    .followRedirects(false)
                    .cookieJar(com.betterstreamflix.app.utils.WebViewCookieJar)
                    .build()
                client.newCall(
                    okhttp3.Request.Builder().url(url)
                        .header("User-Agent", CloudflareDocumentFetch.BROWSER_UA)
                        .header("Referer", baseUrl)
                        .build()
                ).execute().use { r ->
                    r.header("Location")?.takeIf { it.startsWith("http") }
                }
            }.getOrNull()
        }

    private fun watchUrlsOf(id: String, d: Document): List<String> {
        val out = LinkedHashSet<String>()
        if (id.contains("/watch", ignoreCase = true)) out.add(id)
        d.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            if (isInternal(href) &&
                (href.contains("/watch", ignoreCase = true) ||
                    href.contains("/play", ignoreCase = true) ||
                    href.contains("/stream", ignoreCase = true))
            ) out.add(href)
        }
        out.add(id)
        return out.toList()
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val detail = runCatching { doc(id) }.getOrNull()
        val embeds = LinkedHashSet<String>()
        if (detail != null) embeds.addAll(embedsOf(detail))
        if (embeds.isEmpty() && detail != null) {
            for (wu in watchUrlsOf(id, detail).take(3)) {
                if (wu == id) continue
                runCatching { doc(wu) }.getOrNull()?.let { embeds.addAll(embedsOf(it)) }
                if (embeds.isNotEmpty()) break
            }
        }
        return embeds.mapIndexed { i, embed ->
            Video.Server(id = embed, name = "$name ${i + 1}", src = embed)
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        var src = server.src.ifBlank { server.id }
        if (isRedirectUrl(src)) {
            src = resolveRedirect(src) ?: src
        }
        return Extractor.extract(src, server)
    }
}
