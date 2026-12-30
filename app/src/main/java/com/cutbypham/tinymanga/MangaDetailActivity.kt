package com.cutbypham.tinymanga

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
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
        const val EXTRA_SOURCE_NAME = "extra_source_name"
        const val EXTRA_MANGA_URL = "extra_manga_url"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_MANGA_DESC = "extra_manga_desc"
        const val EXTRA_MANGA_THUMB = "extra_manga_thumb"
        const val EXTRA_MANGA_MEMO = "extra_manga_memo"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var tvStatus: TextView
    private lateinit var tvDesc: TextView
    private lateinit var btnFav: Button
    private lateinit var btnResume: Button
    private lateinit var adapter: ChapterAdapter

    private var loadedChapters: List<SChapter> = emptyList()
    private var readUrls: MutableSet<String> = mutableSetOf()
    private var readKeys: MutableSet<String> = mutableSetOf()
    private var sortReversed: Boolean = false
    private var thumbUrl: String? = null
    private lateinit var ivCover: android.widget.ImageView
    private lateinit var btnSort: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_manga_detail)

        val sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME)
        val mangaUrl = intent.getStringExtra(EXTRA_MANGA_URL).orEmpty()
        val mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE).orEmpty()
        val initialDesc = intent.getStringExtra(EXTRA_MANGA_DESC).orEmpty()
        thumbUrl = intent.getStringExtra(EXTRA_MANGA_THUMB)?.ifBlank { null }
        val seriesId = ProgressStore.normalizeId(mangaTitle)

        findViewById<TextView>(R.id.tvDetailTitle).text = mangaTitle
        ivCover = findViewById(R.id.ivDetailCover)
        tvDesc = findViewById(R.id.tvDetailDesc)
        tvDesc.text = initialDesc
        tvDesc.visibility = if (initialDesc.isNotBlank()) View.VISIBLE else View.GONE
        tvStatus = findViewById(R.id.tvDetailStatus)
        btnFav = findViewById(R.id.btnDetailFav)
        btnResume = findViewById(R.id.btnDetailResume)
        btnSort = findViewById(R.id.btnChapterSort)
        val savedEntry = LibraryStore.loadAll(this)[seriesId]
        readUrls = savedEntry?.readChapterUrls?.toMutableSet() ?: mutableSetOf()
        readKeys = savedEntry?.readChapterKeys?.toMutableSet() ?: mutableSetOf()

        val source = ExtensionHost.getSource(sourceId, this, sourceName)
        val mangaMemoRaw = intent.getStringExtra(EXTRA_MANGA_MEMO)
        val manga = ExtensionHost.pendingManga?.takeIf { it.url == mangaUrl }
            ?: SManga.create().apply {
                url = mangaUrl
                title = mangaTitle
                description = initialDesc.ifBlank { null }
                thumbnail_url = thumbUrl
                if (!mangaMemoRaw.isNullOrBlank()) {
                    memo = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(mangaMemoRaw)
                            as? kotlinx.serialization.json.JsonObject
                    }.getOrNull() ?: kotlinx.serialization.json.JsonObject(emptyMap())
                }
                if (memo == null) {
                    memo = kotlinx.serialization.json.JsonObject(emptyMap())
                }
            }

        fun updateFavButton() {
            btnFav.text = if (LibraryStore.isFavorite(this, seriesId)) "Saved" else "Save"
        }
        updateFavButton()

        btnFav.setOnClickListener {
            if (LibraryStore.isFavorite(this, seriesId)) {
                LibraryStore.remove(this, seriesId)
                Toast.makeText(this, "Removed from Library", Toast.LENGTH_SHORT).show()
            } else {
                LibraryStore.upsert(
                    this,
                    LibraryEntry(
                        id = seriesId,
                        title = mangaTitle,
                        sourceId = sourceId,
                        sourceName = source?.name.orEmpty(),
                        mangaUrl = mangaUrl,
                        thumbnailUrl = thumbUrl,
                        knownChapters = loadedChapters.size,
                        unreadCount = 0,
                        lastCheckedAt = ProgressStore.nowIso(),
                        updatedAt = ProgressStore.nowIso()
                    )
                )
                Toast.makeText(this, "Saved to Library", Toast.LENGTH_SHORT).show()
            }
            updateFavButton()
        }

        findViewById<Button>(R.id.btnDetailBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnDetailWeb).setOnClickListener {
            val url = (source as? HttpSource)?.getMangaUrl(manga)
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!url.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, url)
            })
        }

        fun isChapterRead(ch: SChapter): Boolean =
            ch.url in readUrls || ProgressStore.normalizeId(ch.name) in readKeys

        val lastReadChapter = ProgressStore.loadAll(this)[seriesId]?.chapter
        val rv = findViewById<RecyclerView>(R.id.rvChapters)
        fun openChapter(ch: SChapter, idx: Int) {
            readUrls.add(ch.url)
            readKeys.add(ProgressStore.normalizeId(ch.name))
            LibraryStore.markChapterRead(this, seriesId, ch.url, read = true, chapterName = ch.name)
            adapter.notifyDataSetChanged()

            val offlineFile = ChapterDownloader.chapterFile(this, mangaTitle, ch.name)
            if (offlineFile.exists() && offlineFile.length() > 0L) {
                startActivity(Intent(this, ReaderActivity::class.java).apply {
                    putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(offlineFile).toString())
                    putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                    putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                })
            } else {
                val realIdx = loadedChapters.indexOf(ch).takeIf { it >= 0 } ?: idx
                val urls = ArrayList(loadedChapters.map { it.url })
                val names = ArrayList(loadedChapters.map { it.name })
                val memos = ArrayList(loadedChapters.map { it.memo?.toString() ?: "" })
                startActivity(Intent(this, ReaderActivity::class.java).apply {
                    putExtra(ReaderActivity.EXTRA_SOURCE_ID, sourceId)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_URL, ch.url)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, ch.memo?.toString() ?: "")
                    putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_URLS, urls)
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_NAMES, names)
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_MEMOS, memos)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, realIdx)
                })
            }
        }

        fun pickResumeChapter(): SChapter? {
            if (loadedChapters.isEmpty()) return null
            // Prefer the oldest unread chapter that sits ABOVE the highest read chapter
            // (so unread promo Chapter 0 doesn't hijack Resume when Ch. 1–23 are already read).
            val readIndices = loadedChapters.indices.filter { isChapterRead(loadedChapters[it]) }
            if (readIndices.isNotEmpty()) {
                val highestReadIdx = readIndices.minOrNull()!! // loadedChapters is newest-first
                val newerUnread = (highestReadIdx - 1 downTo 0)
                    .map { loadedChapters[it] }
                    .firstOrNull { !isChapterRead(it) }
                if (newerUnread != null) return newerUnread
            }
            return loadedChapters.asReversed().firstOrNull { !isChapterRead(it) }
                ?: loadedChapters.first()
        }

        btnResume.setOnClickListener {
            val target = pickResumeChapter() ?: return@setOnClickListener
            openChapter(target, loadedChapters.indexOf(target))
        }

        adapter = ChapterAdapter(
            isDownloaded = { ch -> ChapterDownloader.isDownloaded(this, mangaTitle, ch.name) },
            isRead = { ch -> isChapterRead(ch) },
            isLastRead = { ch -> lastReadChapter != null && ch.name == lastReadChapter },
            onClick = { ch, idx -> openChapter(ch, idx) },
            onLongClick = { ch ->
                val currentlyRead = isChapterRead(ch)
                val toggleLabel = if (currentlyRead) "Mark as unread" else "Mark as read"
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(ch.name)
                    .setItems(arrayOf(toggleLabel, "Download offline")) { _, which ->
                        if (which == 0) {
                            val nextRead = !currentlyRead
                            val key = ProgressStore.normalizeId(ch.name)
                            if (nextRead) {
                                readUrls.add(ch.url)
                                readKeys.add(key)
                            } else {
                                readUrls.remove(ch.url)
                                readKeys.remove(key)
                            }
                            LibraryStore.markChapterRead(this, seriesId, ch.url, read = nextRead, chapterName = ch.name)
                            adapter.notifyDataSetChanged()
                        } else {
                            val httpSrc = source as? HttpSource
                            if (httpSrc == null) {
                                Toast.makeText(this, "Download requires an HttpSource", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "Downloading ${ch.name}...", Toast.LENGTH_SHORT).show()
                                executor.execute {
                                    val res = ChapterDownloader.download(this, httpSrc, mangaTitle, ch) { done, total ->
                                        runOnUiThread { tvStatus.text = "Downloading ${ch.name}: $done/$total" }
                                    }
                                    runOnUiThread {
                                        if (res.isSuccess) {
                                            tvStatus.text = "Saved offline: ${ch.name}"
                                            adapter.notifyDataSetChanged()
                                        } else {
                                            tvStatus.text = "Download failed: ${res.exceptionOrNull()?.message.orEmpty()}"
                                        }
                                    }
                                }
                            }
                        }
                    }
                    .show()
            }
        )
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        btnSort.setOnClickListener {
            sortReversed = !sortReversed
            btnSort.text = if (sortReversed) "Oldest" else "Newest"
            adapter.submit(if (sortReversed) loadedChapters.reversed() else loadedChapters)
        }

        if (!thumbUrl.isNullOrBlank()) {
            val coverUrl = thumbUrl!!
            executor.execute {
                val httpSrc = source as? HttpSource
                val bmp = ImageCache.loadCoverBitmap(
                    context = applicationContext,
                    url = coverUrl,
                    targetWidth = 240,
                    client = runCatching { httpSrc?.client }.getOrNull() ?: eu.kanade.tachiyomi.network.NetworkHelper.client,
                    headers = runCatching { httpSrc?.headers }.getOrNull()
                )
                runOnUiThread {
                    if (bmp != null) {
                        ivCover.setImageBitmap(bmp)
                        ivCover.visibility = View.VISIBLE
                    }
                }
            }
        }

        if (source == null) {
            tvStatus.text = "Source not available."
            return
        }

        tvStatus.text = "Loading chapters..."
        executor.execute {
            val chaptersRes: Result<Pair<SManga?, List<SChapter>>> = runCatching {
                kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(25_000L) {
                        val updateMethod = source.javaClass.methods.firstOrNull {
                            it.name == "getMangaUpdate" && it.parameterTypes.size == 5
                        }
                        if (updateMethod != null) {
                            val raw = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                                updateMethod.invoke(source, manga, emptyList<SChapter>(), true, true, cont)
                            }
                            android.util.Log.e("TinyMangaNet", "getMangaUpdate returned: ${raw?.javaClass?.name} -> $raw")
                            extractUpdateResult(raw)
                        } else {
                            val list = source.getChapterList(manga)
                            null to list
                        }
                    }
                }
            }
            if (chaptersRes.isFailure) {
                var err = chaptersRes.exceptionOrNull()
                if (err is java.lang.reflect.InvocationTargetException && err.targetException != null) {
                    err = err.targetException
                }
                android.util.Log.e("TinyMangaBrowse", "Chapters failed for $mangaTitle (url=${manga.url})", err)
            }
            runOnUiThread {
                val pair = chaptersRes.getOrNull()
                if (pair == null) {
                    var err = chaptersRes.exceptionOrNull()
                    if (err is java.lang.reflect.InvocationTargetException && err.targetException != null) {
                        err = err.targetException
                    }
                    tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                    return@runOnUiThread
                }
                val details = pair.first
                val rawChapters = pair.second
                val chapters = deduplicateChapters(rawChapters)
                if (details?.description?.isNotBlank() == true) {
                    tvDesc.text = details.description
                    tvDesc.visibility = View.VISIBLE
                }
                if (details?.thumbnail_url?.isNotBlank() == true) {
                    thumbUrl = details.thumbnail_url
                }
                loadedChapters = chapters
                val unreadNow = chapters.count { !isChapterRead(it) }
                val dupRemoved = (rawChapters.size - chapters.size).coerceAtLeast(0)
                val dupNote = if (dupRemoved > 0) " (-$dupRemoved dup)" else ""
                tvStatus.text = "${chapters.size} chapters$dupNote · $unreadNow unread · hold for options"
                if (chapters.isNotEmpty()) {
                    val readIndices = chapters.indices.filter { isChapterRead(chapters[it]) }
                    val nextUnread = if (readIndices.isNotEmpty()) {
                        val highestReadIdx = readIndices.minOrNull()!!
                        (highestReadIdx - 1 downTo 0)
                            .map { chapters[it] }
                            .firstOrNull { !isChapterRead(it) }
                            ?: chapters.asReversed().firstOrNull { !isChapterRead(it) }
                    } else {
                        chapters.asReversed().firstOrNull { !isChapterRead(it) }
                    }
                    btnResume.text = when {
                        readUrls.isEmpty() && readKeys.isEmpty() -> "Start Reading"
                        nextUnread != null -> "Resume · ${nextUnread.name}"
                        else -> "Re-read Latest"
                    }
                    btnResume.visibility = View.VISIBLE
                }
                adapter.submit(chapters)

                if (intent.getBooleanExtra("auto_open_first", false) && chapters.isNotEmpty()) {
                    intent.removeExtra("auto_open_first")
                    val ch = chapters.last()
                    val idx = chapters.lastIndex
                    ExtensionHost.pendingChapter = ch
                    ExtensionHost.pendingChapters = chapters
                    val urls = ArrayList(chapters.map { it.url })
                    val names = ArrayList(chapters.map { it.name })
                    val memos = ArrayList(chapters.map { it.memo?.toString() ?: "" })
                    startActivity(Intent(this, ReaderActivity::class.java).apply {
                        putExtra(ReaderActivity.EXTRA_SOURCE_ID, sourceId)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_URL, ch.url)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, ch.memo?.toString() ?: "")
                        putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
                        putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_URLS, urls)
                        putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_NAMES, names)
                        putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_MEMOS, memos)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, idx)
                    })
                }
            }
        }
    }

    private fun deduplicateChapters(input: List<SChapter>): List<SChapter> {
        val seen = linkedMapOf<String, SChapter>()
        for (ch in input) {
            val key = if (ch.chapter_number >= 0f) {
                "num:${ch.chapter_number}"
            } else {
                "name:${ProgressStore.normalizeId(ch.name)}"
            }
            val prev = seen[key]
            if (prev == null || ch.date_upload > prev.date_upload) {
                seen[key] = ch
            }
        }
        return seen.values.toList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractUpdateResult(raw: Any?): Pair<SManga?, List<SChapter>> {
        if (raw == null) return null to emptyList()
        if (raw is Pair<*, *>) {
            return (raw.first as? SManga) to ((raw.second as? List<SChapter>) ?: emptyList())
        }
        val m = runCatching { raw.javaClass.getMethod("getManga").invoke(raw) as? SManga }.getOrNull()
        val c = runCatching { raw.javaClass.getMethod("getChapters").invoke(raw) as? List<SChapter> }.getOrNull()
            ?: runCatching { raw.javaClass.getMethod("getChapterList").invoke(raw) as? List<SChapter> }.getOrNull()
            ?: emptyList()
        return m to c
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private class ChapterAdapter(
        private val isDownloaded: (SChapter) -> Boolean,
        private val isRead: (SChapter) -> Boolean,
        private val isLastRead: (SChapter) -> Boolean,
        private val onClick: (SChapter, Int) -> Unit,
        private val onLongClick: (SChapter) -> Unit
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
            val read = isRead(item)
            val last = isLastRead(item)
            val downloaded = isDownloaded(item)

            // Unmistakable Mihon-style Read / Unread / Last-Read distinction
            holder.itemView.alpha = if (read && !last) 0.42f else 1.0f
            holder.title.text = buildString {
                if (!read && !last) append("● ")
                append(item.name)
                if (downloaded) append("  ↓")
            }
            holder.title.setTextColor(
                when {
                    last -> 0xFF93C5FD.toInt()
                    read -> 0xFF71717A.toInt()
                    else -> 0xFFFFFFFF.toInt()
                }
            )
            holder.title.setTypeface(
                null,
                if (!read || last) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
            )

            val dateStr = if (item.date_upload > 0L) {
                runCatching {
                    java.time.Instant.ofEpochMilli(item.date_upload)
                        .toString()
                        .substringBefore('T')
                }.getOrDefault("")
            } else ""
            val parts = listOfNotNull(
                if (last) "Last read" else if (read) "Read" else "Unread",
                dateStr.ifBlank { null },
                item.scanlator?.takeIf { it.isNotBlank() }
            )
            holder.meta.text = parts.joinToString(" · ")
            holder.meta.setTextColor(if (read && !last) 0xFF3F3F46.toInt() else 0xFF71717A.toInt())
            holder.itemView.setOnClickListener { onClick(item, position) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvItemTitle)
            val meta: TextView = view.findViewById(R.id.tvItemMeta)
        }
    }
}
