package com.betterstreamflix.app.providers

import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * LookMovie2 (lookmovie2.to) — server-rendered catalog. Play pages embed a
 * window['movie_storage'] config {id_movie, hash, expires}; the streams come
 * from /api/v1/security/movie-access as direct HLS m3u8 per quality plus
 * subtitles. Hashes are short-lived, so every server/video call replays the
 * play-page fetch.
 *
 * Series are intentionally not exposed: episode-level access tokens live in
 * the site's Vue state and are not in the static HTML.
 */
object LookMovie2Provider : Provider {

    override val name = "LookMovie2"
    override val language = "en"
    override val logo = "https://www.lookmovie2.to/images/logo1.webp"
    override val baseUrl = "https://www.lookmovie2.to"

    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private val storageRegex = Regex(
        "window\\['movie_storage'\\]\\s*=\\s*\\{(.*?)\\};",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val idRegex = Regex("id_movie:\\s*(\\d+)")
    private val hashRegex = Regex("hash:\\s*\"([^\"]+)\"")
    private val expiresRegex = Regex("expires:\\s*(\\d+)")

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .get()
        .build()

    private suspend fun getDoc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) error("LookMovie2 ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun movieOf(el: org.jsoup.nodes.Element): Movie? {
        val href = el.attr("href").takeIf { it.isNotBlank() }
            ?: el.selectFirst("a[href]")?.attr("href") ?: return null
        if (!href.contains("/movies/view/")) return null
        val url = absolute(href)
        val img = el.selectFirst("img")
        val poster = (img?.attr("data-src-portrait") ?: img?.attr("data-src")
            ?: img?.attr("src"))?.takeIf { it.isNotBlank() }?.let(::absolute)
        val banner = img?.attr("data-src-landscape")
            ?.takeIf { it.isNotBlank() }?.let(::absolute) ?: poster
        val title = img?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: el.selectFirst(".mv-item-infor h2 a, .title, h3")?.text()
                ?.takeIf { it.isNotBlank() }
            ?: return null
        val year = el.selectFirst(".mv-year, .year")?.text()?.trim()?.toIntOrNull()
        return Movie(
            id = url,
            title = title.trim(),
            released = year?.toString(),
            poster = poster,
            banner = banner,
        )
    }

    private fun parseMovies(doc: Document): List<Movie> {
        val out = mutableListOf<Movie>()
        // Every anchor pointing at a movie detail page is a candidate item.
        doc.select("a[href*=/movies/view/]").forEach { a ->
            movieOf(a.parent() ?: a)?.let(out::add)
                ?: movieOf(a)?.let(out::add)
        }
        return out.distinctBy { it.id }
    }

    override suspend fun getHome(): List<Category> {
        val doc = getDoc(baseUrl)
        val items = parseMovies(doc)
        return if (items.isEmpty()) emptyList()
        else listOf(Category(name = Category.FEATURED, list = items))
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val doc = getDoc(
            "$baseUrl/movies/search/?q=${java.net.URLEncoder.encode(query, "UTF-8")}&page=$page",
        )
        return parseMovies(doc)
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        parseMovies(getDoc("$baseUrl/movies/?p=$page"))

    override suspend fun getTvShows(page: Int): List<TvShow> = emptyList()

    /** Fetch play page and resolve direct stream sources + subtitles. */
    private data class Resolved(
        val streams: Map<String, String>,
        val subtitles: List<Video.Subtitle>,
    )

    private suspend fun resolveStreams(detailUrl: String): Resolved {
        // Detail URL is /movies/view/{id}-{slug}; the play page is /movies/play/{id}-{slug}
        val playUrl = detailUrl.replace("/movies/view/", "/movies/play/")
        val playHtml = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(request(playUrl, referer = detailUrl))
                .execute().use { response ->
                    if (!response.isSuccessful) return Resolved(emptyMap(), emptyList())
                    response.body?.string().orEmpty()
                }
        }
        val storage = storageRegex.find(playHtml)?.groupValues?.get(1) ?: return Resolved(emptyMap(), emptyList())
        val idMovie = idRegex.find(storage)?.groupValues?.get(1) ?: return Resolved(emptyMap(), emptyList())
        val hash = hashRegex.find(storage)?.groupValues?.get(1) ?: return Resolved(emptyMap(), emptyList())
        val expires = expiresRegex.find(storage)?.groupValues?.get(1) ?: return Resolved(emptyMap(), emptyList())
        val api = "$baseUrl/api/v1/security/movie-access" +
            "?id_movie=$idMovie&hash=$hash&expires=$expires&step=1"
        val root = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(request(api, referer = playUrl)).execute().use { response ->
                if (!response.isSuccessful) return Resolved(emptyMap(), emptyList())
                JSONObject(response.body?.string().orEmpty())
            }
        }
        if (!root.optBoolean("success")) return Resolved(emptyMap(), emptyList())
        val streams = mutableMapOf<String, String>()
        root.optJSONObject("streams")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val quality = keys.next()
                val url = obj.optString(quality)
                if (!url.isNullOrBlank() && url != "null") streams[quality] = url
            }
        }
        val subtitles = mutableListOf<Video.Subtitle>()
        root.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val src = s.optString("src").ifBlank { s.optString("file") }
                    .takeIf { it.isNotBlank() } ?: continue
                val label = s.optString("language").ifBlank { s.optString("label") }
                    .ifBlank { "en" }
                subtitles.add(Video.Subtitle(label = label, file = absolute(src)))
            }
        }
        return Resolved(streams, subtitles)
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - LookMovie").substringBefore(" | ").trim()
        val poster = doc.selectFirst("img[src*=/images/p/], p.movie__poster")
            ?.let { it.attr("src").ifBlank { it.attr("style") } }
            ?.let { Regex("""/images/p/[^")]+""").find(it)?.value }
            ?.let(::absolute)
        val overview = doc.selectFirst(".description, .mv-desc, [itemprop=description]")
            ?.text()?.takeIf { it.isNotBlank() }
        return Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow = TvShow(id = id, title = "")

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> = emptyList()

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(id = id, name = "")

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        // id may be a view URL or an episode play URL.
        val detail = if (id.contains("/movies/view/")) id else id.replace("/movies/play/", "/movies/view/")
        return resolveStreams(detail).streams.map { (quality, url) ->
            Video.Server(id = id, name = "LookMovie $quality", src = url)
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val detail = if (server.id.contains("/movies/view/")) server.id
            else server.id.replace("/movies/play/", "/movies/view/")
        val resolved = runCatching { resolveStreams(detail) }.getOrNull()
        val subtitles = resolved?.subtitles.orEmpty()
        return Video(
            source = server.src,
            subtitles = subtitles,
            headers = mapOf(
                "User-Agent" to UA,
                "Referer" to detail,
            ),
        )
    }
}
