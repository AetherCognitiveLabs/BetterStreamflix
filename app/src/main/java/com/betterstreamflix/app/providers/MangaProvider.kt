package com.betterstreamflix.app.providers

import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.models.MangaPage

/**
 * Contract for manga/comic sources. Distinct from [Provider] which is built
 * around Video playback — manga sources yield page image lists instead.
 */
interface MangaProvider {

    val name: String
    val baseUrl: String
    val language: String
    val logo: String

    /** Featured / latest manga sections for the browse screen. */
    suspend fun getHome(): List<MangaCategory>

    /** Search the catalog. [page] is 1-based. */
    suspend fun search(query: String, page: Int = 1): List<Manga>

    /** Full manga metadata including the chapter list. */
    suspend fun getManga(id: String): Manga

    /** Ordered page images for [MangaChapter.id]. */
    suspend fun getPages(chapterId: String): List<MangaPage>

    companion object {

        /**
         * Registered manga providers, shown in the manga browser. Keep this
         * list separate from the video [providers] registry.
         */
        val list: List<MangaProvider> = listOf(
            MangaFreakProvider,
            FlameComicsProvider,
            WeebCentralProvider,
            MangahereProvider,
            MadaraMangaProvider(
                name = "ManhuaPlus",
                baseUrl = "https://manhuaplus.com",
                language = "en",
                logo = "https://manhuaplus.com/wp-content/uploads/2017/10/logo-1-1.png",
            ),
            MadaraMangaProvider(
                name = "Toonily",
                baseUrl = "https://toonily.com",
                language = "en",
                logo = "https://toonily.com/favicon.ico",
                mangaPath = "/serie",
            ),
        )

        fun find(name: String?): MangaProvider? =
            list.firstOrNull { it.name == name }
    }
}
