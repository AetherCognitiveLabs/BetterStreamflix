package com.betterstreamflix.app.providers

import android.text.Html
import com.tanasi.retrofit_jsoup.converter.JsoupConverterFactory
import com.betterstreamflix.app.adapters.AppAdapter
import com.betterstreamflix.app.extractors.ApiVoirFilmExtractor
import com.betterstreamflix.app.extractors.Extractor
import com.betterstreamflix.app.extractors.OnRegardeOuExtractor
import com.betterstreamflix.app.models.Category
import com.betterstreamflix.app.models.Episode
import com.betterstreamflix.app.models.Genre
import com.betterstreamflix.app.models.Movie
import com.betterstreamflix.app.models.People
import com.betterstreamflix.app.models.Season
import com.betterstreamflix.app.models.TvShow
import com.betterstreamflix.app.models.Video
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Field
import retrofit2.http.FormUrlEncoded
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import com.betterstreamflix.app.models.Show
import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import com.betterstreamflix.app.utils.DnsResolver
import com.betterstreamflix.app.utils.UserPreferences
import org.json.JSONObject
import com.google.gson.annotations.SerializedName

object UnJourUnFilmProvider : Provider, ProviderPortalUrl, ProviderConfigUrl {
    override val name = "1Jour1Film"

    const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
    override val defaultPortalUrl: String = "https://1jour1film-officiel.site/"

