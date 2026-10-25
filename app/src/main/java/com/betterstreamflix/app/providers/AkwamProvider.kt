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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Akwam (akwam.ss, reached via ak.sv and mirror domains) — Arabic movie/series
 * catalog. Detail pages list per-quality download links pointing at
 * /download/{fileId}/{contentId}/{slug} pages which expose direct MP4 files on
 * downet.net, so streams play without any hoster extractor.
 */
object AkwamProvider : Provider {

    override val name = "Akwam"
    override val language = "ar"
    override val logo = "https://akwam.ss/assets/images/logo.png"
    override val baseUrl = "https://akwam.ss"

    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private val fileLinkRegex = Regex("""https?://[^"'\s]+\.(?:mp4|mkv)""")

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .get()
        .build()

    private suspend fun getDoc(url: String, referer: String = baseUrl): Document =
        withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(request(url, referer)).execute().use { response ->
                if (!response.isSuccessful) error("Akwam ${response.code} for $url")
                Jsoup.parse(response.body?.string().orEmpty(), url)
            }
        }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun titleFromSlug(url: String): String =
        url.trimEnd('/').substringAfterLast('/')
            .replace('-', ' ')
            .takeIf { it.isNotBlank() } ?: ""

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        doc.select(".entry-box").forEach { box ->
            val link = box.selectFirst(".entry-image a.box[href], a[href*='/movie/'], a[href*='/series/']")
                ?: return@forEach
            val href = link.attr("href").takeIf { it.isNotBlank() } ?: return@forEach
            if (!href.contains("/movie/") && !href.contains("/series/")) return@forEach
            val url = absolute(href)
            val title = box.selectFirst(".entry-title")?.text()?.takeIf { it.isNotBlank() }
                ?: link.attr("title").takeIf { it.isNotBlank() }
                ?: titleFromSlug(href).takeIf { it.isNotBlank() }
                ?: return@forEach
            val img = box.selectFirst("img[data-src], img[src]")
            val poster = (img?.attr("data-src") ?: img?.attr("src"))
                ?.takeIf { it.isNotBlank() && !it.contains("placeholder") }
                ?.let(::absolute)
            if (href.contains("/series/")) {
                out.add(TvShow(id = url, title = title, poster = poster, banner = poster))
            } else {
                out.add(Movie(id = url, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(getDoc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        val movies = itemsAt("/movies")
        if (movies.isNotEmpty()) categories.add(Category(name = "Movies", list = movies))
        val series = itemsAt("/series")
        if (series.isNotEmpty()) categories.add(Category(name = "Series", list = series))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page"
        return parseItems(getDoc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/movies?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/series?page=$page").filterIsInstance<TvShow>()

    private fun detailPoster(doc: Document): String? =
        doc.selectFirst(".entry-image img[src], .poster img[src], meta[property='og:image']")
            ?.let { it.attr("src").ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() }
            ?.let(::absolute)

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim()
        val poster = detailPoster(doc)
        val overview = doc.selectFirst(".sub-desc, .description, [itemprop=description]")
            ?.text()?.takeIf { it.isNotBlank() }
        val year = Regex("""\b(19|20)\d{2}\b""").find(doc.selectFirst(".entry-content, body")?.text().orEmpty())
            ?.value
        return Movie(id = id, title = title, released = year, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").trim()
        val poster = detailPoster(doc)
        val episodes = doc.select("#series-episodes a[href*='/episode/'], a[href*='/episode/']")
            .mapIndexedNotNull { index, a ->
                val href = a.attr("href").takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                val epUrl = absolute(href)
                val epNum = Regex("""الحلقة-(\d+)|/(\d+)$""").find(href)
                    ?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
                    ?.toIntOrNull() ?: (index + 1)
                Episode(
                    id = epUrl,
                    title = a.text().takeIf { it.isNotBlank() },
                    number = epNum,
                )
            }
            .distinctBy { it.id }
            .sortedBy { it.number }
        val season = Season(id = "$id|s1", number = 1, episodes = episodes)
        val tvShow = TvShow(
            id = id,
            title = title,
            overview = doc.selectFirst(".sub-desc, .description, [itemprop=description]")
                ?.text()?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
            seasons = listOf(season),
        )
        season.tvShow = tvShow
        episodes.forEach { it.tvShow = tvShow }
        return tvShow
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.removeSuffix("|s1")
        return getTvShow(showId).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val items = itemsAt("${id.substringAfter(baseUrl)}?page=$page")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    /**
     * Collects the per-file download links from a movie or episode page. Each
     * link sits inside a block tagged with data-server/data-quality which we
     * surface as the server label.
     */
    private fun downloadLinks(doc: Document): List<Video.Server> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<Video.Server>()
        doc.select("a[href*='/download/']").forEach { a ->
            val url = absolute(a.attr("href")).takeIf { seen.add(it) } ?: return@forEach
            val block = a.parents().firstOrNull { it.hasAttr("data-quality") }
            val quality = block?.selectFirst(".label")?.text()?.takeIf { it.isNotBlank() }
                ?: block?.attr("data-quality")?.takeIf { it.isNotBlank() }
            out.add(Video.Server(id = url, name = "Akwam ${quality ?: "Direct"}", src = url))
        }
        return out
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> =
        runCatching { downloadLinks(getDoc(id)) }.getOrDefault(emptyList())

    override suspend fun getVideo(server: Video.Server): Video {
        val pageUrl = server.src.ifBlank { server.id }
        val doc = getDoc(pageUrl, referer = baseUrl)
        val mp4 = doc.select("a[href]").map { it.attr("href") }
            .firstOrNull { it.contains("downet.net") || fileLinkRegex.matches(it) }
            ?: fileLinkRegex.find(doc.html())?.value
            ?: error("Akwam: no file link on $pageUrl")
        return Video(
            source = mp4,
            headers = mapOf(
                "User-Agent" to UA,
                "Referer" to pageUrl,
            ),
        )
    }
}
