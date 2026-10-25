package com.betterstreamflix.app.providers

import com.betterstreamflix.app.adapters.AppAdapter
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
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * ZDF Mediathek — public api.zdf.de JSON API.
 *
 * Auth is an `Api-Auth: Bearer` token embedded in the zdf.de homepage; it
 * rotates occasionally, so the provider refreshes it lazily by scraping the
 * homepage and falls back to the last known good token.
 */
object ZdfMediathekProvider : Provider {

    override val name = "ZDF Mediathek"
    override val language = "de"
    override val logo = "https://www.zdf.de/favicon.ico"
    override val baseUrl = "https://api.zdf.de"

    private const val REL_RESULTS = "http://zdf.de/rels/search/results"
    private const val REL_TARGET = "http://zdf.de/rels/target"
    private const val REL_PTMD = "http://zdf.de/rels/streams/ptmd-template"
    private val API_TOKEN_REGEX = Regex("apiToken\\\":\\\"([^\"]+)\\\"")

    @Volatile private var apiToken = "ahBaeMeekaiy5ohsai4bee4ki6Oopoi5quailieb"

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("Api-Auth", "Bearer $apiToken")
        .get()
        .build()

    private suspend fun getJson(url: String, retryAuth: Boolean = true): JSONObject = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url)).execute().use { response ->
            if ((response.code == 401 || response.code == 403) && retryAuth) {
                refreshToken()
                return@withContext getJson(url, retryAuth = false)
            }
            if (!response.isSuccessful) error("ZDF API ${response.code} for $url")
            JSONObject(response.body?.string().orEmpty())
        }
    }

    private suspend fun refreshToken() = withContext(Dispatchers.IO) {
        runCatching {
            NetworkClient.default.newCall(
                Request.Builder().url("https://www.zdf.de/")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                    .get().build(),
            ).execute().use { response ->
                val html = response.body?.string().orEmpty()
                API_TOKEN_REGEX.find(html)?.groupValues?.get(1)?.let { apiToken = it }
            }
        }
    }

    /** teaserImageRef → best available layout URL. */
    private fun imageOf(obj: JSONObject?): String? {
        val ref = obj?.optJSONObject("teaserImageRef") ?: return null
        ref.optString("canonical").takeIf { it.isNotBlank() }?.let { return it }
        val layouts = ref.optJSONObject("layouts") ?: return null
        val keys = layouts.keys()
        while (keys.hasNext()) {
            val url = layouts.optString(keys.next())
            if (url.isNotBlank()) return url
        }
        return null
    }

    private fun docIdOf(result: JSONObject): String? {
        val target = result.optJSONObject(REL_TARGET) ?: return null
        return target.optString("canonical")
            .substringAfter("/content/documents/")
            .removeSuffix(".json")
            .ifBlank { null }
            ?: target.optString("id").takeIf { it.isNotBlank() }
    }

    private fun isBrand(result: JSONObject): Boolean {
        val target = result.optJSONObject(REL_TARGET)
        return target?.optString("contentType") == "brand" ||
            result.optString("type") == "page-index" ||
            result.optString("type") == "collection-index"
    }

    private fun titleOf(result: JSONObject): String {
        val target = result.optJSONObject(REL_TARGET)
        return target?.optString("teaserHeadline").orEmpty().ifBlank {
            result.optString("title")
        }.ifBlank {
            target?.optString("title").orEmpty()
        }
    }

    private fun resultToItem(result: JSONObject): AppAdapter.Item? {
        val id = docIdOf(result) ?: return null
        val title = titleOf(result).ifBlank { return null }
        val target = result.optJSONObject(REL_TARGET)
        val poster = imageOf(target) ?: imageOf(result)
        val overview = target?.optString("teasertext")?.takeIf { it.isNotBlank() }
        return if (isBrand(result)) {
            TvShow(id = id, title = title, overview = overview, poster = poster, banner = poster)
        } else {
            Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
        }
    }

    private suspend fun searchPage(query: String, page: Int): List<AppAdapter.Item> {
        val url = "$baseUrl/search/documents?q=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&profile=default&itemCount=24&page=$page"
        val root = getJson(url)
        val results = root.optJSONArray(REL_RESULTS) ?: return emptyList()
        val items = mutableListOf<AppAdapter.Item>()
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.let { resultToItem(it) }?.let(items::add)
        }
        return items
    }

    override suspend fun getHome(): List<Category> {
        // Blank query returns the whole catalog; split by content kind.
        val url = "$baseUrl/search/documents?q=&profile=default&itemCount=48"
        val root = getJson(url)
        val results = root.optJSONArray(REL_RESULTS) ?: return emptyList()
        val shows = mutableListOf<AppAdapter.Item>()
        val movies = mutableListOf<AppAdapter.Item>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i)?.let { resultToItem(it) } ?: continue
            if (item is TvShow) shows.add(item) else movies.add(item)
        }
        return listOfNotNull(
            if (shows.isNotEmpty()) Category(name = "Sendungen", list = shows) else null,
            if (movies.isNotEmpty()) Category(name = "Filme & Beiträge", list = movies) else null,
        )
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        return searchPage(query, page)
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        searchPage("", page).filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        searchPage("", page).filterIsInstance<TvShow>()

    private suspend fun docFor(id: String): JSONObject =
        getJson("$baseUrl/content/documents/$id.json?profile=default")

    private fun collectEpisodes(node: Any?, out: MutableList<Episode>, showId: String) {
        when (node) {
            is JSONObject -> {
                val type = node.optString("type")
                val ct = node.optString("contentType")
                if ((type == "page-video" || ct == "episode") && node.optString("canonical").isNotBlank()) {
                    val id = node.optString("canonical")
                        .substringAfter("/content/documents/")
                        .removeSuffix(".json")
                    if (id.isNotBlank()) {
                        out.add(
                            Episode(
                                id = id,
                                title = node.optString("teaserHeadline")
                                    .ifBlank { node.optString("title") }.ifBlank { null },
                                overview = node.optString("teasertext").takeIf { it.isNotBlank() },
                                poster = imageOf(node),
                            ),
                        )
                    }
                    return
                }
                val keys = node.keys()
                while (keys.hasNext()) collectEpisodes(node.opt(keys.next()), out, showId)
            }
            is JSONArray -> for (i in 0 until node.length()) collectEpisodes(node.opt(i), out, showId)
        }
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = docFor(id)
        return Movie(
            id = id,
            title = doc.optString("title").ifBlank { id },
            overview = doc.optString("leadParagraph").takeIf { it.isNotBlank() }
                ?: doc.optString("subtitle").takeIf { it.isNotBlank() },
            poster = imageOf(doc),
            banner = imageOf(doc),
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = docFor(id)
        val episodes = mutableListOf<Episode>()
        collectEpisodes(doc, episodes, id)
        val distinct = episodes.distinctBy { it.id }
            .mapIndexed { i, ep -> ep.copy(number = i + 1) }
        val season = Season(id = "$id|s1", number = 1, episodes = distinct)
        val tvShow = TvShow(
            id = id,
            title = doc.optString("title").ifBlank { id },
            overview = doc.optString("leadParagraph").takeIf { it.isNotBlank() }
                ?: doc.optString("teasertext").takeIf { it.isNotBlank() },
            poster = imageOf(doc),
            banner = imageOf(doc),
            seasons = listOf(season),
        )
        season.tvShow = tvShow
        distinct.forEach { it.tvShow = tvShow }
        return tvShow
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.removeSuffix("|s1")
        return getTvShow(showId).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(id = id, name = "")

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    /** Resolve the ptmd document (streams + captions) for a video doc id. */
    private suspend fun ptmdFor(id: String): JSONObject? {
        val doc = docFor(id)
        val template = doc.optJSONObject("mainVideoContent")
            ?.optJSONObject(REL_TARGET)
            ?.optJSONObject("streams")
            ?.optJSONObject("default")
            ?.optString(REL_PTMD)
            ?: return null
        val path = template.substringBefore("{playerId}").ifBlank { template }
        return getJson(if (path.startsWith("http")) path else "$baseUrl$path")
    }

    private fun streamsOf(ptmd: JSONObject): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val pl = ptmd.optJSONArray("priorityList") ?: return out
        for (i in 0 until pl.length()) {
            val formitaeten = pl.optJSONObject(i)?.optJSONArray("formitaeten") ?: continue
            for (j in 0 until formitaeten.length()) {
                val f = formitaeten.optJSONObject(j) ?: continue
                val kind = when (f.optString("type")) {
                    "h264_aac_ts_http_m3u8_http" -> "HLS"
                    "h264_aac_mp4_http_na_na" -> "MP4"
                    else -> continue
                }
                val qualities = f.optJSONArray("qualities") ?: continue
                for (k in 0 until qualities.length()) {
                    val q = qualities.optJSONObject(k) ?: continue
                    val tracks = q.optJSONObject("audio")?.optJSONArray("tracks") ?: continue
                    val uri = tracks.optJSONObject(0)?.optString("uri") ?: continue
                    if (uri.isBlank()) continue
                    out.add("$kind ${q.optString("quality").ifBlank { "auto" }}" to uri)
                }
            }
        }
        return out
    }

    private fun captionsOf(ptmd: JSONObject): List<Video.Subtitle> {
        val out = mutableListOf<Video.Subtitle>()
        val caps = ptmd.optJSONArray("captions") ?: return out
        for (i in 0 until caps.length()) {
            val c = caps.optJSONObject(i) ?: continue
            val uri = c.optString("uri").takeIf { it.isNotBlank() } ?: continue
            out.add(Video.Subtitle(label = c.optString("language").ifBlank { "de" }, file = uri))
        }
        return out
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val ptmd = ptmdFor(id) ?: return emptyList()
        return streamsOf(ptmd)
            .map { (label, uri) -> Video.Server(id = id, name = "ZDF $label", src = uri) }
            .distinctBy { it.src }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val subtitles = runCatching { ptmdFor(server.id)?.let(::captionsOf) }
            .getOrNull().orEmpty()
        return Video(
            source = server.src,
            subtitles = subtitles,
            headers = mapOf("User-Agent" to "Mozilla/5.0"),
        )
    }
}
