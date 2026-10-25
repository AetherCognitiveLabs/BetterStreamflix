package com.betterstreamflix.app.providers

import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.models.MangaPage
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * WeebCentral (weebcentral.com) — server-rendered English manga reader.
 * Series routes: /series/{ulid}/{slug}; chapter routes: /chapters/{ulid}.
 * Full chapter list: GET /series/{ulid}/full-chapter-list (htmx fragment).
 * Page images: GET /chapters/{ulid}/images?is_prev=False&reading_style=long_strip
 * -> <img src="https://scans-hot.planeptune.us/manga/{title}/{ch}-{n}.png">.
 * Search: GET /search/data?text={q} returns <article> cards (htmx).
 * Covers derive from the series ULID: temp.compsci88.com/cover/{size}/{ulid}.webp.
 */
object WeebCentralProvider : MangaProvider {

    override val name = "WeebCentral"
    override val baseUrl = "https://weebcentral.com"
    override val language = "en"
    override val logo = "$baseUrl/static/images/brand.png"

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"
    private const val COVER_BASE = "https://temp.compsci88.com/cover/normal"

    private suspend fun doc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", UA).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private fun absolute(url: String): String =
        if (url.startsWith("http")) url else "$baseUrl$url"

    private fun seriesUlid(url: String): String? =
        Regex("""/series/([0-9A-Z]+)""").find(url)?.groupValues?.get(1)

    private fun coverFor(url: String, fallback: String? = null): String? =
        seriesUlid(url)?.let { "$COVER_BASE/$it.webp" } ?: fallback

    private fun parseCards(d: Document): List<Manga> {
        val out = mutableListOf<Manga>()
        val seen = mutableSetOf<String>()
        d.select("a[href*='/series/']").forEach { a ->
            val href = a.attr("href")
            val path = Regex("""/series/[0-9A-Z]+/[^"'?#\s]+""").find(href)?.value
                ?: return@forEach
            val url = absolute(path)
            if (!seen.add(url)) return@forEach
            val title = a.selectFirst("img[alt]")?.attr("alt")
                    ?.removeSuffix(" cover")?.trim()?.takeIf { it.isNotBlank() }
                ?: a.selectFirst(".truncate.text-white")?.text()
                    ?.takeIf { it.isNotBlank() }
                ?: a.attr("data-tip").takeIf { it.isNotBlank() }
                ?: path.substringAfterLast('/').replace('-', ' ')
            val img = a.selectFirst("img[src], source[srcset]")
            val cover = coverFor(
                url,
                img?.attr("abs:src")?.takeIf { it.isNotBlank() }
                    ?: img?.attr("abs:srcset")?.takeIf { it.isNotBlank() },
            )
            out.add(Manga(id = url, title = title, cover = cover, providerName = name))
        }
        return out
    }

    override suspend fun getHome(): List<MangaCategory> {
        val d = doc(baseUrl)
        val latest = parseCards(d)
        return if (latest.isEmpty()) emptyList()
        else listOf(MangaCategory("Latest Updates", latest))
    }

    override suspend fun search(query: String, page: Int): List<Manga> {
        if (query.isBlank() || page > 1) return emptyList()
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return parseCards(doc("$baseUrl/search/data?text=$q&limit=24&display_mode=Full%20Display"))
    }

    private val chapterLink = Regex("""/chapters/[0-9A-Z]+""")
    private val numberRegex = Regex("""(\d+(?:\.\d+)?)""")

    override suspend fun getManga(id: String): Manga {
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.selectFirst("meta[property='og:title']")?.attr("content")
                ?.substringBefore(" - ")?.trim()
            ?: id.substringAfterLast('/').replace('-', ' ')
        val cover = coverFor(
            id,
            d.selectFirst("meta[property='og:image']")?.attr("content"),
        )
        val overview = d.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }

        val ulid = seriesUlid(id)
        val chapters = if (ulid == null) {
            emptyList()
        } else {
            val list = doc("$baseUrl/series/$ulid/full-chapter-list")
            list.select("a[href*='/chapters/']").mapNotNull { a ->
                val path = chapterLink.find(a.attr("href"))?.value
                    ?: return@mapNotNull null
                val label = (a.selectFirst("span.grow span")?.text()
                    ?: a.selectFirst("span.grow")?.text()
                    ?: a.text()).trim()
                MangaChapter(
                    id = absolute(path),
                    number = numberRegex.findAll(label).lastOrNull()
                        ?.value?.toFloatOrNull() ?: 0f,
                    title = label.takeIf { it.isNotBlank() },
                )
            }.distinctBy { it.id }.sortedBy { it.number }
        }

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

    override suspend fun getPages(chapterId: String): List<MangaPage> {
        val path = chapterLink.find(chapterId)?.value ?: return emptyList()
        val d = doc("$baseUrl$path/images?is_prev=False&reading_style=long_strip")
        return d.select("#chapter-images img[src], section img[src]")
            .mapNotNull { it.attr("abs:src").takeIf { s -> s.isNotBlank() } }
            .filter { it.startsWith("http") }
            .distinct()
            .sortedBy {
                Regex("""-(\d+)\.[a-z]+$""").find(it)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE
            }
            .mapIndexed { i, url ->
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
}
