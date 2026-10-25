package com.betterstreamflix.app.activities.manga

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.betterstreamflix.app.R
import com.betterstreamflix.app.models.Manga
import com.betterstreamflix.app.models.MangaCategory
import com.betterstreamflix.app.providers.MangaProvider
import com.betterstreamflix.app.utils.MangaFavoritesStore
import com.betterstreamflix.app.utils.MangaProgressStore
import com.betterstreamflix.app.utils.ThemeManager
import com.betterstreamflix.app.utils.UserPreferences
import com.bumptech.glide.Glide
import kotlinx.coroutines.launch

/**
 * Manga catalog browser: provider header, search field, cover grid, and
 * category rows folded into one vertical list. Entry point for the whole
 * manga subsystem — launched via [intent].
 */
class MangaBrowserActivity : AppCompatActivity() {

    companion object {
        fun intent(context: Context): Intent =
            Intent(context, MangaBrowserActivity::class.java)
    }

    private var provider: MangaProvider = MangaProvider.list.first()
    private val adapter = GridAdapter()
    private var categories: List<MangaCategory> = emptyList()
    private var searched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeManager.mobileThemeRes(UserPreferences.selectedTheme))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_browser)

        val providerName = findViewById<TextView>(R.id.manga_provider_name)
        providerName.setOnClickListener { showProviderPicker() }
        providerName.isFocusable = true
        providerName.isClickable = true
        updateProviderTitle()
        val search = findViewById<EditText>(R.id.manga_search)
        val grid = findViewById<RecyclerView>(R.id.manga_grid)
        grid.layoutManager = GridLayoutManager(this, spanCount())
        grid.adapter = adapter

        search.setOnEditorActionListener { v, _, _ ->
            val q = v.text.toString().trim()
            if (q.isNotEmpty()) {
                searched = true
                runSearch(q)
            }
            true
        }

        loadHome()
    }

    private fun updateProviderTitle() {
        findViewById<TextView>(R.id.manga_provider_name).text =
            if (MangaProvider.list.size > 1) "${provider.name} ▾" else provider.name
    }

    private fun showProviderPicker() {
        val providers = MangaProvider.list
        if (providers.size <= 1) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(provider.name)
            .setItems(providers.map { it.name }.toTypedArray()) { _, which ->
                val picked = providers[which]
                if (picked.name != provider.name) {
                    provider = picked
                    searched = false
                    updateProviderTitle()
                    loadHome()
                }
            }
            .show()
    }

    private fun loadHome() {
        lifecycleScope.launch {
            try {
                categories = provider.getHome()
                submitHome()
            } catch (e: Exception) {
                adapter.submit(emptyList())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!searched && categories.isNotEmpty()) submitHome()
    }

    private fun submitHome() {
        val resume = MangaProgressStore.recent(this).map { entry ->
            Manga(
                id = entry.mangaId,
                title = entry.title,
                cover = entry.cover,
                providerName = entry.provider,
            )
        }
        val resumeKeys = resume.map { "${it.providerName}|${it.id}" }.toSet()
        val favs = MangaFavoritesStore.list(this).mapNotNull { f ->
            val key = "${f.provider}|${f.mangaId}"
            if (key in resumeKeys) null else Manga(
                id = f.mangaId,
                title = "★ ${f.title}",
                cover = f.cover,
                providerName = f.provider,
            )
        }
        adapter.submit(resume + favs + categories.flatMap { it.list })
    }

    private fun spanCount(): Int {
        val dm = resources.displayMetrics
        val widthDp = dm.widthPixels / dm.density
        return (widthDp / 120f).toInt().coerceIn(2, 8)
    }

    private fun runSearch(query: String) {
        lifecycleScope.launch {
            try {
                adapter.submit(provider.search(query))
            } catch (e: Exception) {
                adapter.submit(emptyList())
            }
        }
    }

    private fun openManga(manga: Manga) {
        val target = MangaProvider.find(manga.providerName) ?: provider
        startActivity(MangaChaptersActivity.intent(this, target, manga))
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {

        private val items = mutableListOf<Manga>()

        fun submit(list: List<Manga>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.manga_cover)
            val title: TextView = view.findViewById(R.id.manga_title)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_manga_grid, parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val manga = items[position]
            holder.title.text = manga.title
            Glide.with(holder.cover)
                .load(manga.cover)
                .placeholder(android.R.color.darker_gray)
                .into(holder.cover)
            holder.itemView.setOnClickListener { openManga(manga) }
            holder.itemView.isFocusable = true
            holder.itemView.isClickable = true
        }
    }
}
