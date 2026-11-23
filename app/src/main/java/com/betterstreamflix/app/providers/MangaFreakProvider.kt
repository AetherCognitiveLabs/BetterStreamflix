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
 * MangaFreak (ww1.mangafreak.me) — classic server-rendered manga reader.
 * Catalog cards: .latest_item / a[href^=/Manga/]. Manga pages list chapters
 * as /Read1_{slug}_{chapter} links; every read page embeds ALL page images
 * inline (images.mangafreak.me/mangas/{slug}/{slug}_{ch}/..._{n}.jpg), so a
 * chapter resolves in a single request. Search is GET /Find/{query}.
 */
object MangaFreakProvider : MangaProvider {

    override val name = "MangaFreak"
    override val baseUrl = "https://ww1.mangafreak.me"
    override val language = "en"
    override val logo = "$baseUrl/images/logo.png"

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"

    private suspend fun doc(url: String): Document = withContext(Dispatchers.IO) {
        NetworkClient.default.newCall(
            Request.Builder().url(url).header("User-Agent", UA).get().build(),
        ).execute().use { response ->
            if (!response.isSuccessful) error("$name ${response.code} for $url")
            Jsoup.parse(response.body?.string().orEmpty(), url)
        }
    }

    private fun absolute(url: String): String = when {
        url.startsWith("http") -> url
        else -> "$baseUrl${url.removePrefix("/").let { "/$it" }}"
    }

    private fun parseItems(d: Document): List<Manga> {
        val out = mutableListOf<Manga>()
        val seen = mutableSetOf<String>()
        d.select("a[href^='/Manga/'], a.image[href]").forEach { a ->
            val href = a.attr("href")
            if (!href.startsWith("/Manga/") && !href.contains("/Manga/")) return@forEach
            val url = absolute(href)
            if (!seen.add(url)) return@forEach
            val img = a.selectFirst("img[src]")
            val cover = img?.attr("abs:src")?.takeIf { it.isNotBlank() }
            val title = a.attr("title").takeIf { it.isNotBlank() }
                ?: img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.attr("title")
                ?: a.text().takeIf { it.isNotBlank() && it.length < 100 }
                ?: url.substringAfterLast('/').replace('_', ' ')
            out.add(
                Manga(
                    id = url,
                    title = title,
                    cover = cover,
                    providerName = name,
                )
            )
        }
        return out
    }

    override suspend fun getHome(): List<MangaCategory> {
        val d = doc(baseUrl)
        val latest = d.select(".latest_item").mapNotNull { item ->
            val a = item.selectFirst("a[href^='/Manga/']") ?: return@mapNotNull null
            val url = absolute(a.attr("href"))
            Manga(
                id = url,
                title = item.selectFirst("a.name")?.text()?.takeIf { it.isNotBlank() }
                    ?: a.attr("title").takeIf { it.isNotBlank() }
                    ?: url.substringAfterLast('/').replace('_', ' '),
                cover = a.selectFirst("img[src]")?.attr("abs:src")?.takeIf { it.isNotBlank() },
                providerName = name,
            )
        }.distinctBy { it.id }
        val categories = mutableListOf<MangaCategory>()
        if (latest.isNotEmpty()) categories.add(MangaCategory("Latest Updates", latest))
        val popular = parseItems(d).filter { it.id !in latest.map { l -> l.id }.toSet() }
        if (popular.isNotEmpty()) categories.add(MangaCategory("Popular", popular))
        return categories
    }

    override suspend fun search(query: String, page: Int): List<Manga> {
        if (query.isBlank() || page > 1) return emptyList()
        val path = URLEncoder.encode(query.trim().replace(' ', '_'), "UTF-8")
            .replace("+", "%20")
        return parseItems(doc("$baseUrl/Find/$path"))
    }

    private val chapterRegex = Regex("""/Read1_[^"'\s<>]+""")

    override suspend fun getManga(id: String): Manga {
        val d = doc(id)
        val title = d.selectFirst("h1")?.text()?.takeIf { it.isNotBlank() }
            ?: d.selectFirst("meta[property='og:title']")?.attr("content")
                ?.substringBefore(" - ")?.trim()
            ?: id.substringAfterLast('/').replace('_', ' ')
        val cover = d.selectFirst("meta[property='og:image']")?.attr("content")
            ?: d.selectFirst("img[src*='manga_images']")?.attr("abs:src")
        val overview = d.selectFirst("meta[name=description]")?.attr("content")
            ?.takeIf { it.isNotBlank() }

        val chapters = chapterRegex.findAll(d.html())
            .map { it.value }
            .distinct()
            .mapNotNull { path ->
                val num = Regex("""_(\d+(?:e\d+)?)(?:_|$)""").find(path)
                    ?.groupValues?.get(1)
                    ?.removeSuffix("e")
                    ?.toFloatOrNull()
                    ?: return@mapNotNull null
                MangaChapter(
                    id = absolute(path),
                    number = num,
                )
            }
            .sortedBy { it.number }
            .toList()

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
        val d = doc(chapterId)
        return d.select("img[src]")
            .mapNotNull { it.attr("abs:src").takeIf { s -> s.isNotBlank() } }
            .filter { it.contains("/mangas/") && it.endsWith(".jpg") }
            .distinct()
            .sortedBy {
                Regex("""_(\d+)\.jpg$""").find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE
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
