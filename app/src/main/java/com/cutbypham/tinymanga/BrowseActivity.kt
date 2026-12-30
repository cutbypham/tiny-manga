package com.cutbypham.tinymanga

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.concurrent.Executors

class BrowseActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
    }

    private val executor = Executors.newFixedThreadPool(4)
    private var source: CatalogueSource? = null
    private var sourceId: Long = -1L
    private var sourceName: String = "Browse"
    private var currentQuery: String = ""
    private var useLatest: Boolean = false
    private var currentPage: Int = 1
    private var hasNextPage: Boolean = false
    @Volatile private var isLoadingPage: Boolean = false
    private val mangas = mutableListOf<SManga>()

    private lateinit var tvStatus: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnLoadMore: Button
    private lateinit var btnRetry: Button
    private lateinit var adapter: MangaGridAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)

        sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: "Browse"
        source = ExtensionHost.getCatalogueSource(sourceId, this, sourceName)

        findViewById<TextView>(R.id.tvBrowseTitle).text = sourceName
        tvStatus = findViewById(R.id.tvBrowseStatus)
        etSearch = findViewById(R.id.etBrowseSearch)
        btnLoadMore = findViewById(R.id.btnBrowseMore)
        btnRetry = findViewById(R.id.btnBrowseRetry)

        val httpSrc = source as? HttpSource
        val sourceClient = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
        val sourceHeaders = runCatching { httpSrc?.headers }.getOrNull()
        val rv = findViewById<RecyclerView>(R.id.rvBrowse)
        adapter = MangaGridAdapter(
            executor = executor,
            client = sourceClient,
            headers = sourceHeaders
        ) { manga ->
            ExtensionHost.pendingManga = manga
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, sourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, manga.url)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, manga.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, manga.description ?: "")
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, manga.thumbnail_url ?: "")
                putExtra(MangaDetailActivity.EXTRA_MANGA_MEMO, manga.memo?.toString() ?: "")
            })
        }
        adapter.setLibraryIds(LibraryStore.loadAll(this).keys)
        val glm = GridLayoutManager(this, 3)
        rv.layoutManager = glm
        rv.adapter = adapter
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoadingPage || !hasNextPage) return
                val lastVisible = glm.findLastVisibleItemPosition()
                if (lastVisible >= mangas.size - 6) {
                    loadPage(currentPage + 1, append = true)
                }
            }
        })

        val btnSettings = findViewById<ImageButton>(R.id.btnBrowseSettings)
        btnSettings.visibility = if (source is eu.kanade.tachiyomi.source.ConfigurableSource) View.VISIBLE else View.GONE
        btnSettings.setOnClickListener {
            startActivity(Intent(this, SourcePreferencesActivity::class.java).apply {
                putExtra(SourcePreferencesActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(SourcePreferencesActivity.EXTRA_SOURCE_NAME, "$sourceName Settings")
            })
        }

        val btnFeed = findViewById<Button>(R.id.btnBrowseFeed)
        btnFeed.visibility = if (source?.supportsLatest == true) View.VISIBLE else View.GONE
        btnFeed.setOnClickListener {
            useLatest = !useLatest
            currentQuery = ""
            etSearch.setText("")
            btnFeed.text = if (useLatest) "Latest" else "Popular"
            loadPage(1, append = false)
        }
        findViewById<ImageButton>(R.id.btnBrowseBack).setOnClickListener { finish() }
        val btnWeb = findViewById<ImageButton>(R.id.btnBrowseWeb)
        btnWeb.setOnClickListener {
            val baseUrl = httpSrc?.baseUrl
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!baseUrl.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, baseUrl)
            })
        }
        btnRetry.setOnClickListener {
            loadPage(currentPage.coerceAtLeast(1), append = false)
        }
        findViewById<Button>(R.id.btnBrowseSearch).setOnClickListener {
            currentQuery = etSearch.text?.toString()?.trim().orEmpty()
            loadPage(1, append = false)
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                currentQuery = etSearch.text?.toString()?.trim().orEmpty()
                loadPage(1, append = false)
                true
            } else {
                false
            }
        }
        btnLoadMore.setOnClickListener {
            if (hasNextPage) loadPage(currentPage + 1, append = true)
        }

        if (source == null) {
            tvStatus.text = "Source not available. Re-open from Extensions."
            return
        }
        loadPage(1, append = false)
    }

    private fun loadPage(page: Int, append: Boolean) {
        val src = source ?: return
        if (append && isLoadingPage) return
        isLoadingPage = true
        tvStatus.text = when {
            currentQuery.isNotBlank() -> "Searching \"$currentQuery\" (p.$page)..."
            useLatest -> "Loading latest (p.$page)..."
            else -> "Loading popular (p.$page)..."
        }
        btnLoadMore.visibility = View.GONE
        btnRetry.visibility = View.GONE

        executor.execute {
            val result = runCatching {
                kotlinx.coroutines.runBlocking {
                    when {
                        currentQuery.isNotBlank() -> src.getSearchManga(page, currentQuery, src.getFilterList())
                        useLatest -> src.getLatestUpdates(page)
                        else -> src.getPopularManga(page)
                    }
                }
            }
            runOnUiThread {
                isLoadingPage = false
                val mp = result.getOrNull()
                if (mp == null) {
                    val err = result.exceptionOrNull()
                    android.util.Log.e("TinyMangaBrowse", "Browse failed for ${src.name}", err)
                    tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                    btnRetry.visibility = View.VISIBLE
                    if (append && hasNextPage) btnLoadMore.visibility = View.VISIBLE
                    return@runOnUiThread
                }
                if (!append) mangas.clear()
                mangas.addAll(mp.mangas)
                currentPage = page
                hasNextPage = mp.hasNextPage
                adapter.submit(mangas.toList())
                tvStatus.text = "${mangas.size} title(s)"
                btnLoadMore.visibility = View.GONE

                if (!append && intent.getBooleanExtra("auto_open_first", false) && mp.mangas.isNotEmpty()) {
                    intent.removeExtra("auto_open_first")
                    val first = mp.mangas.first()
                    ExtensionHost.pendingManga = first
                    startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                        putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, sourceId)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_URL, first.url)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, first.title)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, first.description ?: "")
                        putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, first.thumbnail_url ?: "")
                        putExtra(MangaDetailActivity.EXTRA_MANGA_MEMO, first.memo?.toString() ?: "")
                        putExtra("auto_open_first", true)
                    })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) {
            adapter.setLibraryIds(LibraryStore.loadAll(this).keys)
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private class MangaGridAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val client: okhttp3.OkHttpClient,
        private val headers: okhttp3.Headers?,
        private val onClick: (SManga) -> Unit
    ) : RecyclerView.Adapter<MangaGridAdapter.VH>() {
        private var items: List<SManga> = emptyList()
        private var libraryIds: Set<String> = emptySet()

        fun submit(newItems: List<SManga>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun setLibraryIds(ids: Set<String>) {
            if (ids != libraryIds) {
                libraryIds = ids
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_library_card, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val density = holder.itemView.resources.displayMetrics.density
            val h = (176 * density).toInt()
            if (holder.cover.layoutParams.height != h) {
                holder.cover.layoutParams = holder.cover.layoutParams.apply { height = h }
            }
            val inLib = ProgressStore.normalizeId(item.title) in libraryIds
            holder.title.text = item.title
            holder.unread.visibility = if (inLib) View.VISIBLE else View.GONE
            holder.unread.text = "SAVED"
            holder.playBtn.visibility = View.GONE
            holder.cover.alpha = if (inLib) 0.6f else 1.0f
            val thumb = item.thumbnail_url
            holder.cover.tag = thumb
            val memBmp = if (!thumb.isNullOrBlank()) ImageCache.getMemoryCover(thumb) else null
            if (memBmp != null) {
                holder.cover.setImageBitmap(memBmp)
            } else {
                holder.cover.setImageBitmap(null)
                if (!thumb.isNullOrBlank()) {
                    val ctx = holder.itemView.context.applicationContext
                    executor.execute {
                        if (holder.cover.tag != thumb) return@execute
                        val bmp = ImageCache.loadCoverBitmap(
                            context = ctx,
                            url = thumb,
                            targetWidth = 360,
                            client = client,
                            headers = headers
                        )
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) {
                                holder.cover.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
            val playBtn: ImageButton = view.findViewById(R.id.btnCardPlay)
        }
    }
}
