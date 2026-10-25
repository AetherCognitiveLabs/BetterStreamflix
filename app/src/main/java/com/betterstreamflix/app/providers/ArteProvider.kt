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
import java.net.URLEncoder

/**
 * ARTE (arte.tv) — public European broadcaster API. Catalog lives under
 * api.arte.tv/api/emac/v4/{lang}/web: pages/HOME exposes curated zones with
 * paginated content (zones/{zoneId}/content?page=N), pages/SEARCH?query=
 * returns a listing_SEARCH zone. Items carry deeplinks arte://program/{pid}
 * (single videos) and arte://collection/{cid} (multi-part collections).
 * Playback: api.arte.tv/api/player/v2/config/{lang}/{pid} returns direct
 * HLS manifest URLs plus optional subtitles — no extractor needed.
 */
open class ArteProvider(
    override val language: String,
    channelName: String = "ARTE",
) : Provider {

    override val name = if (language == "de") channelName else "$channelName ${language.uppercase()}"
    override val logo = "https://www.arte.tv/sites/corporate/files/arte-logo.png"
    override val baseUrl = "https://www.arte.tv"

    private val emac = "https://api.arte.tv/api/emac/v4/$language/web"
    private val player = "https://api.arte.tv/api/player/v2/config/$language"

    private fun request(url: String): Request = Request.Builder()
        .url(url)
        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
        .get()
        .build()

    private suspend fun getJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) error("$name API ${response.code} for $url")
            JSONObject(response.body?.string().orEmpty())
        }
    }

    private fun programIdOf(item: JSONObject): String? =
        item.optString("deeplink")
            .removePrefix("arte://")
            .takeIf { it.startsWith("program/") }
            ?.removePrefix("program/")
            ?.takeIf { it.isNotBlank() }

    private fun collectionIdOf(item: JSONObject): String? =
        item.optString("deeplink")
            .removePrefix("arte://")
            .takeIf { it.startsWith("collection/") }
            ?.removePrefix("collection/")
            ?.takeIf { it.isNotBlank() }

    private fun posterOf(pid: String) =
        "https://api-cdn.arte.tv/img/v2/program/$language/$pid/940x530"

    private fun itemToItem(item: JSONObject): AppAdapter.Item? {
        val title = item.optString("title").takeIf { it.isNotBlank() } ?: return null
        val subtitle = item.optString("subtitle").takeIf { it.isNotBlank() }
        val overview = listOfNotNull(subtitle, item.optString("description").takeIf { it.isNotBlank() })
            .firstOrNull()
        programIdOf(item)?.let { pid ->
            return Movie(
                id = pid,
                title = title,
                overview = overview,
                poster = posterOf(pid),
                banner = posterOf(pid),
            )
        }
        collectionIdOf(item)?.let { cid ->
            return TvShow(
                id = cid,
                title = title,
                overview = overview,
                poster = "https://api-cdn.arte.tv/img/v2/collection/$language/$cid/940x530",
            )
        }
        return null
    }

    private fun zoneItems(zone: JSONObject): List<AppAdapter.Item> {
        val data = zone.optJSONObject("content")?.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { itemToItem(data.optJSONObject(it) ?: return@mapNotNull null) }
    }

    /** Fetch zone content page N via the pagination links embedded in a page response. */
    private suspend fun zonePage(pageUrl: String, zoneCode: String, page: Int): List<AppAdapter.Item> {
        val root = getJson(pageUrl)
        val zones = root.optJSONArray("zones") ?: return emptyList()
        var zoneId: String? = null
        var zoneData: JSONArray? = null
        for (i in 0 until zones.length()) {
            val z = zones.optJSONObject(i) ?: continue
            if (z.optString("code") == zoneCode) {
                zoneId = z.optString("id").takeIf { it.isNotBlank() }
                zoneData = z.optJSONObject("content")?.optJSONArray("data")
                break
            }
        }
        if (page <= 1 || zoneId == null) {
            return zoneData?.let { data ->
                (0 until data.length()).mapNotNull { itemToItem(data.optJSONObject(it) ?: return@mapNotNull null) }
            } ?: emptyList()
        }
        val content = getJson("$emac/zones/$zoneId/content?authorizedCountry=all&page=$page")
        val data = content.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { itemToItem(data.optJSONObject(it) ?: return@mapNotNull null) }
    }

    override suspend fun getHome(): List<Category> {
        val root = getJson("$emac/pages/HOME")
        val zones = root.optJSONArray("zones") ?: return emptyList()
        val categories = mutableListOf<Category>()
        for (i in 0 until zones.length()) {
            val z = zones.optJSONObject(i) ?: continue
            val items = zoneItems(z)
            val title = z.optString("title").takeIf { it.isNotBlank() } ?: continue
            if (items.isNotEmpty() && categories.size < 12) {
                categories.add(Category(name = title, list = items))
            }
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val q = URLEncoder.encode(query, "UTF-8")
        return zonePage("$emac/pages/SEARCH?query=$q", "listing_SEARCH", page)
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        zonePage("$emac/pages/HOME", "films", page).filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        zonePage("$emac/pages/HOME", "series", page).filterIsInstance<TvShow>()

    override suspend fun getMovie(id: String): Movie {
        val attrs = getJson("$player/$id").optJSONObject("data")?.optJSONObject("attributes")
        val meta = attrs?.optJSONObject("metadata")
        val title = meta?.optString("title").orEmpty()
        val poster = posterOf(id)
        return Movie(
            id = id,
            title = title,
            overview = meta?.optString("description")?.takeIf { it.isNotBlank() }
                ?: meta?.optString("subtitle")?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val root = getJson("$emac/collections/$id")
        val meta = root.optJSONObject("metadata")
        val title = meta?.optString("title")?.takeIf { it.isNotBlank() } ?: id
        val episodes = mutableListOf<Episode>()
        val zones = root.optJSONArray("zones")
        if (zones != null) {
            for (i in 0 until zones.length()) {
                val data = zones.optJSONObject(i)?.optJSONObject("content")?.optJSONArray("data") ?: continue
                for (j in 0 until data.length()) {
                    val it = data.optJSONObject(j) ?: continue
                    val pid = programIdOf(it) ?: continue
                    episodes.add(
                        Episode(
                            id = pid,
                            title = it.optString("title").takeIf { t -> t.isNotBlank() },
                            number = episodes.size + 1,
                            poster = posterOf(pid),
                        )
                    )
                }
            }
        }
        val season = Season(id = "$id|s1", number = 1, episodes = episodes)
        val show = TvShow(
            id = id,
            title = title,
            overview = meta?.optString("description")?.takeIf { it.isNotBlank() },
            poster = "https://api-cdn.arte.tv/img/v2/collection/$language/$id/940x530",
            seasons = listOf(season),
        )
        season.tvShow = show
        episodes.forEach { it.tvShow = show; it.season = season }
        return show
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val cid = seasonId.substringBefore("|s")
        return getTvShow(cid).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val shows = search(id.substringAfterLast('/'), page)
            .filterIsInstance<com.betterstreamflix.app.models.Show>()
        return Genre(id = id, name = id.substringAfterLast('/'), shows = shows)
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val attrs = getJson("$player/$id").optJSONObject("data")?.optJSONObject("attributes")
            ?: return emptyList()
        val streams = attrs.optJSONArray("streams") ?: return emptyList()
        val servers = mutableListOf<Video.Server>()
        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val url = s.optString("url").takeIf { it.isNotBlank() } ?: continue
            val quality = s.optJSONObject("mainQuality")?.optString("label")
                ?.takeIf { it.isNotBlank() } ?: "auto"
            val version = s.optString("versionLabel").takeIf { it.isNotBlank() }
            servers.add(
                Video.Server(
                    id = "$id#$i",
                    name = listOfNotNull("ARTE", version, quality).joinToString(" "),
                    src = url,
                )
            )
        }
        return servers
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val pid = server.id.substringBefore('#')
        val index = server.id.substringAfter('#').toIntOrNull() ?: 0
        val attrs = getJson("$player/$pid").optJSONObject("data")?.optJSONObject("attributes")
            ?: error("$name: no player config")
        val streams = attrs.optJSONArray("streams")
        val url = streams?.optJSONObject(index)?.optString("url")
            ?.takeIf { it.isNotBlank() }
            ?: server.src.takeIf { it.isNotBlank() }
            ?: error("$name: no stream url")
        val subtitles = attrs.optJSONArray("subtitles")?.let { subs ->
            (0 until subs.length()).mapNotNull { i ->
                val s = subs.optJSONObject(i) ?: return@mapNotNull null
                val file = s.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Video.Subtitle(
                    label = s.optString("code", "sub"),
                    file = file,
                )
            }
        } ?: emptyList()
        return Video(
            source = url,
            subtitles = subtitles,
            headers = mapOf("User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"),
        )
    }
}

object ArteDeProvider : ArteProvider(language = "de", channelName = "ARTE")

object ArteFrProvider : ArteProvider(language = "fr", channelName = "ARTE")
