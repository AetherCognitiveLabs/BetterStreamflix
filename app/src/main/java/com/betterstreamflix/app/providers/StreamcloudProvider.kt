package com.betterstreamflix.app.providers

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
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * StreamCloud (streamcloud.date) — Next.js site. Catalog pages are
 * server-rendered (`a.cv` cards on /filme, /serien, /suche?q=). Detail pages
 * embed devideosrc.co players by IMDb id; the embed page carries a
 * short-lived `data-resolve-token` that unlocks POST /api/resolve returning
 * standard hoster embed URLs (dropload, doodstream, supervideo, ...) which
 * are resolved by the shared Extractor pipeline.
 */
object StreamcloudProvider : Provider {

    override val name = "StreamCloud"
    override val language = "de"
    override val logo = "https://www.google.com/s2/favicons?domain=streamcloud.date&sz=128"
    override val baseUrl = "https://streamcloud.date"

    private const val DEVIDEOSRC = "https://devideosrc.co"
    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private val yearRegex = Regex("""(\d{4})""")
    private val imdbRegex = Regex("""tt\d{6,}""")

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .get()
        .build()

    private suspend fun getDoc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) error("StreamCloud ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private suspend fun getText(url: String, referer: String): String = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url, referer)).execute().use { response ->
            if (!response.isSuccessful) error("StreamCloud ${response.code} for $url")
            response.body?.string().orEmpty()
        }
    }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        doc.select("a.cv[href]").forEach { card ->
            val href = card.attr("href").takeIf { it.isNotBlank() } ?: return@forEach
            val url = absolute(href)
            val isSeries = href.contains("/serie/", ignoreCase = true)
            val isMovie = href.contains("/filme/", ignoreCase = true)
            if (!isSeries && !isMovie) return@forEach
            val title = card.attr("title").takeIf { it.isNotBlank() }
                ?: card.selectFirst(".cv-t")?.text()?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val poster = card.selectFirst(".cv-art img[src]")?.attr("src")
                ?.takeIf { it.isNotBlank() }
            val meta = card.selectFirst(".cv-m")?.text().orEmpty()
            val year = yearRegex.find(meta)?.groupValues?.get(1)?.toIntOrNull()?.toString()
            if (isSeries) {
                out.add(TvShow(id = url, title = title, released = year, poster = poster, banner = poster))
            } else {
                out.add(Movie(id = url, title = title, released = year, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(getDoc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        val movies = itemsAt("/filme")
        if (movies.isNotEmpty()) categories.add(Category(name = "Filme", list = movies))
        val series = itemsAt("/serien")
        if (series.isNotEmpty()) categories.add(Category(name = "Serien", list = series))
        val charts = itemsAt("/top-charts")
        if (charts.isNotEmpty()) categories.add(Category(name = "Top Charts", list = charts))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/suche?q=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            if (page > 1) "&page=$page" else ""
        return itemsAt(url.removePrefix(baseUrl))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/filme?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/serien?page=$page").filterIsInstance<TvShow>()

    private fun detailMeta(doc: Document): Triple<String, String?, String?> {
        val title = doc.selectFirst("h1.sc-h1, h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" stream").substringBefore(" Stream").trim()
        val poster = doc.selectFirst("img.sc-poster[src]")?.attr("src")
            ?: doc.selectFirst("meta[property=og\\:image]")?.attr("content")
        val overview = doc.selectFirst(".sc-testo p, .sc-plot, [itemprop=description]")
            ?.text()?.takeIf { it.isNotBlank() }
        return Triple(title, poster, overview)
    }

    /** IMDb id from detail page (imdb.com link or devideosrc embed). */
    private fun imdbOf(doc: Document): String? {
        doc.select("a[href*=imdb.com/title/]").forEach { a ->
            imdbRegex.find(a.attr("href"))?.let { return it.value }
        }
        doc.select("iframe[src*=devideosrc]").forEach { f ->
            imdbRegex.find(f.attr("src"))?.let { return it.value }
        }
        return imdbRegex.find(doc.html())?.value
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val (title, poster, overview) = detailMeta(doc)
        return Movie(
            id = id,
            title = title,
            overview = overview,
            poster = poster,
            banner = poster,
            imdbId = imdbOf(doc),
        )
    }

    /** Extract the escaped RSC JSON array that follows [key] in the page source. */
    private fun rscArray(html: String, key: String): JSONArray? {
        val marker = "\\\"$key\\\":["
        val start = html.indexOf(marker)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var escape = false
        var i = start + marker.length - 1 // position of '['
        while (i < html.length) {
            val c = html[i]
            if (escape) { escape = false }
            else if (c == '\\') { escape = true }
            else if (c == '"') { inString = !inString }
            else if (!inString) {
                if (c == '[') depth++
                else if (c == ']') {
                    depth--
                    if (depth == 0) {
                        val raw = html.substring(start + marker.length - 1, i + 1)
                        return runCatching {
                            JSONArray(unescapeRsc(raw))
                        }.getOrNull()
                    }
                }
            }
            i++
        }
        return null
    }

    private fun unescapeRsc(s: String): String = buildString(s.length) {
        var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    '"' -> append('"')
                    '\\' -> append('\\')
                    '/' -> append('/')
                    'n' -> append('\n')
                    't' -> append('\t')
                    'r' -> append('\r')
                    'u' -> {
                        if (i + 5 < s.length) {
                            append(s.substring(i + 2, i + 6).toIntOrNull(16)?.toChar() ?: '?')
                            i += 4
                        }
                    }
                    else -> append(n)
                }
                i += 2
            } else {
                append(s[i])
                i++
            }
        }
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDoc(id)
        val html = doc.html()
        val (title, poster, overview) = detailMeta(doc)
        val imdb = imdbOf(doc)

        val seasonArray = rscArray(html, "stagioni")
        val episodeArray = rscArray(html, "episodi")

        data class Ep(val season: Int, val number: Int, val name: String?, val overview: String?, val airDate: String?, val runtime: Int?)
        val episodes = mutableListOf<Ep>()
        if (episodeArray != null) {
            for (i in 0 until episodeArray.length()) {
                val e = episodeArray.optJSONObject(i) ?: continue
                if (e.optInt("stream_available", 0) != 1) continue
                episodes += Ep(
                    season = e.optInt("season_number", 1),
                    number = e.optInt("episode_number", 0),
                    name = e.optString("name").takeIf { it.isNotBlank() },
                    overview = e.optString("overview").takeIf { it.isNotBlank() },
                    airDate = e.optString("air_date").removePrefix("\$D").takeIf { it.isNotBlank() },
                    runtime = e.optInt("runtime", 0).takeIf { it > 0 },
                )
            }
        }
        if (episodes.isEmpty()) {
            // Fallback: single pseudo-episode so the detail page still opens playback.
            episodes += Ep(1, 1, title, overview, null, null)
        }

        val seasonNumbers = LinkedHashSet<Int>()
        seasonArray?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.optInt("season_number", 0)?.takeIf { it > 0 }?.let { seasonNumbers += it }
            }
        }
        if (seasonNumbers.isEmpty()) episodes.forEach { seasonNumbers += it.season }

        val seasons = seasonNumbers.sorted().map { seasonNum ->
            val seasonEps = episodes.filter { it.season == seasonNum }.sortedBy { it.number }
            val seasonTitle = seasonArray?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optInt("season_number", 0) == seasonNum }
                    ?.optString("name")?.takeIf { it.isNotBlank() }
            }
            Season(
                id = "$id|s$seasonNum",
                number = seasonNum,
                title = seasonTitle,
                episodes = seasonEps.map { ep ->
                    Episode(
                        id = "$id|${imdb.orEmpty()}|${ep.season}x${ep.number}",
                        number = ep.number,
                        title = ep.name,
                        overview = ep.overview,
                        released = ep.airDate?.take(10),
                        poster = poster,
                    )
                },
            )
        }

        val tvShow = TvShow(
            id = id,
            title = title,
            overview = overview,
            poster = poster,
            banner = poster,
            imdbId = imdb,
            seasons = seasons,
        )
        seasons.forEach { season ->
            season.tvShow = tvShow
            season.episodes.forEach { it.tvShow = tvShow; it.season = season }
        }
        return tvShow
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("|")
        val seasonNum = seasonId.substringAfter("|s", "").toIntOrNull() ?: 1
        return getTvShow(showId).seasons
            .firstOrNull { it.number == seasonNum }?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val items = itemsAt(id.removePrefix(baseUrl) + if (page > 1) "?page=$page" else "")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People =
        if (page > 1) ProviderDefaults.emptyPeople(id)
        else People(id = id, name = "", filmography = emptyList())

    /**
     * Resolve a devideosrc embed page to concrete hoster sources.
     * GET embed page → read player-shell data-* attrs → POST resolve endpoint.
     */
    private suspend fun resolveEmbed(embedUrl: String, referer: String): List<Video.Server> {
        val html = getText(embedUrl, referer)
        fun attr(name: String): String? =
            Regex("""$name="([^"]*)"""").find(html)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

        val type = attr("data-type") ?: return emptyList()
        val imdb = attr("data-id") ?: return emptyList()
        val token = attr("data-resolve-token") ?: return emptyList()
        val endpoint = attr("data-resolve-endpoint")?.let { ep ->
            if (ep.startsWith("http")) ep else DEVIDEOSRC + ep
        } ?: "$DEVIDEOSRC/api/resolve"

        val payload = JSONObject()
            .put("type", type)
            .put("id", imdb)
            .apply {
                attr("data-season")?.let { put("season", it) }
                attr("data-episode")?.let { put("episode", it) }
                attr("data-mode")?.let { put("mode", it) }
            }
            .put("token", token)
            .toString()
            .toRequestBody("application/json".toMediaType())

        val apiReq = Request.Builder()
            .url(endpoint)
            .header("User-Agent", UA)
            .header("Referer", embedUrl)
            .post(payload)
            .build()

        val root = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(apiReq).execute().use { response ->
                if (!response.isSuccessful) return@use null
                runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            }
        } ?: return emptyList()
        if (!root.optBoolean("ok", true)) return emptyList()

        val sources = root.optJSONArray("sources") ?: return emptyList()
        val out = mutableListOf<Video.Server>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val url = s.optString("url").takeIf { it.isNotBlank() } ?: continue
            val name = s.optString("name").ifBlank { "Server ${i + 1}" }
            out.add(Video.Server(id = "$name|$url", name = name, src = url))
        }
        return out.distinctBy { it.src }
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val parts = id.split("|")
        return when {
            // Episode id: "{detailUrl}|{imdb}|{season}x{episode}"
            videoType is Video.Type.Episode && parts.size >= 3 -> {
                val detailUrl = parts[0]
                val imdb = parts[1]
                val s = parts[2].substringBefore("x").toIntOrNull() ?: 1
                val e = parts[2].substringAfter("x", "1").toIntOrNull() ?: 1
                if (imdb.isBlank()) return emptyList()
                resolveEmbed("$DEVIDEOSRC/custom/serial/$imdb/$s/$e", detailUrl)
            }
            // Movie detail page
            else -> {
                val doc = getDoc(id)
                val imdb = imdbOf(doc) ?: return emptyList()
                resolveEmbed("$DEVIDEOSRC/movie/$imdb", id)
            }
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val src = server.src.ifBlank { server.id.substringAfterLast("|") }
        return Extractor.extract(src, server)
    }
}
