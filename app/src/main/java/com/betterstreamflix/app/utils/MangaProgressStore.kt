package com.betterstreamflix.app.utils

import android.content.Context
import androidx.core.content.edit
import androidx.core.view.isNotEmpty
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists per-manga reading progress (last chapter + page) in a dedicated
 * SharedPreferences file so the reader can resume and the browser can show
 * a "continue reading" shelf. Entries are keyed by provider+manga id; an
 * ordered index array keeps recency for the shelf.
 */
object MangaProgressStore {

    private const val PREFS = "manga_reading_progress"
    private const val KEY_INDEX = "index"
    private const val MAX_RECENT = 40

    data class Entry(
        val provider: String,
        val mangaId: String,
        val title: String,
        val cover: String?,
        val chapterId: String,
        val chapterTitle: String?,
        val pageIndex: Int,
        val updatedAt: Long,
        val chapterIds: List<String>,
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun key(provider: String, mangaId: String) =
        "e|" + (provider + "|" + mangaId).hashCode().toUInt().toString(16)

    fun save(
        context: Context,
        provider: String,
        mangaId: String,
        title: String,
        cover: String?,
        chapterId: String,
        chapterTitle: String?,
        pageIndex: Int,
        chapterIds: List<String>,
    ) {
        val k = key(provider, mangaId)
        val obj = JSONObject()
            .put("provider", provider)
            .put("mangaId", mangaId)
            .put("title", title)
            .put("cover", cover ?: JSONObject.NULL)
            .put("chapterId", chapterId)
            .put("chapterTitle", chapterTitle ?: JSONObject.NULL)
            .put("pageIndex", pageIndex)
            .put("updatedAt", System.currentTimeMillis())
            .put("chapterIds", JSONArray(chapterIds))

        val index = JSONArray(prefs(context).getString(KEY_INDEX, "[]"))
        val keys = ArrayList<String>(index.length() + 1)
        keys.add(k)
        for (i in 0 until index.length()) {
            val existing = index.optString(i)
            if (existing != k) keys.add(existing)
        }

        prefs(context).edit {
            putString(k, obj.toString())
            .putString(KEY_INDEX, JSONArray(keys.take(MAX_RECENT)).toString())
        }
    }

    fun get(context: Context, provider: String, mangaId: String): Entry? =
        parse(prefs(context).getString(key(provider, mangaId), null))

    fun recent(context: Context): List<Entry> {
        val p = prefs(context)
        val index = JSONArray(p.getString(KEY_INDEX, "[]"))
        val out = ArrayList<Entry>(index.length())
        for (i in 0 until index.length()) {
            parse(p.getString(index.optString(i), null))?.let(out::add)
        }
        return out
    }

    fun remove(context: Context, provider: String, mangaId: String) {
        val k = key(provider, mangaId)
        val index = JSONArray(prefs(context).getString(KEY_INDEX, "[]"))
        val keys = ArrayList<String>(index.length())
        for (i in 0 until index.length()) {
            val existing = index.optString(i)
            if (existing != k) keys.add(existing)
        }
        prefs(context).edit {
            remove(k)
            putString(KEY_INDEX, JSONArray(keys).toString())
        }
    }

    private fun parse(raw: String?): Entry? {
        if (raw.isNullOrEmpty()) return null
        return try {
            val o = JSONObject(raw)
            val ids = o.optJSONArray("chapterIds")
            Entry(
                provider = o.optString("provider"),
                mangaId = o.optString("mangaId"),
                title = o.optString("title"),
                cover = o.optString("cover").takeIf { it.isNotEmpty() && it != "null" },
                chapterId = o.optString("chapterId"),
                chapterTitle = o.optString("chapterTitle")
                    .takeIf { it.isNotEmpty() && it != "null" },
                pageIndex = o.optInt("pageIndex"),
                updatedAt = o.optLong("updatedAt"),
                chapterIds = (0 until (ids?.length() ?: 0)).map { ids!!.optString(it) },
            )
        } catch (e: Exception) {
            null
        }
    }
}
