package com.betterstreamflix.app.models

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.io.Serializable

/**
 * Manga catalog entry. [id] is provider-scoped (usually the manga page URL).
 * Chapters may be embedded directly or resolved lazily by the provider.
 */
@Parcelize
data class Manga(
    var id: String = "",
    var title: String = "",
    var cover: String? = null,
    var overview: String? = null,
    var author: String? = null,
    var artist: String? = null,
    var status: String? = null,
    var released: String? = null,
    var genres: List<String> = emptyList(),
    var providerName: String = "",
    var chapters: List<MangaChapter> = emptyList(),
    var isFavorite: Boolean = false,
    var lastReadChapterId: String? = null,
) : Parcelable, Serializable

@Parcelize
data class MangaChapter(
    var id: String = "",
    var number: Float = 0f,
    var title: String? = null,
    var released: String? = null,
    var manga: Manga? = null,
    var isRead: Boolean = false,
) : Parcelable, Serializable

@Parcelize
data class MangaPage(
    var index: Int = 0,
    var imageUrl: String = "",
    var headers: Map<String, String> = emptyMap(),
) : Parcelable, Serializable

data class MangaCategory(
    var name: String,
    var list: List<Manga>,
)
