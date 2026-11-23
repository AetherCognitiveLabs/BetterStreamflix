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
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Vostfree (vostfree.ws) — French DLE anime site (VF/VOSTFR). Detail posts
 * live on the ipv4.vostfree.ws mirror ({newsId}-{slug}.html). Episodes are
 * grouped in .button_box#buttons_N containers; each episode exposes several
 * servers as .new_player_{type} divs whose embed data sits in hidden
 * #content_{playerId} elements — no AJAX round-trip required. Server types
 * map to extractor-friendly hosts: sibnet / uqload / voe / vudeo / mp4upload.
 */
object VostfreeProvider : Provider {

    override val name = "Vostfree"
    override val language = "fr"
    override val logo = "https://vostfree.ws/templates/Animix/images/logo.png"
    override val baseUrl = "https://vostfree.ws"

    private const val MIRROR = "https://ipv4.vostfree.ws"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"

    private suspend fun doc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", UA).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private fun parseItems(d: Document): List<TvShow> {
        val out = mutableListOf<TvShow>()
        val seen = mutableSetOf<String>()
        d.select("a[title][href]").forEach { a ->
            val href = a.attr("abs:href")
            if (!href.contains("vostfree.ws/") || !href.endsWith(".html")) return@forEach
            if (!seen.add(href)) return@forEach
            val img = a.selectFirst("img[src]") ?: a.parent()?.selectFirst("img[src]")
            val poster = img?.attr("abs:src")?.takeIf { it.isNotBlank() }
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: return@forEach
            out.add(TvShow(id = href, title = title, poster = poster, banner = poster))
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<TvShow> =
        runCatching { parseItems(doc("$baseUrl$path")) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        runCatching {
            val d = doc(baseUrl)
            val all = parseItems(d)
            if (all.isNotEmpty()) categories.add(Category(name = "Nouveautés", list = all.take(40)))
        }
        val vostfr = itemsAt("/animes-vostfr/")
        if (vostfr.isNotEmpty()) categories.add(Category(name = "Animes VOSTFR", list = vostfr))
        val vf = itemsAt("/animes-vf/")
        if (vf.isNotEmpty()) categories.add(Category(name = "Animes VF", list = vf))
        val films = itemsAt("/films-vf-vostfr/")
        if (films.isNotEmpty()) categories.add(Category(name = "Films", list = films))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/index.php?do=search&subaction=search&search_start=${(page - 1).coerceAtLeast(0)}&full_search=0&result_from=${(page - 1).coerceAtLeast(0) * 30 + 1}&story=${URLEncoder.encode(query, "UTF-8")}"
        return parseItems(doc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/films-vf-vostfr/page/$page/").map { it.toMovie() }

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/animes-vostfr/page/$page/")

    private fun TvShow.toMovie() = Movie(
        id = id, title = title, overview = overview,
        poster = poster, banner = banner,
    )

    override suspend fun getMovie(id: String): Movie {
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").substringBefore("«").trim()
        val poster = d.selectFirst(".movie-poster img[src], .fposter img[src], img[src*='/uploads/posts/']")
            ?.attr("abs:src")
        return Movie(id = id, title = title, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").substringBefore("«").trim()
        val poster = d.selectFirst(".movie-poster img[src], .fposter img[src], img[src*='/uploads/posts/']")
            ?.attr("abs:src")
        val overview = d.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }

        val episodes = d.select(".new_player_selector option[value^=buttons_]")
            .mapNotNull { opt ->
                val epNum = Regex("""\d+""").findAll(opt.text()).lastOrNull()?.value?.toIntOrNull()
                    ?: opt.attr("value").removePrefix("buttons_").toIntOrNull()
                    ?: return@mapNotNull null
                Episode(
                    id = "$id|${opt.attr("value")}",
                    title = opt.text().takeIf { it.isNotBlank() },
                    number = epNum,
                    poster = poster,
                )
            }
            .sortedBy { it.number }
            .ifEmpty {
                listOf(Episode(id = "$id|buttons_1", title = title, number = 1, poster = poster))
            }

        val season = Season(id = "$id|s1", number = 1, episodes = episodes)
        val show = TvShow(
            id = id,
            title = title,
            overview = overview,
            poster = poster,
            banner = poster,
            seasons = listOf(season),
        )
        season.tvShow = show
        episodes.forEach { it.tvShow = show; it.season = season }
        return show
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("|s")
        return getTvShow(showId).seasons.firstOrNull()?.episodes ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(
        id = id,
        name = id.substringAfterLast('/').ifBlank { "" },
        shows = itemsAt("${id.substringAfter(baseUrl).trimEnd('/')}/page/$page/")
            .filterIsInstance<com.betterstreamflix.app.models.Show>(),
    )

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    private fun serverUrl(type: String, content: String): String? = when {
        type.contains("vip") -> content.takeIf { it.startsWith("http") }
        type.contains("uqload") -> "https://uqload.io/embed-$content.html"
        type.contains("sibnet") -> "https://video.sibnet.ru/shell.php?videoid=$content"
        type.contains("myvi") -> "https://myvi.ru/player/embed/html/$content"
        type.contains("mp4") -> "https://www.mp4upload.com/embed-$content.html"
        type.contains("uptostream") -> "https://uptostream.com/iframe/$content"
        else -> content.takeIf { it.startsWith("http") }
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val pageUrl = id.substringBefore('|')
        val buttonId = id.substringAfter('|', "buttons_1")
        val d = doc(pageUrl)
        val box = d.selectFirst("#$buttonId") ?: return emptyList()
        val servers = mutableListOf<Video.Server>()
        box.select("div[id^=player_]").forEach { div ->
            val playerId = div.attr("id")
            val type = div.attr("class")
            val label = div.text().takeIf { it.isNotBlank() } ?: type
            val content = d.selectFirst("#content_$playerId")?.html()?.trim()
                ?.replace(Regex("""\)+$"""), "")
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val url = serverUrl(type, content) ?: return@forEach
            servers.add(
                Video.Server(
                    id = "$playerId|$type|$content",
                    name = "Vostfree $label",
                    src = url,
                )
            )
        }
        return servers
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val parts = server.id.split('|')
        val url = server.src.takeIf { it.isNotBlank() }
            ?: (if (parts.size == 3) serverUrl(parts[1], parts[2]) else null)
            ?: error("$name: bad server id")
        return runCatching { Extractor.extract(url, server) }
            .getOrElse { error("$name: no extractor for $url") }
    }
}
