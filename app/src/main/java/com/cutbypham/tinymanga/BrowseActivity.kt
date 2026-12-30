package com.cutbypham.tinymanga

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.concurrent.Executors

class BrowseActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var source: CatalogueSource? = null
    private var sourceId: Long = -1L
    private var currentQuery: String = ""
    private var currentPage: Int = 1
    private var hasNextPage: Boolean = false
    private val mangas = mutableListOf<SManga>()

    private lateinit var tvStatus: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnLoadMore: Button
    private lateinit var adapter: MangaAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)

        sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: "Browse"
        source = ExtensionHost.getCatalogueSource(sourceId)

        findViewById<TextView>(R.id.tvBrowseTitle).text = sourceName
        tvStatus = findViewById(R.id.tvBrowseStatus)
        etSearch = findViewById(R.id.etBrowseSearch)
        btnLoadMore = findViewById(R.id.btnBrowseMore)

        val rv = findViewById<RecyclerView>(R.id.rvBrowse)
        adapter = MangaAdapter { manga ->
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, manga.url)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, manga.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, manga.description ?: "")
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, manga.thumbnail_url ?: "")
            })
        }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        findViewById<Button>(R.id.btnBrowseBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnBrowseWeb).setOnClickListener {
            val baseUrl = (source as? HttpSource)?.baseUrl
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!baseUrl.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, baseUrl)
            })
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
        tvStatus.text = if (currentQuery.isBlank()) "Loading popular (p.$page)..." else "Searching \"$currentQuery\" (p.$page)..."
        btnLoadMore.visibility = View.GONE

        executor.execute {
            val result = runCatching {
                val obs = if (currentQuery.isBlank()) {
                    src.fetchPopularManga(page)
                } else {
                    src.fetchSearchManga(page, currentQuery, src.getFilterList())
                }
                obs.toBlocking().first()
            }
            runOnUiThread {
                val mp = result.getOrNull()
                if (mp == null) {
                    val err = result.exceptionOrNull()
                    tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}\nTry WebView button if the site requires manual login/verification."
                    return@runOnUiThread
                }
                if (!append) mangas.clear()
                mangas.addAll(mp.mangas)
                currentPage = page
                hasNextPage = mp.hasNextPage
                adapter.submit(mangas.toList())
                tvStatus.text = "${mangas.size} title(s)"
                btnLoadMore.visibility = if (hasNextPage) View.VISIBLE else View.GONE
            }
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private class MangaAdapter(
        private val onClick: (SManga) -> Unit
    ) : RecyclerView.Adapter<MangaAdapter.VH>() {
        private var items: List<SManga> = emptyList()

        fun submit(newItems: List<SManga>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_recent, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.meta.text = item.url
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvItemTitle)
            val meta: TextView = view.findViewById(R.id.tvItemMeta)
        }
    }
}
