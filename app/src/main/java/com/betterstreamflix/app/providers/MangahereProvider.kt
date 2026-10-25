package com.betterstreamflix.app.providers

import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.models.MangaPage
import com.betterstreamflix.app.utils.JsUnpacker
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * MangaHere (mangahere.cc) — classic long-running English reader.
 * Cards: img.manga-list-*-cover inside a[href*='/manga/']; series ids are
 * /manga/{slug}/; chapters /manga/{slug}/c{n}/1.html (volumes v{n}/c{n}).
 * Search: /search?title={q} (.manga-list-4 items).
 * Pages: chapter HTML exposes chapterid + imagecount + #dm5_key; each page
 * resolves via GET {dir}chapterfun.ashx?cid&page&key -> Dean-Edwards packed
 * JS (JsUnpacker) whose `d` array yields the CDN url (d[0] may be a suffix
 * onto a '//host/...jpg' base literal in the same script).
 */
object MangahereProvider : MangaProvider {

    override val name = "MangaHere"
    override val baseUrl = "https://www.mangahere.cc"
    override val language = "en"
    override val logo = "$baseUrl/favicon.ico"

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"

    private suspend fun get(url: String, referer: String = baseUrl): String =
        withContext(Dispatchers.IO) {
            NetworkClient.default.newCall(
                Request.Builder().url(url).header("User-Agent", UA)
                    .header("Referer", referer).get().build(),
            ).execute().use { response ->
                if (!response.isSuccessful) error("$name ${response.code} for $url")
                response.body?.string().orEmpty()
            }
        }

    private suspend fun doc(url: String): Document = Jsoup.parse(get(url), url)

    private fun absolute(url: String): String =
        if (url.startsWith("http")) url else "$baseUrl$url"

    private fun parseCards(d: Document): List<Manga> {
        val out = mutableListOf<Manga>()
        val seen = mutableSetOf<String>()
        d.select("img[class*='manga-list'][class*='-cover']").forEach { img ->
            val a = img.closest("a[href*='/manga/']") ?: return@forEach
            val path = Regex("""/manga/[a-zA-Z0-9_]+/""").find(a.attr("href"))?.value
                ?: return@forEach
            val url = absolute(path)
            if (!seen.add(url)) return@forEach
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: img.attr("alt").takeIf { it.isNotBlank() }
                ?: path.trim('/').substringAfterLast('/').replace('_', ' ')
            out.add(
                Manga(
                    id = url,
                    title = title,
                    cover = img.attr("abs:src").takeIf { it.isNotBlank() },
                    providerName = name,
                )
            )
        }
        return out
    }

    override suspend fun getHome(): List<MangaCategory> {
        val latest = parseCards(doc(baseUrl))
        return if (latest.isEmpty()) emptyList()
        else listOf(MangaCategory("Latest Updates", latest))
    }

    override suspend fun search(query: String, page: Int): List<Manga> {
        if (query.isBlank() || page > 1) return emptyList()
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return parseCards(doc("$baseUrl/search?title=$q"))
    }

    private val chapterPath = Regex("""/manga/[a-zA-Z0-9_]+/(?:v\d+/)?c[\d.]+/\d+\.html""")
    private val numRegex = Regex("""/c([\d.]+)/""")

    override suspend fun getManga(id: String): Manga {
        val d = doc(id)
        val title = d.selectFirst("h1, .detail-info-text-title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: id.trim('/').substringAfterLast('/').replace('_', ' ')
        val cover = d.selectFirst(".detail-main-cover img, img.detail-info-cover-img")
            ?.attr("abs:src")?.takeIf { it.isNotBlank() }
            ?: d.selectFirst("meta[property='og:image']")?.attr("content")
        val overview = d.selectFirst(".fullcontent, .detail-info p, #show")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }

        val chapters = d.select("a[href*='/manga/']").mapNotNull { a ->
            val path = chapterPath.find(a.attr("href"))?.value
                ?: return@mapNotNull null
            MangaChapter(
                id = absolute(path),
                number = numRegex.find(path)?.groupValues?.get(1)
                    ?.toFloatOrNull() ?: 0f,
                title = a.attr("title").takeIf { it.isNotBlank() }
                    ?: a.text().trim().takeIf { it.isNotBlank() },
            )
        }.distinctBy { it.id }.sortedBy { it.number }

        val manga = Manga(
            id = id,
            title = title,
            cover = cover,
            overview = overview,
            providerName = name,
            chapters = chapters,
        )
        chapters.forEach { it.manga = manga }
        return manga
    }

    private val chapterIdRegex = Regex("""chapterid\s*=\s*(\d+)""")
    private val imageCountRegex = Regex("""imagecount\s*=\s*(\d+)""")
    private val dm5KeyRegex = Regex("""id="dm5_key"\s+value="([^"]*)"""")
    private val packedRegex = Regex("""(\}\s*\('.*?'\.split\('\|'\))""")
    private val dArrayRegex = Regex("""\bd\s*=\s*\[([^\]]*)\]""")
    private val stringLit = Regex("""["']([^"']+)["']""")
    private val baseUrlLit = Regex("""["']((?:https?:)?//[^'"]+)["']""")

    override suspend fun getPages(chapterId: String): List<MangaPage> {
        val html = get(chapterId)
        val cid = chapterIdRegex.find(html)?.groupValues?.get(1) ?: return emptyList()
        val count = imageCountRegex.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: return emptyList()
        val key = dm5KeyRegex.find(html)?.groupValues?.get(1).orEmpty()
        val dir = chapterId.substringBeforeLast('/') + "/"

        val urls = ArrayList<String>(count)
        for (p in 1..count) {
            val raw = try {
                get("${dir}chapterfun.ashx?cid=$cid&page=$p&key=$key", chapterId)
            } catch (e: Exception) {
                break
            }
            resolvePageUrl(raw)?.let(urls::add) ?: break
        }
        return urls.mapIndexed { i, url ->
            MangaPage(
                index = i,
                imageUrl = url,
                headers = mapOf(
                    "User-Agent" to UA,
                    "Referer" to baseUrl,
                ),
            )
        }
    }

    /** Unpacks the chapterfun.ashx response and rebuilds d[0]. */
    private fun resolvePageUrl(raw: String): String? {
        val packed = packedRegex.find(
            raw.substringAfter("function(p,a,c,k,e,d){"),
        )?.groupValues?.get(1) ?: return null
        val js = JsUnpacker(packed).unpack() ?: return null
        val first = dArrayRegex.find(js)?.groupValues?.get(1)
            ?.let { stringLit.find(it)?.groupValues?.get(1) }
            ?: return null
        return when {
            first.startsWith("http") -> first
            first.startsWith("//") -> "https:$first"
            first.startsWith("/") -> {
                val base = baseUrlLit.find(js)?.groupValues?.get(1)
                    ?.let { if (it.startsWith("//")) "https:$it" else it }
                    ?: return null
                base + first
            }
            else -> null
        }
    }
}
