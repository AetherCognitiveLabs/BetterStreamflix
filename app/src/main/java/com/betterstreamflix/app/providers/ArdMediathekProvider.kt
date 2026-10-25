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
 * Shared implementation for ARD page-gateway channels (public JSON API, no
 * auth, no scraping). Each registry entry binds a channel ("ard",
 * "sportschau", "daserste", ...). EVENT_LIVESTREAM assets are filtered out —
 * the dedicated live providers cover live TV.
 */
open class ArdGatewayProvider(
    override val name: String,
    override val logo: String,
    private val channel: String,
) : Provider {

    override val language = "de"
    override val baseUrl = "https://api.ardmediathek.de"

    private val gateway = "$baseUrl/page-gateway"

    private suspend fun getJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url).get().build()
        NetworkClient.default.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("ARD API ${response.code} for $url")
            JSONObject(response.body?.string().orEmpty())
        }
    }

    /** Image src templates carry a {width} placeholder. */
    private fun imageOf(obj: JSONObject?, aspect: String = "aspect16x9", width: Int = 720): String? {
        val src = obj?.optJSONObject("images")
            ?.optJSONObject(aspect)
            ?.optString("src")
            ?: obj?.optJSONObject("images")
                ?.optJSONObject("16x9")
                ?.optString("src")
            ?: return null
        return src.replace("{width}", width.toString()).ifBlank { null }
    }

    private fun teaserId(t: JSONObject): String? =
        t.optJSONObject("links")?.optJSONObject("target")?.optString("id")
            ?.takeIf { it.isNotBlank() }
            ?: t.optJSONObject("links")?.optJSONObject("target")?.optString("href")
                ?.substringAfter("/page-gateway/")
                ?.takeIf { it.isNotBlank() }

    private fun teaserTarget(t: JSONObject): String? =
        t.optJSONObject("links")?.optJSONObject("target")?.optString("href")
            ?.substringAfter("/page-gateway/")
            ?.takeIf { it.isNotBlank() }

    private fun isSeries(t: JSONObject): Boolean {
        val asset = t.optString("coreAssetType")
        return asset == "SEASON_SERIES" || asset == "INFINITE_SERIES" ||
            t.optString("type") == "show" ||
            (teaserTarget(t)?.contains("/grouping/") == true)
    }

    private fun titleOf(t: JSONObject): String =
        t.optString("shortTitle").ifBlank {
            t.optString("mediumTitle").ifBlank { t.optString("longTitle") }
        }.ifBlank { t.optString("title") }

    private fun teaserToItem(t: JSONObject): AppAdapter.Item? {
        if (t.optString("coreAssetType") == "EVENT_LIVESTREAM") return null
        val id = teaserId(t) ?: return null
        val target = teaserTarget(t) ?: return null
        // id must round-trip: item vs grouping pages resolve differently.
        val key = "$id|$target"
        val title = titleOf(t).ifBlank { return null }
        val poster = imageOf(t)
        val banner = imageOf(t, "aspect16x7") ?: poster
        val synopsis = t.optJSONObject("show")?.optString("shortSynopsis")
            ?.takeIf { it.isNotBlank() }
            ?: t.optString("longSynopsis").takeIf { it.isNotBlank() }
        return if (isSeries(t)) {
            TvShow(id = key, title = title, overview = synopsis, poster = poster, banner = banner)
        } else {
            Movie(id = key, title = title, overview = synopsis, poster = poster, banner = banner)
        }
    }

    private fun collectTeasers(root: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val widgets = root.optJSONArray("widgets")
        if (widgets != null) {
            for (i in 0 until widgets.length()) {
                val teasers = widgets.optJSONObject(i)?.optJSONArray("teasers") ?: continue
                for (j in 0 until teasers.length()) {
                    teasers.optJSONObject(j)?.let(out::add)
                }
            }
        }
        root.optJSONArray("teasers")?.let { arr ->
            for (j in 0 until arr.length()) arr.optJSONObject(j)?.let(out::add)
        }
        return out
    }

    private fun itemsOf(arr: JSONArray?): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { teaserToItem(it) }?.let(out::add)
        }
        return out
    }

    private suspend fun searchPage(query: String, page: Int, perType: Int = 24): JSONObject = getJson(
        "$gateway/pages/$channel/search" +
            "?query=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&vodPageSize=$perType&showPageSize=$perType" +
            "&vodPageNumber=$page&showPageNumber=$page",
    )

    override suspend fun getHome(): List<Category> {
        val root = getJson("$gateway/pages/$channel/home")
        val widgets = root.optJSONArray("widgets") ?: return emptyList()
        val categories = mutableListOf<Category>()
        for (i in 0 until widgets.length()) {
            val widget = widgets.optJSONObject(i) ?: continue
            val items = mutableListOf<AppAdapter.Item>()
            val teasers = widget.optJSONArray("teasers") ?: continue
            for (j in 0 until teasers.length()) {
                teasers.optJSONObject(j)?.let { teaserToItem(it) }?.let(items::add)
            }
            if (items.isEmpty()) continue
            val name = widget.optString("title").ifBlank {
                widget.optJSONObject("compilation")?.optString("title").orEmpty()
            }.ifBlank { continue }
            categories.add(Category(name = name, list = items))
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val root = searchPage(query, page)
        return itemsOf(root.optJSONArray("vodResults")) +
            itemsOf(root.optJSONArray("showResults"))
    }

    /** Blank query returns the channel's whole catalog — used for the browse tabs. */
    override suspend fun getMovies(page: Int): List<Movie> =
        itemsOf(searchPage("", page).optJSONArray("vodResults")).filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsOf(searchPage("", page).optJSONArray("showResults")).filterIsInstance<TvShow>()

    private fun splitKey(id: String): Pair<String, String> {
        val crid = id.substringBefore('|')
        val target = id.substringAfter('|', "")
        return crid to target.ifBlank { "pages/$channel/item/$crid" }
    }

    /** Fetch the page referenced by a model id (works for item + grouping keys). */
    private suspend fun pageFor(id: String): JSONObject {
        val (_, target) = splitKey(id)
        return getJson("$gateway/$target")
    }

    private fun mediaCollections(root: JSONObject): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        root.optJSONObject("mediaCollection")?.let(out::add)
        val widgets = root.optJSONArray("widgets") ?: return out
        for (i in 0 until widgets.length()) {
            val w = widgets.optJSONObject(i) ?: continue
            w.optJSONObject("mediaCollection")?.let(out::add)
            val teasers = w.optJSONArray("teasers") ?: continue
            for (j in 0 until teasers.length()) {
                teasers.optJSONObject(j)?.optJSONObject("mediaCollection")?.let(out::add)
            }
        }
        return out
    }

    private fun streamsOf(mc: JSONObject): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val streams = mc.optJSONArray("streams") ?: return out
        for (i in 0 until streams.length()) {
            val media = streams.optJSONObject(i)?.optJSONArray("media") ?: continue
            for (j in 0 until media.length()) {
                val m = media.optJSONObject(j) ?: continue
                val url = m.optString("url").takeIf { it.isNotBlank() } ?: continue
                val label = m.optString("forcedLabel").ifBlank {
                    m.optString("maxHResolutionPx").takeIf { it.isNotBlank() && it != "0" }
                        ?.let { "${it}p" }.orEmpty()
                }.ifBlank { "Auto" }
                out.add(label to url)
            }
        }
        return out
    }

    private fun subtitlesOf(mc: JSONObject): List<Video.Subtitle> {
        val out = mutableListOf<Video.Subtitle>()
        val subs = mc.optJSONArray("subtitles") ?: return out
        for (i in 0 until subs.length()) {
            val s = subs.optJSONObject(i) ?: continue
            val sources = s.optJSONArray("sources") ?: continue
            for (j in 0 until sources.length()) {
                val url = sources.optJSONObject(j)?.optString("url") ?: continue
                if (url.isBlank()) continue
                val kind = url.substringAfterLast('.').lowercase()
                if (kind != "vtt" && kind != "webvtt" && kind != "srt") continue
                val label = s.optString("languageCode").ifBlank { "de" }
                out.add(Video.Subtitle(label = label, file = url))
                break
            }
        }
        return out
    }

    override suspend fun getMovie(id: String): Movie {
        val (crid, _) = splitKey(id)
        val page = pageFor(id)
        return Movie(
            id = id,
            title = page.optString("title").ifBlank { crid },
            overview = page.optString("synopsis").takeIf { it.isNotBlank() }
                ?: page.optString("longSynopsis").takeIf { it.isNotBlank() },
            poster = imageOf(page),
            banner = imageOf(page, "aspect16x7") ?: imageOf(page),
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val (crid, _) = splitKey(id)
        val page = pageFor(id)
        val episodes = episodesFromPage(page)
            .mapIndexed { i, ep -> ep.copy(number = i + 1) }
        val season = Season(
            id = "${id}|s1",
            number = 1,
            episodes = episodes,
        )
        val tvShow = TvShow(
            id = id,
            title = page.optString("title").ifBlank { crid },
            overview = page.optString("synopsis").takeIf { it.isNotBlank() }
                ?: page.optString("longSynopsis").takeIf { it.isNotBlank() },
            poster = imageOf(page),
            banner = imageOf(page, "aspect16x7") ?: imageOf(page),
            seasons = listOf(season),
        )
        season.tvShow = tvShow
        episodes.forEach { it.tvShow = tvShow }
        return tvShow
    }

    private fun episodesFromPage(page: JSONObject): List<Episode> {
        return collectTeasers(page).mapNotNull { t ->
            val eid = teaserId(t) ?: return@mapNotNull null
            val target = teaserTarget(t) ?: return@mapNotNull null
            if (isSeries(t)) return@mapNotNull null
            Episode(
                id = "$eid|$target",
                title = titleOf(t).ifBlank { null },
                overview = t.optString("longSynopsis").takeIf { it.isNotBlank() },
                poster = imageOf(t),
                released = t.optString("broadcastedOn").takeIf { it.isNotBlank() },
            )
        }
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.removeSuffix("|s1")
        val show = getTvShow(showId)
        return show.seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(id = id, name = "")

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val page = pageFor(id)
        val servers = mutableListOf<Video.Server>()
        mediaCollections(page).forEach { mc ->
            streamsOf(mc).forEach { (label, url) ->
                servers.add(Video.Server(id = id, name = "$name $label", src = url))
            }
        }
        return servers.distinctBy { it.src }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val subtitles = runCatching {
            mediaCollections(pageFor(server.id))
                .firstOrNull { streamsOf(it).any { (_, u) -> u == server.src } }
                ?.let(::subtitlesOf)
        }.getOrNull().orEmpty()
        return Video(
            source = server.src,
            subtitles = subtitles,
            headers = mapOf("User-Agent" to "Mozilla/5.0"),
        )
    }
}

object ArdMediathekProvider : ArdGatewayProvider(
    name = "ARD Mediathek",
    logo = "https://www.ardmediathek.de/favicon.ico",
    channel = "ard",
)

object SportschauProvider : ArdGatewayProvider(
    name = "Sportschau",
    logo = "https://www.sportschau.de/favicon.ico",
    channel = "sportschau",
)