    override val portalUrl: String = defaultPortalUrl
        get() {
            val cachePortalURL = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_PORTAL_URL)
            return cachePortalURL
                .takeIf { isSafeHttpUrl(it) }
                ?: field
        }

    override val defaultBaseUrl: String = "https://1jour1film1126b.shop/"
    override val baseUrl: String = defaultBaseUrl
        get() {
            val cacheURL = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_URL)
            return cacheURL.takeIf { isSafeHttpUrl(it) } ?: field
        }

    override val logo: String
        get() {
            val cacheLogo = UserPreferences.getProviderCache(this, UserPreferences.PROVIDER_LOGO)
            return cacheLogo.ifEmpty { portalUrl + "wp-content/uploads/2025/07/1J1F-150x150.jpg" }
        }
    override val language = "fr"
    override val changeUrlMutex = Mutex()

    private lateinit var service: Service
    private var serviceInitialized = false
    private val initializationMutex = Mutex()

    /**
     * Cloudflare-aware document fetcher for detail pages. /films/, /saisons/
     * and (intermittently) /tvshows/ sit behind a JS challenge that plain
     * OkHttp cannot pass — the WebView fallback clears it on device.
     */
    @Volatile
    private var docFetch: CloudflareDocumentFetch? = null

    private fun fetcher(): CloudflareDocumentFetch {
        docFetch?.let { return it }
        val host = baseUrl.trimEnd('/').substringAfter("://").substringBefore('/')
            .ifBlank { "1jour1film1126b.shop" }
        return CloudflareDocumentFetch(host = host, userAgent = USER_AGENT).also { docFetch = it }
    }

    fun ignoreSource(source: String, href: String): Boolean {
        if (arrayOf("youtube.").any {
                href.contains(
                    it,
                    true
                )
            })
            return true
        return false
    }

    // ── URL / card helpers ──────────────────────────────────────────────

    private fun normalizedBase(): String = baseUrl.trim().removeSuffix("/")

    private fun absoluteUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = normalizedBase()
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    private fun slugFromHref(href: String): String =
        href.trim().trimEnd('/').substringAfterLast("/")

    /** Poster URL — skips lazyload svg placeholders and data: URIs. */
    private fun cardImage(el: Element): String {
        val lazy = el.selectFirst("img[data-src]")?.attr("data-src")?.trim().orEmpty()
        if (lazy.isNotBlank() && !lazy.startsWith("data:")) return lazy
        val bg = el.attr("data-bg").trim()
        if (bg.isNotBlank() && !bg.startsWith("data:")) return bg
        val src = el.selectFirst("img")?.attr("src")?.trim().orEmpty()
        if (src.isNotBlank() && !src.startsWith("data:")) return src
        return ""
    }

    /**
     * Parses one `a.j1f-card` (or slide/see-all anchor) into a Movie/TvShow.
     * Cards exist in two flavours: homepage cards carry `data-type` and
     * `.j1f-card__title`; AJAX catalogue cards only have `/films/` vs
     * `/tvshows/` in the href and `.card-title`.
     */
    private fun parseCard(el: Element): AppAdapter.Item? {
        val href = el.attr("href").trim()
        if (href.isBlank()) return null
        val isMovie = href.contains("/films/")
        val isTv = href.contains("/tvshows/")
        if (!isMovie && !isTv) return null
        val id = slugFromHref(href)
        if (id.isBlank()) return null
        val title = el.selectFirst(".j1f-card__title, .card-title, .j1f-card__back-title")
            ?.text()?.trim()?.ifBlank { null }
            ?: el.selectFirst("img")?.attr("alt")?.trim().orEmpty()
        val poster = cardImage(el)
        return if (isMovie) {
            Movie(id = id, title = title, poster = poster.ifBlank { null })
        } else {
            TvShow(id = id, title = title, poster = poster.ifBlank { null })
        }
    }

    private fun parseCards(root: Element): List<AppAdapter.Item> =
        root.select("a.j1f-card").mapNotNull { parseCard(it) }
            .distinctBy {
                when (it) {
                    is Movie -> "m:${it.id}"
                    is TvShow -> "t:${it.id}"
                    else -> it.hashCode().toString()
                }
            }

    /** Parses the `j1f_catalogue` admin-ajax JSON payload into a Jsoup fragment. */
    private fun catalogueDoc(response: CatalogueResponse): Pair<Document, CatalogueData?> {
        val data = response.data
        val html = data?.html.orEmpty()
        return Jsoup.parse(html, normalizedBase()) to data
    }

    // ── JSON-LD helpers ─────────────────────────────────────────────────

    private fun jsonLdBlocks(doc: Document): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        doc.select("script[type=application/ld+json]").forEach { script ->
            val raw = script.data().trim()
            if (raw.isEmpty()) return@forEach
            runCatching {
                val obj = JSONObject(raw)
                val graph = obj.optJSONArray("@graph")
                if (graph != null) {
                    for (i in 0 until graph.length()) {
                        graph.optJSONObject(i)?.let { out.add(it) }
                    }
                } else {
                    out.add(obj)
                }
            }
        }
        return out
    }

    private fun jsonLdFor(doc: Document, vararg types: String): JSONObject? =
        jsonLdBlocks(doc).firstOrNull { block ->
            val t = block.optString("@type")
            types.any { t.equals(it, ignoreCase = true) }
        }

    fun decodeHtml(s: String): String {
        @Suppress("DEPRECATION")
        val text = Html.fromHtml(s).toString()
        return JSONObject("""{"v":"$text"}""").getString("v")
    }

    private fun cleanDescription(raw: String?): String {
        var s = decodeHtml(raw.orEmpty()).trim()
        // Theme appends a SEO tail like "Voir X streaming vf ..." — strip it.
        val idx = s.lastIndexOf(" Voir ")
        if (idx > 0 && idx > s.length / 2) s = s.substring(0, idx).trim()
        return s
    }

    private fun youtubeFromEmbed(embed: String?): String? {
        if (embed.isNullOrBlank()) return null
        val id = embed.substringBefore("?").substringAfterLast("/")
        return if (id.isNotBlank() && id != embed) "https://www.youtube.com/watch?v=$id" else null
    }

    private fun jsonLdStringArray(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    private fun jsonLdPeople(obj: JSONObject, key: String): List<People> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = p.optString("name").trim()
            if (name.isBlank()) null else People(id = "", name = name)
        }
    }

    /** WP-style slug for genre names coming from JSON-LD ("Science-Fiction"). */
    private fun genreSlug(name: String): String {
        val normalized = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}"), "")
        return normalized.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
    }

    // ── Provider methods ────────────────────────────────────────────────

    override suspend fun getHome(): List<Category> {
        initializeService()

        val document = service.getHome()
        val categories = mutableListOf<Category>()

        // Hero slider → FEATURED shelf
        val slides = document.select("section.j1f-slider .j1f-slide, div.j1f-slide")
            .mapNotNull { slide ->
                val btn = slide.selectFirst("a.j1f-slide__btn") ?: slide.selectFirst("a[href]")
                val href = btn?.attr("href") ?: return@mapNotNull null
                parseCardFromParts(href, slide.selectFirst(".j1f-slide__title")?.text(), cardImage(slide))
            }
        if (slides.isNotEmpty()) {
            categories.add(Category(name = Category.FEATURED, list = slides))
        }

        document.select("section.j1f-section").forEach { section ->
            val title = section.selectFirst("h2.j1f-section__title")?.text()?.trim().orEmpty()
            if (title.isBlank()) return@forEach
            val items = parseCards(section)
            if (items.isNotEmpty()) {
                categories.add(Category(name = title, list = items))
            }
        }

        return categories
    }

    private fun parseCardFromParts(href: String, title: String?, poster: String): AppAdapter.Item? {
        val isMovie = href.contains("/films/")
        val isTv = href.contains("/tvshows/")
        if (!isMovie && !isTv) return null
        val id = slugFromHref(href)
        if (id.isBlank()) return null
        return if (isMovie) {
            Movie(id = id, title = title?.trim().orEmpty(), poster = poster.ifBlank { null })
        } else {
            TvShow(id = id, title = title?.trim().orEmpty(), poster = poster.ifBlank { null })
        }
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        initializeService()
        if (query.isEmpty()) return genres()

        // The catalogue AJAX handles search per type; merge movies+tvshows.
        val movies = runCatching {
            val (doc, _) = catalogueDoc(service.catalogue(type = "movies", search = query, page = page))
            parseCards(doc).filterIsInstance<Movie>()
        }.getOrDefault(emptyList())
        val tvshows = runCatching {
            val (doc, _) = catalogueDoc(service.catalogue(type = "tvshows", search = query, page = page))
            parseCards(doc).filterIsInstance<TvShow>()
        }.getOrDefault(emptyList())

        return (movies + tvshows).distinctBy {
            when (it) {
                is Movie -> "m:${it.id}"
                is TvShow -> "t:${it.id}"
                else -> it.hashCode().toString()
            }
        }
    }

    /** Genre list parsed once from the catalogue-films filter dropdown. */
    @Volatile
    private var cachedGenres: List<Genre>? = null

    private suspend fun genres(): List<Genre> {
        cachedGenres?.let { return it }
        return runCatching {
            val doc = fetcher().get(absoluteUrl("catalogue-films/"))
            doc.select("select.j1f-filter[data-filter=genre] option")
                .mapNotNull { opt ->
                    val value = opt.attr("value").trim()
                    if (value.isBlank()) return@mapNotNull null
                    val name = opt.text().trim()
                        .replace(Regex("\\s*\\(\\d+\\)\\s*$"), "")
                        .trim()
                    if (name.isBlank()) null else Genre(id = value, name = name)
                }
        }.getOrDefault(emptyList()).also { if (it.isNotEmpty()) cachedGenres = it }
    }

    override suspend fun getMovies(page: Int): List<Movie> {
        initializeService()
        val (doc, _) = catalogueDoc(service.catalogue(type = "movies", page = page))
        return parseCards(doc).filterIsInstance<Movie>()
    }

    override suspend fun getTvShows(page: Int): List<TvShow> {
        initializeService()
        val (doc, _) = catalogueDoc(service.catalogue(type = "tvshows", page = page))
        return parseCards(doc).filterIsInstance<TvShow>()
    }

    override suspend fun getGenre(id: String, page: Int): Genre {
        initializeService()

        val name = runCatching {
            val doc = fetcher().get(absoluteUrl("genre/$id/"))
            doc.selectFirst("h1.tax-name, h1")?.text()?.trim()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: id

        val movies = runCatching {
            val (doc, _) = catalogueDoc(service.catalogue(type = "movies", genre = id, page = page))
            parseCards(doc).filterIsInstance<Movie>()
        }.getOrDefault(emptyList())
        val tvshows = runCatching {
            val (doc, _) = catalogueDoc(service.catalogue(type = "tvshows", genre = id, page = page))
            parseCards(doc).filterIsInstance<TvShow>()
        }.getOrDefault(emptyList())

        return Genre(id = id, name = name, shows = movies + tvshows)
    }

    override suspend fun getPeople(id: String, page: Int): People {
        initializeService()
        val doc = runCatching {
            fetcher().get(absoluteUrl("cast/$id/"))
        }.getOrNull() ?: return People(id = id, name = "")

        val name = doc.selectFirst("h1")?.text()?.trim().orEmpty()
        val filmography = parseCards(doc).filterIsInstance<Show>()
        return People(id = id, name = name, filmography = filmography)
    }

    // ── Detail pages ────────────────────────────────────────────────────

    override suspend fun getMovie(id: String): Movie {
        initializeService()
        val doc = fetcher().get(absoluteUrl("films/$id/"))

        val ld = jsonLdFor(doc, "Movie", "Film")
        val heroBg = doc.selectFirst(".j1f-hero[data-bg]")?.attr("data-bg")
            ?: doc.selectFirst(".j1f-hero img.lazyload[data-src]")?.attr("data-src")
        val poster = ld?.optString("image")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".j1f-hero img.lazyload[data-src], .j1f-hero img[data-src]")
                ?.attr("data-src")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")

        val trailer = youtubeFromEmbed(
            ld?.optJSONObject("trailer")?.optString("embedUrl")
                ?: doc.selectFirst("[data-embed]")?.attr("data-embed")
        )

        val year = ld?.optString("datePublished")?.take(4)?.toIntOrNull()
            ?: Regex("(19|20)\\d{2}").find(id)?.value?.toIntOrNull()

        return Movie(
            id = id,
            title = ld?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("h1")?.text()?.trim().orEmpty(),
            overview = cleanDescription(ld?.optString("description")),
            released = year?.toString(),
            poster = poster,
            banner = heroBg?.takeIf { it.isNotBlank() && !it.startsWith("data:") },
            trailer = trailer,
            quality = doc.selectFirst(".badge-quality, .film-badges .badge")?.text()?.trim(),
            rating = ld?.optJSONObject("aggregateRating")
                ?.optDouble("ratingValue")?.takeIf { it > 0 },
            genres = jsonLdStringArray(ld ?: JSONObject(), "genre")
                .map { Genre(id = genreSlug(it), name = it) }
                .ifEmpty {
                    doc.select("a[href*=\"/genre/\"]").mapNotNull {
                        Genre(id = slugFromHref(it.attr("href")), name = it.text().trim())
                            .takeIf { g -> g.name.isNotBlank() }
                    }
                },
            cast = jsonLdPeople(ld ?: JSONObject(), "actor")
                .ifEmpty {
                    doc.select("a[href*=\"/cast/\"], a[href*=\"/acteur/\"]").mapNotNull {
                        People(id = "", name = it.text().trim())
                            .takeIf { p -> p.name.isNotBlank() }
                    }
                },
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        initializeService()
        val doc = fetcher().get(absoluteUrl("tvshows/$id/"))

        val ld = jsonLdFor(doc, "TVSeries", "TvSeries", "TVShow", "Series")
        val heroBg = doc.selectFirst(".j1f-hero[data-bg]")?.attr("data-bg")
            ?: doc.selectFirst(".j1f-hero img.lazyload[data-src]")?.attr("data-src")
        val poster = ld?.optString("image")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".hero-poster img.lazyload[data-src], .hero-poster img[data-src]")
                ?.attr("data-src")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")

        val seasons = doc.select("a.season-card, .season-card")
            .mapNotNull { card ->
                val href = card.attr("href").ifBlank {
                    card.selectFirst("a")?.attr("href").orEmpty()
                }
                if (!href.contains("/saisons/") && !href.contains("/seasons/")) return@mapNotNull null
                val slug = slugFromHref(href)
                val num = Regex("saison[-_ ]?(\\d+)", RegexOption.IGNORE_CASE)
                    .find(slug)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Regex("s(\\d+)", RegexOption.IGNORE_CASE)
                        .find(slug)?.groupValues?.get(1)?.toIntOrNull()
                    ?: 0
                val img = card.selectFirst("img")
                val title = img?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
                    ?: card.selectFirst(".season-title, .card-title, h3, h4")?.text()?.trim()
                    ?: "Saison $num"
                Season(
                    id = slug,
                    number = num,
                    title = title,
                    poster = cardImage(card).ifBlank { null },
                )
            }
            .distinctBy { it.number }
            .sortedBy { it.number }

        val trailer = youtubeFromEmbed(
            ld?.optJSONObject("trailer")?.optString("embedUrl")
                ?: doc.selectFirst("[data-embed]")?.attr("data-embed")
        )

        val year = ld?.optString("datePublished")?.take(4)?.toIntOrNull()
            ?: doc.selectFirst(".badge-plain[href*=\"/sortie/\"], a[href*=\"/sortie/\"]")
                ?.attr("href")?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
            ?: Regex("(19|20)\\d{2}").find(id)?.value?.toIntOrNull()

        return TvShow(
            id = id,
            title = ld?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("h1.serie-title, h1")?.text()?.trim().orEmpty(),
            overview = cleanDescription(ld?.optString("description")),
            released = year?.toString(),
            poster = poster,
            banner = heroBg?.takeIf { it.isNotBlank() && !it.startsWith("data:") },
            seasons = seasons,
            trailer = trailer,
            rating = ld?.optJSONObject("aggregateRating")
                ?.optDouble("ratingValue")?.takeIf { it > 0 },
            genres = jsonLdStringArray(ld ?: JSONObject(), "genre")
                .map { Genre(id = genreSlug(it), name = it) }
                .ifEmpty {
                    doc.select("a[href*=\"/genre/\"]").mapNotNull {
                        Genre(id = slugFromHref(it.attr("href")), name = it.text().trim())
                            .takeIf { g -> g.name.isNotBlank() }
                    }
                },
            cast = jsonLdPeople(ld ?: JSONObject(), "actor")
                .ifEmpty {
                    doc.select("a[href*=\"/cast/\"], a[href*=\"/acteur/\"]").mapNotNull {
                        People(id = "", name = it.text().trim())
                            .takeIf { p -> p.name.isNotBlank() }
                    }
                },
        )
    }

    // ── Episodes & servers ──────────────────────────────────────────────

    /**
     * A `/saisons/{slug}/` page carries every episode of the season plus its
     * players. Markup varies; this parser accepts the common container
     * patterns (episode rows/cards/lists) and falls back to indexing player
     * blocks directly.
     */
    private fun episodeContainers(doc: Document): List<Element> {
        val selectors = listOf(
            "[class*=episode i] > li, li[class*=episode i]",
            ".j1f-episode, .episode-item, .ep-card, .episode-card",
            "[id*=episode i] > div, div[id*=episode i]",
            "ul.episodios > li",
        )
        for (sel in selectors) {
            val found = doc.select(sel).filter { el ->
                el.text().length < 2000
            }
            if (found.size >= 2) return found
        }
        return emptyList()
    }

    private val episodeNumberRegex = Regex(
        "(?:épisode|episode|ep\\.?|s\\d+e)\\s*\\.?\\s*(\\d{1,3})",
        RegexOption.IGNORE_CASE
    )

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        initializeService()
        val doc = fetcher().get(absoluteUrl("saisons/$seasonId/"))

        val containers = episodeContainers(doc)
        if (containers.isEmpty()) {
            // Fallback: numbered "Épisode N" anchors anywhere on the page.
            return doc.select("a").mapNotNull { a ->
                val m = episodeNumberRegex.find(a.text()) ?: return@mapNotNull null
                Episode(
                    id = "$seasonId#${m.groupValues[1]}",
                    number = m.groupValues[1].toIntOrNull() ?: 0,
                    title = a.text().trim().ifBlank { null },
                    poster = null,
                )
            }.distinctBy { it.number }.sortedBy { it.number }
        }

        return containers.mapIndexedNotNull { idx, el ->
            val text = el.text()
            val num = episodeNumberRegex.find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: (idx + 1)
            val link = el.selectFirst("a[href]")
            val title = el.selectFirst(".episode-title, .ep-title, h3, h4, h5")?.text()?.trim()
                ?: link?.text()?.trim()?.ifBlank { null }
                ?: text.trim().take(80).ifBlank { null }
            Episode(
                id = "$seasonId#$num",
                number = num,
                title = title,
                poster = cardImage(el).ifBlank { null },
            )
        }.sortedBy { it.number }
    }

    /** Extract playable embed URLs from a detail/saison page. */
    private suspend fun extractEmbedUrls(doc: Document): List<Pair<String, String>> {
        val out = linkedSetOf<Pair<String, String>>()

        // Iframes / embeds with real src
        doc.select("iframe[src], embed[src]").forEach { el ->
            val src = el.attr("src").trim()
            if (src.startsWith("http") && !ignoreSource("", src)) {
                val host = src.substringAfter("://").substringBefore('/').substringBefore('?')
                out.add(host to src)
            }
        }

        // data-* embed attributes (lazy players)
        doc.select("[data-embed], [data-src], [data-player], [data-url]")
            .forEach { el ->
                val src = (el.attr("data-embed").ifBlank { el.attr("data-src") }
                    .ifBlank { el.attr("data-player") }.ifBlank { el.attr("data-url") })
                    .trim()
                if (src.startsWith("http") && !ignoreSource("", src) && !src.contains("image.tmdb.org")) {
                    val host = src.substringAfter("://").substringBefore('/').substringBefore('?')
                    out.add(host to src)
                }
            }

        // dooplay-style player options → AJAX resolution (old scheme, kept as fallback)
        doc.select("li.dooplay_player_option[data-nume][data-post]").forEach { el ->
            val nume = el.attr("data-nume")
            val post = el.attr("data-post")
            val type = el.attr("data-type").ifBlank { "movie" }
            val link = runCatching {
                service.getServers(num = nume, post = post, type = type)
            }.getOrNull()
            link?.let {
                val src = it.embed_url
                if (!src.isNullOrBlank() && !ignoreSource("", src)) {
                    val host = src.substringAfter("://").substringBefore('/').substringBefore('?')
                    out.add(host to src)
                }
            }
        }

        return out.toList()
    }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        initializeService()

        val apivoirfilm = ApiVoirFilmExtractor()
        val onregadeou = OnRegardeOuExtractor()
        var apiUrl = ""
        var onregardeUrl = ""

        val document = when (videoType) {
            is Video.Type.Movie -> fetcher().get(absoluteUrl("films/$id/"))
            is Video.Type.Episode -> {
                // id format: "{seasonSlug}#{episodeNumber}" → re-fetch saison
                // page, pick the container whose text carries that number.
                val seasonSlug = id.substringBefore('#')
                val epNum = id.substringAfter('#', "0").toIntOrNull()
                    ?: videoType.number
                val doc = fetcher().get(absoluteUrl("saisons/$seasonSlug/"))
                val containers = episodeContainers(doc)
                val match = containers.firstOrNull { el ->
                    episodeNumberRegex.find(el.text())
                        ?.groupValues?.get(1)?.toIntOrNull() == epNum
                } ?: containers.getOrNull(epNum - 1)
                if (match != null) {
                    Jsoup.parse(match.outerHtml(), normalizedBase())
                } else {
                    doc
                }
            }
        }

        val embeds = extractEmbedUrls(document)

        val servers = embeds.mapIndexedNotNull { idx, (host, src) ->
            if (src.isBlank() || ignoreSource("", src)) return@mapIndexedNotNull null
            if (src.startsWith(apivoirfilm.mainUrl)) {
                apiUrl = src
                return@mapIndexedNotNull null
            }
            if (src.startsWith(onregadeou.mainUrl)) {
                onregardeUrl = src
                return@mapIndexedNotNull null
            }
            Video.Server(
                id = "srv$idx",
                name = host.removePrefix("www."),
                src = src
            )
        }

        val other = if (apiUrl.isNotEmpty())
            apivoirfilm.expand(apiUrl, baseUrl, "FR ")
        else if (onregardeUrl.isNotEmpty())
            onregadeou.expand(onregardeUrl, baseUrl, "FR ")
        else
            emptyList()

        return servers + other
    }

    override suspend fun getVideo(server: Video.Server): Video {
        return Extractor.extract(server.src)
    }

    /**
     * Initializes the service with the current domain URL.
     * This function is necessary because the provider's domain frequently changes.
     * We fetch the latest URL from a dedicated website that tracks these changes.
     */
    override suspend fun onChangeUrl(forceRefresh: Boolean): String {
        changeUrlMutex.withLock {
            if (forceRefresh || UserPreferences.getProviderCache(this,UserPreferences.PROVIDER_AUTOUPDATE) != "false") {
                val addressService = Service.buildAddressFetcher()
                try {
                    val document = addressService.getHome()

                    val parsed = document.html()
                        .substringAfter("window.location.href = \"")
                        .substringBefore("\"")
                        .trim()
                    val candidate = parsed
                        .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        ?.takeIf { !it.contains('<') && !it.contains(' ') }
                        ?.let { if (it.endsWith("/")) it else "$it/" }
                    if (candidate != null) {
                        val newIcon = document.selectFirst("link[rel=apple-touch-icon]")
                            ?.attr("href")
                            ?: "$defaultPortalUrl/wp-content/uploads/2025/07/1J1F-150x150.jpg"
                        UserPreferences.setProviderCache(this, UserPreferences.PROVIDER_URL, candidate)
                        UserPreferences.setProviderCache(
                            this,
                            UserPreferences.PROVIDER_LOGO,
                            newIcon
                        )
                    }
                } catch (e: Exception) {
                    // In case of failure, we'll use the default URL
                    // No need to throw as we already have a fallback URL
                }
            }
            val safeBase = baseUrl.takeIf { isSafeHttpUrl(it) } ?: defaultBaseUrl
            if (safeBase != baseUrl) {
                // Cached value was HTML/garbage (BETTERSTREAMFLIX-2N) — reset.
                UserPreferences.setProviderCache(this, UserPreferences.PROVIDER_URL, safeBase)
            }
            service = Service.build(safeBase)
            serviceInitialized = true
            docFetch = null // rebuild for the (possibly new) host
        }
        return baseUrl
    }

    /** Reject HTML bodies / relative junk before Retrofit.baseUrl (BETTERSTREAMFLIX-2N). */
    internal fun isSafeHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://"))) return false
        if (trimmed.contains('<') || trimmed.contains(' ') || trimmed.contains('\n')) return false
        return true
    }

    private suspend fun initializeService() {
        initializationMutex.withLock {
            if (serviceInitialized) return
            onChangeUrl()
        }
    }

    // ── Service layer ───────────────────────────────────────────────────

    data class CatalogueResponse(
        @SerializedName("success") val success: Boolean = false,
        @SerializedName("data") val data: CatalogueData? = null,
    )

    data class CatalogueData(
        @SerializedName("html") val html: String = "",
        @SerializedName("total") val total: Int = 0,
        @SerializedName("pages") val pages: Int = 0,
        @SerializedName("page") val page: Int = 0,
    )

    data class itemLink(
        val embed_url: String?,
        val type: String?
    )

    private interface Service {

        companion object {
            private val client = OkHttpClient.Builder()
                .readTimeout(30, TimeUnit.SECONDS)
                .connectTimeout(30, TimeUnit.SECONDS)
                .dns(DnsResolver.doh)
                .build()

            fun buildAddressFetcher(): Service {
                val safePortal = portalUrl.takeIf { UnJourUnFilmProvider.isSafeHttpUrl(it) }
                    ?: defaultPortalUrl
                val addressRetrofit = Retrofit.Builder()
                    .baseUrl(if (safePortal.endsWith("/")) safePortal else "$safePortal/")
                    .addConverterFactory(JsoupConverterFactory.create())
                    .client(client)
                    .build()

                return addressRetrofit.create(Service::class.java)
            }

            fun build(baseUrl: String): Service {
                val safe = baseUrl.takeIf { UnJourUnFilmProvider.isSafeHttpUrl(it) }
                    ?: defaultBaseUrl
                val normalized = if (safe.endsWith("/")) safe else "$safe/"
                val retrofit = Retrofit.Builder()
                    .baseUrl(normalized)
                    .addConverterFactory(JsoupConverterFactory.create())
                    .addConverterFactory(GsonConverterFactory.create())
                    .client(client)
                    .build()

                return retrofit.create(Service::class.java)
            }
        }

        @GET(".")
        suspend fun getHome(
            @Header("User-agent") user_agent: String = USER_AGENT
        ): Document

        /**
         * The site's catalogue/search endpoint. type ∈ movies|tvshows|seasons;
         * empty type defaults to movies server-side. `search` does a full-text
         * match; `genre` takes the WP genre slug; `tri` ∈ date|maj|alpha|rating.
         */
        @POST("wp-admin/admin-ajax.php")
        @FormUrlEncoded
        suspend fun catalogue(
            @Field("action") action: String = "j1f_catalogue",
            @Field("type") type: String,
            @Field("genre") genre: String = "",
            @Field("annee") annee: String = "",
            @Field("qualite") qualite: String = "",
            @Field("reseau") reseau: String = "",
            @Field("decennie") decennie: String = "",
            @Field("tri") tri: String = "date",
            @Field("search") search: String = "",
            @Field("page") page: Int = 1,
            @Header("User-agent") user_agent: String = USER_AGENT
        ): CatalogueResponse

        /** Legacy dooplay player AJAX — still registered on the new theme. */
        @POST("wp-admin/admin-ajax.php")
        @FormUrlEncoded
        suspend fun getServers(
            @Field("action") action: String = "doo_player_ajax",
            @Field("post") post: String,
            @Field("nume") num: String,
            @Field("type") type: String = "movie",
            @Header("User-agent") user_agent: String = USER_AGENT
        ): itemLink
    }
}
