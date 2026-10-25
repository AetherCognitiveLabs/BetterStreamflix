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
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * StreamCloud (streamcloud.date) — Datalife Engine site. Detail pages embed
 * devideosrc.co by IMDb id; the embed page carries a short-lived token that
 * unlocks POST /api/embed-links returning standard hoster embed URLs
 * (dropload, doodstream, mixdrop, voe, supervideo, ...) which are resolved by
 * the shared Extractor pipeline.
 */
object StreamcloudProvider : Provider {

    override val name = "StreamCloud"
    override val language = "de"
    override val logo = "https://streamcloud.date/templates/streamcloud/images/favicon.png"
    override val baseUrl = "https://streamcloud.date"

    private const val DEVIDEOSRC = "https://devideosrc.co"
    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private val tokenRegex = Regex("""token: "([^"]+)"""")
    private val apiTypeRegex = Regex("""type: '(\w+)'""")
    private val imdbRegex = Regex("""devideosrc\.co/(movie|tv|embed/movie)/([a-z]{2}\d+)""")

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

    private suspend fun getJson(url: String, referer: String): JSONObject = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url, referer)).execute().use { response ->
            if (!response.isSuccessful) error("StreamCloud ${response.code} for $url")
            JSONObject(response.body?.string().orEmpty())
        }
    }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun isSeriesItem(url: String): Boolean =
        url.contains("/serien/", ignoreCase = true)

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        doc.select("#dle-content .item, .section-content .item").forEach { item ->
            val link = item.selectFirst(".thumb a[href], .f_title a[href]")
                ?: return@forEach
            val href = link.attr("href").takeIf { it.isNotBlank() } ?: return@forEach
            val url = absolute(href)
            if (!url.contains(".html")) return@forEach
            val title = item.selectFirst(".thumb[title]")?.attr("title")?.takeIf { it.isNotBlank() }
                ?: item.selectFirst(".f_title")?.text()?.takeIf { it.isNotBlank() }
                ?: link.attr("title").takeIf { it.isNotBlank() }
                ?: return@forEach
            val img = item.selectFirst("img[src], img[data-src]")
            val poster = (img?.attr("data-src") ?: img?.attr("src"))
                ?.takeIf { it.isNotBlank() }?.let(::absolute)
            val year = item.selectFirst(".f_year")?.text()?.trim()?.toIntOrNull()
            if (isSeriesItem(href)) {
                out.add(TvShow(id = url, title = title, released = year?.toString(), poster = poster, banner = poster))
            } else {
                out.add(Movie(id = url, title = title, released = year?.toString(), poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(getDoc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        val movies = itemsAt("/filme-stream/")
        if (movies.isNotEmpty()) categories.add(Category(name = "Filme", list = movies))
        val series = itemsAt("/serien/")
        if (series.isNotEmpty()) categories.add(Category(name = "Serien", list = series))
        val latest = itemsAt("/neue-filme/")
        if (latest.isNotEmpty()) categories.add(Category(name = "Neue Filme", list = latest))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/index.php?do=search&subaction=search&search_start=$page" +
            "&full_search=0&result_from=1&story=${java.net.URLEncoder.encode(query, "UTF-8")}"
        return parseItems(getDoc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/filme-stream/page/$page/").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/serien/page/$page/").filterIsInstance<TvShow>()

    /** Extract devideosrc kind+imdb id from a detail page's iframe. */
    private fun embedRefOf(doc: Document): Pair<String, String>? {
        doc.select("iframe[src]").forEach { iframe ->
            val m = imdbRegex.find(iframe.attr("src")) ?: return@forEach
            val kind = if (m.groupValues[1].contains("tv")) "tv" else "movie"
            return kind to m.groupValues[2]
        }
        return null
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" stream").substringBefore(" Stream").trim()
        val poster = doc.selectFirst(".fimg img, .poster img, img[src*=uploads]")
            ?.attr("src")?.let(::absolute)
        val overview = doc.selectFirst(".fdesc, .full-story, .description, [itemprop=description]")
            ?.text()?.takeIf { it.isNotBlank() }
        return Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" stream").substringBefore(" Stream").trim()
        val poster = doc.selectFirst(".fimg img, .poster img, img[src*=uploads]")
            ?.attr("src")?.let(::absolute)
        val episode = Episode(
            id = id,
            title = doc.title().substringBefore(" stream").trim().ifBlank { null },
            poster = poster,
            number = 1,
        )
        val season = Season(id = "$id|s1", number = 1, episodes = listOf(episode))
        val tvShow = TvShow(
            id = id,
            title = title,
            overview = doc.selectFirst(".fdesc, .full-story, [itemprop=description]")
                ?.text()?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
            seasons = listOf(season),
        )
        season.tvShow = tvShow
        episode.tvShow = tvShow
        return tvShow
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.removeSuffix("|s1")
        return getTvShow(showId).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val items = itemsAt(id.substringAfter(baseUrl).ifBlank { id } + "page/$page/")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    private suspend fun embedSources(detailUrl: String): List<Pair<String, String>> {
        val doc = getDoc(detailUrl)
        val (kind, imdb) = embedRefOf(doc) ?: return emptyList()
        val embedUrl = "$DEVIDEOSRC/$kind/$imdb"
        val embedPage = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(request(embedUrl, referer = detailUrl))
                .execute().use { it.body?.string().orEmpty() }
        }
        val token = tokenRegex.find(embedPage)?.groupValues?.get(1) ?: return emptyList()
        val apiType = apiTypeRegex.find(embedPage)?.groupValues?.get(1) ?: kind
        val body = JSONObject()
            .put("type", apiType)
            .put("id", imdb)
            .put("token", token)
            .toString()
            .toRequestBody("application/json".toMediaType())
        val apiReq = Request.Builder()
            .url("$DEVIDEOSRC/api/embed-links")
            .header("User-Agent", UA)
            .header("Referer", embedUrl)
            .post(body)
            .build()
        val root = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(apiReq).execute().use { response ->
                if (!response.isSuccessful) return@use null
                JSONObject(response.body?.string().orEmpty())
            }
        } ?: return emptyList()
        val sources = root.optJSONArray("sources") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val url = s.optString("url").takeIf { it.isNotBlank() } ?: continue
            val name = s.optString("name").ifBlank { "Server ${i + 1}" }
            out.add(name to url)
        }
        return out
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        // For episodes the id is the detail page url; for movies likewise.
        return embedSources(id).map { (label, embedUrl) ->
            Video.Server(id = embedUrl, name = label, src = embedUrl)
        }.distinctBy { it.src }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val src = server.src.ifBlank { server.id }
        return Extractor.extract(src, server)
    }
}
