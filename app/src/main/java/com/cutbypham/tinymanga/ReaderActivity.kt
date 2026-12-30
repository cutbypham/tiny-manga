package com.cutbypham.tinymanga

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.util.SparseIntArray
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_IS_TREE = "extra_is_tree"
        const val EXTRA_INITIAL_PAGE = "extra_initial_page"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
        const val EXTRA_MANGA_URL = "extra_manga_url"
        const val EXTRA_MANGA_THUMB = "extra_manga_thumb"
        const val EXTRA_CHAPTER_URL = "extra_chapter_url"
        const val EXTRA_CHAPTER_NAME = "extra_chapter_name"
        const val EXTRA_CHAPTER_MEMO = "extra_chapter_memo"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_CHAPTER_URLS = "extra_chapter_urls"
        const val EXTRA_CHAPTER_NAMES = "extra_chapter_names"
        const val EXTRA_CHAPTER_MEMOS = "extra_chapter_memos"
        const val EXTRA_CHAPTER_INDEX = "extra_chapter_index"
        const val EXTRA_FROM_DETAIL = "extra_from_detail"
    }

    private lateinit var rvPages: RecyclerView
    private lateinit var hudOverlay: FrameLayout
    private lateinit var tvCornerPage: TextView
    private lateinit var tvReaderTitle: TextView
    private lateinit var tvReaderChapter: TextView
    private lateinit var tvRailCurrent: TextView
    private lateinit var tvRailTotal: TextView
    private lateinit var verticalScrubber: VerticalPageScrubberView
    private lateinit var btnPrevChapter: ImageButton
    private lateinit var btnNextChapter: ImageButton
    private lateinit var btnModeVertical: Button
    private lateinit var btnModePaged: Button
    private lateinit var readerErrorBox: LinearLayout
    private lateinit var tvReaderMessage: TextView
    private lateinit var btnReaderRetry: Button

    private val decodeExecutor = Executors.newFixedThreadPool(4)
    private val prefetchExecutor = Executors.newFixedThreadPool(2)
    private var openStartMs: Long = 0L
    private val firstPageLogged = AtomicBoolean(false)
    private var markedCurrentRead = false
    private var fromDetail = false
    private var source: ComicSource? = null
    private var seriesId: String = "untitled"
    private var seriesTitle: String = "tiny-manga"
    private var chapterName: String = "1"
    private var currentChapterUrl: String = ""
    private var rawUriString: String? = null
    private var currentMode: String = ProgressStore.MODE_VERTICAL
    private var currentPage: Int = 0
    private var snapHelper: PagerSnapHelper? = null
    private var pageAdapter: PageAdapter? = null

    private var onlineSourceId: Long = -1L
    private var onlineSourceName: String = ""
    private var mangaUrl: String = ""
    private var mangaThumb: String? = null
    private var chapterUrls: List<String> = emptyList()
    private var chapterNames: List<String> = emptyList()
    private var chapterMemos: List<String> = emptyList()
    private var chapterIndex: Int = -1

    private var lastOpenIsOnline: Boolean = false
    private var lastOpenChapterUrl: String? = null
    private var lastOpenChapterLabel: String = "1"
    private var lastOpenChapterMemo: String? = null
    private var lastOpenUri: Uri? = null
    private var lastOpenIsTree: Boolean = false

    private val pageCache = object : LruCache<Int, DecodedPage>(
        minOf((Runtime.getRuntime().maxMemory() / 1024 / 4).toInt(), 96 * 1024).coerceAtLeast(16384)
    ) {
        override fun sizeOf(key: Int, value: DecodedPage): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val pageHeights = SparseIntArray()
    private val chapterGeneration = AtomicInteger(0)
    private val inFlightDecodes = ConcurrentHashMap<Int, CompletableFuture<DecodedPage?>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_reader)

        rvPages = findViewById(R.id.rvPages)
        rvPages.setItemViewCacheSize(3)
        hudOverlay = findViewById(R.id.hudOverlay)
        val hudBottomBar = findViewById<LinearLayout>(R.id.hudBottomBar)
        ViewCompat.setOnApplyWindowInsetsListener(hudOverlay) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            hudBottomBar.setPadding(
                hudBottomBar.paddingLeft,
                hudBottomBar.paddingTop,
                hudBottomBar.paddingRight,
                bars.bottom + (8 * resources.displayMetrics.density).toInt()
            )
            insets
        }
        hudOverlay.setOnClickListener { toggleHud() }
        applyImmersiveMode(hideBars = true)
        tvCornerPage = findViewById(R.id.tvCornerPage)
        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvReaderChapter = findViewById(R.id.tvReaderChapter)
        tvRailCurrent = findViewById(R.id.tvRailCurrent)
        tvRailTotal = findViewById(R.id.tvRailTotal)
        verticalScrubber = findViewById(R.id.verticalScrubber)
        btnPrevChapter = findViewById(R.id.btnPrevChapter)
        btnNextChapter = findViewById(R.id.btnNextChapter)
        btnModeVertical = findViewById(R.id.btnModeVertical)
        btnModePaged = findViewById(R.id.btnModePaged)
        readerErrorBox = findViewById(R.id.readerErrorBox)
        tvReaderMessage = findViewById(R.id.tvReaderMessage)
        btnReaderRetry = findViewById(R.id.btnReaderRetry)

        fromDetail = intent.getBooleanExtra(EXTRA_FROM_DETAIL, false)

        btnReaderRetry.setOnClickListener {
            openComic(
                isOnline = lastOpenIsOnline,
                mangaTitle = seriesTitle,
                chapterUrl = lastOpenChapterUrl,
                chapterLabel = lastOpenChapterLabel,
                chapterMemo = lastOpenChapterMemo,
                uri = lastOpenUri,
                isTree = lastOpenIsTree
            )
        }

        verticalScrubber.onProgressChanged = { progress, fromUser ->
            if (fromUser) {
                val total = source?.pageCount ?: 0
                if (total > 0) {
                    currentPage = progress.coerceIn(0, total - 1)
                    rvPages.scrollToPosition(currentPage)
                    updateHud()
                    checkAndMarkChapterCompleted()
                }
            }
        }
        verticalScrubber.onStopTracking = {
            persistProgress()
            checkAndMarkChapterCompleted()
        }

        findViewById<ImageButton>(R.id.btnReaderBack).setOnClickListener { finish() }
        btnModeVertical.setOnClickListener { setReadingMode(ProgressStore.MODE_VERTICAL) }
        btnModePaged.setOnClickListener { setReadingMode(ProgressStore.MODE_LTR) }
        findViewById<ImageButton>(R.id.btnHudWeb).setOnClickListener {
            val httpSrc = ExtensionHost.getHttpSource(onlineSourceId, this, onlineSourceName)
            val chapterRef = currentChapterUrl
            val memoObj = lastOpenChapterMemo?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(raw)
                        as? kotlinx.serialization.json.JsonObject
                }.getOrNull()
            }
            val targetUrl = when {
                chapterRef.startsWith("http") -> chapterRef
                httpSrc != null && chapterRef.isNotBlank() -> runCatching {
                    httpSrc.getChapterUrl(
                        eu.kanade.tachiyomi.source.model.SChapter.create().apply {
                            url = chapterRef
                            name = chapterName
                            if (memoObj != null) memo = memoObj
                        }
                    )
                }.getOrNull()?.takeIf { it.startsWith("http") }
                else -> null
            } ?: httpSrc?.baseUrl?.takeIf { it.isNotBlank() }
            startActivity(Intent(this, WebViewActivity::class.java).apply {
                if (!targetUrl.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, targetUrl)
            })
        }

        onlineSourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        onlineSourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        mangaUrl = intent.getStringExtra(EXTRA_MANGA_URL).orEmpty()
        mangaThumb = intent.getStringExtra(EXTRA_MANGA_THUMB)?.ifBlank { null }
        chapterUrls = intent.getStringArrayListExtra(EXTRA_CHAPTER_URLS) ?: emptyList()
        chapterNames = intent.getStringArrayListExtra(EXTRA_CHAPTER_NAMES) ?: emptyList()
        chapterMemos = intent.getStringArrayListExtra(EXTRA_CHAPTER_MEMOS) ?: emptyList()
        chapterIndex = intent.getIntExtra(EXTRA_CHAPTER_INDEX, -1)

        val chapterUrl = intent.getStringExtra(EXTRA_CHAPTER_URL)
        val chapterMemo = intent.getStringExtra(EXTRA_CHAPTER_MEMO)
        val uriRaw = intent.getStringExtra(EXTRA_URI)
        val isOnline = uriRaw.isNullOrBlank() && onlineSourceId != -1L && !chapterUrl.isNullOrBlank()
        currentChapterUrl = chapterUrl.orEmpty()
        if (!isOnline && uriRaw.isNullOrBlank()) {
            showMessage("Missing file URI.", allowRetry = false)
            return
        }
        rawUriString = uriRaw
        val isTree = intent.getBooleanExtra(EXTRA_IS_TREE, false)
        val uri = if (!isOnline) Uri.parse(uriRaw!!) else null
        chapterName = intent.getStringExtra(EXTRA_CHAPTER_NAME) ?: "1"
        val mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE) ?: "tiny-manga"
        seriesTitle = mangaTitle
        seriesId = ProgressStore.normalizeId(seriesTitle)

        // chapterUrls is newest-first: index + 1 is OLDER (Prev), index - 1 is NEWER (Next)
        btnPrevChapter.setOnClickListener { openAdjacentChapter(+1) }
        btnNextChapter.setOnClickListener { openAdjacentChapter(-1) }
        updateChapterButtons()

        val readerTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = false

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val w = rvPages.width
                    if (w <= 0) return false
                    val ratio = e.x / w.toFloat()
                    val zone = when {
                        ratio < 0.22f -> -1
                        ratio > 0.78f -> 1
                        else -> 0
                    }
                    handleTapZone(zone)
                    return true
                }
            }
        )
        rvPages.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                // Only handle single-finger taps; never block scroll, fling, or pinch-to-zoom.
                if (e.pointerCount == 1) {
                    readerTapDetector.onTouchEvent(e)
                }
                return false
            }
        })

        rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val total = source?.pageCount ?: 0
                val pos = if (currentMode == ProgressStore.MODE_VERTICAL && total > 0 && !recyclerView.canScrollVertically(1)) {
                    total - 1
                } else if (currentMode == ProgressStore.MODE_VERTICAL) {
                    val midY = recyclerView.height / 2
                    var found = RecyclerView.NO_POSITION
                    for (i in 0 until recyclerView.childCount) {
                        val child = recyclerView.getChildAt(i)
                        if (child != null && child.top <= midY && child.bottom >= midY) {
                            found = recyclerView.getChildAdapterPosition(child)
                            break
                        }
                    }
                    if (found != RecyclerView.NO_POSITION) found else lm.findFirstVisibleItemPosition()
                } else {
                    lm.findFirstVisibleItemPosition()
                }
                if (pos != RecyclerView.NO_POSITION && pos != currentPage) {
                    currentPage = pos
                    updateHud()
                }
                checkAndMarkChapterCompleted()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    persistProgress()
                    checkAndMarkChapterCompleted()
                }
            }
        })

        openComic(
            isOnline = isOnline,
            mangaTitle = mangaTitle,
            chapterUrl = chapterUrl,
            chapterLabel = chapterName,
            chapterMemo = chapterMemo,
            uri = uri,
            isTree = isTree
        )
    }

    private fun openComic(
        isOnline: Boolean,
        mangaTitle: String,
        chapterUrl: String?,
        chapterLabel: String,
        chapterMemo: String?,
        uri: Uri?,
        isTree: Boolean
    ) {
        lastOpenIsOnline = isOnline
        lastOpenChapterUrl = chapterUrl
        lastOpenChapterLabel = chapterLabel
        lastOpenChapterMemo = chapterMemo
        lastOpenUri = uri
        lastOpenIsTree = isTree
        openStartMs = SystemClock.elapsedRealtime()
        firstPageLogged.set(false)
        markedCurrentRead = false

        showMessage("Opening $chapterLabel...", allowRetry = false)
        source?.close()
        source = null
        val gen = chapterGeneration.incrementAndGet()
        inFlightDecodes.clear()
        pageCache.evictAll()
        pageHeights.clear()
        chapterName = chapterLabel
        currentChapterUrl = chapterUrl.orEmpty()

        decodeExecutor.execute {
            var resolvedOfflineUri = uri
            if (resolvedOfflineUri == null && isOnline && chapterLabel.isNotBlank()) {
                resolvedOfflineUri = runCatching {
                    ChapterDownloader.getChapterUri(applicationContext, mangaTitle, chapterLabel)
                }.getOrNull()
            }
            val loaded = runCatching {
                if (resolvedOfflineUri != null) {
                    runCatching {
                        ComicSourceLoader.open(this, resolvedOfflineUri, isTree)
                    }.getOrElse { err ->
                        if (isOnline && !chapterUrl.isNullOrBlank()) {
                            val httpSource = ExtensionHost.getHttpSource(onlineSourceId, this, onlineSourceName)
                                ?: throw err
                            OnlineComicSource(
                                appContext = applicationContext,
                                source = httpSource,
                                title = mangaTitle,
                                chapterUrl = chapterUrl,
                                chapterName = chapterLabel,
                                chapterMemoJson = chapterMemo
                            )
                        } else {
                            throw err
                        }
                    }
                } else if (isOnline) {
                    val httpSource = ExtensionHost.getHttpSource(onlineSourceId, this, onlineSourceName)
                        ?: error("Extension source unavailable")
                    OnlineComicSource(
                        appContext = applicationContext,
                        source = httpSource,
                        title = mangaTitle,
                        chapterUrl = chapterUrl!!,
                        chapterName = chapterLabel,
                        chapterMemoJson = chapterMemo
                    )
                } else {
                    error("Missing file URI")
                }
            }
            runOnUiThread {
                if (chapterGeneration.get() != gen) {
                    loaded.getOrNull()?.close()
                    return@runOnUiThread
                }
                val comic = loaded.getOrNull()
                if (comic == null || comic.pageCount == 0) {
                    val err = loaded.exceptionOrNull()
                    loaded.getOrNull()?.close()
                    showMessage(
                        if (err != null) "Failed: ${err.javaClass.simpleName}: ${err.message.orEmpty()}"
                        else "No readable images found.",
                        allowRetry = true
                    )
                    return@runOnUiThread
                }
                source = comic
                seriesTitle = mangaTitle.ifBlank { comic.title }
                seriesId = ProgressStore.normalizeId(seriesTitle)
                Log.i(
                    "TinyMangaPerf",
                    "ReaderPageList: ${SystemClock.elapsedRealtime() - openStartMs}ms (${comic.pageCount} pages, offline=${resolvedOfflineUri != null && comic !is OnlineComicSource}, cached=${(comic as? OnlineComicSource)?.pageListFromCache})"
                )

                val saved = ProgressStore.loadAll(this)[seriesId]
                val sameChapter = saved != null &&
                    ProgressStore.normalizeId(saved.chapter) == ProgressStore.normalizeId(chapterName)
                val initialExtra = if (intent.hasExtra(EXTRA_INITIAL_PAGE)) {
                    val v = intent.getIntExtra(EXTRA_INITIAL_PAGE, 0)
                    intent.removeExtra(EXTRA_INITIAL_PAGE)
                    v
                } else null
                currentPage = when {
                    initialExtra != null -> initialExtra
                    sameChapter -> saved!!.page
                    else -> 0
                }.coerceIn(0, (comic.pageCount - 1).coerceAtLeast(0))

                val requestedMode = intent.getStringExtra(EXTRA_MODE) ?: saved?.mode
                currentMode = if (requestedMode == ProgressStore.MODE_LTR) {
                    ProgressStore.MODE_LTR
                } else {
                    ProgressStore.MODE_VERTICAL
                }

                readerErrorBox.visibility = View.GONE
                tvReaderTitle.text = seriesTitle
                tvReaderChapter.text = chapterName
                val screenWidth = resources.displayMetrics.widthPixels
                val screenHeight = resources.displayMetrics.heightPixels

                pageAdapter = PageAdapter(
                    source = comic,
                    targetWidth = screenWidth,
                    minPlaceholderHeight = (screenHeight / 2).coerceAtLeast(360),
                    generation = gen
                )
                rvPages.adapter = pageAdapter
                applyLayoutMode()
                updateChapterButtons()
                if (intent.getBooleanExtra("auto_show_hud", false)) {
                    intent.removeExtra("auto_show_hud")
                    hudOverlay.visibility = View.VISIBLE
                }
                updateHud()
            }
        }
    }

    private fun openAdjacentChapter(delta: Int) {
        if (chapterUrls.isEmpty() || chapterIndex < 0) return
        val nextIdx = chapterIndex + delta
        if (nextIdx !in chapterUrls.indices) return
        // If advancing forward (delta < 0), mark the chapter just finished as read
        if (delta < 0 && currentChapterUrl.isNotBlank() && !markedCurrentRead) {
            markedCurrentRead = true
            LibraryStore.markChapterRead(
                context = this,
                seriesId = seriesId,
                chapterUrl = currentChapterUrl,
                read = true,
                chapterName = chapterName
            )
        }
        chapterIndex = nextIdx
        val nextUrl = chapterUrls[nextIdx]
        val nextName = chapterNames.getOrElse(nextIdx) { "Ch. ${nextIdx + 1}" }
        val labelPrefix = if (delta < 0) "Next" else "Prev"
        Toast.makeText(this, "$labelPrefix: $nextName", Toast.LENGTH_SHORT).show()
        val offlineUri = ChapterDownloader.getCachedChapterUri(seriesTitle, nextName)
        openComic(
            isOnline = offlineUri == null,
            mangaTitle = seriesTitle,
            chapterUrl = nextUrl,
            chapterLabel = nextName,
            chapterMemo = chapterMemos.getOrNull(nextIdx),
            uri = offlineUri,
            isTree = false
        )
    }

    private fun setReadingMode(mode: String) {
        if (currentMode == mode) return
        currentMode = mode
        applyLayoutMode()
        updateHud()
        persistProgress()
    }

    private fun checkAndMarkChapterCompleted() {
        if (currentChapterUrl.isBlank() || markedCurrentRead) return
        val total = source?.pageCount ?: return
        if (total <= 0) return
        val lm = rvPages.layoutManager as? LinearLayoutManager ?: return
        val finished = if (currentMode == ProgressStore.MODE_VERTICAL) {
            total == 1 ||
                lm.findLastCompletelyVisibleItemPosition() >= total - 1 ||
                (lm.findLastVisibleItemPosition() >= total - 1 && !rvPages.canScrollVertically(1))
        } else {
            currentPage >= total - 1
        }
        if (finished) {
            markedCurrentRead = true
            LibraryStore.markChapterRead(
                context = this,
                seriesId = seriesId,
                chapterUrl = currentChapterUrl,
                read = true,
                chapterName = chapterName
            )
            Log.i("TinyMangaPerf", "Marked chapter read at bottom: $chapterName")
        }
    }

    private fun updateChapterButtons() {
        val hasList = chapterUrls.size > 1 && chapterIndex in chapterUrls.indices
        // Newest-first list: Prev (older) exists when index < lastIndex; Next (newer) exists when index > 0
        val hasPrev = hasList && chapterIndex < chapterUrls.lastIndex
        val hasNext = hasList && chapterIndex > 0
        btnPrevChapter.visibility = if (hasList) View.VISIBLE else View.GONE
        btnPrevChapter.isEnabled = hasPrev
        btnPrevChapter.alpha = if (hasPrev) 1.0f else 0.28f
        btnNextChapter.visibility = if (hasList) View.VISIBLE else View.GONE
        btnNextChapter.isEnabled = hasNext
        btnNextChapter.alpha = if (hasNext) 1.0f else 0.28f
    }

    override fun onPause() {
        super.onPause()
        persistProgress()
    }

    override fun onDestroy() {
        super.onDestroy()
        chapterGeneration.incrementAndGet()
        inFlightDecodes.clear()
        decodeExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
        pageCache.evictAll()
        source?.close()
        source = null
    }

    private fun applyLayoutMode() {
        snapHelper?.attachToRecyclerView(null)
        snapHelper = null

        val lm = when (currentMode) {
            ProgressStore.MODE_LTR -> {
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false).also {
                    snapHelper = PagerSnapHelper().also { s -> s.attachToRecyclerView(rvPages) }
                }
            }
            else -> {
                LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false)
            }
        }
        rvPages.layoutManager = lm
        pageAdapter?.setVertical(currentMode == ProgressStore.MODE_VERTICAL)
        rvPages.scrollToPosition(currentPage)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (currentMode == ProgressStore.MODE_VERTICAL) {
                    val stepPx = (rvPages.height * 0.75f).toInt().coerceAtLeast(300)
                    if (!rvPages.canScrollVertically(1) && chapterUrls.isNotEmpty() && chapterIndex > 0) {
                        openAdjacentChapter(-1)
                    } else {
                        rvPages.smoothScrollBy(0, stepPx)
                    }
                } else {
                    stepPage(1)
                }
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                if (currentMode == ProgressStore.MODE_VERTICAL) {
                    val stepPx = (rvPages.height * 0.75f).toInt().coerceAtLeast(300)
                    rvPages.smoothScrollBy(0, -stepPx)
                } else {
                    stepPage(-1)
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun isAnyPageZoomed(): Boolean {
        for (i in 0 until rvPages.childCount) {
            val child = rvPages.getChildAt(i) as? ZoomableImageView ?: continue
            if (child.isZoomed) return true
        }
        return false
    }

    private fun handleTapZone(zone: Int) {
        if (zone == 0) {
            toggleHud()
            return
        }
        if (isAnyPageZoomed()) return
        if (currentMode == ProgressStore.MODE_VERTICAL) {
            val stepPx = (rvPages.height * 0.75f).toInt().coerceAtLeast(300)
            if (zone < 0) {
                rvPages.smoothScrollBy(0, -stepPx)
            } else {
                if (!rvPages.canScrollVertically(1) && chapterUrls.isNotEmpty() && chapterIndex > 0) {
                    openAdjacentChapter(-1)
                } else {
                    rvPages.smoothScrollBy(0, stepPx)
                }
            }
            return
        }
        when (zone) {
            -1 -> stepPage(-1)
            1 -> stepPage(1)
        }
    }

    private fun stepPage(delta: Int) {
        val total = source?.pageCount ?: return
        if (total <= 0) return
        val target = currentPage + delta
        if (target in 0 until total) {
            currentPage = target
            rvPages.scrollToPosition(target)
            updateHud()
            persistProgress()
            checkAndMarkChapterCompleted()
        } else if (delta > 0 && chapterUrls.isNotEmpty() && chapterIndex > 0) {
            // Newest-first list: stepping past last page advances to the newer chapter (index - 1)
            openAdjacentChapter(-1)
        } else {
            toggleHud()
        }
    }

    private fun toggleHud() {
        val show = hudOverlay.visibility != View.VISIBLE
        hudOverlay.animate().cancel()
        if (show) {
            hudOverlay.alpha = 0f
            hudOverlay.visibility = View.VISIBLE
            hudOverlay.animate().alpha(1f).setDuration(140L).start()
        } else {
            hudOverlay.animate().alpha(0f).setDuration(140L).withEndAction {
                hudOverlay.visibility = View.GONE
                hudOverlay.alpha = 1f
                updateHud()
            }.start()
        }
        updateHud()
    }

    private fun applyImmersiveMode(hideBars: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hideBars) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun updateHud() {
        val total = source?.pageCount ?: 0
        val label = if (total > 0) "${currentPage + 1} / $total" else "0 / 0"
        tvCornerPage.text = label
        tvCornerPage.visibility = if (total > 0 && hudOverlay.visibility != View.VISIBLE) View.VISIBLE else View.GONE
        tvRailCurrent.text = if (total > 0) "${currentPage + 1}" else "0"
        tvRailTotal.text = "$total"
        verticalScrubber.max = (total - 1).coerceAtLeast(0)
        verticalScrubber.progress = currentPage.coerceIn(0, verticalScrubber.max)
        val isVert = currentMode != ProgressStore.MODE_LTR
        btnModeVertical.setBackgroundResource(if (isVert) R.drawable.bg_btn_primary else R.drawable.bg_btn)
        btnModeVertical.setTextColor(if (isVert) 0xFF000000.toInt() else 0xFF71717A.toInt())
        btnModeVertical.setTypeface(null, if (isVert) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        btnModePaged.setBackgroundResource(if (!isVert) R.drawable.bg_btn_primary else R.drawable.bg_btn)
        btnModePaged.setTextColor(if (!isVert) 0xFF000000.toInt() else 0xFF71717A.toInt())
        btnModePaged.setTypeface(null, if (!isVert) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun persistProgress() {
        val comic = source ?: return
        if (comic.pageCount == 0) return
        ProgressStore.save(
            this,
            ReadingProgress(
                id = seriesId,
                title = seriesTitle,
                chapter = chapterName,
                page = currentPage.coerceIn(0, comic.pageCount - 1),
                mode = currentMode,
                updatedAt = ProgressStore.nowIso(),
                localUri = rawUriString,
                sourceId = onlineSourceId,
                sourceName = onlineSourceName,
                mangaUrl = mangaUrl,
                thumbnailUrl = mangaThumb,
                chapterUrl = currentChapterUrl
            )
        )
    }

    private fun showMessage(text: String, allowRetry: Boolean) {
        tvReaderMessage.text = text
        btnReaderRetry.visibility = if (allowRetry) View.VISIBLE else View.GONE
        readerErrorBox.visibility = View.VISIBLE
        tvCornerPage.visibility = View.GONE
    }

    private inner class PageAdapter(
        private val source: ComicSource,
        private val targetWidth: Int,
        private val minPlaceholderHeight: Int,
        private val generation: Int
    ) : RecyclerView.Adapter<PageAdapter.PageVH>() {

        private var isVertical: Boolean = true

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = position.toLong()

        fun setVertical(vertical: Boolean) {
            if (isVertical != vertical) {
                isVertical = vertical
                notifyDataSetChanged()
            }
        }

        private fun getOrDecodeAsync(position: Int, prefetch: Boolean): CompletableFuture<DecodedPage?> {
            val cached = pageCache.get(position)
            if (cached != null && cached.isValid) {
                return CompletableFuture.completedFuture(cached)
            }
            inFlightDecodes[position]?.let { return it }
            val created = CompletableFuture<DecodedPage?>()
            val existing = inFlightDecodes.putIfAbsent(position, created)
            if (existing != null) return existing
            val pool = if (prefetch) prefetchExecutor else decodeExecutor
            pool.execute {
                var decoded: DecodedPage? = null
                try {
                    if (chapterGeneration.get() == generation) {
                        decoded = PageDecoder.decode(source, position, targetWidth)
                        if (decoded != null && chapterGeneration.get() == generation) {
                            pageCache.put(position, decoded)
                        }
                    }
                } finally {
                    inFlightDecodes.remove(position, created)
                    created.complete(decoded)
                }
            }
            return created
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val iv = ZoomableImageView(parent.context).apply {
                setBackgroundColor(0xFF000000.toInt())
            }
            return PageVH(iv)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            val lp = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (isVertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            )
            holder.imageView.layoutParams = lp
            holder.imageView.minimumHeight = if (isVertical) {
                pageHeights.get(position, minPlaceholderHeight)
            } else {
                0
            }
            holder.imageView.tag = position

            val cached = pageCache.get(position)
            if (cached != null && cached.isValid) {
                if (isVertical && cached.totalWidth > 0) {
                    val estH = (cached.totalHeight.toLong() * targetWidth / cached.totalWidth).toInt()
                    if (estH > 0) {
                        pageHeights.put(position, estH)
                        holder.imageView.minimumHeight = estH
                    }
                }
                holder.imageView.setPage(cached, isVertical)
                schedulePrefetch(position)
                return
            }

            holder.imageView.setPage(null, isVertical)
            getOrDecodeAsync(position, prefetch = false).whenComplete { decoded, _ ->
                if (chapterGeneration.get() != generation) return@whenComplete
                holder.imageView.post {
                    if (holder.imageView.tag == position && chapterGeneration.get() == generation && decoded != null && decoded.isValid) {
                        if (isVertical && decoded.totalWidth > 0) {
                            val estH = (decoded.totalHeight.toLong() * targetWidth / decoded.totalWidth).toInt()
                            if (estH > 0) {
                                pageHeights.put(position, estH)
                                holder.imageView.minimumHeight = estH
                            }
                        }
                        holder.imageView.setPage(decoded, isVertical)
                        if (firstPageLogged.compareAndSet(false, true)) {
                            Log.i(
                                "TinyMangaPerf",
                                "ReaderFirstPage: ${SystemClock.elapsedRealtime() - openStartMs}ms (pageListCached=${(source as? OnlineComicSource)?.pageListFromCache})"
                            )
                        }
                    }
                }
                schedulePrefetch(position)
            }
        }

        private fun schedulePrefetch(position: Int) {
            val next = position + 1
            if (next < source.pageCount && pageCache.get(next) == null) {
                getOrDecodeAsync(next, prefetch = true)
            }
            val online = source as? OnlineComicSource ?: return
            prefetchExecutor.execute {
                online.prefetch(position + 2)
                online.prefetch(position + 3)
            }
        }

        override fun onViewRecycled(holder: PageVH) {
            holder.imageView.tag = null
            holder.imageView.setPage(null, isVertical)
        }

        override fun getItemCount(): Int = source.pageCount

        inner class PageVH(val imageView: ZoomableImageView) : RecyclerView.ViewHolder(imageView)
    }
}
