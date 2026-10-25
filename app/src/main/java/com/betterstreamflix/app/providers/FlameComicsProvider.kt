package com.betterstreamflix.app.providers

import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.models.MangaPage
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Flame Comics (flamecomics.xyz) — Next.js scanlation site with full
 * __NEXT_DATA__ hydration JSON on every page. Home exposes
 * pageProps.{latestEntries,popularEntries,staffPicks} blocks with series
 * {series_id,title,cover,type,status}; /browse ships the entire catalog for
 * client-side filtering. Series pages carry pageProps.chapters[] with
 * {chapter_id,chapter,token}; chapter pages /series/{id}/{token} expose
 * pageProps.chapter.images keyed by page index, resolving to
 * cdn.flamecomics.xyz/uploads/images/series/{id}/{token}/{name}?{edit_time}.
 */
object FlameComicsProvider : MangaProvider {

    override val name = "FlameComics"
    override val baseUrl = "https://flamecomics.xyz"
    override val language = "en"
    override val logo = "$baseUrl/favicon.ico"

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
    private const val CDN = "https://cdn.flamecomics.xyz/uploads/images/series"

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", UA).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            response.body?.string().orEmpty()
        }
    }

    private val nextDataRegex = Regex(
        """<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""",
        RegexOption.DOT_MATCHES_ALL,
    )

    private suspend fun pageProps(url: String): JSONObject? {
        val html = get(url)
        val raw = nextDataRegex.find(html)?.groupValues?.get(1) ?: return null
        return runCatching {
            JSONObject(raw).optJSONObject("props")?.optJSONObject("pageProps")
        }.getOrNull()
    }

    private fun coverOf(seriesId: String, cover: String?): String? {
        val file = cover?.takeIf { it.isNotBlank() } ?: "thumbnail.webp"
        return "$CDN/$seriesId/$file"
    }

    private fun mangaOf(s: JSONObject): Manga? {
        val id = s.optInt("series_id", -1)
        if (id < 0) return null
        val title = s.optString("title").takeIf { it.isNotBlank() } ?: return null
        return Manga(
            id = "$baseUrl/series/$id",
            title = title,
            cover = coverOf(id.toString(), s.optString("cover").takeIf { it.isNotBlank() }),
            overview = s.optString("description")
                .replace(Regex("""<[^>]+>"""), "")
                .takeIf { it.isNotBlank() },
            status = s.optString("status").takeIf { it.isNotBlank() },
            providerName = name,
        )
    }

    private fun blockSeries(pp: JSONObject?, vararg keys: String): List<Manga> {
        if (pp == null) return emptyList()
        for (key in keys) {
            val section = pp.optJSONObject(key) ?: continue
            val blocks = section.optJSONArray("blocks") ?: continue
            val out = mutableListOf<Manga>()
            for (i in 0 until blocks.length()) {
                val series = blocks.optJSONObject(i)?.optJSONArray("series") ?: continue
                for (j in 0 until series.length()) {
                    mangaOf(series.optJSONObject(j) ?: continue)?.let { out.add(it) }
                }
            }
            if (out.isNotEmpty()) return out.distinctBy { it.id }
        }
        return emptyList()
    }

    override suspend fun getHome(): List<MangaCategory> {
        val pp = pageProps(baseUrl) ?: return emptyList()
        val categories = mutableListOf<MangaCategory>()
        blockSeries(pp, "latestEntries").takeIf { it.isNotEmpty() }
            ?.let { categories.add(MangaCategory("Latest", it)) }
        blockSeries(pp, "popularEntries").takeIf { it.isNotEmpty() }
            ?.let { categories.add(MangaCategory("Popular", it)) }
        blockSeries(pp, "staffPicks").takeIf { it.isNotEmpty() }
            ?.let { categories.add(MangaCategory("Staff Picks", it)) }
        return categories
    }

    override suspend fun search(query: String, page: Int): List<Manga> {
        if (query.isBlank() || page > 1) return emptyList()
        val pp = pageProps("$baseUrl/browse?search=${URLEncoder.encode(query, "UTF-8")}")
            ?: return emptyList()
        val series = pp.optJSONArray("series") ?: return emptyList()
        val q = query.trim().lowercase()
        return (0 until series.length())
            .mapNotNull { i -> series.optJSONObject(i) }
            .filter {
                it.optString("title").lowercase().contains(q) ||
                    it.optString("description").lowercase().contains(q)
            }
            .mapNotNull(::mangaOf)
    }

    override suspend fun getManga(id: String): Manga {
        val pp = pageProps(id) ?: return Manga(id = id, title = "", providerName = name)
        val s = pp.optJSONObject("series") ?: JSONObject()
        val sid = s.optString("series_id", id.substringAfterLast('/'))
        val chapters = mutableListOf<MangaChapter>()
        pp.optJSONArray("chapters")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val token = c.optString("token").takeIf { it.isNotBlank() } ?: continue
                chapters.add(
                    MangaChapter(
                        id = "$id/$token",
                        number = c.optString("chapter").toFloatOrNull()
                            ?: (i + 1).toFloat(),
                        title = c.optString("title").takeIf { it.isNotBlank() },
                    )
                )
            }
        }
        chapters.sortBy { it.number }
        val manga = Manga(
            id = id,
            title = s.optString("title").takeIf { it.isNotBlank() } ?: "",
            cover = coverOf(sid, s.optString("cover").takeIf { it.isNotBlank() }),
            overview = s.optString("description")
                .replace(Regex("""<[^>]+>"""), "")
                .takeIf { it.isNotBlank() },
            status = s.optString("status").takeIf { it.isNotBlank() },
            providerName = name,
            chapters = chapters,
        )
        chapters.forEach { it.manga = manga }
        return manga
    }

    override suspend fun getPages(chapterId: String): List<MangaPage> {
        val pp = pageProps(chapterId) ?: return emptyList()
        val chapter = pp.optJSONObject("chapter") ?: return emptyList()
        val sid = chapter.optString("series_id")
        val token = chapter.optString("token").takeIf { it.isNotBlank() }
            ?: chapterId.substringAfterLast('/')
        val edit = chapter.optString("edit_time").takeIf { it.isNotBlank() }
        val images = chapter.optJSONObject("images") ?: return emptyList()
        val keys = images.keys().asSequence()
            .mapNotNull { it.toIntOrNull() }
            .sorted()
            .toList()
        return keys.map { idx ->
            val img = images.optJSONObject(idx.toString()) ?: JSONObject()
            val file = img.optString("name")
            MangaPage(
                index = idx,
                imageUrl = "$CDN/$sid/$token/$file" + (edit?.let { "?$it" } ?: ""),
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to "$baseUrl/",
                ),
            )
        }
    }
}
