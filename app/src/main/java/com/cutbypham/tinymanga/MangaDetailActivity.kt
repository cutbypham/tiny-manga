package com.cutbypham.tinymanga

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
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
import androidx.activity.OnBackPressedCallback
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

    private lateinit var adapter: ChapterAdapter
    private lateinit var detailNormalBar: LinearLayout
    private lateinit var detailSelectionBar: LinearLayout
    private lateinit var tvSelCount: TextView
    private lateinit var detailActionBar: LinearLayout
    private lateinit var btnBatchDelete: Button
    private val selectedChapterUrls = linkedSetOf<String>()
    private var lastSelectedPos: Int = -1
    private var demoSelectApplied = false
    private var sourceId: Long = -1L
    private var sourceName: String = ""
    private var mangaUrl: String = ""
    private var mangaTitle: String = ""
    private var seriesId: String = ""
    private var source: Source? = null
    private lateinit var manga: SManga

    private var loadedChapters: List<SChapter> = emptyList()
    private var lastRawCount: Int = 0
    private var descText: String = ""
    private var statusText: String = ""
    private var showRetry: Boolean = false
    private var coverBitmap: Bitmap? = null
    private var readUrls: MutableSet<String> = mutableSetOf()
    private var readKeys: MutableSet<String> = mutableSetOf()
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
        descText = intent.getStringExtra(EXTRA_MANGA_DESC).orEmpty()
        thumbUrl = intent.getStringExtra(EXTRA_MANGA_THUMB)?.ifBlank { null }
        seriesId = ProgressStore.normalizeId(mangaTitle)

        val savedEntry = LibraryStore.loadAll(this)[seriesId]
        readUrls = savedEntry?.readChapterUrls?.toMutableSet() ?: mutableSetOf()
        readKeys = savedEntry?.readChapterKeys?.toMutableSet() ?: mutableSetOf()

        source = ExtensionHost.getCachedSource(sourceId, sourceName)
        if (sourceName.isBlank()) sourceName = source?.name.orEmpty()

        val mangaMemoRaw = intent.getStringExtra(EXTRA_MANGA_MEMO)
        manga = ExtensionHost.pendingManga?.takeIf { it.url == mangaUrl }
            ?: SManga.create().apply {
                url = mangaUrl
                title = mangaTitle
                description = descText.ifBlank { null }
                thumbnail_url = thumbUrl
                if (!mangaMemoRaw.isNullOrBlank()) {
                    memo = runCatching {
                        Json.parseToJsonElement(mangaMemoRaw) as? JsonObject
                    }.getOrNull() ?: JsonObject(emptyMap())
                }
                if (memo == null) memo = JsonObject(emptyMap())
            }

        detailNormalBar = findViewById(R.id.detailNormalBar)
        detailSelectionBar = findViewById(R.id.detailSelectionBar)
        tvSelCount = findViewById(R.id.tvSelCount)
        detailActionBar = findViewById(R.id.detailActionBar)
        btnBatchDelete = findViewById(R.id.btnBatchDelete)

        findViewById<ImageButton>(R.id.btnSelClose).setOnClickListener { clearSelection() }
        findViewById<Button>(R.id.btnSelAll).setOnClickListener {
            selectedChapterUrls.clear()
            displayedChapters().forEach { selectedChapterUrls.add(it.url) }
            updateSelectionUi()
        }
        findViewById<Button>(R.id.btnSelInvert).setOnClickListener {
            val disp = displayedChapters()
            val next = linkedSetOf<String>()
            for (ch in disp) {
                if (ch.url !in selectedChapterUrls) next.add(ch.url)
            }
            selectedChapterUrls.clear()
            selectedChapterUrls.addAll(next)
            updateSelectionUi()
        }
        findViewById<Button>(R.id.btnSelBelow).setOnClickListener {
            val disp = displayedChapters()
            if (disp.isEmpty()) return@setOnClickListener
            val startIdx = disp.indexOfLast { it.url in selectedChapterUrls }
                .takeIf { it >= 0 } ?: lastSelectedPos.coerceIn(0, disp.lastIndex)
            for (i in startIdx..disp.lastIndex) {
                selectedChapterUrls.add(disp[i].url)
            }
            updateSelectionUi()
        }
        findViewById<Button>(R.id.btnBatchRead).setOnClickListener { batchMarkRead(true) }
        findViewById<Button>(R.id.btnBatchUnread).setOnClickListener { batchMarkRead(false) }
        findViewById<Button>(R.id.btnBatchDownload).setOnClickListener { batchDownloadSelected() }
        btnBatchDelete.setOnClickListener { batchDeleteSelected() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selectedChapterUrls.isNotEmpty()) {
                    clearSelection()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        findViewById<ImageButton>(R.id.btnDetailBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnDetailMarkAllRead).setOnClickListener {
            if (loadedChapters.isNotEmpty()) {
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
                Toast.makeText(this, "Marked all chapters read", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<ImageButton>(R.id.btnDetailWeb).setOnClickListener { openWebView() }
        findViewById<ImageButton>(R.id.btnDetailRefresh).setOnClickListener { loadChapters(silentRefresh = false) }

        val rv = findViewById<RecyclerView>(R.id.rvChapters)
        adapter = ChapterAdapter(
            bindHeader = { vh -> bindHeaderView(vh) },
            isDownloaded = { ch -> ChapterDownloader.isDownloaded(this, mangaTitle, ch.name) },
            isRead = { ch -> isChapterRead(ch) },
            isSelected = { ch -> ch.url in selectedChapterUrls },
            onClick = { ch, idx ->
                if (selectedChapterUrls.isNotEmpty()) {
                    toggleChapterSelection(ch, idx)
                } else {
                    openChapter(ch, idx)
                }
            },
            onLongClick = { ch, idx -> onChapterLongPress(ch, idx) }
        )
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        loadCover()
        executor.execute {
            if (ChapterDownloader.refreshDownloadedSet(applicationContext, mangaTitle)) {
                runOnUiThread { adapter.notifyDataSetChanged() }
            }
        }

        val cached = ChapterCache.load(this, sourceId, mangaUrl)
        if (cached != null && cached.chapters.isNotEmpty()) {
            if (!cached.description.isNullOrBlank() && descText.isBlank()) descText = cached.description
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

    private fun bindHeaderView(h: ChapterAdapter.HeaderVH) {
        h.title.text = mangaTitle
        if (sourceName.isNotBlank()) {
            h.source.text = sourceName
            h.source.visibility = View.VISIBLE
        } else {
            h.source.visibility = View.GONE
        }

        val unreadNow = loadedChapters.count { !isChapterRead(it) }
        if (loadedChapters.isNotEmpty()) {
            h.heroMeta.text = "${loadedChapters.size} CH · $unreadNow UNREAD"
            h.heroMeta.visibility = View.VISIBLE
        } else {
            h.heroMeta.visibility = View.GONE
        }

        if (coverBitmap != null) {
            h.cover.setImageBitmap(coverBitmap)
            h.cover.visibility = View.VISIBLE
        } else if (!thumbUrl.isNullOrBlank()) {
            h.cover.setImageBitmap(null)
            h.cover.visibility = View.VISIBLE
        } else {
            h.cover.visibility = View.GONE
        }

        val fav = LibraryStore.isFavorite(this, seriesId)
        val tint = if (fav) 0xFFFAFAFA.toInt() else 0xFF71717A.toInt()
        h.libIcon.setImageResource(if (fav) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline)
        h.libIcon.setColorFilter(tint)
        h.libLabel.text = if (fav) "SAVED" else "SAVE"
        h.libLabel.setTextColor(tint)
        h.btnLib.setOnClickListener {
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
            adapter.notifyItemChanged(0)
        }

        if (descText.isNotBlank()) {
            h.desc.text = descText
            h.desc.maxLines = if (descExpanded) Int.MAX_VALUE else 3
            h.desc.visibility = View.VISIBLE
            val toggleDesc = View.OnClickListener {
                descExpanded = !descExpanded
                h.desc.maxLines = if (descExpanded) Int.MAX_VALUE else 3
                h.descToggle.text = if (descExpanded) "SHOW LESS ▴" else "SHOW MORE ▾"
            }
            h.desc.setOnClickListener(toggleDesc)
            h.descToggle.setOnClickListener(toggleDesc)
            if (descExpanded) {
                h.descToggle.text = "SHOW LESS ▴"
                h.descToggle.visibility = View.VISIBLE
            } else {
                h.descToggle.text = "SHOW MORE ▾"
                h.desc.post {
                    val layout = h.desc.layout
                    val ellipsized = layout != null && layout.lineCount > 0 &&
                        layout.getEllipsisCount(layout.lineCount - 1) > 0
                    h.descToggle.visibility = if (ellipsized || descText.length > 130) View.VISIBLE else View.GONE
                }
            }
        } else {
            h.desc.visibility = View.GONE
            h.descToggle.visibility = View.GONE
        }

        if (loadedChapters.isNotEmpty()) {
            val nextUnread = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
            val hasAnyRead = readUrls.isNotEmpty() || readKeys.isNotEmpty()
            h.btnResume.text = when {
                !hasAnyRead -> "▶  Start Reading"
                unreadNow > 0 && nextUnread != null -> "▶  Resume · ${nextUnread.name}"
                else -> "▶  Re-read Latest"
            }
            h.btnResume.visibility = View.VISIBLE
            h.btnResume.setOnClickListener {
                val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) }
                    ?: return@setOnClickListener
                openChapter(target, loadedChapters.indexOf(target))
            }
        } else {
            h.btnResume.visibility = View.GONE
        }

        h.status.text = statusText
        h.btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
        h.btnRetry.setOnClickListener { loadChapters(silentRefresh = false) }
        h.btnSort.text = if (sortReversed) "Oldest" else "Newest"
        h.btnSort.setOnClickListener {
            sortReversed = !sortReversed
            adapter.submit(if (sortReversed) loadedChapters.reversed() else loadedChapters)
            adapter.notifyItemChanged(0)
        }
    }

    private fun openWebView() {
        val url = (source as? HttpSource)?.getMangaUrl(manga)
        startActivity(Intent(this, WebViewActivity::class.java).apply {
            if (!url.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, url)
        })
    }

    override fun onResume() {
        super.onResume()
        val savedEntry = LibraryStore.loadAll(this)[seriesId]
        if (savedEntry != null) {
            readUrls = savedEntry.readChapterUrls.toMutableSet()
            readKeys = savedEntry.readChapterKeys.toMutableSet()
        }
        if (loadedChapters.isNotEmpty()) {
            refreshChapterUi()
        } else {
            adapter.notifyItemChanged(0)
        }
    }

    private fun isChapterRead(ch: SChapter): Boolean =
        SourceChapterFetcher.isChapterRead(ch, readUrls, readKeys)

    private fun loadCover() {
        val coverUrl = thumbUrl ?: return
        ImageCache.getMemoryCover(coverUrl)?.let { bmp ->
            coverBitmap = bmp
            if (::adapter.isInitialized) adapter.notifyItemChanged(0)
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
                    coverBitmap = bmp
                    adapter.notifyItemChanged(0)
                }
            }
        }
    }

    private fun prewarmResumeChapter() {
        val target = SourceChapterFetcher.pickResumeChapter(loadedChapters) { isChapterRead(it) } ?: return
        if (ChapterDownloader.isDownloaded(this, mangaTitle, target.name)) return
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
        showRetry = false
        if (!silentRefresh) {
            statusText = if (loadedChapters.isEmpty()) "Loading chapters..." else "${loadedChapters.size} chapters · refreshing..."
            adapter.notifyItemChanged(0)
        }
        executor.execute {
            val src = source ?: ExtensionHost.getSource(sourceId, applicationContext, sourceName)?.also {
                source = it
                if (sourceName.isBlank()) sourceName = it.name
            }
            if (src == null) {
                runOnUiThread {
                    if (!silentRefresh) {
                        statusText = "Source not available."
                        showRetry = false
                        adapter.notifyItemChanged(0)
                    }
                }
                return@execute
            }
            val chaptersRes = runCatching {
                SourceChapterFetcher.fetch(src, manga, readUrls.toSet(), readKeys.toSet())
            }
            if (chaptersRes.isFailure) {
                var err = chaptersRes.exceptionOrNull()
                if (err is InvocationTargetException && err.targetException != null) err = err.targetException
                Log.e("TinyMangaBrowse", "Chapters failed for $mangaTitle (url=${manga.url})", err)
            }
            runOnUiThread {
                val res = chaptersRes.getOrNull()
                if (res == null) {
                    if (!silentRefresh) {
                        var err = chaptersRes.exceptionOrNull()
                        if (err is InvocationTargetException && err.targetException != null) err = err.targetException
                        statusText = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                        showRetry = true
                        adapter.notifyItemChanged(0)
                    }
                    return@runOnUiThread
                }
                val details = res.mangaDetails
                if (details?.description?.isNotBlank() == true) {
                    descText = details.description.orEmpty()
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
                        description = details?.description ?: descText.ifBlank { null },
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

    private fun displayedChapters(): List<SChapter> =
        if (sortReversed) loadedChapters.reversed() else loadedChapters

    private fun clearSelection() {
        selectedChapterUrls.clear()
        lastSelectedPos = -1
        updateSelectionUi()
    }

    private fun toggleChapterSelection(ch: SChapter, pos: Int) {
        val wasSelecting = selectedChapterUrls.isNotEmpty()
        if (!selectedChapterUrls.remove(ch.url)) {
            selectedChapterUrls.add(ch.url)
        }
        lastSelectedPos = pos
        if (wasSelecting && selectedChapterUrls.isNotEmpty()) {
            tvSelCount.text = "${selectedChapterUrls.size} SELECTED"
            val anyDownloaded = loadedChapters.any {
                it.url in selectedChapterUrls && ChapterDownloader.isDownloaded(this, mangaTitle, it.name)
            }
            btnBatchDelete.alpha = if (anyDownloaded) 1.0f else 0.35f
            btnBatchDelete.isEnabled = anyDownloaded
            adapter.notifyItemChanged(pos + 1)
        } else {
            updateSelectionUi()
        }
    }

    private fun onChapterLongPress(ch: SChapter, pos: Int) {
        val disp = displayedChapters()
        if (selectedChapterUrls.isEmpty()) {
            selectedChapterUrls.add(ch.url)
            lastSelectedPos = pos
        } else if (lastSelectedPos in disp.indices && pos in disp.indices) {
            val from = minOf(lastSelectedPos, pos)
            val to = maxOf(lastSelectedPos, pos)
            for (i in from..to) {
                selectedChapterUrls.add(disp[i].url)
            }
            lastSelectedPos = pos
        } else {
            toggleChapterSelection(ch, pos)
            return
        }
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val count = selectedChapterUrls.size
        val selecting = count > 0
        detailNormalBar.visibility = if (selecting) View.GONE else View.VISIBLE
        detailSelectionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        detailActionBar.visibility = if (selecting) View.VISIBLE else View.GONE
        if (selecting) {
            tvSelCount.text = "$count SELECTED"
            val anyDownloaded = loadedChapters.any {
                it.url in selectedChapterUrls && ChapterDownloader.isDownloaded(this, mangaTitle, it.name)
            }
            btnBatchDelete.alpha = if (anyDownloaded) 1.0f else 0.35f
            btnBatchDelete.isEnabled = anyDownloaded
        }
        adapter.notifyDataSetChanged()
    }

    private fun batchMarkRead(read: Boolean) {
        val targets = loadedChapters.filter { it.url in selectedChapterUrls }
        if (targets.isEmpty()) return
        val pairs = targets.map { it.url to it.name }
        val nums = targets.map { it.chapter_number }
        targets.forEach { ch ->
            val canon = SourceChapterFetcher.canonicalChapterKey(ch.name, ch.chapter_number)
            val norm = ProgressStore.normalizeId(ch.name)
            if (read) {
                readUrls.add(ch.url)
                readKeys.add(canon)
                readKeys.add(norm)
            } else {
                readUrls.remove(ch.url)
                readKeys.remove(canon)
                readKeys.remove(norm)
            }
        }
        val unreadNow = loadedChapters.count { !isChapterRead(it) }
        LibraryStore.markChaptersRead(
            context = this,
            seriesId = seriesId,
            chapters = pairs,
            read = read,
            chapterNumbers = nums,
            exactKnownChapters = loadedChapters.size,
            exactUnreadCount = unreadNow
        )
        clearSelection()
        refreshChapterUi()
        Toast.makeText(
            this,
            "Marked ${targets.size} chapter(s) ${if (read) "read" else "unread"}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun batchDownloadSelected() {
        if (!StorageManager.hasStorageFolder(this)) {
            Toast.makeText(this, "Set Storage Location in More first", Toast.LENGTH_SHORT).show()
            return
        }
        val httpSrc = source as? HttpSource
        if (httpSrc == null) {
            Toast.makeText(this, "Download requires an HttpSource", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = displayedChapters().filter {
            it.url in selectedChapterUrls && !ChapterDownloader.isDownloaded(this, mangaTitle, it.name)
        }
        clearSelection()
        if (targets.isEmpty()) {
            Toast.makeText(this, "Selected chapters already downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Downloading ${targets.size} chapter(s)...", Toast.LENGTH_SHORT).show()
        executor.execute {
            var okCount = 0
            targets.forEachIndexed { idx, ch ->
                val res = ChapterDownloader.download(this, httpSrc, mangaTitle, ch) { done, pages ->
                    runOnUiThread {
                        statusText = "Downloading ${idx + 1}/${targets.size}: ${ch.name} ($done/$pages)"
                        adapter.notifyItemChanged(0)
                    }
                }
                if (res.isSuccess) okCount++
            }
            runOnUiThread {
                refreshChapterUi()
                Toast.makeText(this, "Downloaded $okCount/${targets.size} chapter(s)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun batchDeleteSelected() {
        val targets = loadedChapters.filter {
            it.url in selectedChapterUrls && ChapterDownloader.isDownloaded(this, mangaTitle, it.name)
        }
        clearSelection()
        if (targets.isEmpty()) return
        executor.execute {
            var delCount = 0
            targets.forEach { ch ->
                if (ChapterDownloader.delete(this, mangaTitle, ch.name)) delCount++
            }
            runOnUiThread {
                adapter.notifyDataSetChanged()
                Toast.makeText(this, "Deleted $delCount offline copy(s)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshChapterUi() {
        val unreadNow = loadedChapters.count { !isChapterRead(it) }
        val dupRemoved = (lastRawCount - loadedChapters.size).coerceAtLeast(0)
        val dupNote = if (dupRemoved > 0) " (-$dupRemoved dup)" else ""
        statusText = "${loadedChapters.size} chapters$dupNote · $unreadNow unread"
        showRetry = false
        val disp = displayedChapters()
        adapter.submit(disp)
        if (!demoSelectApplied && intent.getBooleanExtra("auto_select_demo", false) && disp.isNotEmpty()) {
            demoSelectApplied = true
            selectedChapterUrls.clear()
            disp.take(3).forEach { selectedChapterUrls.add(it.url) }
            lastSelectedPos = (disp.take(3).size - 1).coerceAtLeast(0)
            updateSelectionUi()
        }
    }

    private fun openChapter(ch: SChapter, idx: Int, autoShowHud: Boolean = false) {
        // Do NOT mark as read on open — ReaderActivity marks read when scrolled all the way to the bottom!
        val realIdx = loadedChapters.indexOf(ch).takeIf { it >= 0 } ?: idx
        val urls = ArrayList(loadedChapters.map { it.url })
        val names = ArrayList(loadedChapters.map { it.name })
        val memos = ArrayList(loadedChapters.map { it.memo?.toString() ?: "" })
        val buildIntent: (Uri?) -> Intent = { offlineUri ->
            Intent(this, ReaderActivity::class.java).apply {
                if (offlineUri != null) {
                    putExtra(ReaderActivity.EXTRA_URI, offlineUri.toString())
                    putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                }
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
                putExtra(ReaderActivity.EXTRA_FROM_DETAIL, true)
                if (autoShowHud) putExtra("auto_show_hud", true)
            }
        }
        val cachedUri = ChapterDownloader.getCachedChapterUri(mangaTitle, ch.name)
        if (cachedUri != null) {
            startActivity(buildIntent(cachedUri))
        } else {
            startActivity(buildIntent(null))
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
                            executor.execute {
                                val ok = ChapterDownloader.delete(this, mangaTitle, ch.name)
                                runOnUiThread {
                                    if (ok) {
                                        Toast.makeText(this, "Deleted offline copy", Toast.LENGTH_SHORT).show()
                                        adapter.notifyDataSetChanged()
                                    }
                                }
                            }
                        } else {
                            val httpSrc = source as? HttpSource
                            if (httpSrc == null) {
                                Toast.makeText(this, "Download requires an HttpSource", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(this, "Downloading ${ch.name}...", Toast.LENGTH_SHORT).show()
                                executor.execute {
                                    val res = ChapterDownloader.download(this, httpSrc, mangaTitle, ch) { done, total ->
                                        runOnUiThread {
                                            statusText = "Downloading ${ch.name}: $done/$total"
                                            adapter.notifyItemChanged(0)
                                        }
                                    }
                                    runOnUiThread {
                                        if (res.isSuccess) {
                                            Toast.makeText(this, "Saved offline: ${ch.name}", Toast.LENGTH_SHORT).show()
                                            refreshChapterUi()
                                        } else {
                                            statusText = "Download failed: ${res.exceptionOrNull()?.message.orEmpty()}"
                                            adapter.notifyItemChanged(0)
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
        private val bindHeader: (HeaderVH) -> Unit,
        private val isDownloaded: (SChapter) -> Boolean,
        private val isRead: (SChapter) -> Boolean,
        private val isSelected: (SChapter) -> Boolean,
        private val onClick: (SChapter, Int) -> Unit,
        private val onLongClick: (SChapter, Int) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_CHAPTER = 1
        }

        private var items: List<SChapter> = emptyList()
        private var selectableBgResId: Int = 0

        fun submit(newItems: List<SChapter>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            if (position == 0) TYPE_HEADER else TYPE_CHAPTER

        override fun getItemCount(): Int = items.size + 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderVH(inflater.inflate(R.layout.item_manga_detail_header, parent, false))
            } else {
                ChapterVH(inflater.inflate(R.layout.item_recent, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is HeaderVH) {
                bindHeader(holder)
                return
            }
            val chHolder = holder as ChapterVH
            val chPos = position - 1
            val item = items[chPos]
            val read = isRead(item)
            val selected = isSelected(item)
            val downloaded = isDownloaded(item)

            chHolder.itemView.alpha = 1.0f
            if (selected) {
                chHolder.itemView.setBackgroundColor(0xFF1A1A1D.toInt())
            } else {
                if (selectableBgResId == 0) {
                    val tv = android.util.TypedValue()
                    chHolder.itemView.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    selectableBgResId = tv.resourceId
                }
                chHolder.itemView.setBackgroundResource(selectableBgResId)
            }
            val labelText = buildString {
                if (selected) append("✓ ")
                else if (!read) append("● ")
                append(item.name)
                if (downloaded) append("  ↓")
            }
            if (selected) {
                chHolder.title.text = labelText
                chHolder.title.setTextColor(0xFFFFFFFF.toInt())
                chHolder.title.setTypeface(null, Typeface.BOLD)
            } else if (!read) {
                val sp = android.text.SpannableString(labelText)
                sp.setSpan(
                    android.text.style.ForegroundColorSpan(0xFFFFFFFF.toInt()),
                    0,
                    1,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                chHolder.title.text = sp
                chHolder.title.setTextColor(0xFFFAFAFA.toInt())
                chHolder.title.setTypeface(null, Typeface.BOLD)
            } else {
                chHolder.title.text = labelText
                chHolder.title.setTextColor(0xFF52525B.toInt())
                chHolder.title.setTypeface(null, Typeface.NORMAL)
            }

            val dateStr = if (item.date_upload > 0L) {
                runCatching {
                    java.time.Instant.ofEpochMilli(item.date_upload).toString().substringBefore('T')
                }.getOrDefault("")
            } else ""
            chHolder.meta.text = listOfNotNull(
                if (read) "Read" else "Unread",
                dateStr.ifBlank { null },
                item.scanlator?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            chHolder.meta.setTextColor(
                if (selected || !read) 0xFFA1A1AA.toInt() else 0xFF3F3F46.toInt()
            )
            chHolder.itemView.setOnClickListener { onClick(item, chPos) }
            chHolder.itemView.setOnLongClickListener {
                onLongClick(item, chPos)
                true
            }
        }

        class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivDetailCover)
            val title: TextView = view.findViewById(R.id.tvDetailTitle)
            val source: TextView = view.findViewById(R.id.tvDetailSource)
            val heroMeta: TextView = view.findViewById(R.id.tvDetailHeroMeta)
            val btnLib: LinearLayout = view.findViewById(R.id.btnActionLibrary)
            val libIcon: ImageView = view.findViewById(R.id.ivActionLibIcon)
            val libLabel: TextView = view.findViewById(R.id.tvActionLibLabel)
            val desc: TextView = view.findViewById(R.id.tvDetailDesc)
            val descToggle: TextView = view.findViewById(R.id.tvDetailDescToggle)
            val btnResume: Button = view.findViewById(R.id.btnDetailResume)
            val status: TextView = view.findViewById(R.id.tvDetailStatus)
            val btnRetry: Button = view.findViewById(R.id.btnDetailRetry)
            val btnSort: Button = view.findViewById(R.id.btnChapterSort)
        }

        class ChapterVH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvItemTitle)
            val meta: TextView = view.findViewById(R.id.tvItemMeta)
        }
    }
}
