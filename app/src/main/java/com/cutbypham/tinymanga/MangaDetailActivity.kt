package com.cutbypham.tinymanga

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.concurrent.Executors

class MangaDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_MANGA_URL = "extra_manga_url"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_MANGA_DESC = "extra_manga_desc"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var tvStatus: TextView
    private lateinit var tvDesc: TextView
    private lateinit var adapter: ChapterAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_detail)

        val sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        val mangaUrl = intent.getStringExtra(EXTRA_MANGA_URL).orEmpty()
        val mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE).orEmpty()
        val initialDesc = intent.getStringExtra(EXTRA_MANGA_DESC).orEmpty()

        findViewById<TextView>(R.id.tvDetailTitle).text = mangaTitle
        tvDesc = findViewById(R.id.tvDetailDesc)
        tvDesc.text = initialDesc
        tvDesc.visibility = if (initialDesc.isNotBlank()) View.VISIBLE else View.GONE
        tvStatus = findViewById(R.id.tvDetailStatus)

        val source = ExtensionHost.getSource(sourceId)
        val manga = SManga.create().apply {
            url = mangaUrl
            title = mangaTitle
            description = initialDesc.ifBlank { null }
        }

        findViewById<Button>(R.id.btnDetailBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnDetailWeb).setOnClickListener {
            val url = (source as? HttpSource)?.getMangaUrl(manga)
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!url.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, url)
            })
        }

        val rv = findViewById<RecyclerView>(R.id.rvChapters)
        adapter = ChapterAdapter { ch ->
            startActivity(Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(ReaderActivity.EXTRA_CHAPTER_URL, ch.url)
                putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
            })
        }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        if (source == null) {
            tvStatus.text = "Source not available."
            return
        }

        tvStatus.text = "Loading chapters..."
        executor.execute {
            val details = runCatching { source.fetchMangaDetails(manga).toBlocking().first() }.getOrNull()
            val chaptersRes = runCatching { source.fetchChapterList(manga).toBlocking().first() }
            runOnUiThread {
                if (details?.description?.isNotBlank() == true) {
                    tvDesc.text = details.description
                    tvDesc.visibility = View.VISIBLE
                }
                val chapters = chaptersRes.getOrNull()
                if (chapters == null) {
                    val err = chaptersRes.exceptionOrNull()
                    tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                    return@runOnUiThread
                }
                tvStatus.text = "${chapters.size} chapter(s)"
                adapter.submit(chapters)
            }
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private class ChapterAdapter(
        private val onClick: (SChapter) -> Unit
    ) : RecyclerView.Adapter<ChapterAdapter.VH>() {
        private var items: List<SChapter> = emptyList()

        fun submit(newItems: List<SChapter>) {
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
            holder.title.text = item.name
            holder.meta.text = item.scanlator?.takeIf { it.isNotBlank() } ?: item.url
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvItemTitle)
            val meta: TextView = view.findViewById(R.id.tvItemMeta)
        }
    }
}
