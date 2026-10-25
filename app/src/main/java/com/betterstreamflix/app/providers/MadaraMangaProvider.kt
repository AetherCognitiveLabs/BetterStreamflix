package com.betterstreamflix.app.providers

import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.models.MangaPage
import com.betterstreamflix.app.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Generic provider for WordPress "Madara"-theme manga sites (the dominant
 * scanlation theme — dozens of sites share this exact markup).
 *
 * Conventions (verified on manhuaplus.com):
 * - Series: /manga/{slug}; chapters: /manga/{slug}/chapter-{n}/
 * - Cards: .page-item-detail with a[href*='/manga/'] + img[data-src|src]
 * - Series page: title .post-title h1, cover .summary_image img[data-src],
 *   overview .summary__content/.description-summary, chapters
 *   li.wp-manga-chapter a[href*='/chapter-'] embedded in HTML; if absent,
 *   POST /wp-admin/admin-ajax.php action=manga_get_chapters&manga={id}
 *   (id from #manga-chapters-holder[data-id] or input[name=manga_id])
 * - Pages: .reading-content img (data-src preferred; srcs may carry
 *   surrounding whitespace — trimmed)
 * - Search: /?s={q}&post_type=wp-manga
 */
open class MadaraMangaProvider(
    override val name: String,
    override val baseUrl: String,
    override val language: String,
    override val logo: String,
    private val mangaPath: String = "/manga",
) : MangaProvider {

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"

    private suspend fun doc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", ua).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private suspend fun postChapters(mangaId: String): Document =
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder()
                .add("action", "manga_get_chapters")
                .add("manga", mangaId)
                .build()
            NetworkClient.default.newCall(
                Request.Builder()
                    .url("$baseUrl/wp-admin/admin-ajax.php")
                    .header("User-Agent", ua)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .post(body)
                    .build(),
            ).execute().use { response ->
                Jsoup.parse(response.body?.string().orEmpty(), baseUrl)
            }
        }

    private fun absolute(url: String): String =
        if (url.startsWith("http")) url else "$baseUrl$url"

    private fun imgOf(el: org.jsoup.nodes.Element?): String? = el
        ?.attr("abs:data-src")?.takeIf { it.isNotBlank() }
        ?: el?.attr("abs:src")?.takeIf { it.isNotBlank() }
        ?: el?.attr("abs:data-lazy-src")?.takeIf { it.isNotBlank() }

    private fun parseCards(d: Document): List<Manga> {
        val out = mutableListOf<Manga>()
        val seen = mutableSetOf<String>()
        d.select(".page-item-detail, .c-tabs-item__content, .manga").forEach { card ->
            val a = card.selectFirst("a[href*='$mangaPath/']")
                ?: return@forEach
            val href = Regex("""$mangaPath/[^"'?#\s]+/?""").find(a.attr("href"))?.value
                ?: return@forEach
            val url = absolute(href.trimEnd('/') + "/")
            if (!seen.add(url)) return@forEach
            val title = card.selectFirst(".post-title, .manga-name, h3, h4")?.text()
                ?.trim()?.takeIf { it.isNotBlank() }
                ?: a.attr("title").trim().takeIf { it.isNotBlank() }
                ?: url.substringAfter("$mangaPath/").trim('/')
                    .replace('-', ' ').replaceFirstChar { it.uppercase() }
            out.add(
                Manga(
                    id = url,
                    title = title,
                    cover = imgOf(card.selectFirst("img")),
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
        return parseCards(doc("$baseUrl/?s=$q&post_type=wp-manga"))
    }

    private val chapterPath
        get() = Regex("""$mangaPath/[^"'?#\s]*/chapter-[^"'?#\s]+/?""")
    private val numRegex = Regex("""chapter-(\d+(?:[.-]\d+)?)""", RegexOption.IGNORE_CASE)

    override suspend fun getManga(id: String): Manga {
        var d = doc(id)
        val title = d.selectFirst(".post-title h1, h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: id.substringAfter("$mangaPath/").trim('/').replace('-', ' ')
        val cover = imgOf(d.selectFirst(".summary_image img, .thumb img"))
        val overview = d.selectFirst(
            ".summary__content, .description-summary, .summary_content",
        )?.text()?.trim()?.takeIf { it.isNotBlank() }
        val author = d.selectFirst(".author-content a, .post-author a")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }
        val status = d.selectFirst(".post-status .summary-content, .post-status")
            ?.text()?.trim()?.takeIf { it.isNotBlank() }

        if (d.select("li.wp-manga-chapter a[href], .wp-manga-chapter a[href]")
            .isEmpty()
        ) {
            val mangaId = d.selectFirst("#manga-chapters-holder")?.attr("data-id")
                ?: d.selectFirst("input[name=manga_id]")?.attr("value")
                ?: d.selectFirst(".wp-manga[data-id]")?.attr("data-id")
            if (!mangaId.isNullOrBlank()) d = postChapters(mangaId)
        }

        val chapters = d.select(
            "li.wp-manga-chapter a[href], .wp-manga-chapter a[href], " +
                "a[href*='/chapter-']",
        ).mapNotNull { a ->
            val path = chapterPath.find(a.attr("href"))?.value
                ?: return@mapNotNull null
            val url = absolute(path)
            val label = a.text().trim()
            val num = numRegex.find(url)?.groupValues?.get(1)
                ?.replace('-', '.')
                ?: Regex("""(\d+(?:\.\d+)?)""").find(label)?.value
            MangaChapter(
                id = url,
                number = num?.toFloatOrNull() ?: 0f,
                title = label.takeIf { it.isNotBlank() },
            )
        }.distinctBy { it.id }.sortedBy { it.number }

        val manga = Manga(
            id = id,
            title = title,
            cover = cover,
            overview = overview,
            author = author,
            status = status,
            providerName = name,
            chapters = chapters,
        )
        chapters.forEach { it.manga = manga }
        return manga
    }

    override suspend fun getPages(chapterId: String): List<MangaPage> {
        val d = doc(chapterId)
        val imgs = d.select(".reading-content img, .page-break img, img.wp-manga-chapter-img")
        val list = if (imgs.isEmpty()) d.select("img") else imgs
        val imageExt = Regex("""\.(webp|jpe?g|png)(\?|#|$)""", RegexOption.IGNORE_CASE)
        return list.mapNotNull { img ->
            val url = (img.attr("abs:data-src").takeIf { it.isNotBlank() }
                ?: img.attr("abs:src").takeIf { it.isNotBlank() })
                ?.trim()
                ?: return@mapNotNull null
            if (url.startsWith("http") && !url.contains("logo") &&
                imageExt.containsMatchIn(url)
            ) url else null
        }.distinct().mapIndexed { i, url ->
            MangaPage(
                index = i,
                imageUrl = url,
                headers = mapOf(
                    "User-Agent" to ua,
                    "Referer" to baseUrl,
                ),
            )
        }
    }
}
