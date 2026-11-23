package com.betterstreamflix.app.utils

import android.content.Context
import androidx.core.content.edit
import androidx.core.view.isNotEmpty

/**
 * Manga favorites backed by a single SharedPreferences StringSet. Each
 * record packs provider/id/title/cover with a separator that cannot occur
 * in ids (\u0001). Ordering follows insertion (LinkedHashSet preserved
 * through SharedPreferences' unordered get, so we re-sort on read).
 */
object MangaFavoritesStore {

    private const val PREFS = "manga_favorites"
    private const val KEY = "items"
    private const val SEP = ""

    data class Fav(
        val provider: String,
        val mangaId: String,
        val title: String,
        val cover: String?,
        val addedAt: Long,
    )

    private fun pack(f: Fav) =
        listOf(f.provider, f.mangaId, f.title, f.cover ?: "", f.addedAt)
            .joinToString(SEP)

    private fun unpack(s: String): Fav? {
        val p = s.split(SEP)
        return if (p.size >= 5) {
            Fav(p[0], p[1], p[2], p[3].takeIf { it.isNotEmpty() },
                p[4].toLongOrNull() ?: 0L)
        } else null
    }

    private fun all(context: Context): MutableSet<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY, emptySet()).orEmpty().toMutableSet()

    fun isFavorite(context: Context, provider: String, mangaId: String): Boolean =
        all(context).any { it.startsWith("$provider$SEP$mangaId$SEP") }

    fun toggle(
        context: Context,
        provider: String,
        mangaId: String,
        title: String,
        cover: String?,
    ): Boolean {
        val items = all(context)
        val existing = items.firstOrNull {
            it.startsWith("$provider$SEP$mangaId$SEP")
        }
        val nowFav = existing == null
        if (existing != null) items.remove(existing)
        else items.add(pack(Fav(provider, mangaId, title, cover,
            System.currentTimeMillis())))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit { putStringSet(KEY, items) }
        return nowFav
    }

    fun list(context: Context): List<Fav> =
        all(context).mapNotNull(::unpack).sortedByDescending { it.addedAt }
}
