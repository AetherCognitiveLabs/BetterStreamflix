package com.betterstreamflix.app.activities.manga

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.betterstreamflix.app.R
import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaChapter
import com.betterstreamflix.app.providers.MangaProvider
import com.betterstreamflix.app.utils.MangaFavoritesStore
import com.betterstreamflix.app.utils.MangaProgressStore
import com.betterstreamflix.app.utils.ThemeManager
import com.betterstreamflix.app.utils.UserPreferences
import com.bumptech.glide.Glide
import kotlinx.coroutines.launch

/**
 * Manga detail + chapter list. Opens [MangaReaderActivity] on selection and
 * forwards the complete chapter id list so the reader can page chapters.
 */
class MangaChaptersActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PROVIDER = "extra_provider"
        const val EXTRA_MANGA_ID = "extra_manga_id"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_MANGA_COVER = "extra_manga_cover"

        fun intent(
            context: Context,
            provider: MangaProvider,
            manga: Manga,
        ): Intent = Intent(context, MangaChaptersActivity::class.java).apply {
            putExtra(EXTRA_PROVIDER, provider.name)
            putExtra(EXTRA_MANGA_ID, manga.id)
            putExtra(EXTRA_MANGA_TITLE, manga.title)
            putExtra(EXTRA_MANGA_COVER, manga.cover)
        }
    }

    private lateinit var provider: MangaProvider
    private var mangaId: String = ""
    private val adapter = ChapterAdapter()
    private var progress: MangaProgressStore.Entry? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeManager.mobileThemeRes(UserPreferences.selectedTheme))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_chapters)

        provider = MangaProvider.find(intent.getStringExtra(EXTRA_PROVIDER))
            ?: run { finish(); return }
        mangaId = intent.getStringExtra(EXTRA_MANGA_ID).orEmpty()
        progress = MangaProgressStore.get(this, provider.name, mangaId)

        findViewById<TextView>(R.id.manga_detail_title).apply {
            text = intent.getStringExtra(EXTRA_MANGA_TITLE).orEmpty()
            isFocusable = true
            isClickable = true
            setOnClickListener { toggleFavorite() }
        }
        val coverView = findViewById<ImageView>(R.id.manga_detail_cover)
        intent.getStringExtra(EXTRA_MANGA_COVER)?.takeIf { it.isNotBlank() }
            ?.let { Glide.with(coverView).load(it).into(coverView) }

        val list = findViewById<RecyclerView>(R.id.manga_chapters)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        refreshFavStar()

        lifecycleScope.launch {
            try {
                val manga = provider.getManga(mangaId)
                findViewById<TextView>(R.id.manga_detail_title).text =
                    manga.title
                manga.cover?.takeIf { it.isNotBlank() }
                    ?.let { Glide.with(coverView).load(it).into(coverView) }
                findViewById<TextView>(R.id.manga_detail_overview).text =
                    manga.overview.orEmpty()
                refreshFavStar()
                adapter.submit(manga.chapters)
            } catch (e: Exception) {
                adapter.submit(emptyList())
            }
        }
    }

    private fun toggleFavorite() {
        val titleView = findViewById<TextView>(R.id.manga_detail_title)
        val fav = MangaFavoritesStore.toggle(
            this, provider.name, mangaId,
            titleView.text?.toString().orEmpty().removePrefix("★ "),
            intent.getStringExtra(EXTRA_MANGA_COVER),
        )
        refreshFavStar()
        if (fav) toast(R.string.manga_fav_added) else toast(R.string.manga_fav_removed)
    }

    private fun refreshFavStar() {
        val titleView = findViewById<TextView>(R.id.manga_detail_title)
        val base = titleView.text?.toString().orEmpty().removePrefix("★ ")
        val fav = MangaFavoritesStore.isFavorite(this, provider.name, mangaId)
        titleView.text = if (fav) "★ $base" else base
    }

    private fun toast(res: Int) =
        android.widget.Toast.makeText(this, res, android.widget.Toast.LENGTH_SHORT).show()

    private fun chapterLabel(chapter: MangaChapter): String =
        chapter.title ?: getString(
            R.string.manga_chapter_label,
            chapter.number.let {
                if (it == it.toInt().toFloat()) it.toInt().toString() else it.toString()
            },
        )

    private fun openChapter(chapter: MangaChapter) {
        startActivity(
            MangaReaderActivity.intent(
                this,
                provider,
                chapter.id,
                chapterLabel(chapter),
                adapter.items.map { it.id },
                mangaId = mangaId,
                mangaTitle = findViewById<TextView>(R.id.manga_detail_title).text
                    ?.toString().orEmpty(),
                mangaCover = intent.getStringExtra(EXTRA_MANGA_COVER),
            )
        )
    }

    override fun onResume() {
        super.onResume()
        if (!::provider.isInitialized) return
        progress = MangaProgressStore.get(this, provider.name, mangaId)
        if (adapter.items.isNotEmpty()) adapter.notifyDataSetChanged()
    }

    private inner class ChapterAdapter :
        RecyclerView.Adapter<ChapterAdapter.VH>() {

        val items = mutableListOf<MangaChapter>()

        fun submit(list: List<MangaChapter>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val label: TextView = view.findViewById(R.id.manga_chapter_name)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_manga_chapter, parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val chapter = items[position]
            holder.label.text = chapterLabel(chapter)
            val lastIdx = items.indexOfFirst { it.id == progress?.chapterId }
            holder.label.alpha =
                if (lastIdx >= 0 && position <= lastIdx) 0.55f else 1.0f
            holder.itemView.setOnClickListener { openChapter(chapter) }
            holder.itemView.isFocusable = true
            holder.itemView.isClickable = true
        }
    }
}
