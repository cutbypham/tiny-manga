package com.cutbypham.tinymanga

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.lang.reflect.InvocationTargetException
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
    private val prewarmExecutor = Executors.newSingleThreadExecutor()
    private var openStartMs: Long = 0L
    private lateinit var tvStatus: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvHeroMeta: TextView
    private lateinit var tvDesc: TextView
    private lateinit var ivActionLibIcon: ImageView
    private lateinit var tvActionLibLabel: TextView
    private lateinit var btnResume: Button
    private lateinit var btnRetry: Button
    private lateinit var ivCover: ImageView
    private lateinit var btnSort: Button
    private lateinit var adapter: ChapterAdapter

    private var sourceId: Long = -1L
    private var sourceName: String = ""
    private var mangaUrl: String = ""
    private var mangaTitle: String = ""
    private var seriesId: String = ""
    private var source: Source? = null
    private lateinit var manga: SManga

    private var loadedChapters: List<SChapter> = emptyList()
    private var lastRawCount: Int = 0
    private var readUrls: MutableSet<String> = mutableSetOf()
    private var readKeys: MutableSet<String> = mutableSetOf()
    private var lastReadChapter: String? = null
    private var sortReversed: Boolean = false
    private var descExpanded: Boolean = false
    private var thumbUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openStartMs = SystemClock.elapsedRealtime()
        setContentView(R.layout.activity_manga_detail)

        sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        mangaUrl = intent.getStringExtra(EXTRA_MANGA_URL).orEmpty()
        mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE).orEmpty()
        val initialDesc = intent.getStringExtra(EXTRA_MANGA_DESC).orEmpty()
        thumbUrl = intent.getStringExtra(EXTRA_MANGA_THUMB)?.ifBlank { null }
        seriesId = ProgressStore.normalizeId(mangaTitle)

        findViewById<TextView>(R.id.tvDetailTitle).text = mangaTitle
        tvSource = findViewById(R.id.tvDetailSource)
        tvHeroMeta = findViewById(R.id.tvDetailHeroMeta)
        ivCover = findViewById(R.id.ivDetailCover)
        tvDesc = findViewById(R.id.tvDetailDesc)
        tvStatus = findViewById(R.id.tvDetailStatus)
        ivActionLibIcon = findViewById(R.id.ivActionLibIcon)
        tvActionLibLabel = findViewById(R.id.tvActionLibLabel)
        btnResume = findViewById(R.id.btnDetailResume)
        btnRetry = findViewById(R.id.btnDetailRetry)
        btnSort = findViewById(R.id.btnChapterSort)

        tvDesc.text = initialDesc
        tvDesc.visibility = if (initialDesc.isNotBlank()) View.VISIBLE else View.GONE
        tvDesc.setOnClickListener {
            descExpanded = !descExpanded
            tvDesc.maxLines = if (descExpanded) Int.MAX_VALUE else 3
        }

        val savedEntry = LibraryStore.loadAll(this)[seriesId]
        readUrls = savedEntry?.readChapterUrls?.toMutableSet() ?: mutableSetOf()
        readKeys = savedEntry?.readChapterKeys?.toMutableSet() ?: mutableSetOf()
        lastReadChapter = ProgressStore.loadAll(this)[seriesId]?.chapter

        // Non-blocking O(1) lookup; falls back to background load inside loadChapters()
        source = ExtensionHost.getCachedSource(sourceId, sourceName)
        if (sourceName.isBlank()) {
            sourceName = source?.name.orEmpty()
        }
        if (sourceName.isNotBlank()) {
            tvSource.text = sourceName
            tvSource.visibility = View.VISIBLE
        }

        val mangaMemoRaw = intent.getStringExtra(EXTRA_MANGA_MEMO)
        manga = ExtensionHost.pendingManga?.takeIf { it.url == mangaUrl }
            ?: SManga.create().apply {
                url = mangaUrl
                title = mangaTitle
                description = initialDesc.ifBlank { null }
                thumbnail_url = thumbUrl
                if (!mangaMemoRaw.isNullOrBlank()) {
                    memo = runCatching {
                        Json.parseToJsonElement(mangaMemoRaw) as? JsonObject
                    }.getOrNull() ?: JsonObject(emptyMap())
                }
                if (memo == null) {
                    memo = JsonObject(emptyMap())
                }
            }

        updateFavButton()

        findViewById<LinearLayout>(R.id.btnActionLibrary).setOnClickListener {
            if (LibraryStore.isFavorite(this, seriesId)) {
                LibraryStore.remove(this, seriesId)
                Toast.makeText(this, "Removed from Library", Toast.LENGTH_SHORT).show()
            } else {
                val unreadNow = loadedChapters.count { !isChapterRead(it) }
                LibraryStore.upsert(
                    this,
                    LibraryEntry(
                        id = seriesId,
                        title = mangaTitle,
                        sourceId = sourceId,
                        sourceName = sourceName.ifBlank { source?.name.orEmpty() },
                        mangaUrl = mangaUrl,
                        thumbnailUrl = thumbUrl,
                        knownChapters = loadedChapters.size,
                        unreadCount = unreadNow,
                        readChapterUrls = readUrls.toSet(),
                        readChapterKeys = readKeys.toSet(),
                        lastCheckedAt = ProgressStore.nowIso(),
                        updatedAt = ProgressStore.nowIso()
                    )
                )
                Toast.makeText(this, "Saved to Library", Toast.LENGTH_SHORT).show()
            }
            updateFavButton()
        }

        findViewById<ImageButton>(R.id.btnDetailBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnDetailRefresh).setOnClickListener { loadChapters() }
        findViewById<LinearLayout>(R.id.btnActionRefresh).setOnClickListener { loadChapters() }
        findViewById<LinearLayout>(R.id.btnActionWeb).setOnClickListener {
            val url = (source as? HttpSource)?.getMangaUrl(manga)
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!url.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, url)
            })
        }
        findViewById<ImageButton>(R.id.btnDetailMore).setOnClickListener {
            AlertDialog.Builder(this)
                .setItems(arrayOf("Mark all chapters read", "Open in WebView")) { _, which ->
                    if (which == 0 && loadedChapters.isNotEmpty()) {
                        val pairs = loadedChapters.map { it.url to it.name }
                        val nums = loadedChapters.map { it.chapter_number }
                        loadedChapters.forEach {
                            readUrls.add(it.url)
                            readKeys.add(SourceChapterFetcher.canonicalChapterKey(it.name, it.chapter_number))
                            readKeys.add(ProgressStore.normalizeId(it.name))
                        }
                        LibraryStore.markChaptersRead(
                            context = this,
                            seriesId = seriesId,
                            chapters = pairs,
                            read = true,
                            chapterNumbers = nums,
                            exactKnownChapters = loadedChapters.size,
                            exactUnreadCount = 0
                        )
                        refreshChapterUi()
                    } else if (which == 1) {
                        val url = (source as? HttpSource)?.getMangaUrl(manga)
                        startActivity(Intent(this, WebViewActivity::class.java).apply {
                            if (!url.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, url)
                        })
                    }
                }
                .show()
        }

        btnRetry.setOnClickListener { loadChapters() }

        btnResume.setOnClickListener {
            val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
                ?: return@setOnClickListener
            openChapter(target, loadedChapters.indexOf(target))
        }

        val rv = findViewById<RecyclerView>(R.id.rvChapters)
        adapter = ChapterAdapter(
            isDownloaded = { ch -> ChapterDownloader.isDownloaded(this, mangaTitle, ch.name) },
            isRead = { ch -> isChapterRead(ch) },
            isLastRead = { ch -> lastReadChapter != null && ch.name == lastReadChapter },
            onClick = { ch, idx -> openChapter(ch, idx) },
            onLongClick = { ch -> showChapterMenu(ch) }
        )
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        btnSort.setOnClickListener {
            sortReversed = !sortReversed
            btnSort.text = if (sortReversed) "Oldest" else "Newest"
            adapter.submit(if (sortReversed) loadedChapters.reversed() else loadedChapters)
        }

        loadCover()

        val cached = ChapterCache.load(this, sourceId, mangaUrl)
        if (cached != null && cached.chapters.isNotEmpty()) {
            if (!cached.description.isNullOrBlank() && tvDesc.text.isNullOrBlank()) {
                tvDesc.text = cached.description
                tvDesc.visibility = View.VISIBLE
            }
            if (!cached.thumbnailUrl.isNullOrBlank() && thumbUrl.isNullOrBlank()) {
                thumbUrl = cached.thumbnailUrl
                loadCover()
            }
            lastRawCount = cached.rawCount
            loadedChapters = cached.chapters
            refreshChapterUi()
            Log.i(
                "TinyMangaPerf",
                "DetailReady(cached): ${SystemClock.elapsedRealtime() - openStartMs}ms (${loadedChapters.size} ch)"
            )
            if (intent.getBooleanExtra("auto_resume", false)) {
                intent.removeExtra("auto_resume")
                val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
                if (target != null) {
                    openChapter(
                        target,
                        loadedChapters.indexOf(target),
                        autoShowHud = intent.getBooleanExtra("auto_show_hud", false)
                    )
                }
            }
            prewarmResumeChapter()
            if (!ChapterCache.isFresh(cached)) {
                loadChapters(silentRefresh = true)
            }
        } else {
            loadChapters(silentRefresh = false)
        }
    }

    override fun onResume() {
        super.onResume()
        val savedEntry = LibraryStore.loadAll(this)[seriesId]
        if (savedEntry != null) {
            readUrls = savedEntry.readChapterUrls.toMutableSet()
            readKeys = savedEntry.readChapterKeys.toMutableSet()
        }
        lastReadChapter = ProgressStore.loadAll(this)[seriesId]?.chapter
        updateFavButton()
        if (loadedChapters.isNotEmpty()) {
            refreshChapterUi()
        }
    }

    private fun isChapterRead(ch: SChapter): Boolean =
        SourceChapterFetcher.isChapterRead(ch, readUrls, readKeys)

    private fun updateFavButton() {
        val fav = LibraryStore.isFavorite(this, seriesId)
        ivActionLibIcon.setImageResource(if (fav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
        val tint = if (fav) 0xFFADC6FF.toInt() else 0xFFA1A1AA.toInt()
        ivActionLibIcon.setColorFilter(tint)
        tvActionLibLabel.text = if (fav) "In library" else "Add to library"
        tvActionLibLabel.setTextColor(tint)
    }

    private fun loadCover() {
        val coverUrl = thumbUrl ?: return
        ImageCache.getMemoryCover(coverUrl)?.let { bmp ->
            ivCover.setImageBitmap(bmp)
            ivCover.visibility = View.VISIBLE
            return
        }
        executor.execute {
            val httpSrc = (source ?: ExtensionHost.getCachedSource(sourceId, sourceName)) as? HttpSource
            val bmp = ImageCache.loadCoverBitmap(
                context = applicationContext,
                url = coverUrl,
                targetWidth = 480,
                client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client,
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

    private fun prewarmResumeChapter() {
        val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) } ?: return
        val offlineFile = ChapterDownloader.chapterFile(this, mangaTitle, target.name)
        if (offlineFile.exists() && offlineFile.length() > 0L) return
        val appCtx = applicationContext
        prewarmExecutor.execute {
            runCatching {
                val httpSrc = ((source as? HttpSource) ?: ExtensionHost.getHttpSource(sourceId, appCtx, sourceName)) ?: return@execute
                source = httpSrc
                val comic = OnlineComicSource(
                    appContext = appCtx,
                    source = httpSrc,
                    title = mangaTitle,
                    chapterUrl = target.url,
                    chapterName = target.name,
                    chapterMemoJson = target.memo?.toString()
                )
                comic.prefetch(0)
                comic.prefetch(1)
                comic.close()
            }
        }
    }

    private fun loadChapters(silentRefresh: Boolean = false) {
        btnRetry.visibility = View.GONE
        if (!silentRefresh) {
            tvStatus.text = if (loadedChapters.isEmpty()) "Loading chapters..." else "${loadedChapters.size} chapters · refreshing..."
        }
        executor.execute {
            val src = source ?: ExtensionHost.getSource(sourceId, applicationContext, sourceName)?.also {
                source = it
                if (sourceName.isBlank()) sourceName = it.name
            }
            if (src == null) {
                runOnUiThread {
                    if (!silentRefresh) {
                        tvStatus.text = "Source not available."
                        btnRetry.visibility = View.GONE
                    }
                }
                return@execute
            }
            val chaptersRes = runCatching {
                SourceChapterFetcher.fetch(src, manga, readUrls.toSet(), readKeys.toSet())
            }
            if (chaptersRes.isFailure) {
                var err = chaptersRes.exceptionOrNull()
                if (err is InvocationTargetException && err.targetException != null) {
                    err = err.targetException
                }
                Log.e("TinyMangaBrowse", "Chapters failed for $mangaTitle (url=${manga.url})", err)
            }
            runOnUiThread {
                val res = chaptersRes.getOrNull()
                if (res == null) {
                    if (!silentRefresh) {
                        var err = chaptersRes.exceptionOrNull()
                        if (err is InvocationTargetException && err.targetException != null) {
                            err = err.targetException
                        }
                        tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                        btnRetry.visibility = View.VISIBLE
                    }
                    return@runOnUiThread
                }
                val details = res.mangaDetails
                if (details?.description?.isNotBlank() == true) {
                    tvDesc.text = details.description
                    tvDesc.visibility = View.VISIBLE
                }
                if (details?.thumbnail_url?.isNotBlank() == true && thumbUrl.isNullOrBlank()) {
                    thumbUrl = details.thumbnail_url
                    loadCover()
                }
                readKeys.addAll(res.discoveredReadKeys)
                lastRawCount = res.rawCount
                loadedChapters = res.chapters

                ChapterCache.save(
                    context = applicationContext,
                    sourceId = sourceId,
                    mangaUrl = mangaUrl,
                    data = CachedMangaChapters(
                        fetchedAtMs = System.currentTimeMillis(),
                        rawCount = res.rawCount,
                        description = details?.description ?: tvDesc.text?.toString()?.ifBlank { null },
                        thumbnailUrl = thumbUrl,
                        chapters = res.chapters
                    )
                )

                val unreadNow = loadedChapters.count { !isChapterRead(it) }
                if (LibraryStore.isFavorite(this, seriesId)) {
                    LibraryStore.syncChapterStats(
                        context = this,
                        seriesId = seriesId,
                        knownChapters = loadedChapters.size,
                        unreadCount = unreadNow,
                        extraReadKeys = res.discoveredReadKeys,
                        thumbnailUrl = thumbUrl
                    )
                }
                refreshChapterUi()
                if (!silentRefresh) {
                    Log.i(
                        "TinyMangaPerf",
                        "DetailReady(network): ${SystemClock.elapsedRealtime() - openStartMs}ms (${loadedChapters.size} ch)"
                    )
                }
                prewarmResumeChapter()

                if (intent.getBooleanExtra("auto_resume", false) && loadedChapters.isNotEmpty()) {
                    intent.removeExtra("auto_resume")
                    val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
                    if (target != null) {
                        openChapter(
                            target,
                            loadedChapters.indexOf(target),
                            autoShowHud = intent.getBooleanExtra("auto_show_hud", false)
                        )
                    }
                } else if (intent.getBooleanExtra("auto_open_first", false) && loadedChapters.isNotEmpty()) {
                    intent.removeExtra("auto_open_first")
                    val ch = loadedChapters.last()
                    openChapter(ch, loadedChapters.lastIndex)
                }
            }
        }
    }

    private fun refreshChapterUi() {
        val unreadNow = loadedChapters.count { !isChapterRead(it) }
        val dupRemoved = (lastRawCount - loadedChapters.size).coerceAtLeast(0)
        val dupNote = if (dupRemoved > 0) " (-$dupRemoved dup)" else ""
        tvStatus.text = "${loadedChapters.size} chapters$dupNote · $unreadNow unread"
        tvHeroMeta.text = "${loadedChapters.size} chapters · $unreadNow unread"
        tvHeroMeta.visibility = if (loadedChapters.isNotEmpty()) View.VISIBLE else View.GONE
        if (loadedChapters.isNotEmpty()) {
            val nextUnread = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
            val hasAnyRead = readUrls.isNotEmpty() || readKeys.isNotEmpty()
            btnResume.text = when {
                !hasAnyRead -> "▶  Start Reading"
                unreadNow > 0 && nextUnread != null -> "▶  Resume · ${nextUnread.name}"
                else -> "▶  Re-read Latest"
            }
            btnResume.visibility = View.VISIBLE
        } else {
            btnResume.visibility = View.GONE
        }
        adapter.submit(if (sortReversed) loadedChapters.reversed() else loadedChapters)
    }

    private fun openChapter(ch: SChapter, idx: Int, autoShowHud: Boolean = false) {
        val canon = SourceChapterFetcher.canonicalChapterKey(ch.name, ch.chapter_number)
        readUrls.add(ch.url)
        readKeys.add(canon)
        readKeys.add(ProgressStore.normalizeId(ch.name))
        lastReadChapter = ch.name
        val unreadNow = loadedChapters.count { !isChapterRead(it) }
        LibraryStore.markChapterRead(
            context = this,
            seriesId = seriesId,
            chapterUrl = ch.url,
            read = true,
            chapterName = ch.name,
            chapterNumber = ch.chapter_number,
            exactKnownChapters = loadedChapters.size,
            exactUnreadCount = unreadNow
        )
        refreshChapterUi()

        val offlineFile = ChapterDownloader.chapterFile(this, mangaTitle, ch.name)
        if (offlineFile.exists() && offlineFile.length() > 0L) {
            startActivity(Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_URI, Uri.fromFile(offlineFile).toString())
                putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
                putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                if (autoShowHud) putExtra("auto_show_hud", true)
            })
        } else {
            val realIdx = loadedChapters.indexOf(ch).takeIf { it >= 0 } ?: idx
            val urls = ArrayList(loadedChapters.map { it.url })
            val names = ArrayList(loadedChapters.map { it.name })
            val memos = ArrayList(loadedChapters.map { it.memo?.toString() ?: "" })
            startActivity(Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(ReaderActivity.EXTRA_SOURCE_NAME, sourceName)
                putExtra(ReaderActivity.EXTRA_MANGA_URL, mangaUrl)
                putExtra(ReaderActivity.EXTRA_MANGA_THUMB, thumbUrl ?: "")
                putExtra(ReaderActivity.EXTRA_CHAPTER_URL, ch.url)
                putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, ch.name)
                putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, ch.memo?.toString() ?: "")
                putExtra(ReaderActivity.EXTRA_MANGA_TITLE, mangaTitle)
                putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_URLS, urls)
                putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_NAMES, names)
                putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_MEMOS, memos)
                putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, realIdx)
                if (autoShowHud) putExtra("auto_show_hud", true)
            })
        }
    }

    private fun showChapterMenu(ch: SChapter) {
        val currentlyRead = isChapterRead(ch)
        val downloaded = ChapterDownloader.isDownloaded(this, mangaTitle, ch.name)
        val toggleLabel = if (currentlyRead) "Mark as unread" else "Mark as read"
        val offlineLabel = if (downloaded) "Delete offline copy" else "Download offline"
        AlertDialog.Builder(this)
            .setTitle(ch.name)
            .setItems(arrayOf(toggleLabel, "Mark previous as read", offlineLabel)) { _, which ->
                when (which) {
                    0 -> {
                        val nextRead = !currentlyRead
                        val canon = SourceChapterFetcher.canonicalChapterKey(ch.name, ch.chapter_number)
                        val norm = ProgressStore.normalizeId(ch.name)
                        if (nextRead) {
                            readUrls.add(ch.url)
                            readKeys.add(canon)
                            readKeys.add(norm)
                        } else {
                            readUrls.remove(ch.url)
                            readKeys.remove(canon)
                            readKeys.remove(norm)
                        }
                        val unreadNow = loadedChapters.count { !isChapterRead(it) }
                        LibraryStore.markChapterRead(
                            context = this,
                            seriesId = seriesId,
                            chapterUrl = ch.url,
                            read = nextRead,
                            chapterName = ch.name,
                            chapterNumber = ch.chapter_number,
                            exactKnownChapters = loadedChapters.size,
                            exactUnreadCount = unreadNow
                        )
                        refreshChapterUi()
                    }
                    1 -> {
                        val realIdx = loadedChapters.indexOf(ch)
                        if (realIdx >= 0 && realIdx < loadedChapters.lastIndex) {
                            val older = loadedChapters.subList(realIdx + 1, loadedChapters.size)
                            val pairs = older.map { it.url to it.name }
                            val nums = older.map { it.chapter_number }
                            older.forEach {
                                readUrls.add(it.url)
                                readKeys.add(SourceChapterFetcher.canonicalChapterKey(it.name, it.chapter_number))
                                readKeys.add(ProgressStore.normalizeId(it.name))
                            }
                            val unreadNow = loadedChapters.count { !isChapterRead(it) }
                            LibraryStore.markChaptersRead(
                                context = this,
                                seriesId = seriesId,
                                chapters = pairs,
                                read = true,
                                chapterNumbers = nums,
                                exactKnownChapters = loadedChapters.size,
                                exactUnreadCount = unreadNow
                            )
                            refreshChapterUi()
                            Toast.makeText(this, "Marked ${older.size} previous chapter(s) read", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, "No earlier chapters", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> {
                        if (downloaded) {
                            val f = ChapterDownloader.chapterFile(this, mangaTitle, ch.name)
                            if (f.delete()) {
                                Toast.makeText(this, "Deleted offline copy", Toast.LENGTH_SHORT).show()
                                adapter.notifyDataSetChanged()
                            }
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
                                            Toast.makeText(this, "Saved offline: ${ch.name}", Toast.LENGTH_SHORT).show()
                                            refreshChapterUi()
                                        } else {
                                            tvStatus.text = "Download failed: ${res.exceptionOrNull()?.message.orEmpty()}"
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .show()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        prewarmExecutor.shutdownNow()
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

            // Mihon-style Read / Unread / Last-Read distinction
            holder.itemView.alpha = if (read && !last) 0.42f else 1.0f
            holder.title.text = buildString {
                if (!read && !last) append("● ")
                append(item.name)
                if (downloaded) append("  ↓")
            }
            holder.title.setTextColor(
                when {
                    last -> 0xFFADC6FF.toInt()
                    read -> 0xFF71717A.toInt()
                    else -> 0xFFE3E2E6.toInt()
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
