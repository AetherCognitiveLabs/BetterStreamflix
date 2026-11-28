package com.betterstreamflix.app.providers

import android.util.Log
import androidx.media3.common.MimeTypes
import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.Season
import com.betterstreamflix.app.models.Show
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import com.betterstreamflix.app.utils.DnsResolver
import com.betterstreamflix.app.utils.UserPreferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.TimeUnit

/**
 * AnimeUnity — animeunity.cx (Laravel + Inertia). Public JSON API under the
 * api prefix covers catalog/search/episodes; stream URLs come from vixcloud.cc embeds
 * whose HLS playlist is assembled from window.streams + masterPlaylist params.
 */
object AnimeUnityProvider : Provider, ProviderConfigUrl {

    private const val TAG = "AnimeUnity"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    override val name = "AnimeUnity"
    override val defaultBaseUrl = "https://animeunity.cx"
    override val baseUrl: String
        get() = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_URL)
            .ifBlank { defaultBaseUrl }
    override val changeUrlMutex = Mutex()
    override val logo: String
        get() = "https://www.google.com/s2/favicons?domain=animeunity.cx&sz=128"
    override val language = "it"

    override suspend fun onChangeUrl(forceRefresh: Boolean): String = changeUrlMutex.withLock { baseUrl }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .dns(DnsResolver.doh)
        .build()

    // ---------- HTTP helpers ----------

    private fun newRequest(url: String): Request.Builder =
        Request.Builder().url(url).get().header("User-Agent", UA)

    private fun getJson(path: String): JSONObject {
        val url = if (path.startsWith("http")) path else baseUrl.trimEnd('/') + path
        return client.newCall(newRequest(url).header("Accept", "application/json").build())
            .execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code} for $url")
                JSONObject(body)
            }
    }

    /** Fetch an Inertia page and return props from the #app data-page JSON blob. */
    private fun pageProps(url: String): JSONObject {
        return client.newCall(newRequest(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code} for $url")
            val doc = Jsoup.parse(response.body?.string().orEmpty())
            val raw = doc.selectFirst("#app")?.attr("data-page").orEmpty()
            if (raw.isBlank()) throw java.io.IOException("no inertia props for $url")
            JSONObject(raw).optJSONObject("props") ?: JSONObject()
        }
    }

    // ---------- models ----------

    private data class AnimeEntry(
        val id: String,
        val slug: String,
        val title: String,
        val titleJa: String?,
        val type: String,
        val season: String?,
        val year: Int?,
        val score: Double?,
        val poster: String?,
        val banner: String?,
        val totalEpisodes: Int?,
        val genres: List<String>,
        val plot: String?,
        val studios: List<String>,
    ) {
        val isMovie get() = type.equals("movie", true)
    }

    private fun jsonToEntry(e: JSONObject, fallbackId: String? = null): AnimeEntry? {
        val id = (e.opt("id")?.toString() ?: fallbackId)?.takeIf { it.isNotBlank() } ?: return null
        val images = e.optJSONObject("images")
        return AnimeEntry(
            id = id,
            slug = e.optString("slug"),
            title = e.optString("title"),
            titleJa = e.optString("title_ja").takeIf { it.isNotBlank() },
            type = e.optString("type"),
            season = e.optString("season").takeIf { it.isNotBlank() },
            year = e.opt("year") as? Int,
            score = e.optString("score").toDoubleOrNull(),
            poster = images?.optString("poster")?.takeIf { it.isNotBlank() },
            banner = images?.optString("banner")?.takeIf { it.isNotBlank() },
            totalEpisodes = e.opt("total_episodes") as? Int,
            genres = e.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            } ?: emptyList(),
            plot = e.optString("plot").takeIf { it.isNotBlank() },
            studios = e.optJSONArray("studios")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
            } ?: emptyList(),
        )
    }

    private fun entryToShow(e: JSONObject): Show? {
        val entry = jsonToEntry(e) ?: return null
        if (entry.title.isBlank()) return null
        return entry.toShow()
    }

    private fun AnimeEntry.toShow(): Show {
        val genreList = genres.map { Genre(id = it, name = it) }
        return if (isMovie) {
            Movie(
                id = id,
                title = title,
                overview = plot,
                rating = score,
                poster = poster,
                banner = banner,
                genres = genreList,
                providerName = name,
            )
        } else {
            TvShow(
                id = id,
                title = title,
                overview = plot,
                rating = score,
                poster = poster,
                banner = banner,
                genres = genreList,
                providerName = name,
            )
        }
    }

    // ---------- API ----------

    private fun archive(params: String, page: Int): Pair<List<Show>, Int> {
        val url = "${baseUrl.trimEnd('/')}/api/archive?page=$page&per_page=30$params"
        val json = getJson(url)
        val data = json.optJSONArray("data") ?: JSONArray()
        val shows = (0 until data.length()).mapNotNull { i ->
            runCatching { entryToShow(data.getJSONObject(i)) }.getOrNull()
        }
        val lastPage = json.optInt("last_page", page)
        return shows to lastPage
    }

    private fun allPages(params: String, maxPages: Int = 3): List<Show> {
        val out = mutableListOf<Show>()
        var page = 1
        while (page <= maxPages) {
            val (shows, lastPage) = archive(params, page)
            out += shows
            if (shows.isEmpty() || page >= lastPage) break
            page++
        }
        return out
    }

    private fun animeDetail(id: String): AnimeEntry? {
        val props = runCatching { pageProps("${baseUrl.trimEnd('/')}/anime/$id-x") }.getOrNull()
            ?: return null
        val a = props.optJSONObject("anime") ?: return null
        return jsonToEntry(a, fallbackId = id)
    }

    private data class EpisodeVideo(val id: Int, val language: String, val scwsId: Long, val hidden: Boolean)
    private data class EpisodeNode(val seqStart: Int, val seqEnd: Int, val number: String, val filler: Boolean, val videos: List<EpisodeVideo>)

    private fun episodesPage(animeId: String, start: Int): Triple<List<EpisodeNode>, Int, Int> {
        val json = getJson("${baseUrl.trimEnd('/')}/api/anime/$animeId/episodes?start=$start")
        val arr = json.optJSONArray("episodes") ?: JSONArray()
        val eps = (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val vids = e.optJSONArray("videos")?.let { v ->
                (0 until v.length()).mapNotNull { j ->
                    val vv = v.optJSONObject(j) ?: return@mapNotNull null
                    EpisodeVideo(
                        id = vv.optInt("id"),
                        language = vv.optString("language"),
                        scwsId = vv.optLong("scws_id"),
                        hidden = vv.optBoolean("is_hidden"),
                    )
                }
            } ?: emptyList()
            EpisodeNode(
                seqStart = e.optInt("seq_number_start", e.optInt("number")),
                seqEnd = e.optInt("seq_number_end", e.optInt("seq_number_start")),
                number = e.optString("number"),
                filler = e.optBoolean("is_filler"),
                videos = vids.filter { it.id > 0 && !it.hidden },
            )
        }
        return Triple(eps, json.optInt("total", 0), json.optInt("tab_size", eps.size))
    }

    private fun allEpisodes(animeId: String): List<EpisodeNode> {
        val out = mutableListOf<EpisodeNode>()
        var start = 1
        repeat(40) {
            val (eps, total, _) = episodesPage(animeId, start)
            if (eps.isEmpty()) return out
            out += eps
            if (total > 0 && out.size >= total) return out
            val next = eps.maxOf { it.seqEnd } + 1
            if (next <= start) return out
            start = next
        }
        return out
    }

    // ---------- Provider API ----------

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        runCatching {
            val featured = allPages("")
            if (featured.isNotEmpty()) categories += Category(Category.FEATURED, featured)
        }
        runCatching {
            val latest = allPages("&sort_by=latest")
            if (latest.isNotEmpty()) categories += Category("Ultimi aggiunti", latest)
        }
        runCatching {
            val tv = allPages("&type=tv")
            if (tv.isNotEmpty()) categories += Category("Serie TV", tv.filterIsInstance<TvShow>())
        }
        runCatching {
            val movies = allPages("&type=movie")
            if (movies.isNotEmpty()) categories += Category("Film", movies.filterIsInstance<Movie>())
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "${baseUrl.trimEnd('/')}/api/search?q=$encoded&page=$page&per_page=30"
        val json = runCatching { getJson(url) }.getOrNull() ?: return emptyList()
        val data = json.optJSONArray("data") ?: JSONArray()
        return (0 until data.length()).mapNotNull { i ->
            runCatching { entryToShow(data.getJSONObject(i)) as? AppAdapter.Item }.getOrNull()
        }
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        val (shows, _) = archive("&type=movie", page)
        return shows.filterIsInstance<Movie>()
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        val (shows, _) = archive("&type=tv", page)
        return shows.filterIsInstance<TvShow>()
    }

    private fun seasonOf(anime: AnimeEntry, id: String): Season {
        val label = anime.season?.replaceFirstChar { it.uppercase() }
        return Season(id = "$id|s1", number = 1, title = label)
    }

    override suspend fun getMovie(id: String): Movie {
        val anime = animeDetail(id) ?: throw java.io.IOException("anime $id not found")
        if (!anime.isMovie) {
            // non-film entries still resolve to a Movie shell for direct play
        }
        return Movie(
            id = id,
            title = anime.title,
            overview = anime.plot,
            rating = anime.score,
            poster = anime.poster,
            banner = anime.banner,
            genres = anime.genres.map { Genre(id = it, name = it) },
            providerName = name,
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val anime = animeDetail(id) ?: throw java.io.IOException("anime $id not found")
        return TvShow(
            id = id,
            title = anime.title,
            overview = anime.plot,
            rating = anime.score,
            poster = anime.poster,
            banner = anime.banner,
            genres = anime.genres.map { Genre(id = it, name = it) },
            seasons = listOf(seasonOf(anime, id)),
            providerName = name,
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val animeId = seasonId.substringBefore("|")
        val eps = allEpisodes(animeId)
        val season = Season(id = "$animeId|s1", number = 1)
        return eps.map { node ->
            val num = node.seqStart
            val label = node.number.ifBlank { "Episodio $num" }
            Episode(
                id = "$animeId|$num",
                number = num,
                title = if (node.filler) "$label · Filler" else label,
                season = season,
            )
        }.sortedBy { it.number }
    }

    // ---------- streaming ----------

    private fun embedUrlFor(animeId: String, videoId: Int): String? {
        val url = "${baseUrl.trimEnd('/')}/anime/$animeId-x/$videoId"
        val props = runCatching { pageProps(url) }.getOrNull() ?: return null
        return props.optString("embedUrl").takeIf { it.isNotBlank() }
    }

    private fun serversForEpisode(animeId: String, seqStart: Int): List<Video.Server> {
        val (eps, _, _) = runCatching { episodesPage(animeId, seqStart) }.getOrNull()
            ?: return emptyList()
        val ep = eps.firstOrNull { it.seqStart == seqStart } ?: eps.firstOrNull() ?: return emptyList()
        return ep.videos.mapNotNull { v ->
            val embed = embedUrlFor(animeId, v.id) ?: return@mapNotNull null
            val lang = when (v.language.lowercase()) {
                "ita" -> "ITA"
                "jpn" -> "JPN"
                else -> v.language.uppercase()
            }
            Video.Server(id = embed, name = lang, src = embed)
        }.distinctBy { it.src }
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val animeId: String
        val seq: Int
        if ("|" in id) {
            animeId = id.substringBefore("|")
            seq = id.substringAfter("|").toIntOrNull() ?: 1
        } else {
            animeId = id
            seq = 1
        }
        return serversForEpisode(animeId, seq)
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val embed = server.src.ifBlank { server.id }
        val request = Request.Builder()
            .url(embed)
            .get()
            .header("User-Agent", UA)
            .header("Referer", "${baseUrl.trimEnd('/')}/")
            .header("Accept", "text/html,application/xhtml+xml")
            .build()
        val html = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("embed HTTP ${response.code}")
            response.body?.string().orEmpty()
        }

        // window.streams = [{"name":"Server1","active":true,"url":"https:\/\/vixcloud.cc\/playlist\/312224?ub=1"}]
        val streamUrl = Regex(""""url"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")
            ?.let { if (it.startsWith("http")) it else "https:$it" }

        // window.masterPlaylist.params token/expires/asn
        fun param(name: String): String? =
            Regex("""'$name'\s*:\s*'([^']*)'""").find(html)?.groupValues?.get(1)

        val token = param("token")
        val expires = param("expires")
        val asn = param("asn")
        val canFhd = html.contains("canPlayFHD = true") || html.contains("canPlayFHD=true")

        if (streamUrl != null && token != null) {
            val sep = if (streamUrl.contains("?")) "&" else "?"
            var hls = "$streamUrl${sep}token=$token&expires=${expires.orEmpty()}&asn=${asn.orEmpty()}"
            if (canFhd) hls += "&h=1"
            return Video(source = hls, type = MimeTypes.APPLICATION_M3U8)
        }

        // fallback: direct mp4 download link
        val mp4 = Regex("""window\.downloadUrl\s*=\s*'([^']+)'""").find(html)?.groupValues?.get(1)
        if (mp4 != null) {
            return Video(source = mp4.replace("\\/", "/"), type = MimeTypes.VIDEO_MP4)
        }
        throw java.io.IOException("no playable source in embed page")
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val genreId = id.filter { it.isDigit() }
        if (genreId.isBlank()) return ProviderDefaults.emptyGenre(id)
        val (shows, _) = archive("&genres[]=$genreId", page)
        return Genre(id = id, name = "", shows = shows)
    }

    override suspend fun getPeople(id: String, page: Int): People {
        if (page > 1) return ProviderDefaults.emptyPeople(id)
        return People(id = id, name = "", filmography = emptyList())
    }
}
