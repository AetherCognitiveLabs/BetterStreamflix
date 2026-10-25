package com.betterstreamflix.app.providers

import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.extractors.Extractor
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * TopCinema (topcinema.film) — Arabic WordPress streaming site. Movie watch
 * pages list li.server--item[data-id][data-server] entries whose names sit in
 * a child span; POSTing {id, i} to the theme's Ajaxat/Single/Server.php returns
 * an iframe pointing at a standard hoster embed resolved via the shared
 * Extractor pipeline. Series are unsupported: their /watch/ links redirect to
 * the dead topcinema.series domain.
 */
object TopcinemaProvider : Provider {

    override val name = "TopCinema"
    override val language = "ar"
    override val logo = "https://topcinema.film/wp-content/themes/movies2023/UI/images/logo.png"
    override val baseUrl = "https://topcinema.film"

    private const val AJAX = "https://topcinema.film/wp-content/themes/movies2023/Ajaxat/"
    private val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .get()
        .build()

    private suspend fun getDoc(url: String, referer: String = baseUrl): Document =
        withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(request(url, referer)).execute().use { response ->
                if (!response.isSuccessful) error("TopCinema ${response.code} for $url")
                Jsoup.parse(response.body?.string().orEmpty(), url)
            }
        }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun isSeries(url: String): Boolean = url.contains("/series/")

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        doc.select(".Small--Box").forEach { box ->
            val link = box.selectFirst("a[href]") ?: return@forEach
            val href = link.attr("abs:href").takeIf { it.isNotBlank() } ?: return@forEach
            if (!href.startsWith(baseUrl)) return@forEach
            if (href.contains("/category/") || href.contains("/genre/")
                || href.contains("/release-year/") || href.contains("/Quality/")
                || href.contains("/language/")
            ) return@forEach
            val title = link.attr("title").takeIf { it.isNotBlank() }
                ?: box.selectFirst(".Title h2, .title, h2")?.text()?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val img = box.selectFirst(".Poster img[src], .Poster img[data-src], img[data-src], img[src]")
            val poster = (img?.attr("data-src") ?: img?.attr("src"))
                ?.takeIf { it.isNotBlank() }?.let(::absolute)
            if (isSeries(href)) {
                out.add(TvShow(id = href, title = title, poster = poster, banner = poster))
            } else {
                out.add(Movie(id = href, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(getDoc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        val movies = itemsAt("/movies/")
        if (movies.isNotEmpty()) categories.add(Category(name = "Movies", list = movies))
        val recent = itemsAt("/recent/")
        if (recent.isNotEmpty()) categories.add(Category(name = "Recent", list = recent))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val suffix = if (page > 1) "page/$page/" else ""
        val url = "$baseUrl/${suffix}?s=${URLEncoder.encode(query, "UTF-8")}"
        return parseItems(getDoc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/movies/page/$page/").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/series/page/$page/").filterIsInstance<TvShow>()

    override suspend fun getMovie(id: String): Movie {
        val doc = getDoc(id)
        val title = doc.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" - ").substringBefore(" | ").trim()
        val poster = doc.selectFirst(".SingleInfo img[src], .Poster img[src], meta[property='og:image']")
            ?.let { it.attr("src").ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() }?.let(::absolute)
        val overview = doc.selectFirst(".Story, .story, [itemprop=description], meta[name=description]")
            ?.let { it.text().ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() }
        val year = doc.selectFirst("a[href*='/release-year/']")?.text()
            ?.let { Regex("""\d{4}""").find(it)?.value }
        return Movie(id = id, title = title, released = year, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow = TvShow(id = id, title = "")

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> = emptyList()

    override suspend fun getGenre(id: String, page: Int): Genre {
        val path = id.substringAfter(baseUrl).ifBlank { id }
        val items = itemsAt("${path.trimEnd('/')}/page/$page/")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    private fun watchUrlOf(id: String): String =
        if (id.endsWith("/watch/")) id else "${id.trimEnd('/')}/watch/"

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val doc = runCatching { getDoc(watchUrlOf(id)) }.getOrNull() ?: return emptyList()
        return doc.select("li.server--item[data-server]").mapNotNull { li ->
            val postId = li.attr("data-id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val index = li.attr("data-server").toIntOrNull() ?: return@mapNotNull null
            val label = li.selectFirst("span")?.text()?.takeIf { it.isNotBlank() }
                ?: "Server $index"
            Video.Server(id = "$postId|$index", name = label, src = watchUrlOf(id))
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val postId = server.id.substringBefore('|')
        val index = server.id.substringAfter('|').toIntOrNull() ?: 0
        val body = FormBody.Builder()
            .add("id", postId)
            .add("i", index.toString())
            .build()
        val req = Request.Builder()
            .url("${AJAX}Single/Server.php")
            .header("User-Agent", UA)
            .header("Referer", server.src.ifBlank { baseUrl })
            .header("X-Requested-With", "XMLHttpRequest")
            .post(body)
            .build()
        val html = withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(req).execute().use { response ->
                if (!response.isSuccessful) error("TopCinema ${response.code} for server $server")
                response.body?.string().orEmpty()
            }
        }
        val embed = Jsoup.parse(html, baseUrl).selectFirst("iframe[src]")
            ?.attr("src")?.takeIf { it.isNotBlank() }
            ?: error("TopCinema: no iframe for $postId#$index")
        return Extractor.extract(embed, server)
    }
}
