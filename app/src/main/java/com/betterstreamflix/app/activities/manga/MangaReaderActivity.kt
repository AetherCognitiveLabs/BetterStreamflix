package com.betterstreamflix.app.activities.manga

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.betterstreamflix.app.R
import com.betterstreamflix.app.models.MangaPage
import com.betterstreamflix.app.providers.MangaProvider
import com.betterstreamflix.app.utils.MangaProgressStore
import com.betterstreamflix.app.utils.ThemeManager
import com.betterstreamflix.app.utils.UserPreferences
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import kotlinx.coroutines.launch

/**
 * Vertical-scroll manga reader. Works on phone and TV: the RecyclerView
 * scrolls with touch/swipe and D-pad alike. Previous/next chapter buttons
 * appear when the caller passes the full chapter id list.
 */
class MangaReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_PROVIDER = "extra_provider"
        const val EXTRA_CHAPTER_ID = "extra_chapter_id"
        const val EXTRA_CHAPTER_TITLE = "extra_chapter_title"
        const val EXTRA_CHAPTER_IDS = "extra_chapter_ids"
        const val EXTRA_MANGA_ID = "extra_manga_id"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_MANGA_COVER = "extra_manga_cover"

        fun intent(
            context: Context,
            provider: MangaProvider,
            chapterId: String,
            chapterTitle: String? = null,
            chapterIds: List<String> = emptyList(),
            mangaId: String = "",
            mangaTitle: String = "",
            mangaCover: String? = null,
        ): Intent = Intent(context, MangaReaderActivity::class.java).apply {
            putExtra(EXTRA_PROVIDER, provider.name)
            putExtra(EXTRA_CHAPTER_ID, chapterId)
            putExtra(EXTRA_CHAPTER_TITLE, chapterTitle)
            putStringArrayListExtra(EXTRA_CHAPTER_IDS, ArrayList(chapterIds))
            putExtra(EXTRA_MANGA_ID, mangaId)
            putExtra(EXTRA_MANGA_TITLE, mangaTitle)
            putExtra(EXTRA_MANGA_COVER, mangaCover)
        }
    }

    private lateinit var recycler: RecyclerView
    private lateinit var counter: TextView
    private lateinit var titleView: TextView
    private lateinit var btnPrev: View
    private lateinit var btnNext: View

    private val adapter = PageAdapter()
    private var chapterIds: List<String> = emptyList()
    private var chapterId: String = ""
    private lateinit var provider: MangaProvider
    private var mangaId: String = ""
    private var mangaTitle: String = ""
    private var mangaCover: String? = null
    private var resumed = false
    private var lastSavedPage = -1

    @android.annotation.SuppressLint("ClickableViewAccessibility") // touch listener calls performClick()
    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(ThemeManager.mobileThemeRes(UserPreferences.selectedTheme))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_reader)

        provider = MangaProvider.find(intent.getStringExtra(EXTRA_PROVIDER))
            ?: run { finish(); return }
        chapterId = intent.getStringExtra(EXTRA_CHAPTER_ID).orEmpty()
        chapterIds = intent.getStringArrayListExtra(EXTRA_CHAPTER_IDS).orEmpty()
        mangaId = intent.getStringExtra(EXTRA_MANGA_ID).orEmpty()
        mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE).orEmpty()
        mangaCover = intent.getStringExtra(EXTRA_MANGA_COVER)

        recycler = findViewById(R.id.manga_pages)
        counter = findViewById(R.id.manga_page_counter)
        titleView = findViewById(R.id.manga_reader_title)
        btnPrev = findViewById(R.id.manga_prev_chapter)
        btnNext = findViewById(R.id.manga_next_chapter)

        titleView.text = intent.getStringExtra(EXTRA_CHAPTER_TITLE)
            ?: getString(R.string.manga_chapter_fallback)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        recycler.setItemViewCacheSize(4)
        recycler.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_UP &&
                ev.eventTime - ev.downTime < 300
            ) {
                v.performClick()
                val third = recycler.width / 3f
                val dy = (recycler.height * 0.75f).toInt()
                when {
                    ev.x < third -> recycler.smoothScrollBy(0, -dy)
                    ev.x > third * 2 -> recycler.smoothScrollBy(0, dy)
                }
            }
            false
        }
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val first = (rv.layoutManager as LinearLayoutManager)
                    .findFirstVisibleItemPosition()
                val total = adapter.itemCount
                if (total > 0 && first >= 0) {
                    counter.text = getString(R.string.manga_page_counter, first + 1, total)
                    saveProgress(first)
                }
            }
        })

        fun nav(delta: Int) {
            val idx = chapterIds.indexOf(chapterId)
            val target = chapterIds.getOrNull(idx + delta) ?: return
            chapterId = target
            adapter.submit(emptyList())
            recycler.scrollToPosition(0)
            lastSavedPage = -1
            saveProgress(0)
            loadChapter()
        }
        btnPrev.setOnClickListener { nav(-1) }
        btnNext.setOnClickListener { nav(1) }
        refreshNavButtons()
        loadChapter()
    }

    private fun refreshNavButtons() {
        val idx = chapterIds.indexOf(chapterId)
        // Chapter lists arrive ascending; "previous" = lower index.
        btnPrev.isEnabled = idx > 0
        btnNext.isEnabled = idx in 0 until chapterIds.size - 1
        btnPrev.alpha = if (btnPrev.isEnabled) 1f else 0.35f
        btnNext.alpha = if (btnNext.isEnabled) 1f else 0.35f
    }

    private fun loadChapter() {
        lifecycleScope.launch {
            try {
                val pages = provider.getPages(chapterId)
                adapter.submit(pages)
                pages.take(4).forEach { p ->
                    val model: Any = if (p.headers.isEmpty()) p.imageUrl else GlideUrl(
                        p.imageUrl,
                        LazyHeaders.Builder().apply {
                            p.headers.forEach { (k, v) -> addHeader(k, v) }
                        }.build(),
                    )
                    Glide.with(this@MangaReaderActivity).load(model).preload()
                }
                counter.text = getString(R.string.manga_page_counter, 1, pages.size)
                if (pages.isEmpty()) {
                    toast(R.string.manga_pages_empty)
                } else if (!resumed) {
                    resumed = true
                    val saved = savedEntry()?.takeIf { it.chapterId == chapterId }
                    if (saved != null && saved.pageIndex in 1 until pages.size) {
                        recycler.scrollToPosition(saved.pageIndex)
                        counter.text = getString(
                            R.string.manga_page_counter, saved.pageIndex + 1, pages.size)
                    }
                }
            } catch (e: Exception) {
                toast(R.string.manga_pages_error)
            }
            refreshNavButtons()
        }
    }

    private fun savedEntry(): MangaProgressStore.Entry? =
        if (mangaId.isEmpty()) null else MangaProgressStore.get(this, provider.name, mangaId)

    private fun saveProgress(pageIndex: Int) {
        if (mangaId.isEmpty() || pageIndex == lastSavedPage) return
        lastSavedPage = pageIndex
        MangaProgressStore.save(
            this, provider.name, mangaId, mangaTitle, mangaCover,
            chapterId, titleView.text?.toString(), pageIndex, chapterIds,
        )
    }

    private fun toast(res: Int) =
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    private inner class PageAdapter :
        RecyclerView.Adapter<PageAdapter.VH>() {

        private val items = mutableListOf<MangaPage>()

        fun submit(list: List<MangaPage>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val image: ImageView = view.findViewById(R.id.manga_page_image)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_manga_page, parent, false)
        )

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val page = items[position]
            val model: Any = if (page.headers.isEmpty()) {
                page.imageUrl
            } else {
                GlideUrl(
                    page.imageUrl,
                    LazyHeaders.Builder().apply {
                        page.headers.forEach { (k, v) -> addHeader(k, v) }
                    }.build(),
                )
            }
            Glide.with(holder.image)
                .load(model)
                .into(holder.image)
        }

        override fun onViewRecycled(holder: VH) {
            Glide.with(holder.image).clear(holder.image)
        }
    }
}
