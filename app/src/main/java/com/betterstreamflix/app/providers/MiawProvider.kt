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
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Miaw (miaw.tv) — French Next.js streaming site with full SSR. Catalog
 * cards link to /film/{slug} and /series/{slug}; episode pages live at
 * /series/{slug}/episode/{ep}/saison/{season}. Search is a public JSON
 * endpoint (/api/search?q=). Players are declared server-side via
 * data-player-entry / data-player-label attributes and resolve to hoster
 * embeds (vidzy.org/movie/{tmdb}/vf, vidzy.org/serie/{tmdb}/{s}/{e}/{lang})
 * that the shared VidzyExtractor handles.
 */
object MiawProvider : Provider {

    override val name = "Miaw"
    override val language = "fr"
    override val logo = "https://miaw.tv/favicon.ico"
    override val baseUrl = "https://miaw.tv"

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
    private const val TMDB_IMG = "https://image.tmdb.org/t/p/w342"

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", UA).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            response.body?.string().orEmpty()
        }
    }

    private suspend fun doc(url: String): Document = Jsoup.parse(get(url), url)

    private fun parseItems(d: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        val seen = mutableSetOf<String>()
        d.select("a.card-link[href], a[href^='/film/'], a[href^='/series/']").forEach { a ->
            val href = a.attr("href")
            if (!seen.add(href)) return@forEach
            val kind = when {
                href.startsWith("/film/") -> "movie"
                href.startsWith("/series/") -> "series"
                else -> return@forEach
            }
            if (href.contains("/episode/")) return@forEach
            val img = a.selectFirst("img[src]")
            val poster = img?.attr("src")?.takeIf { it.isNotBlank() }
            val title = img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text().trim().lines().firstOrNull { it.isNotBlank() }
                ?: return@forEach
            val id = "$baseUrl$href"
            out.add(
                if (kind == "movie") Movie(id = id, title = title, poster = poster, banner = poster)
                else TvShow(id = id, title = title, poster = poster, banner = poster)
            )
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(doc("$baseUrl$path")) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        itemsAt("/films").takeIf { it.isNotEmpty() }
            ?.let { categories.add(Category(name = "Films", list = it)) }
        itemsAt("/series").takeIf { it.isNotEmpty() }
            ?.let { categories.add(Category(name = "Séries", list = it)) }
        itemsAt("/animes").takeIf { it.isNotEmpty() }
            ?.let { categories.add(Category(name = "Animes", list = it)) }
        itemsAt("/documentaires").takeIf { it.isNotEmpty() }
            ?.let { categories.add(Category(name = "Documentaires", list = it)) }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank() || page > 1) return emptyList()
        val json = runCatching {
            JSONObject(get("$baseUrl/api/search?q=${URLEncoder.encode(query, "UTF-8")}"))
        }.getOrNull() ?: return emptyList()
        val titles = json.optJSONObject("data")?.optJSONArray("titles") ?: return emptyList()
        return (0 until titles.length()).mapNotNull { i ->
            val t = titles.optJSONObject(i) ?: return@mapNotNull null
            if (!t.optBoolean("available", true)) return@mapNotNull null
            val slug = t.optString("slug").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = t.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val poster = t.optString("posterPath")
                .takeIf { it.isNotBlank() }?.let { "$TMDB_IMG$it" }
            when (t.optString("kind")) {
                "movie" -> Movie(id = "$baseUrl/film/$slug", title = title, poster = poster, banner = poster)
                "series" -> TvShow(id = "$baseUrl/series/$slug", title = title, poster = poster, banner = poster)
                else -> null
            }
        }
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/films?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/series?page=$page").filterIsInstance<TvShow>()

    private fun metaTitle(d: Document): String =
        d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore("·").substringBefore("|").trim()

    override suspend fun getMovie(id: String): Movie {
        val d = doc(id)
        val poster = d.selectFirst("meta[property='og:image']")?.attr("content")
            ?: d.selectFirst("img[src*='image.tmdb.org']")?.attr("src")
        return Movie(
            id = id,
            title = metaTitle(d),
            overview = d.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val d = doc(id)
        val poster = d.selectFirst("meta[property='og:image']")?.attr("content")
            ?: d.selectFirst("img[src*='image.tmdb.org']")?.attr("src")
        val slug = id.substringAfterLast('/')
        val seasons = mutableListOf<Season>()
        d.select("a[href]").forEach { a ->
            val href = a.attr("href")
            val m = Regex("""/series/$slug/episode/(\d+)/saison/(\d+)""").find(href) ?: return@forEach
            val epNum = m.groupValues[1].toIntOrNull() ?: return@forEach
            val seasonNum = m.groupValues[2].toIntOrNull() ?: return@forEach
            val seasonId = "$id|s$seasonNum"
            var season = seasons.firstOrNull { it.id == seasonId }
            if (season == null) {
                season = Season(id = seasonId, number = seasonNum, episodes = mutableListOf())
                seasons.add(season)
            }
            val eps = (season.episodes as? MutableList<Episode>)
                ?: season.episodes.toMutableList().also { season.episodes = it }
            if (eps.none { it.number == epNum }) {
                eps.add(
                    Episode(
                        id = "$baseUrl/series/$slug/episode/$epNum/saison/$seasonNum",
                        number = epNum,
                        title = a.text().takeIf { it.isNotBlank() },
                        poster = poster,
                    )
                )
            }
        }
        if (seasons.isEmpty()) {
            seasons.add(
                Season(
                    id = "$id|s1", number = 1,
                    episodes = listOf(Episode(id = id, number = 1, poster = poster)),
                )
            )
        }
        seasons.sortBy { it.number }
        seasons.forEach { s -> (s.episodes as? MutableList)?.sortBy { it.number } }
        val show = TvShow(
            id = id,
            title = metaTitle(d),
            overview = d.selectFirst("meta[name=description]")?.attr("content")
                ?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = poster,
            seasons = seasons,
        )
        seasons.forEach { s ->
            s.tvShow = show
            s.episodes.forEach { it.tvShow = show; it.season = s }
        }
        return show
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("|s")
        return getTvShow(showId).seasons.firstOrNull { it.id == seasonId }?.episodes
            ?: emptyList()
    }

    override suspend fun getGenre(id: String, page: Int): Genre = Genre(
        id = id,
        name = id.substringAfterLast('/').ifBlank { "" },
        shows = itemsAt("${id.substringAfter(baseUrl)}?page=$page")
            .filterIsInstance<com.betterstreamflix.app.models.Show>(),
    )

    override suspend fun getPeople(id: String, page: Int): People = People(id = id, name = "")

    private fun watchUrlOf(id: String): String = when {
        id.contains("/film/") && !id.endsWith("/regarder") -> "${id.trimEnd('/')}/regarder"
        else -> id
    }

    private val embedRegex = Regex(
        """https?://(?:www\.)?(?:vidzy\.org|miwav\.net)/(?:movie|serie|e|embed)/[^"'\s\\<>]+""",
        RegexOption.IGNORE_CASE,
    )

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val d = doc(watchUrlOf(id))
        val servers = mutableListOf<Video.Server>()
        val embeds = embedRegex.findAll(d.html())
            .map { it.value.replace("\\u0026", "&").replace("&amp;", "&") }
            .distinct()
            .toList()
        val labels = d.select("[data-player-label]")
            .mapNotNull { it.attr("data-player-label").takeIf { l -> l.isNotBlank() } }
        embeds.forEachIndexed { i, url ->
            servers.add(
                Video.Server(
                    id = url,
                    name = labels.getOrNull(i) ?: "Miaw ${i + 1}",
                    src = url,
                )
            )
        }
        return servers
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val url = server.src.takeIf { it.isNotBlank() } ?: server.id
        return runCatching { Extractor.extract(url, server) }
            .getOrElse { error("$name: no extractor for $url") }
    }
}
