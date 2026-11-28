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
import com.betterstreamflix.app.utils.CloudflareDocumentFetch
import com.betterstreamflix.app.utils.NetworkClient
import com.betterstreamflix.app.utils.TMDb3
import com.betterstreamflix.app.utils.TMDb3.original
import com.betterstreamflix.app.utils.TMDb3.w500
import com.betterstreamflix.app.utils.WebViewCookieJar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Movy (movy.sx) — Next.js SPA. Catalog/detail pages are server-rendered and
 * carry full metadata in __NEXT_DATA__. Streams come from the companion API
 * api.wecollege.net: GET /seed?mediaId={tmdbId} returns a short-lived seed,
 * then GET /{city}/sources with enc=2&seed=… returns a custom-encrypted blob
 * (XOR keystream + "mvm1" magic check) which is decrypted locally by the
 * bundled [MovyCipher] port. CloudflareDocumentFetch + WebViewCookieJar keep
 * both hosts reachable through the shared WebView bypass.
 */
object MovyProvider : Provider {

    override val name = "Movy"
    override val language = "en"
    override val logo = "https://www.google.com/s2/favicons?domain=movy.sx&sz=128"
    override val baseUrl = "https://www.movy.sx"

    private const val STREAM_API = "https://api.wecollege.net"
    private const val SEED_TTL_MS = 25_000L

    /** City endpoints as exposed by the site's allServerProviders list. */
    private val sourceEndpoints = listOf(
        "miami" to "Movy Miami (EN)",
        "portland" to "Movy Portland (EN)",
        "austin" to "Movy Austin (EN)",
        "dallas" to "Movy Dallas (EN)",
        "munich" to "Movy Munich (DE)",
        "berlin" to "Movy Berlin (DE)",
        "paris" to "Movy Paris (FR)",
        "delhi" to "Movy Delhi (HI)",
        "cancun" to "Movy Cancun (ES)",
    )

    private val UA = CloudflareDocumentFetch.BROWSER_UA

    private val fetcher = CloudflareDocumentFetch(
        host = "www.movy.sx",
        extraChallengeHosts = listOf("wecollege.net", "gnicirp.com"),
    )

    /** Warms api.wecollege.net cookies through the bypass when CF blocks it. */
    private val apiFetcher = CloudflareDocumentFetch(host = "wecollege.net")

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(WebViewCookieJar)
        .build()

    private fun request(url: String, referer: String = baseUrl): Request = Request.Builder()
        .url(url)
        .header("User-Agent", UA)
        .header("Referer", referer)
        .header("Accept", "application/json, text/plain, */*")
        .get()
        .build()

    private suspend fun doc(url: String): Document = fetcher.get(url)

    private fun absolute(path: String): String = when {
        path.startsWith("http") -> path
        path.startsWith("/") -> baseUrl + path
        else -> "$baseUrl/$path"
    }

    // ---- catalog -------------------------------------------------------

    private fun parseItems(d: Document): List<AppAdapter.Item> {
        val out = mutableListOf<AppAdapter.Item>()
        val seen = mutableSetOf<String>()
        d.select("a[href]").forEach { a ->
            val href = a.attr("abs:href")
            val kind = when {
                href.contains("/movie/") -> "movie"
                href.contains("/tv/") || href.contains("/series/") -> "tv"
                else -> return@forEach
            }
            if (!seen.add(href)) return@forEach
            val tmdb = Regex("""/(?:movie|tv|series)/(\d+)""").find(href)
                ?.groupValues?.get(1) ?: return@forEach
            val img = a.selectFirst("img[src], img[data-src]")
            val poster = (img?.attr("src") ?: img?.attr("data-src"))
                ?.takeIf { it.isNotBlank() }?.let(::absolute)
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: a.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text().takeIf { it.isNotBlank() }
                ?: "Title $tmdb"
            val url = "$baseUrl/$kind/$tmdb"
            if (kind == "movie") {
                out.add(Movie(id = url, title = title, poster = poster, banner = poster))
            } else {
                out.add(TvShow(id = url, title = title, poster = poster, banner = poster))
            }
        }
        return out
    }

