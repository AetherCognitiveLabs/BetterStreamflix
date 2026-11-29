package com.betterstreamflix.app.providers

import androidx.core.net.toUri
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import com.betterstreamflix.app.utils.UserPreferences

import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.extractors.Extractor
import com.betterstreamflix.app.models.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

object TioAnimeProvider : Provider, ProviderConfigUrl {
    override val name = "TioAnime"
    override val defaultBaseUrl = "https://tioanime.top"
    override val baseUrl: String
        get() = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_URL).ifBlank { defaultBaseUrl }
    override val changeUrlMutex = Mutex()

    override suspend fun onChangeUrl(forceRefresh: Boolean): String = changeUrlMutex.withLock {
        baseUrl
    }
    override val logo = "$baseUrl/images/tioanime-icon.png"
    override val language = "es"

    private val fetcher by lazy {
        CloudflareDocumentFetch(host = baseUrl.toUri().host ?: "tioanime.top")
    }

    private suspend fun page(url: String): Document = fetcher.get(url)

    override suspend fun getHome(): List<Category> {
        val document = page(baseUrl)
        return buildList {
            homeEpisodes(document).takeIf { it.isNotEmpty() }
                ?.let { add(Category("Últimos episodios", it)) }
            homeSeries(document).takeIf { it.isNotEmpty() }
                ?.let { add(Category("Últimas series", it)) }
        }
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return GENRES
        val url = "$baseUrl/buscar".toHttpUrl().newBuilder()
            .addQueryParameter("q", query).build().toString()
        return parseCards(page(url))
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        parseCards(directoryPage(page)).filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        parseCards(directoryPage(page)).filterIsInstance<TvShow>()

    override suspend fun getMovie(id: String): Movie {
        val slug = normalizeSlug(id)
        val details = details(page(animeUrl(slug)), slug)
        return Movie(
            id = slug, title = details.title, overview = details.overview,
            poster = details.poster, banner = details.poster, genres = details.genres,
            recommendations = details.recommendations
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val slug = normalizeSlug(id)
        val details = details(page(animeUrl(slug)), slug)
        return TvShow(
            id = slug, title = details.title, overview = details.overview,
            poster = details.poster, banner = details.poster,
            seasons = listOf(Season("$slug|s1", 1, "Episodios", details.poster)),
            genres = details.genres, recommendations = details.recommendations
        )
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val slug = seasonId.substringBefore('|').ifBlank { seasonId }
        return episodes(page(animeUrl(normalizeSlug(slug))))
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        val url = if (id.startsWith("http")) id else "$baseUrl/genero/${normalizeSlug(id)}"
        val paged = url.toHttpUrl().newBuilder()
            .addQueryParameter("p", page.coerceAtLeast(1).toString()).build().toString()
        return Genre(
            id, id.substringAfter("/genero/").ifBlank { id }
                .replace('-', ' ').replaceFirstChar { it.uppercase() },
            parseCards(page(paged)).mapNotNull { it as? Show }
        )
    }

    override suspend fun getPeople(id: String, page: Int): People =
        throw UnsupportedOperationException("TioAnime does not expose people pages")

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        var document = page(absolute(id))
        if (document.select("a.play-video[data-player]").isEmpty()) {
            val firstEpisode = document.selectFirst("a[href*='/ver/']")?.attr("abs:href")
                ?: return emptyList()
            document = page(firstEpisode)
        }
        return document.select("a.play-video[data-player]").mapNotNull { a ->
            val encoded = a.attr("data-player").trim()
            if (encoded.isBlank()) return@mapNotNull null
            val url = runCatching {
                String(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT))
            }.getOrNull()?.trim().orEmpty()
            if (url.isBlank() || !url.startsWith("http")) return@mapNotNull null
            val label = a.text().trim().ifBlank { "Server" }
            if (SUPPORTED_SERVERS.none { it.equals(label, true) }) return@mapNotNull null
            Video.Server(url, label, url)
        }.distinctBy { it.id }
    }

    override suspend fun getVideo(server: Video.Server): Video =
        Extractor.extract(server.src.ifBlank { server.id }, server)

    // ---- catalog --------------------------------------------------------

    private suspend fun directoryPage(page: Int): Document {
        val url = "$baseUrl/animes".toHttpUrl().newBuilder()
            .addQueryParameter("p", page.coerceAtLeast(1).toString()).build().toString()
        return page(url)
    }

    /** Anime cards: `a[href*='/anime/']` wrapping `.series`/`.tarjeta` + title + optional type tag. */
    private fun parseCards(document: Document): List<AppAdapter.Item> =
        document.select("a[href*='/anime/']").mapNotNull { a ->
            val href = a.attr("abs:href")
            if (href.isBlank() || isAsset(href)) return@mapNotNull null
            val slug = slugFromAnime(href)
            if (slug.isBlank()) return@mapNotNull null
            val title = a.selectFirst("h2,h3")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@mapNotNull null
            val poster = image(a.selectFirst("img")?.let {
                it.attr("data-src").ifBlank { it.attr("src") }
            })
            val type = a.selectFirst("span.opacity-75, .info_cap span, .seriedetails span")?.text()
            if (isMovieType(type)) Movie(slug, title, poster = poster)
            else TvShow(slug, title, poster = poster)
        }.distinctBy {
            when (it) {
                is Movie -> "m:${it.id}"
                is TvShow -> "t:${it.id}"
                else -> it.toString()
            }
        }

    private fun isMovieType(type: String?): Boolean =
        type?.contains("pelicul", ignoreCase = true) == true

    /** Homepage "Añadidos recientemente" — latest episode cards linking to /ver/. */
    private fun homeEpisodes(document: Document): List<TvShow> =
        document.select("a[href*='/ver/']").mapNotNull { a ->
            val href = a.attr("abs:href")
            val slug = slugFromVer(href) ?: return@mapNotNull null
            val title = a.selectFirst("h3")?.text()?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: a.selectFirst("img")?.attr("alt")?.trim()
            TvShow(slug, title.orEmpty(), poster = image(posterSrc(a)))
        }.distinctBy { it.id }.take(24)

    /** Homepage "Series recientes" — anime cards linking to /anime/. */
    private fun homeSeries(document: Document): List<TvShow> =
        parseCards(document).filterIsInstance<TvShow>().take(24)

    private fun posterSrc(a: Element): String? =
        a.selectFirst("img")?.let { it.attr("data-src").ifBlank { it.attr("src") } }

    // ---- details ---------------------------------------------------------

    private fun details(document: Document, slug: String): Details {
        val article = document.selectFirst("article.row")
            ?: document.selectFirst("article")
            ?: error("TioAnime detail not found: $slug")
        val title = article.selectFirst("h1")?.text()?.trim().orEmpty()
        val poster = image(article.selectFirst(".serieimgficha img, .thumb img, .series2 img")
            ?.attr("src"))
        val overview = sinopsisOf(article)
        val genres = article.select("a[href*='/genero/']").map { a ->
            Genre(
                a.attr("abs:href").ifBlank { a.attr("href") },
                a.text().trim().ifBlank { a.selectFirst("span")?.text().orEmpty() }
            )
        }.filter { it.name.isNotBlank() }.distinctBy { it.id }
        return Details(slug, title, overview, poster, genres, emptyList())
    }

    private fun sinopsisOf(article: Element): String? {
        val heading = article.select("h2").firstOrNull {
            it.text().contains("sinopsis", ignoreCase = true)
        }
        heading?.nextElementSibling()?.takeIf { it.tagName() == "p" }
            ?.text()?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        return article.selectFirst("p.my-2.opacity-75, p.opacity-75")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun episodes(document: Document): List<Episode> =
        document.select("a[href*='/ver/']").mapNotNull { a ->
            val href = a.attr("abs:href")
            if (href.isBlank()) return@mapNotNull null
            val number = Regex("""-episodio-(\d+)""", RegexOption.IGNORE_CASE)
                .find(href)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""/(\d+)x(\d+)""").find(href)?.groupValues?.get(2)?.toIntOrNull()
            Episode(
                id = href,
                title = a.selectFirst("h3,h2")?.text()?.trim()
                    ?: "Episodio ${number ?: 0}",
                number = number ?: 0,
                poster = image(posterSrc(a))
            )
        }.distinctBy { it.id }
            .sortedBy { it.number.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }

    // ---- helpers ---------------------------------------------------------

    private fun isAsset(url: String): Boolean =
        url.contains(".css") || url.contains(".js") ||
            url.matches(Regex(""".*\.(png|jpe?g|webp|gif|svg|ico|woff2?|mp4)(\?.*)?$""", RegexOption.IGNORE_CASE))

    private fun slugFromAnime(href: String): String {
        var v = href.trim().substringBefore('?')
        v = v.replace(Regex("""^https?://[^/]+"""), "")
        v = v.trim('/').removePrefix("anime/")
        return v.replace(Regex("""-episodio-\d+$"""), "")
    }

    private fun slugFromVer(href: String): String? {
        val m = Regex("""/ver/([^/?#]+)""").find(href) ?: return null
        val slug = m.groupValues[1]
            .replace(Regex("""-episodio-\d+$""", RegexOption.IGNORE_CASE), "")
            .trim()
        return slug.ifBlank { null }
    }

    private fun normalizeSlug(value: String): String =
        slugFromAnime(value).ifBlank { value.trim().substringAfterLast('/') }

    private fun animeUrl(slug: String) = "$baseUrl/anime/${normalizeSlug(slug)}"

    private fun absolute(value: String): String =
        if (value.startsWith("http", true)) value else "$baseUrl/${value.trimStart('/')}"

    private fun image(value: String?): String? =
        value?.trim()?.takeIf { it.isNotBlank() && it.startsWith("http", true) }
            ?: value?.trim()?.takeIf { it.isNotBlank() }?.let { "$baseUrl/${it.trimStart('/')}" }

    private data class Details(
        val numericId: String,
        val title: String,
        val overview: String?,
        val poster: String?,
        val genres: List<Genre>,
        val recommendations: List<Show>
    )

    private val SUPPORTED_SERVERS = setOf(
        "filemoon", "voe", "uqload", "lulu", "mxdrop", "listeamed",
        "dsvplay", "mega", "mp4upload"
    )
    private val GENRES = listOf(
        "accion" to "Acción",
        "aventura" to "Aventuras",
        "ciencia-ficcion" to "Ciencia Ficción",
        "comedia" to "Comedia",
        "deportes" to "Deportes",
        "drama" to "Drama",
        "fantasia" to "Fantasía",
        "historico" to "Histórico",
        "magia" to "Magia",
        "mecha" to "Mecha",
        "misterio" to "Misterio",
        "musica" to "Música",
        "romance" to "Romance",
        "samurai" to "Samurai",
        "seinen" to "Seinen",
        "shoujo" to "Shoujo",
        "shounen" to "Shounen",
        "sobrenatural" to "Sobrenatural",
        "terror" to "Terror",
        "vampiros" to "Vampiros",
        "yaoi" to "Yaoi",
        "yuri" to "Yuri"
    ).map { Genre(it.first, it.second) }
}
