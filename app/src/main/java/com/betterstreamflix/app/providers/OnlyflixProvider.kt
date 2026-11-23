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

/**
 * Onlyflix (onlyflix.to) — WordPress site. Cards are server-rendered
 * (article.of-media-card). The player is a WP-AJAX plugin: detail pages
 * expose data-player-post-id / data-player-nonce / data-player-content-type,
 * and POST admin-ajax.php action=mcp_get_available_players returns embed
 * URLs (vidapi, vidfast, nontongo, ...), resolved by Extractor.extract.
 * TV episodes come from action=mcs_home_hero_tv_episodes.
 */
object OnlyflixProvider : Provider {

    override val name = "Onlyflix"
    override val language = "en"
    override val logo = "https://onlyflix.to/favicon.ico"
    override val baseUrl = "https://onlyflix.to"

    private const val AJAX = "https://onlyflix.to/wp-admin/admin-ajax.php"
    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .get()
        .build()

    private suspend fun getDoc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(request(url)).execute().use { response ->
            if (!response.isSuccessful) error("Onlyflix ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private suspend fun ajax(action: String, fields: Map<String, String>, referer: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val form = buildString {
                append("action=").append(action)
                fields.forEach { (k, v) ->
                    append('&').append(k).append('=')
                        .append(java.net.URLEncoder.encode(v, "UTF-8"))
                }
            }.toRequestBody("application/x-www-form-urlencoded".toMediaType())
            val req = Request.Builder()
                .url(AJAX)
                .header("User-Agent", UA)
                .header("Referer", referer)
                .post(form)
                .build()
            NetworkClient.default.newCall(req).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            }
        }

    private fun parseCards(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        doc.select("article.of-media-card").forEach { card ->
            val link = card.selectFirst("a.of-media-card__link[href], a[href]")
                ?: return@forEach
            val url = link.attr("href").takeIf { it.isNotBlank() } ?: return@forEach
            val rawLabel = link.attr("aria-label")
            val title = rawLabel.removePrefix("Open").trim().takeIf { it.isNotBlank() }
                ?: card.selectFirst(".of-media-card__title, h3, h2")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val poster = card.attr("data-of-lazy-poster").takeIf { it.isNotBlank() }
            val banner = card.attr("data-of-lazy-bg").takeIf { it.isNotBlank() } ?: poster
            val kind = card.attr("data-kind").lowercase()
            val isSeries = kind.contains("tv") || kind.contains("series") ||
                kind.contains("show")
            if (isSeries) {
                out.add(TvShow(id = url, title = title, poster = poster, banner = banner))
            } else {
                out.add(Movie(id = url, title = title, poster = poster, banner = banner))
            }
        }
        return out.distinctBy {
            when (it) {
                is Movie -> it.id
                is TvShow -> it.id
                else -> it
            }
        }
    }

    override suspend fun getHome(): List<Category> {
        val items = parseCards(getDoc(baseUrl))
        if (items.isEmpty()) return emptyList()
        val shows = items.filterIsInstance<TvShow>()
        val movies = items.filterIsInstance<Movie>()
        return listOfNotNull(
            if (movies.isNotEmpty()) Category(name = "Movies", list = movies) else null,
            if (shows.isNotEmpty()) Category(name = "Series", list = shows) else null,
        )
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/page/$page/?s=${java.net.URLEncoder.encode(query, "UTF-8")}"
        return parseCards(getDoc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        parseCards(getDoc("$baseUrl/movies/page/$page/")).filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        parseCards(getDoc("$baseUrl/series/page/$page/")).filterIsInstance<TvShow>()

    /** data-player-* attributes on a detail/episode page. */
    private fun playerMeta(doc: Document): Triple<String, String, String>? {
        val el = doc.selectFirst("[data-player-post-id]") ?: return null
        val postId = el.attr("data-player-post-id").takeIf { it.isNotBlank() } ?: return null
        val nonce = el.attr("data-player-nonce")
        val type = el.attr("data-player-content-type").ifBlank { "movie" }
        return Triple(postId, nonce, type)
    }

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" – ").substringBefore(" | ").trim()
        val poster = doc.selectFirst("[data-of-lazy-poster]")?.attr("data-of-lazy-poster")
            ?: doc.selectFirst("img[src*=posters], img[src*=uploads]")?.attr("src")
        val overview = doc.selectFirst("[data-overview]")?.attr("data-overview")
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".of-overview, .description, [itemprop=description]")
                ?.text()?.takeIf { it.isNotBlank() }
        return Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDoc(id)
        val meta = playerMeta(doc)
        val episodes = mutableListOf<Episode>()
        if (meta != null) {
            val (postId, nonce, _) = meta
            val resp = ajax(
                "mcs_home_hero_tv_episodes",
                mapOf("show_id" to postId, "nonce" to nonce),
                referer = id,
            )
            val data = resp?.optJSONObject("data")
            // Episode payloads may be grouped by season or flat.
            val sources = listOfNotNull(
                data?.optJSONArray("episodes"),
                data?.optJSONArray("seasons"),
                data?.optJSONObject("seasons"),
            )
            sources.forEach { node ->
                when (node) {
                    is org.json.JSONArray -> for (i in 0 until node.length()) {
                        parseEpisode(node.optJSONObject(i), id)?.let(episodes::add)
                    }
                    is JSONObject -> {
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val seasonArr = node.optJSONArray(keys.next()) ?: continue
                            for (i in 0 until seasonArr.length()) {
                                parseEpisode(seasonArr.optJSONObject(i), id)?.let(episodes::add)
                            }
                        }
                    }
                }
            }
        }
        if (episodes.isEmpty()) {
            episodes.add(Episode(id = id, number = 1))
        }
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" – ").substringBefore(" | ").trim()
        val poster = doc.selectFirst("[data-of-lazy-poster]")?.attr("data-of-lazy-poster")
            ?: doc.selectFirst("img[src*=posters]")?.attr("src")
        val season = Season(id = "$id|s1", number = 1, episodes = episodes)
        val tvShow = TvShow(
            id = id,
            title = title,
            overview = doc.selectFirst("[data-overview]")?.attr("data-overview")
                ?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
            seasons = listOf(season),
        )
        season.tvShow = tvShow
        episodes.forEach { it.tvShow = tvShow }
        return tvShow
    }

    private fun parseEpisode(obj: JSONObject?, showUrl: String): Episode? {
        obj ?: return null
        val url = obj.optString("url").takeIf { it.isNotBlank() } ?: return null
        val number = obj.optString("episode_number").ifBlank { obj.optString("number") }
            .toIntOrNull()
        val title = obj.optString("title").takeIf { it.isNotBlank() }
            ?: obj.optString("name").takeIf { it.isNotBlank() }
        return Episode(id = absolute(url), title = title, number = number ?: 0)
    }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.removeSuffix("|s1")
        return getTvShow(showId).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(id = id, name = "")

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    private suspend fun playersFor(pageUrl: String): List<Triple<String, String, String>> {
        val doc = getDoc(pageUrl)
        val (postId, nonce, type) = playerMeta(doc) ?: return emptyList()
        val resp = ajax(
            "mcp_get_available_players",
            mapOf("post_id" to postId, "type" to type, "nonce" to nonce),
            referer = pageUrl,
        ) ?: return emptyList()
        val players = resp.optJSONObject("data")?.optJSONArray("players")
            ?: return emptyList()
        val out = mutableListOf<Triple<String, String, String>>()
        for (i in 0 until players.length()) {
            val p = players.optJSONObject(i) ?: continue
            val url = p.optString("url").takeIf { it.isNotBlank() } ?: continue
            val name = p.optString("name").ifBlank { "Server ${i + 1}" }
            val quality = p.optString("quality").takeIf { it.isNotBlank() }
            val language = p.optString("language").takeIf { it.isNotBlank() }
            out.add(Triple("$name ${listOfNotNull(quality, language).joinToString(" ").trim()}".trim(), url, language.orEmpty()))
        }
        return out
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        return playersFor(id).map { (label, embedUrl, _) ->
            Video.Server(id = id, name = label, src = embedUrl)
        }.distinctBy { it.src }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val src = server.src.ifBlank { server.id }
        return Extractor.extract(src, server)
    }
}