    private suspend fun itemsAt(path: String): List<AppAdapter.Item> =
        runCatching { parseItems(doc(absolute(path))) }.getOrDefault(emptyList())

    override suspend fun getHome(): List<Category> {
        val categories = mutableListOf<Category>()
        val movies = itemsAt("/browse/movie")
        if (movies.isNotEmpty()) categories.add(Category(name = "Movies", list = movies))
        val shows = itemsAt("/browse/tv")
        if (shows.isNotEmpty()) categories.add(Category(name = "Series", list = shows))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<AppAdapter.Item> {
        if (query.isBlank()) return emptyList()
        // The site dropped its /search route; catalog ids are TMDb ids, so
        // TMDb multi-search maps 1:1 onto movy detail URLs.
        val result = runCatching {
            TMDb3.Search.multi(query = query, language = "en", page = page)
        }.getOrNull() ?: return emptyList()
        return result.results.mapNotNull { item ->
            when (item) {
                is TMDb3.Movie -> Movie(
                    id = "$baseUrl/movie/${item.id}",
                    title = item.title.ifBlank { item.originalTitle },
                    overview = item.overview,
                    released = item.releaseDate,
                    rating = item.voteAverage.toDouble(),
                    poster = item.posterPath?.w500,
                    banner = item.backdropPath?.original,
                    tmdbId = item.id.toString(),
                )
                is TMDb3.Tv -> TvShow(
                    id = "$baseUrl/tv/${item.id}",
                    title = item.name.ifBlank { item.originalName },
                    overview = item.overview,
                    released = item.firstAirDate,
                    rating = item.voteAverage.toDouble(),
                    poster = item.posterPath?.w500,
                    banner = item.backdropPath?.original,
                    tmdbId = item.id.toString(),
                )
                else -> null
            }
        }
    }

    override suspend fun getMovies(page: Int): List<Movie> =
        itemsAt("/browse/movie?page=$page").filterIsInstance<Movie>()

    override suspend fun getTvShows(page: Int): List<TvShow> =
        itemsAt("/browse/tv?page=$page").filterIsInstance<TvShow>()

    // ---- __NEXT_DATA__ --------------------------------------------------

    private fun nextData(d: Document): JSONObject? {
        val raw = d.selectFirst("script#__NEXT_DATA__")?.data() ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONObject("props")?.optJSONObject("pageProps")
    }

    private fun imageUrl(path: String?): String? =
        path?.takeIf { it.isNotBlank() }?.let(::absolute)

    override suspend fun getMovie(id: String): Movie {
        val d = doc(id)
        val nd = nextData(d)?.optJSONObject("details")
        val title = nd?.optString("title")?.takeIf { it.isNotBlank() }
            ?: d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").trim()
        return Movie(
            id = id,
            title = title,
            released = nd?.optString("release_date")?.takeIf { it.isNotBlank() }
                ?: nd?.optString("year")?.takeIf { it.isNotBlank() },
            overview = nd?.optString("desc")?.takeIf { it.isNotBlank() },
            rating = nd?.optDouble("score")?.takeIf { !it.isNaN() },
            poster = imageUrl(nd?.optString("poster")),
            banner = imageUrl(nd?.optString("background")),
            imdbId = nd?.optString("imdbId")?.takeIf { it.isNotBlank() },
            tmdbId = nd?.optInt("tmdbId")?.takeIf { it > 0 }?.toString(),
        )
    }

    override suspend fun getTvShow(id: String): TvShow {
        val d = doc(id)
        val nd = nextData(d)?.optJSONObject("details")
        val title = nd?.optString("title")?.takeIf { it.isNotBlank() }
            ?: d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.title().substringBefore(" - ").trim()
        val poster = imageUrl(nd?.optString("poster"))
        val tvShow = TvShow(
            id = id,
            title = title,
            overview = nd?.optString("desc")?.takeIf { it.isNotBlank() },
            poster = poster,
            banner = imageUrl(nd?.optString("background")),
            imdbId = nd?.optString("imdbId")?.takeIf { it.isNotBlank() },
            tmdbId = nd?.optInt("tmdbId")?.takeIf { it > 0 }?.toString(),
        )
        val seasons = mutableListOf<Season>()
        nd?.optJSONArray("seasons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val number = s.optInt("seasonNumber", s.optInt("number", i + 1))
                val eps = mutableListOf<Episode>()
                s.optJSONArray("episodes")?.let { ea ->
                    for (j in 0 until ea.length()) {
                        val e = ea.optJSONObject(j) ?: continue
                        eps.add(
                            Episode(
                                id = "$id|s$number|e${e.optInt("episodeNumber", j + 1)}",
                                title = e.optString("title").takeIf { it.isNotBlank() },
                                number = e.optInt("episodeNumber", j + 1),
                                overview = e.optString("desc").takeIf { it.isNotBlank() },
                                poster = imageUrl(e.optString("still")),
                            )
                        )
                    }
                }
                if (eps.isEmpty()) {
                    val count = s.optInt("episodeCount", 0)
                    for (j in 1..count) {
                        eps.add(Episode(id = "$id|s$number|e$j", number = j))
                    }
                }
                seasons.add(Season(id = "$id|s$number", number = number, episodes = eps))
            }
        }
        val show = tvShow.copy(seasons = seasons)
        seasons.forEach { season ->
            season.tvShow = show
            season.episodes.forEach { it.tvShow = show; it.season = season }
        }
        return show
    }

