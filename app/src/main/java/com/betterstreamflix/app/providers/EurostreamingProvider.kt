package com.betterstreamflix.app.providers

import android.util.Log
import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.extractors.Extractor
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
import com.betterstreamflix.app.utils.SafegoResolver
import com.betterstreamflix.app.utils.TmdbUtils
import com.betterstreamflix.app.utils.UprotResolver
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
 * Eurostreaming — eurostream.beer (WordPress). The site exposes the full
 * catalog through the WP REST API (/wp-json/wp/v2/posts), including rendered
 * episode tables with direct hoster links (MaxStream / DeltaBit / MixDrop …).
 */
object EurostreamingProvider : Provider, ProviderConfigUrl {

    private const val TAG = "Eurostreaming"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // wp-json category ids (queried live 2026-11).
    private const val CAT_HOMEPAGE = 3279
    private const val CAT_FILM = 644
    private const val CAT_SERIE_ARCHIVE = 1253
    private const val CAT_SERIE_ONAIR = 647
    private const val CAT_ANIME = 642

    override val name = "Eurostreaming"
    override val defaultBaseUrl = "https://eurostream.beer/"
    override val baseUrl: String
        get() = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_URL)
            .ifBlank { defaultBaseUrl }
    override val changeUrlMutex = Mutex()
    override val logo: String
        get() = "https://www.google.com/s2/favicons?domain=eurostream.beer&sz=128"
    override val language = "it"

    override suspend fun onChangeUrl(forceRefresh: Boolean): String = changeUrlMutex.withLock { baseUrl }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .dns(DnsResolver.doh)
        .build()

    private fun api(): String = baseUrl.trimEnd('/') + "/wp-json/wp/v2"

    private fun fetchJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code} for $url")
            JSONObject(response.body?.string().orEmpty())
        }
    }

    private fun fetchArray(url: String): JSONArray {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw java.io.IOException("HTTP ${response.code} for $url")
            JSONArray(response.body?.string().orEmpty())
        }
    }

    private fun cleanTitle(raw: String): String =
        Jsoup.parse(raw).text().replace(Regex("\\s+"), " ").trim()

    private fun absUrl(path: String): String {
        if (path.startsWith("http")) return path
        return baseUrl.trimEnd('/') + "/" + path.trimStart('/')
    }

    private fun postToShow(post: JSONObject): Show? {
        val id = post.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val title = cleanTitle(post.optJSONObject("title")?.optString("rendered").orEmpty())
        if (title.isBlank()) return null
        val poster = post.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
            ?.optString("source_url")
            .orEmpty()
        val cats = post.optJSONArray("categories") ?: JSONArray()
        val isFilm = (0 until cats.length()).any { cats.optInt(it) == CAT_FILM }
        return if (isFilm) {
            Movie(id = id, title = title, poster = poster, providerName = name)
        } else {
            TvShow(id = id, title = title, poster = poster, providerName = name)
        }
    }

    private fun posts(categories: String, page: Int, perPage: Int = 24): List<Show> {
        val url = "${api()}/posts?categories=$categories&per_page=$perPage&page=$page" +
            "&_fields=id,link,title,categories,_embedded"
        return runCatching { fetchArray(url) }.getOrDefault(JSONArray()).let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { postToShow(arr.getJSONObject(i)) }.getOrNull()
            }
        }
    }

    private fun postDetail(id: String): JSONObject? {
        return runCatching {
            fetchJson("${api()}/posts/$id?_embed=1")
        }.getOrNull()
    }

    private fun contentFragment(post: JSONObject): org.jsoup.nodes.Document? {
        val html = post.optJSONObject("content")?.optString("rendered").orEmpty()
        if (html.isBlank()) return null
        return Jsoup.parseBodyFragment(html)
    }

    // ---------- season / episode parsing ----------

    private val ORDINALS = mapOf(
        "prima" to 1, "primo" to 1, "seconda" to 2, "secondo" to 2, "terza" to 3, "terzo" to 3,
        "quarta" to 4, "quarto" to 4, "quinta" to 5, "quinto" to 5, "sesta" to 6, "sesto" to 6,
        "settima" to 7, "settimo" to 7, "ottava" to 8, "ottavo" to 8, "nona" to 9, "nono" to 9,
        "decima" to 10, "decimo" to 10,
    )

    private fun seasonNumberFromTitle(title: String): Int {
        val digits = Regex("""\d+""").findAll(title).mapNotNull { it.value.toIntOrNull() }.toList()
        if (digits.isNotEmpty()) return digits.first()
        val lower = title.lowercase()
        ORDINALS.entries.firstOrNull { (k, _) -> Regex("\\b$k\\b").containsMatchIn(lower) }?.let { return it.value }
        if (lower.contains("fuori serie") || lower.contains("special")) return 0
        return -1
    }

    private data class EpisodeLine(val season: Int, val number: Int, val title: String, val links: List<Pair<String, String>>)

    /** Parse all episode lines from a post's rendered content (su-spoiler blocks). */
    private fun parseEpisodeLines(post: JSONObject): List<EpisodeLine> {
        val doc = contentFragment(post) ?: return emptyList()
        val out = mutableListOf<EpisodeLine>()
        doc.select(".su-spoiler").forEach { spoiler ->
            val season = seasonNumberFromTitle(spoiler.selectFirst(".su-spoiler-title")?.text().orEmpty())
            spoiler.select(".su-spoiler-content").forEach { content ->
                // Each episode is a chunk separated by <br>.
                val chunks = content.html().split(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE))
                chunks.forEach { chunk ->
                    val frag = Jsoup.parseBodyFragment(chunk)
                    val text = frag.text().replace(Regex("\\s+"), " ").trim()
                    val m = Regex("""^(\d+)\s*[×xX]\s*(\d+)\s*(.*)$""").find(text) ?: return@forEach
                    val epNum = m.groupValues[2].toIntOrNull() ?: return@forEach
                    var epTitle = m.groupValues[3]
                    val links = frag.select("a[href^=http]").mapNotNull { a ->
                        val href = a.attr("href")
                        val label = a.text().trim()
                        epTitle = epTitle.replace(label, "")
                        if (isVideoHost(href)) href to label.ifBlank { hostName(href) } else null
                    }
                    epTitle = epTitle.replace("—", "").replace(Regex("\\s+"), " ").trim()
                    if (links.isNotEmpty()) {
                        out += EpisodeLine(season, epNum, epTitle, links)
                    }
                }
            }
        }
        return out
    }

    private fun isVideoHost(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("wikipedia.org") || lower.contains("facebook.") ||
            lower.contains("t.me") || lower.contains("telegram") || lower.contains("mailto:")
        ) return false
        if (lower.startsWith(baseUrl.trimEnd('/').lowercase())) return false
        return lower.startsWith("http")
    }

    private fun hostName(url: String): String =
        runCatching { java.net.URI(url).host?.removePrefix("www.") ?: url }.getOrDefault(url)

    private fun detailServers(post: JSONObject): List<Video.Server> {
        val doc = contentFragment(post) ?: return emptyList()
        return doc.select("a[href^=http]").mapNotNull { a ->
            val href = a.attr("href")
            if (!isVideoHost(href)) return@mapNotNull null
            Video.Server(id = href, name = a.text().trim().ifBlank { hostName(href) }, src = href)
        }.distinctBy { it.src }
    }

    private fun serversForEpisode(post: JSONObject, seasonNum: Int, epNum: Int): List<Video.Server> {
        return parseEpisodeLines(post)
            .firstOrNull { it.season == seasonNum && it.number == epNum }
            ?.links
            ?.map { (href, label) -> Video.Server(id = href, name = label, src = href) }
            .orEmpty()
    }

    // ---------- Provider API ----------

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        runCatching {
            val featured = posts(CAT_HOMEPAGE.toString(), 1, 24)
            if (featured.isNotEmpty()) categories += Category(Category.FEATURED, featured)
        }
        runCatching {
            val films = posts(CAT_FILM.toString(), 1, 24).filterIsInstance<Movie>()
            if (films.isNotEmpty()) categories += Category("Film", films)
        }
        runCatching {
            val series = posts("$CAT_SERIE_ARCHIVE,$CAT_SERIE_ONAIR", 1, 24)
            if (series.isNotEmpty()) categories += Category("Serie TV", series)
        }
        runCatching {
            val anime = posts(CAT_ANIME.toString(), 1, 24)
            if (anime.isNotEmpty()) categories += Category("Anime", anime)
        }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        // WP REST search is occasionally CF-challenged; fall back to /?s= HTML.
        runCatching {
            val arr = fetchArray("${api()}/posts?search=$encoded&per_page=24&page=$page&_fields=id,link,title,categories,_embedded")
            val items = (0 until arr.length()).mapNotNull { i ->
                runCatching { postToShow(arr.getJSONObject(i)) }.getOrNull()
            }
            if (items.isNotEmpty()) return items
        }
        return runCatching {
            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/?s=$encoded")
                .get().header("User-Agent", UA).build()
            val doc = client.newCall(request).execute().use { Jsoup.parse(it.body?.string().orEmpty()) }
            doc.select("article a[href], .entry-title a[href], h2 a[href], h3 a[href]")
                .mapNotNull { a ->
                    val href = a.attr("href")
                    val title = a.text().trim()
                    if (href.isBlank() || title.isBlank() || !href.startsWith(baseUrl.trimEnd('/'))) return@mapNotNull null
                    // Try to recover the post id via slug lookup is expensive; use link as id fallback.
                    null
                }
        }.getOrDefault(emptyList())
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        return posts(CAT_FILM.toString(), page).filterIsInstance<Movie>()
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        return posts("$CAT_SERIE_ARCHIVE,$CAT_SERIE_ONAIR,$CAT_ANIME", page).filterIsInstance<TvShow>()
    }

    private fun posterOf(post: JSONObject): String =
        post.optJSONObject("_embedded")?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)?.optString("source_url").orEmpty()

    override suspend fun getMovie(id: String): Movie {
        val post = postDetail(id) ?: throw java.io.IOException("post $id not found")
        val title = cleanTitle(post.optJSONObject("title")?.optString("rendered").orEmpty())
        val tmdb = TmdbUtils.getMovie(title, language = language)
        return Movie(
            id = id,
            title = title.ifBlank { "Film $id" },
            poster = tmdb?.poster ?: posterOf(post),
            overview = tmdb?.overview
                ?: contentFragment(post)?.selectFirst("p")?.text()?.trim(),
            rating = tmdb?.rating,
            banner = tmdb?.banner,
            imdbId = tmdb?.imdbId,
            runtime = tmdb?.runtime,
            genres = tmdb?.genres ?: emptyList(),
            cast = emptyList(),
            trailer = tmdb?.trailer,
            providerName = name,
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val post = postDetail(id) ?: throw java.io.IOException("post $id not found")
        val title = cleanTitle(post.optJSONObject("title")?.optString("rendered").orEmpty())
        val tmdb = TmdbUtils.getTvShow(title, language = language)
        val seasons = parseEpisodeLines(post)
            .map { it.season }.distinct().filter { it >= 0 }.sorted()
            .map { n -> Season(id = "$id|$n", number = n) }
        return TvShow(
            id = id,
            title = title.ifBlank { "Serie $id" },
            poster = tmdb?.poster ?: posterOf(post),
            overview = tmdb?.overview
                ?: contentFragment(post)?.selectFirst("p")?.text()?.trim(),
            rating = tmdb?.rating,
            genres = tmdb?.genres ?: emptyList(),
            cast = emptyList(),
            seasons = seasons,
            banner = tmdb?.banner,
            imdbId = tmdb?.imdbId,
            trailer = tmdb?.trailer,
            runtime = tmdb?.runtime,
            providerName = name,
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val parts = seasonId.split("|")
        if (parts.size != 2) return emptyList()
        val postId = parts[0]
        val seasonNum = parts[1].toIntOrNull() ?: return emptyList()
        val post = postDetail(postId) ?: return emptyList()
        return parseEpisodeLines(post)
            .filter { it.season == seasonNum }
            .sortedBy { it.number }
            .map { line ->
                Episode(
                    id = "$postId|${line.season}x${line.number}",
                    number = line.number,
                    title = line.title.ifBlank { null },
                    season = Season(id = "$postId|${line.season}", number = line.season),
                )
            }
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        return try {
            val catId = id.substringAfterLast("/").substringBefore("?").toIntOrNull()
                ?: return ProviderDefaults.emptyGenre(id)
            Genre(id = id, name = "", shows = posts(catId.toString(), page))
        } catch (_: Exception) {
            ProviderDefaults.emptyGenre(id)
        }
    }

    override suspend fun getPeople(id: String, page: Int): People {
        if (page > 1) return ProviderDefaults.emptyPeople(id)
        return People(id = id, name = "", filmography = emptyList())
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val postId = id.substringBefore("|")
        val post = postDetail(postId) ?: return emptyList()
        return if ("x" in id.substringAfter("|", "")) {
            val seasonNum = id.substringAfter("|").substringBefore("x").toIntOrNull() ?: return emptyList()
            val epNum = id.substringAfter("x").substringBefore("|").toIntOrNull()
                ?: id.substringAfterLast("x").toIntOrNull() ?: return emptyList()
            serversForEpisode(post, seasonNum, epNum)
        } else {
            detailServers(post)
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val src = server.src.ifBlank { server.id }
        val target = when {
            SafegoResolver.canHandle(src) ->
                SafegoResolver.resolve(src)
                    ?: throw Exception("Safego resolution cancelled or failed")
            UprotResolver.canHandle(src) ->
                UprotResolver.resolve(src)
                    ?: throw Exception("Uprot resolution cancelled or failed")
            else -> src
        }
        return Extractor.extract(target, server.copy(src = target))
    }
}
