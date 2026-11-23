package com.betterstreamflix.app.providers

import androidx.core.net.toUri
import androidx.core.view.isEmpty
import androidx.core.view.isNotEmpty
import com.betterstreamflix.app.BetterStreamflixApp
import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.Season
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import com.betterstreamflix.app.utils.WebViewResolver
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Flixium (flixium.top) — French Next.js streaming site. Catalog and detail
 * pages are server-rendered (RSC streaming payload) with /movie/{tmdbId} and
 * /series/{id} routes. Playback sits behind a Cloudflare Turnstile on
 * /movie/{id}/watch: after verification the page fetches
 * /api/blinkflux-cached/movie/{id} (proxy to the upstream blink-n3 backend)
 * and injects a playable mp4/hls URL into the DOM. Streams are resolved by
 * driving the real watch page in WebView until a playable URL appears —
 * the interactive challenge UI lets the user complete Turnstile on both
 * mobile and TV.
 */
object FlixiumProvider : Provider {

    override val name = "Flixium"
    override val language = "fr"
    override val logo = "https://flixium.top/icon.ico"
    override val baseUrl = "https://flixium.top"

    private val UA = CloudflareDocumentFetch.BROWSER_UA
    private val fetcher = CloudflareDocumentFetch(host = "flixium.top")

    @Volatile
    @android.annotation.SuppressLint("StaticFieldLeak")
    private var resolver: WebViewResolver? = null

    private fun getResolver(): WebViewResolver =
        resolver ?: WebViewResolver(BetterStreamflixApp.instance).also { resolver = it }

    private suspend fun doc(url: String): Document = fetcher.get(url)

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun parseItems(d: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        val seen = mutableSetOf<String>()
        d.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            val kind = when {
                href.contains("/movie/") -> "movie"
                href.contains("/series/") || href.contains("/tv/") -> "series"
                else -> return@forEach
            }
            if (!seen.add(href)) return@forEach
            val img = a.selectFirst("img[src], img[data-src]")
            val poster = (img?.attr("src") ?: img?.attr("data-src"))
                ?.takeIf { it.isNotBlank() }?.let(::absolute)
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text().takeIf { it.isNotBlank() && it.length < 120 }
                ?: return@forEach
            if (kind == "movie") {
                out.add(Movie(id = href, title = title, poster = poster, banner = poster))
            } else {
                out.add(TvShow(id = href, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(doc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val items = itemsAt("/")
        return if (items.isEmpty()) emptyList()
        else listOf(Category(name = "Trending", list = items))
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/search?q=${URLEncoder.encode(query, "UTF-8")}"
        return parseItems(doc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/movies?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/series?page=$page").filterIsInstance<TvShow>()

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
        val poster = metaOf(d, "meta[property='og:image']")?.let(::absolute)
        val overview = metaOf(d, "meta[name=description]", "meta[property='og:description']")
        val year = metaOf(d, "[class*=year]", ".release-date")
            ?.let { Regex("""\d{4}""").find(it)?.value }
        return Movie(id = id, title = title, released = year, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val d = doc(id)
        val title = metaOf(d, "h1", "meta[property='og:title']", "title")
            ?.substringBefore(" - ")?.substringBefore(" | ")?.trim().orEmpty()
        val poster = metaOf(d, "meta[property='og:image']")?.let(::absolute)
        val episodes = d.select("a[href]")
            .mapNotNull { a ->
                val href = a.attr("abs:href")
                if (!href.contains("/series/") && !href.contains("episode")) return@mapNotNull null
                if (href == id) return@mapNotNull null
                val num = Regex("""(?:episode|ep|e)[-_/]?(\d+)|/(\d+)$""", RegexOption.IGNORE_CASE)
                    .find(href)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }?.toIntOrNull()
                Episode(
                    id = href,
                    title = a.attr("title").ifBlank { a.text() }.takeIf { it.isNotBlank() },
                    number = num ?: 0,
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
            overview = metaOf(d, "meta[name=description]"),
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

    private fun watchUrlOf(id: String): String =
        if (id.endsWith("/watch")) id else "${id.trimEnd('/')}/watch"

    private val playableRegex = Regex(
        """https?://[^"'\s\\]+\.(?:mp4|m3u8)(?:\?[^"'\s\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        // Stream only materializes after Turnstile — a single server entry
        // that resolves through the WebView-driven watch page.
        return listOf(
            Video.Server(
                id = watchUrlOf(id),
                name = "Flixium",
                src = watchUrlOf(id),
            )
        )
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val watchUrl = server.src.ifBlank { server.id }
        val result = getResolver().getResult(
            url = watchUrl,
            headers = mapOf(
                "User-Agent" to UA,
                "Referer" to baseUrl,
            ),
            completion = { _, html, cookies ->
                playableRegex.containsMatchIn(html) ||
                    (cookies.contains("cf_clearance") && html.contains("blinkflux"))
            },
            shouldAllowNavigation = { target, _ ->
                val h = runCatching {
                    target.toUri().host.orEmpty().lowercase()
                }.getOrDefault("")
                h.endsWith("flixium.top") || target.contains("/cdn-cgi/") ||
                    target.contains("challenges.cloudflare.com") ||
                    target.contains("turnstile")
            },
            timeoutMs = ProviderSmoke.SEARCH_TIMEOUT_MS + 30_000L,
        )
        val html = result.html
        val playable = playableRegex.findAll(html)
            .map { it.value.replace("\\u0026", "&").replace("&amp;", "&") }
            .firstOrNull { !it.contains("thumbnail") && !it.contains("preview") }
            ?: error("flixium: no playable source resolved")
        return Video(
            source = playable,
            headers = mapOf("User-Agent" to UA, "Referer" to watchUrl),
        )
    }
}