    override suspend fun getEpisodesBySeason(seasonId: String): List<Episode> {
        val showId = seasonId.substringBefore("|s")
        return getTvShow(showId).seasons
            .firstOrNull { it.id == seasonId }?.episodes ?: emptyList()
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

    // ---- streams --------------------------------------------------------

    private data class StreamRequest(
        val tmdbId: Int,
        val title: String,
        val mediaType: String,
        val year: Int?,
        val imdbId: String?,
        val season: Int?,
        val episode: Int?,
        val totalSeasons: Int?,
        val altTitle: String?,
    )

    private suspend fun requestFor(id: String, videoType: Video.Type): StreamRequest? {
        return when (videoType) {
            is Video.Type.Movie -> {
                val d = runCatching { doc(id) }.getOrNull()
                val nd = d?.let(::nextData)?.optJSONObject("details")
                val tmdb = nd?.optInt("tmdbId")
                    ?: Regex("""/movie/(\d+)""").find(id)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return null
                StreamRequest(
                    tmdbId = tmdb,
                    title = nd?.optString("titleEnglish")?.ifBlank { null }
                        ?: nd?.optString("title").orEmpty(),
                    mediaType = "movie",
                    year = nd?.optInt("year")?.takeIf { it > 0 },
                    imdbId = nd?.optString("imdbId")?.takeIf { it.isNotBlank() },
                    season = null,
                    episode = null,
                    totalSeasons = null,
                    altTitle = null,
                )
            }
            is Video.Type.Episode -> {
                val showId = id.substringBefore("|s")
                val seasonNo = Regex("""\|s(\d+)\|""").find(id)?.groupValues?.get(1)?.toIntOrNull()
                val epNo = Regex("""\|e(\d+)""").find(id)?.groupValues?.get(1)?.toIntOrNull()
                val d = runCatching { doc(showId) }.getOrNull()
                val nd = d?.let(::nextData)?.optJSONObject("details")
                val tmdb = nd?.optInt("tmdbId")
                    ?: Regex("""/(?:tv|series)/(\d+)""").find(showId)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return null
                StreamRequest(
                    tmdbId = tmdb,
                    title = nd?.optString("titleEnglish")?.ifBlank { null }
                        ?: nd?.optString("title").orEmpty(),
                    mediaType = "tv",
                    year = nd?.optInt("year")?.takeIf { it > 0 },
                    imdbId = nd?.optString("imdbId")?.takeIf { it.isNotBlank() },
                    season = seasonNo,
                    episode = epNo,
                    totalSeasons = nd?.optJSONArray("seasons")?.length()?.takeIf { it > 0 },
                    altTitle = nd?.optString("titleGerman")?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    private var cachedSeed: Pair<String, Long>? = null

    private suspend fun fetchSeed(mediaId: Int): String = withContext(Dispatchers.IO) {
        cachedSeed?.takeIf { it.second > System.currentTimeMillis() }?.let { return@withContext it.first }
        val url = "$STREAM_API/seed?mediaId=$mediaId"
        var text = runCatching {
            client.newCall(request(url)).execute().use { r ->
                if (r.code == 403 || r.code == 503) throw CloudflareDocumentFetch.CloudflareHttpException(r.code, "")
                r.body?.string().orEmpty()
            }
        }.getOrElse {
            // Warm wecollege.net cookies through the WebView bypass, then retry.
            runCatching { apiFetcher.get(url) }
            client.newCall(request(url)).execute().use { r ->
                if (!r.isSuccessful) error("movy seed ${r.code}")
                r.body?.string().orEmpty()
            }
        }
        if (text.trimStart().startsWith("<")) error("movy seed returned html")
        val seed = runCatching { JSONObject(text).optString("seed") }
            .getOrDefault("")
            .ifBlank { text.trim().removeSurrounding("\"") }
        val ttl = runCatching { JSONObject(text).optLong("ttlMs") }
            .getOrDefault(SEED_TTL_MS)
        cachedSeed = seed to (System.currentTimeMillis() + ttl - 5_000L)
        seed
    }

    private suspend fun fetchSourcesJson(req: StreamRequest, city: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val seed = fetchSeed(req.tmdbId)
            val url = StringBuilder("$STREAM_API/$city/sources?enc=2")
                .append("&seed=").append(URLEncoder.encode(seed, "UTF-8"))
                .append("&title=").append(URLEncoder.encode(req.title, "UTF-8"))
                .append("&mediaType=").append(req.mediaType)
                .append("&tmdbId=").append(req.tmdbId)
            req.year?.let { url.append("&year=").append(it) }
            req.imdbId?.let { url.append("&imdbId=").append(URLEncoder.encode(it, "UTF-8")) }
            req.season?.let { url.append("&seasonId=").append(it) }
            req.episode?.let { url.append("&episodeId=").append(it) }
            req.totalSeasons?.let { url.append("&totalSeasons=").append(it) }
            req.altTitle?.let { url.append("&altTitle=").append(URLEncoder.encode(it, "UTF-8")) }

            var body = runCatching {
                client.newCall(request(url.toString())).execute().use { r ->
                    if (r.code == 403 || r.code == 503)
                        throw CloudflareDocumentFetch.CloudflareHttpException(r.code, "")
                    if (!r.isSuccessful) return@use null
                    r.body?.string().orEmpty()
                }
            }.getOrElse {
                runCatching { apiFetcher.get(url.toString()) }
                client.newCall(request(url.toString())).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    r.body?.string().orEmpty()
                }
            } ?: return@withContext null

            val plain = runCatching { MovyCipher.decrypt(body, seed, req.tmdbId) }
                .getOrElse { body } // server may answer plain JSON when unencrypted
            runCatching { JSONObject(plain) }.getOrNull()
        }

    override suspend fun getServers(id: String, videoType: Video.Type): List<Video.Server> {
        val req = requestFor(id, videoType) ?: return emptyList()
        val out = mutableListOf<Video.Server>()
        sourceEndpoints.forEach { (city, label) ->
            val json = runCatching { fetchSourcesJson(req, city) }.getOrNull() ?: return@forEach
            val sources = json.optJSONArray("sources") ?: return@forEach
            if (sources.length() == 0) return@forEach
            out.add(
                Video.Server(
                    id = "$id|$city",
                    name = label,
                    src = json.toString(),
                )
            )
        }
        return out
    }

    override suspend fun getVideo(server: Video.Server): Video {
        val json = runCatching { JSONObject(server.src.ifBlank { server.id }) }.getOrNull()
            ?: error("movy: missing sources payload")
        val sources = json.optJSONArray("sources") ?: error("movy: no sources")
        var best: String? = null
        var bestQ = -1
        for (i in 0 until sources.length()) {
            val s = sources.optJSONObject(i) ?: continue
            val url = s.optString("url").takeIf { it.isNotBlank() } ?: continue
            val q = s.optString("quality").filter { it.isDigit() }.toIntOrNull() ?: 0
            if (q >= bestQ) {
                bestQ = q
                best = url
            }
        }
        val src = best ?: error("movy: no playable source")
        val subs = mutableListOf<Video.Subtitle>()
        json.optJSONArray("subtitles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val file = s.optString("url").takeIf { it.isNotBlank() } ?: continue
                subs.add(Video.Subtitle(label = s.optString("lang").ifBlank { "Sub $i" }, file = file))
            }
        }
        return Video(
            source = src,
            subtitles = subs,
            headers = mapOf("User-Agent" to UA, "Referer" to baseUrl),
        )
    }
}

/**
 * Kotlin port of movy.sx's enc=2 response cipher (from the site's shipped
 * Next.js chunk): seed-scoped XOR keystream with an "mvm1" integrity magic.
 * All arithmetic mirrors JS uint32 semantics via Int overflow.
 */
object MovyCipher {

    private fun o(x: Int): Int {
        var e = x
        e = e xor (e ushr 16)
        e *= 0x85ebca6b.toInt()
        e = e xor (e ushr 13)
        e *= 0xc2b2ae35.toInt()
        e = e xor (e ushr 16)
        return e
    }

    private fun fnv(s: String): Int {
        var a = 0x811c9dc5.toInt()
        for (ch in s) a = (a xor ch.code) * 0x1000193
        return o(a)
    }

    private class State(val s: IntArray, var acc: Int)

    private fun initState(seed: String, mediaId: Int): State {
        val s = IntArray(61)
        var n = o(fnv(seed) xor o((mediaId.toLong() and 0xFFFFFFFFL).toInt() xor 0x9e3779b9.toInt()))
        for (e in 0 until 8) {
            // JS: (e*(e+1)&1)==0 is always true -> the "else" arm never runs.
            val a = ((n.toLong() and 0xFFFFFFFFL) % 61).toInt()
            n = Integer.rotateLeft(n + 0x9e3779b9.toInt(), 7 + (7 and e))
            s[a] = n xor o(n)
            n = o(n + a)
        }
        return State(s, o(0xa5a5a5a5.toInt() xor n))
    }

    private fun nextBlock(st: State, counter: Int): Int {
        val d = ((st.acc.toLong() and 0xFFFFFFFFL) % 61).toInt()
        val r = st.s[d]
        val c = 0x9e3779b9.toInt() * (counter + 1)
        val s = r xor c
        var b = (st.acc xor s) or (st.acc and s) // (l^s)|(l&s) since i==-1
        b = Integer.rotateLeft(b + st.acc, d and 31) xor
            Integer.rotateLeft(st.acc, (d * 7) and 31)
        val l = o(b + 0x9e3779b9.toInt())
        st.s[d] = l
        st.acc = l
        return l
    }

    private fun b64UrlDecode(e: String): ByteArray {
        val a = e.replace('-', '+').replace('_', '/')
            .padEnd(4 * ceil(e.length / 4.0).toInt(), '=')
        return android.util.Base64.decode(a, android.util.Base64.DEFAULT)
    }

    fun decrypt(body: String, seed: String, mediaId: Int): String {
        val bytes = b64UrlDecode(body.trim())
        val st = initState(seed, mediaId)
        val out = ByteArray(bytes.size)
        var counter = 0
        var i = 0
        while (i < bytes.size) {
            val blk = nextBlock(st, counter++)
            for (k in 0 until 4) {
                if (i >= bytes.size) break
                out[i] = (bytes[i].toInt() xor ((blk ushr (8 * k)) and 0xFF)).toByte()
                i++
            }
        }
        // "mvm1" integrity magic
        val magic = byteArrayOf(109, 118, 109, 49)
        for (m in magic.indices) {
            if (m >= out.size || out[m] != magic[m])
                throw IllegalStateException("movy: bad seed or tampered payload")
        }
        return String(out, magic.size, out.size - magic.size, Charsets.UTF_8)
    }
}
