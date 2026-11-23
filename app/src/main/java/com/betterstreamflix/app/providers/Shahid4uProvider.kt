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
import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Shahid4u (shahidd4u.day; reached via shaiid4u.net and rotating mirrors) —
 * Arabic streaming site. The pages deliberately serve decoy /m/{hash} URLs
 * inside a `scraper-content` trap, and the real player markup only exists
 * after the site's JS + human-interaction beacon ran, so every document goes
 * through the shared CloudflareDocumentFetch WebView bypass which renders the
 * page for real. Only non-/m/ iframes are treated as stream sources.
 */
object Shahid4uProvider : Provider {

    override val name = "Shahid4u"
    override val language = "ar"
    override val logo = "https://shahidd4u.day/assets/images/logo.png"
    override val baseUrl = "https://shahidd4u.day"

    /**
     * Hosts the site commonly embeds; presence of any in the DOM means the
     * real (non-decoy) content has been rendered.
     */
    private val realEmbedRegex = Regex(
        """https?://[^"'\s]*(embed|player|voe|dood|mixdrop|upstream|vidtube|""" +
            """uqload|filemoon|streamwish|ok\.ru|dailymotion|vidmoly|listeamed)[^"'\s]*""",
        RegexOption.IGNORE_CASE,
    )

    private val fetcher = CloudflareDocumentFetch(
        host = "shahidd4u.day",
        hasUsableContent = { html ->
            // The scraper-trap decoys stay in the DOM next to real content —
            // "usable" means a genuine embed is present, or the page simply
            // has no trap (catalog/search pages).
            val decoyOnly = html.contains("scraper-content") &&
                !realEmbedRegex.containsMatchIn(html)
            !decoyOnly && html.length > 5_000
        },
    )

    private suspend fun doc(url: String): Document = fetcher.get(url)

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> baseUrl + url
        else -> "$baseUrl/$url"
    }

    private fun isEpisodeLink(href: String): Boolean = href.contains("/episode/")
    private fun isFilmLink(href: String): Boolean = href.contains("/film/")

    /** Card title: prefer explicit title attr, fall back to the slug. */
    private fun titleOf(anchor: Element, href: String): String? =
        anchor.attr("title").takeIf { it.isNotBlank() }
            ?: anchor.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: anchor.text().takeIf { it.isNotBlank() }
            ?: href.trimEnd('/').substringAfterLast('/')
                .replace('-', ' ')
                .takeIf { it.isNotBlank() }

    private fun posterOf(anchor: Element): String? {
        val img = anchor.selectFirst("img[data-src], img[src]")
            ?: anchor.parent()?.selectFirst("img[data-src], img[src]")
        return (img?.attr("data-src") ?: img?.attr("src"))
            ?.takeIf { it.isNotBlank() && !it.contains("/m/") && !it.contains("placeholder") }
            ?.let(::absolute)
    }

    private fun parseItems(doc: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        val seen = mutableSetOf<String>()
        doc.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            if (!isEpisodeLink(href) && !isFilmLink(href)) return@forEach
            if (!seen.add(href)) return@forEach
            // Episodes are shown inside series detail pages — for catalog cards
            // a bare /episode/ link is itself playable; /film/ is a movie.
            val title = titleOf(a, href) ?: return@forEach
            val poster = posterOf(a)
            if (isFilmLink(href)) {
                out.add(Movie(id = href, title = title, poster = poster, banner = poster))
            } else {
                out.add(TvShow(id = href, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(doc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val items = itemsAt("/")
        return if (items.isEmpty()) emptyList()
        else listOf(Category(name = "Latest", list = items))
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        val url = "$baseUrl/?s=${URLEncoder.encode(query, "UTF-8")}" +
            if (page > 1) "&paged=$page" else ""
        return parseItems(doc(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/category/افلام-اجنبي/?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/series?page=$page").filterIsInstance<TvShow>()

    override suspend fun getMovie(id: String): Movie {
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").trim()
        val poster = d.selectFirst(".poster img[src], img.poster-image[src], meta[property='og:image']")
            ?.let { it.attr("src").ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() && !it.contains("/m/") }
            ?.let(::absolute)
        val overview = d.selectFirst(".story, .description, [itemprop=description], meta[name=description]")
            ?.let { it.text().ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() }
        return Movie(id = id, title = title, overview = overview, poster = poster, banner = poster)
    }

    override suspend fun getTvShow(id: String): TvShow {
        // Episode detail pages carry a watch button to /watch/{slug}; we expose
        // the single episode as a one-episode show so playback works the same.
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").trim()
        val poster = d.selectFirst(".poster img[src], meta[property='og:image']")
            ?.let { it.attr("src").ifBlank { it.attr("content") } }
            ?.takeIf { it.isNotBlank() && !it.contains("/m/") }
            ?.let(::absolute)
        val episode = Episode(
            id = id,
            title = title,
            number = Regex("""الحلقة-?(\d+)|الحلقة\s+(\d+)""").find(id)
                ?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
                ?.toIntOrNull() ?: 1,
            poster = poster,
        )
        val season = Season(id = "$id|s1", number = 1, episodes = listOf(episode))
        val tvShow = TvShow(
            id = id,
            title = title,
            overview = d.selectFirst(".story, .description")?.text()?.takeIf { it.isNotBlank() },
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
        val items = itemsAt("${id.substringAfter(baseUrl).trimEnd('/')}?page=$page")
        return Genre(
            id = id,
            name = id.substringAfterLast('/').ifBlank { "" },
            shows = items.filterIsInstance<com.betterstreamflix.app.models.Show>(),
        )
    }

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    /** Detail pages link the real player at /watch/{slug}. */
    private fun watchUrlOf(id: String, doc: Document?): String {
        doc?.selectFirst("a[href*='/watch/']")?.attr("abs:href")
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val slug = id.trimEnd('/').substringAfterLast('/')
        return "$baseUrl/watch/$slug"
    }

    /**
     * Real stream sources are iframes (or anchor embeds) whose src is an
     * external hoster — the /m/{hash} decoys and same-origin links are skipped.
     */
    private fun realEmbeds(doc: Document): List<String> {
        val out = LinkedHashSet<String>()
        doc.select("iframe[src]").forEach { f ->
            val src = f.attr("src")
            if (src.startsWith("http") && !src.contains("/m/") &&
                !src.contains("shahidd4u") && !src.contains("youtube")
            ) out.add(src)
        }
        doc.select("[data-url], [data-embed], [data-src]").forEach { el ->
            listOf("data-url", "data-embed", "data-src").forEach { attr ->
                val v = el.attr(attr)
                if (v.startsWith("http") && !v.contains("/m/") &&
                    !v.contains("shahidd4u") && !v.contains("youtube") &&
                    !v.endsWith(".jpg") && !v.endsWith(".png") && !v.endsWith(".webp")
                ) out.add(v)
            }
        }
        return out.toList()
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val detail = runCatching { doc(id) }.getOrNull()
        val watchUrl = watchUrlOf(id, detail)
        val watchDoc = (if (watchUrl == id) detail else runCatching { doc(watchUrl) }.getOrNull())
            ?: return emptyList()
        return realEmbeds(watchDoc).mapIndexed { i, embed ->
            Video.Server(id = embed, name = "Shahid4u ${i + 1}", src = embed)
        }
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val src = server.src.ifBlank { server.id }
        return Extractor.extract(src, server)
    }
}
