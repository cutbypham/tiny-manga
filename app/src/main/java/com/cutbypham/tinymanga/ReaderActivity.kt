package com.cutbypham.tinymanga

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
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
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_IS_TREE = "extra_is_tree"
        const val EXTRA_INITIAL_PAGE = "extra_initial_page"
        const val EXTRA_INITIAL_SCROLL_OFFSET = "extra_initial_scroll_offset"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
        const val EXTRA_MANGA_URL = "extra_manga_url"
        const val EXTRA_MANGA_THUMB = "extra_manga_thumb"
        const val EXTRA_CHAPTER_URL = "extra_chapter_url"
        const val EXTRA_CHAPTER_NAME = "extra_chapter_name"
        const val EXTRA_CHAPTER_MEMO = "extra_chapter_memo"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_CHAPTER_INDEX = "extra_chapter_index"
        const val EXTRA_FROM_DETAIL = "extra_from_detail"
        const val EXTRA_SESSION_TOKEN = "extra_session_token"
        const val EXTRA_RESTORE_CHAPTER_LIST = "extra_restore_chapter_list"

        private const val VIEW_TYPE_PAGE = 0
        private const val VIEW_TYPE_TRANSITION = 1
        private const val PREFS_NAME = "tiny_manga_prefs"
        private const val KEY_NIGHT_DIM = "reader_night_dim"
        private val TRAILING_ZERO_REGEX = Regex("(\\d+)\\.0\\b")
    }

    private data class LoadedChapter(
        val chapterIdx: Int,
        val chapterKey: String,
        val chapterUrl: String,
        val chapterName: String,
        val chapterMemo: String?,
        val source: ComicSource,
        val isOffline: Boolean
    )

    private enum class TransitionState {
        READY,
        LOADING_PREV,
        LOADING_NEXT,
        ERROR_PREV,
        ERROR_NEXT,
        START_OF_SERIES,
        END_OF_SERIES
    }

    private sealed class ReaderItem {
        abstract val stableId: Long

        data class PageItem(
            val chapter: LoadedChapter,
            val pageIndex: Int,
            val tileIndex: Int = -1,
            val tileCount: Int = 1,
            val tileSrcWidth: Int = 0,
            val tileSrcHeight: Int = 0,
            val spreadHalf: Int = ZoomableImageView.HALF_WHOLE
        ) : ReaderItem() {
            override val stableId: Long =
                (1L shl 60) or
                    (((chapter.chapterIdx + 1).toLong() and 0x7FFFFL) shl 30) or
                    ((pageIndex.toLong() and 0xFFFFL) shl 14) or
                    (((tileIndex + 1).toLong() and 0xFFFL) shl 2) or
                    (spreadHalf.toLong() and 0x3L)
        }

        data class TransitionItem(
            val olderIdx: Int,
            val newerIdx: Int,
            val olderName: String,
            val newerName: String,
            val state: TransitionState,
            val errorMessage: String? = null
        ) : ReaderItem() {
            override val stableId: Long =
                (2L shl 60) or (((olderIdx + 1).toLong() and 0xFFFFFFL) shl 24) or ((newerIdx + 1).toLong() and 0xFFFFFFL)
        }
    }

    private class PrioritizedDecodeRunnable(
        val priority: Int,
        val seq: Long,
        private val task: Runnable
    ) : Runnable, Comparable<PrioritizedDecodeRunnable> {
        override fun run() = task.run()

        override fun compareTo(other: PrioritizedDecodeRunnable): Int {
            val byPrio = priority.compareTo(other.priority)
            if (byPrio != 0) return byPrio
            // Visible binds (priority 0) run LIFO so newest scrolled page wins; prefetch (priority 1) runs FIFO.
            return if (priority == 0) other.seq.compareTo(seq) else seq.compareTo(other.seq)
        }
    }

    private lateinit var readerViewport: FrameLayout
    private lateinit var rvPages: RecyclerView
    private lateinit var hudOverlay: FrameLayout
    private lateinit var tvReaderTitle: TextView
    private lateinit var tvReaderChapter: TextView
    private lateinit var tvRailCurrent: TextView
    private lateinit var tvRailTotal: TextView
    private lateinit var verticalScrubber: VerticalPageScrubberView
    private lateinit var btnPrevChapter: ImageButton
    private lateinit var btnNextChapter: ImageButton
    private lateinit var btnModeVertical: Button
    private lateinit var btnModePaged: Button
    private lateinit var btnReaderBack: ImageButton
    private lateinit var btnHudWeb: ImageButton
    private lateinit var btnReaderSettings: ImageButton
    private lateinit var btnRotateSpread: Button
    private lateinit var pagedThumbDock: LinearLayout
    private lateinit var nightDimOverlay: View
    private lateinit var tvChapterNotice: TextView
    private lateinit var seekNightDim: android.widget.SeekBar
    private lateinit var tvDimValue: TextView
    private lateinit var tvDimLabel: TextView
    private lateinit var readerErrorBox: LinearLayout
    private lateinit var tvReaderMessage: TextView
    private lateinit var btnReaderRetry: Button
    private lateinit var btnReaderWebView: Button

    private lateinit var readerSettings: ReaderSettings.Snapshot
    private var currentColorFilter: android.graphics.ColorFilter? = null
    private var volumeKeyDownConsumed: Boolean = false
    private var tempLandscapeActive: Boolean = false
    private val widePageKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var autoFormatResolved: Boolean = true
    private val autoDetectSignals = ConcurrentHashMap<Int, MangaFormatDetector.PageSignal>()

    private var nightDimPercent: Int = 0
    private var lastNonZeroDim: Int = 35
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var hideChapterNoticeRunnable: Runnable? = null
    private var fastFlingUntilMs: Long = 0L
    private var currentScrollState: Int = RecyclerView.SCROLL_STATE_IDLE

    private val decodeSeq = AtomicLong(0L)
    private val decodeExecutor = ThreadPoolExecutor(
        3,
        3,
        0L,
        TimeUnit.MILLISECONDS,
        PriorityBlockingQueue(),
        AppThreads.factory("tm-decode", Process.THREAD_PRIORITY_DEFAULT + 4)
    )
    private val chapterLoadExecutor = Executors.newFixedThreadPool(
        2,
        AppThreads.factory("tm-ch-load", Process.THREAD_PRIORITY_BACKGROUND)
    )
    private val prefetchExecutor = Executors.newFixedThreadPool(
        3,
        AppThreads.factory("tm-page-pf", Process.THREAD_PRIORITY_BACKGROUND)
    )

    private var openStartMs: Long = 0L
    private val firstPageLogged = AtomicBoolean(false)
    private var fromDetail = false

    // Stream state (loadedChapters is oldest-first = descending chapterIdx, since chapterUrls is newest-first)
    private val loadedChapters = mutableListOf<LoadedChapter>()
    private val streamItems = mutableListOf<ReaderItem>()
    private val loadingChapterIndices = ConcurrentHashMap.newKeySet<Int>()
    private val chapterErrors = mutableMapOf<Int, String>()
    private var pendingPrependChapter: LoadedChapter? = null
    private val markedReadUrls = mutableSetOf<String>()
    private val pendingAutoDelete = LinkedHashSet<Pair<String, Boolean>>()
    private val streamGeneration = AtomicInteger(0)
    private val inFlightDecodes = ConcurrentHashMap<String, CompletableFuture<DecodedPage?>>()
    private val inFlightPrefetches = ConcurrentHashMap.newKeySet<String>()

    private var seriesId: String = "untitled"
    private var seriesTitle: String = "tiny-manga"
    private var chapterName: String = "1"
    private var currentChapterUrl: String = ""
    private var rawUriString: String? = null
    private var currentMode: String = ProgressStore.MODE_VERTICAL
    private var activeChapterIdx: Int = -1
    private var activePageIndex: Int = 0
    @Volatile private var volatileActiveChapterIdx: Int = -1
    @Volatile private var volatileActivePageIndex: Int = 0
    private var openedInHomeworkMode: Boolean = false
    private var currentScrollOffset: Int = 0
    private var pendingRestoreOffset: Boolean = false
    private var initialRestoreAdapterPos: Int = RecyclerView.NO_POSITION
    private var lastScrollDy: Int = 0
    private var lastReaderWidthPx: Int = 0

    private var stripScale: Float = 1f
    private var stripTx: Float = 0f
    private var stripTy: Float = 0f
    private var isStripPinching: Boolean = false
    private lateinit var stripScaleDetector: ScaleGestureDetector
    private lateinit var stripGestureDetector: GestureDetector
    private var snapHelper: PagerSnapHelper? = null
    private var streamAdapter: ReaderStreamAdapter? = null

    private var onlineSourceId: Long = -1L
    private var onlineSourceName: String = ""
    private var mangaUrl: String = ""
    private var mangaThumb: String? = null
    private var chapterUrls: List<String> = emptyList()
    private var chapterNames: List<String> = emptyList()
    private var chapterMemos: List<String> = emptyList()

    private var lastOpenIsOnline: Boolean = false
    private var lastOpenChapterUrl: String? = null
    private var lastOpenChapterLabel: String = "1"
    private var lastOpenChapterMemo: String? = null
    private var lastOpenUri: Uri? = null
    private var lastOpenIsTree: Boolean = false
    private var lastOpenChapterIdx: Int = -1

    private val hasMultiChapters: Boolean
        get() = chapterUrls.size > 1 && lastOpenChapterIdx in chapterUrls.indices

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedInHomeworkMode = ProfileManager.isHomeworkMode
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        setContentView(R.layout.activity_reader)
        lastReaderWidthPx = resources.displayMetrics.widthPixels

        readerViewport = findViewById(R.id.readerViewport)
        rvPages = findViewById(R.id.rvPages)
        rvPages.setHasFixedSize(true)
        rvPages.setItemViewCacheSize(4)
        rvPages.itemAnimator = null
        rvPages.pivotX = 0f
        rvPages.pivotY = 0f
        setupStripZoomDetectors()

        hudOverlay = findViewById(R.id.hudOverlay)
        val hudBottomStack = findViewById<LinearLayout>(R.id.hudBottomStack)
        val hudSideRail = findViewById<LinearLayout>(R.id.hudSideRail)
        hudBottomStack.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val targetBottom = hudBottomStack.height + (14 * resources.displayMetrics.density).toInt()
            val lp = hudSideRail.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                hudSideRail.layoutParams = lp
            }
        }
        val hudBottomBar = findViewById<LinearLayout>(R.id.hudBottomBar)

        hudOverlay.setOnClickListener { toggleHud() }
        applyImmersiveMode(hideBars = true)

        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvReaderChapter = findViewById(R.id.tvReaderChapter)
        tvRailCurrent = findViewById(R.id.tvRailCurrent)
        tvRailTotal = findViewById(R.id.tvRailTotal)
        verticalScrubber = findViewById(R.id.verticalScrubber)
        btnPrevChapter = findViewById(R.id.btnPrevChapter)
        btnNextChapter = findViewById(R.id.btnNextChapter)
        btnModeVertical = findViewById(R.id.btnModeVertical)
        btnModePaged = findViewById(R.id.btnModePaged)
        btnRotateSpread = findViewById(R.id.btnRotateSpread)
        btnRotateSpread.setOnClickListener { toggleTemporaryRotate() }
        pagedThumbDock = findViewById(R.id.pagedThumbDock)
        nightDimOverlay = findViewById(R.id.nightDimOverlay)
        tvChapterNotice = findViewById(R.id.tvChapterNotice)
        seekNightDim = findViewById(R.id.seekNightDim)
        tvDimValue = findViewById(R.id.tvDimValue)
        tvDimLabel = findViewById(R.id.tvDimLabel)
        readerErrorBox = findViewById(R.id.readerErrorBox)
        tvReaderMessage = findViewById(R.id.tvReaderMessage)
        btnReaderRetry = findViewById(R.id.btnReaderRetry)
        btnReaderWebView = findViewById(R.id.btnReaderWebView)
        btnReaderWebView.setOnClickListener { openCurrentChapterInWebView() }

        // Always-visible root receives window insets (hudOverlay starts GONE, so it can't).
        // hudTopBar lives inside hudBottomStack at the bottom, so it must NEVER receive top system-bar padding.
        WindowInsetsHelper.applySystemBarInsets(
            root = readerViewport,
            topViews = emptyList(),
            bottomViews = listOf(hudBottomBar),
            bottomMarginViews = listOf(tvChapterNotice, btnRotateSpread)
        )
        ViewCompat.requestApplyInsets(readerViewport)

        readerSettings = ReaderSettings.load(this)
        applyReaderVisualEffects()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        nightDimPercent = prefs.getInt(KEY_NIGHT_DIM, 0).coerceIn(0, 70)
        if (nightDimPercent > 0) lastNonZeroDim = nightDimPercent
        applyNightDim(nightDimPercent, persist = false)

        seekNightDim.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) applyNightDim(progress, persist = false)
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {
                applyNightDim(seekBar?.progress ?: 0, persist = true)
            }
        })
        tvDimLabel.setOnClickListener {
            val next = if (nightDimPercent > 0) 0 else lastNonZeroDim
            applyNightDim(next, persist = true)
        }

        fromDetail = intent.getBooleanExtra(EXTRA_FROM_DETAIL, false)

        btnReaderRetry.setOnClickListener {
            openInitialChapter(
                targetIdx = lastOpenChapterIdx,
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
                val activeCh = getActiveLoadedChapter()
                val total = activeCh?.source?.pageCount ?: 0
                if (activeCh != null && total > 0) {
                    val targetPage = progress.coerceIn(0, total - 1)
                    activePageIndex = targetPage
                    currentScrollOffset = 0
                    pendingRestoreOffset = false
                    val pos = adapterPosOf(activeCh.chapterIdx, targetPage)
                    if (pos != RecyclerView.NO_POSITION) {
                        rvPages.scrollToPosition(pos)
                    }
                    updateHud()
                    checkAndMarkChapterCompleted(activeCh, targetPage)
                }
            }
        }
        verticalScrubber.onStopTracking = {
            persistProgress()
            getActiveLoadedChapter()?.let { checkAndMarkChapterCompleted(it, activePageIndex) }
        }

        btnReaderBack = findViewById<ImageButton>(R.id.btnReaderBack)
        btnReaderBack.setOnClickListener { backToDetail() }
        findViewById<LinearLayout>(R.id.hudTopBar).setOnClickListener { backToDetail() }
        btnModeVertical.setOnClickListener { setReadingMode(ProgressStore.MODE_VERTICAL) }
        btnModePaged.setOnClickListener { setReadingMode(ProgressStore.MODE_RTL) }
        findViewById<ImageButton>(R.id.btnPagePrev).setOnClickListener { stepPage(-1) }
        findViewById<ImageButton>(R.id.btnPageNext).setOnClickListener { stepPage(1) }
        btnReaderSettings = findViewById(R.id.btnReaderSettings)
        btnReaderSettings.setOnClickListener { showMangaOptionsSheet() }
        btnHudWeb = findViewById<ImageButton>(R.id.btnHudWeb)
        btnHudWeb.setOnClickListener { openCurrentChapterInWebView() }

        onlineSourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        onlineSourceName = intent.getStringExtra(EXTRA_SOURCE_NAME).orEmpty()
        mangaUrl = intent.getStringExtra(EXTRA_MANGA_URL).orEmpty()
        mangaThumb = intent.getStringExtra(EXTRA_MANGA_THUMB)?.ifBlank { null }

        // Load chapter list from in-process session store (binder-safe) instead of
        // oversized Intent extras. Falls back to empty; next/prev simply disabled.
        val sessionToken = intent.getStringExtra(EXTRA_SESSION_TOKEN)
        val sessionChapters = if (sessionToken?.isNotBlank() == true) {
            ChapterSessionStore.get(sessionToken)
        } else null
        if (sessionChapters != null) {
            chapterUrls = sessionChapters.map { it.url }.toList()
            chapterNames = sessionChapters.map { it.name }.toList()
            chapterMemos = sessionChapters.map { it.memo.orEmpty() }.toList()
        } else {
            chapterUrls = emptyList()
            chapterNames = emptyList()
            chapterMemos = emptyList()
        }
        sessionToken?.let { ChapterSessionStore.remove(it) }
        if (sessionChapters == null && intent.getBooleanExtra(EXTRA_RESTORE_CHAPTER_LIST, false)) {
            restoreChapterListAsync(onlineSourceId, mangaUrl)
        }

        val initialIdx = intent.getIntExtra(EXTRA_CHAPTER_INDEX, -1)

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
        btnPrevChapter.setOnClickListener { jumpToChapter(activeChapterIdx + 1) }
        btnNextChapter.setOnClickListener { jumpToChapter(activeChapterIdx - 1) }

        val readerTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = false

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    // Instant zero-lag page turn when double-tap zoom is disabled (Mihon #3249).
                    if (!readerSettings.doubleTapZoom && currentMode != ProgressStore.MODE_VERTICAL) {
                        return dispatchReaderSingleTap(e)
                    }
                    return false
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!readerSettings.doubleTapZoom && currentMode != ProgressStore.MODE_VERTICAL) {
                        return true
                    }
                    return dispatchReaderSingleTap(e)
                }
            }
        )

        rvPages.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (currentMode == ProgressStore.MODE_VERTICAL) {
                    stripScaleDetector.onTouchEvent(e)
                    stripGestureDetector.onTouchEvent(e)
                    if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                        isStripPinching = false
                    }
                    if (e.pointerCount > 1 || isStripPinching) {
                        return true
                    }
                }
                if (e.pointerCount == 1) {
                    readerTapDetector.onTouchEvent(e)
                }
                return false
            }

            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                if (currentMode == ProgressStore.MODE_VERTICAL) {
                    stripScaleDetector.onTouchEvent(e)
                    stripGestureDetector.onTouchEvent(e)
                    if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
                        isStripPinching = false
                    }
                }
            }
        })

        rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) lastScrollDy = dy
                if (abs(dy) >= 80 || (currentScrollState == RecyclerView.SCROLL_STATE_SETTLING && abs(dy) >= 50)) {
                    fastFlingUntilMs = SystemClock.elapsedRealtime() + 1200L
                }
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (streamItems.isEmpty()) return

                // If a prepended chapter is waiting and user scrolls near the top, stitch it immediately
                val pending = pendingPrependChapter
                if (pending != null && lm.findFirstVisibleItemPosition() <= 2) {
                    pendingPrependChapter = null
                    commitPrependChapter(pending)
                    return
                }

                if (hasMultiChapters) {
                    if (lm.findFirstVisibleItemPosition() <= 2 &&
                        (streamItems.firstOrNull() as? ReaderItem.TransitionItem)?.state == TransitionState.LOADING_PREV
                    ) {
                        ensureAdjacentChaptersLoaded()
                    }
                    if (lm.findLastVisibleItemPosition() >= streamItems.lastIndex - 2 &&
                        (streamItems.lastOrNull() as? ReaderItem.TransitionItem)?.state == TransitionState.LOADING_NEXT
                    ) {
                        ensureAdjacentChaptersLoaded()
                    }
                }

                val activeItem = findFocalPageItem(recyclerView, lm) ?: return
                val ch = activeItem.chapter
                val pageIdx = activeItem.pageIndex
                val prevChapterIdx = activeChapterIdx

                if (ch.chapterIdx != activeChapterIdx) {
                    // Advancing forward (older -> newer, descending chapterIdx) marks finished chapter read
                    if (prevChapterIdx != -1 && ch.chapterIdx < prevChapterIdx) {
                        loadedChapters.firstOrNull { it.chapterIdx == prevChapterIdx }?.let { finished ->
                            markChapterReadOnce(finished)
                        }
                    }
                    activeChapterIdx = ch.chapterIdx
                    activePageIndex = pageIdx
                    volatileActiveChapterIdx = activeChapterIdx
                    volatileActivePageIndex = activePageIndex
                    chapterName = ch.chapterName
                    currentChapterUrl = ch.chapterUrl
                    lastOpenChapterMemo = ch.chapterMemo
                    tvReaderChapter.text = ch.chapterName
                    updateChapterButtons()
                    updateHud()
                    showChapterNotice(ch.chapterName)
                    streamAdapter?.prefetchAroundActive()
                    Log.i("TinyMangaPerf", "ActiveChapterChanged: ${ch.chapterName} (idx=${ch.chapterIdx}, page=$pageIdx/${ch.source.pageCount})")
                    ensureAdjacentChaptersLoaded()
                } else if (pageIdx != activePageIndex) {
                    activePageIndex = pageIdx
                    volatileActivePageIndex = activePageIndex
                    updateHud()
                    streamAdapter?.prefetchAroundActive()
                }
                checkAndMarkChapterCompleted(ch, pageIdx)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                currentScrollState = newState
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    pendingRestoreOffset = false
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val pending = pendingPrependChapter
                    if (pending != null) {
                        pendingPrependChapter = null
                        commitPrependChapter(pending)
                    }
                    trimDistantChaptersIfIdle()
                    persistProgress()
                    getActiveLoadedChapter()?.let { checkAndMarkChapterCompleted(it, activePageIndex) }
                }
            }
        })

        openInitialChapter(
            targetIdx = initialIdx,
            isOnline = isOnline,
            mangaTitle = mangaTitle,
            chapterUrl = chapterUrl,
            chapterLabel = chapterName,
            chapterMemo = chapterMemo,
            uri = uri,
            isTree = isTree
        )
    }

    private fun openInitialChapter(
        targetIdx: Int,
        isOnline: Boolean,
        mangaTitle: String,
        chapterUrl: String?,
        chapterLabel: String,
        chapterMemo: String?,
        uri: Uri?,
        isTree: Boolean
    ) {
        lastOpenChapterIdx = targetIdx
        lastOpenIsOnline = isOnline
        lastOpenChapterUrl = chapterUrl
        lastOpenChapterLabel = chapterLabel
        lastOpenChapterMemo = chapterMemo
        lastOpenUri = uri
        lastOpenIsTree = isTree
        LastScreenStore.saveReader(
            context = this,
            uri = uri?.toString(),
            isTree = isTree,
            sourceId = onlineSourceId,
            sourceName = onlineSourceName,
            mangaUrl = mangaUrl,
            mangaThumb = mangaThumb,
            chapterUrl = chapterUrl.orEmpty(),
            chapterName = chapterLabel,
            chapterMemo = chapterMemo,
            mangaTitle = mangaTitle,
            chapterIndex = targetIdx,
            fromDetail = fromDetail,
            page = intent.getIntExtra(EXTRA_INITIAL_PAGE, 0),
            mode = intent.getStringExtra(EXTRA_MODE) ?: currentMode,
            scrollOffset = intent.getIntExtra(EXTRA_INITIAL_SCROLL_OFFSET, 0)
        )

        openStartMs = SystemClock.elapsedRealtime()
        firstPageLogged.set(false)
        pendingRestoreOffset = false
        initialRestoreAdapterPos = RecyclerView.NO_POSITION
        currentScrollOffset = 0
        resetStripZoom()

        showMessage("Opening $chapterLabel...", allowRetry = false)
        val gen = streamGeneration.incrementAndGet()
        clearStreamSources()
        flushAllPendingAutoDeletes(excludeChapterName = chapterLabel)
        loadingChapterIndices.clear()
        chapterErrors.clear()
        inFlightDecodes.clear()
        inFlightPrefetches.clear()
        streamItems.clear()
        streamAdapter?.notifyDataSetChanged()

        chapterName = chapterLabel
        currentChapterUrl = chapterUrl.orEmpty()

        chapterLoadExecutor.execute {
            val loadedRes = runCatching {
                openChapterSource(
                    chapterIdx = targetIdx,
                    isOnline = isOnline,
                    mangaTitle = mangaTitle,
                    chapterUrl = chapterUrl,
                    chapterLabel = chapterLabel,
                    chapterMemo = chapterMemo,
                    uri = uri,
                    isTree = isTree
                )
            }
            runOnUiThread {
                if (streamGeneration.get() != gen) {
                    loadedRes.getOrNull()?.source?.close()
                    return@runOnUiThread
                }
                val loaded = loadedRes.getOrNull()
                if (loaded == null || loaded.source.pageCount == 0) {
                    val err = loadedRes.exceptionOrNull()
                    loaded?.source?.close()
                    showMessage(
                        if (err != null) "Failed: ${err.javaClass.simpleName}: ${err.message.orEmpty()}"
                        else "No readable images found.",
                        allowRetry = true,
                        allowWebView = isOnline
                    )
                    return@runOnUiThread
                }

                seriesTitle = mangaTitle.ifBlank { loaded.source.title }
                seriesId = ProgressStore.normalizeId(seriesTitle)
                readerSettings = ReaderSettings.load(this, seriesId)
                applyReaderVisualEffects()
                activeChapterIdx = loaded.chapterIdx
                volatileActiveChapterIdx = activeChapterIdx
                chapterName = loaded.chapterName
                currentChapterUrl = loaded.chapterUrl
                lastOpenChapterMemo = loaded.chapterMemo

                loadedChapters.clear()
                loadedChapters.add(loaded)
                rebuildInitialItems(loaded)

                Log.i(
                    "TinyMangaPerf",
                    "ReaderPageList: ${SystemClock.elapsedRealtime() - openStartMs}ms (${loaded.source.pageCount} pages, offline=${loaded.isOffline}, cached=${(loaded.source as? OnlineComicSource)?.pageListFromCache})"
                )

                val saved = ProgressStore.loadAll(this)[seriesId]
                val sameChapter = saved != null && (
                    (currentChapterUrl.isNotBlank() && saved.chapterUrl == currentChapterUrl) ||
                        ProgressStore.normalizeId(saved.chapter) == ProgressStore.normalizeId(chapterName)
                    )
                val initialExtra = if (intent.hasExtra(EXTRA_INITIAL_PAGE)) {
                    val v = intent.getIntExtra(EXTRA_INITIAL_PAGE, 0)
                    intent.removeExtra(EXTRA_INITIAL_PAGE)
                    v
                } else null
                val initialOffsetExtra = if (intent.hasExtra(EXTRA_INITIAL_SCROLL_OFFSET)) {
                    intent.getIntExtra(EXTRA_INITIAL_SCROLL_OFFSET, 0).also {
                        intent.removeExtra(EXTRA_INITIAL_SCROLL_OFFSET)
                    }
                } else null
                val requestedMode = intent.getStringExtra(EXTRA_MODE) ?: saved?.mode
                autoDetectSignals.clear()
                var showAutoPagedNotice = false
                if (requestedMode != null) {
                    currentMode = if (requestedMode == ProgressStore.MODE_RTL || requestedMode == ProgressStore.MODE_LTR) {
                        ProgressStore.MODE_RTL
                    } else {
                        ProgressStore.MODE_VERTICAL
                    }
                    autoFormatResolved = true
                } else if (!readerSettings.autoDetectManga) {
                    currentMode = ProgressStore.MODE_VERTICAL
                    autoFormatResolved = true
                } else {
                    val genres = if (onlineSourceId != -1L && mangaUrl.isNotBlank()) {
                        ChapterCache.load(this, onlineSourceId, mangaUrl)?.genres.orEmpty()
                    } else {
                        emptyList()
                    }
                    val genreMode = MangaFormatDetector.detectFromGenres(genres)
                    if (genreMode != null) {
                        currentMode = genreMode
                        autoFormatResolved = true
                        Log.i("TinyMangaPerf", "AutoDetectManga($seriesId): genre -> $genreMode (genres=$genres)")
                        showAutoPagedNotice = genreMode == ProgressStore.MODE_RTL
                    } else {
                        currentMode = ProgressStore.MODE_VERTICAL
                        autoFormatResolved = false
                    }
                }
                val isFinishedRead = sameChapter && saved!!.page >= loaded.source.pageCount - 1 &&
                    loaded.source.pageCount > 1 && run {
                        val libEntry = LibraryStore.loadAll(this)[seriesId]
                        if (libEntry == null) false
                        else {
                            val tmp = eu.kanade.tachiyomi.source.model.SChapter.create().apply {
                                url = currentChapterUrl
                                name = chapterName
                            }
                            SourceChapterFetcher.isChapterRead(tmp, libEntry.readChapterUrls, libEntry.readChapterKeys)
                        }
                    }
                activePageIndex = when {
                    initialExtra != null -> initialExtra
                    isFinishedRead -> 0
                    sameChapter -> saved!!.page
                    else -> 0
                }.coerceIn(0, (loaded.source.pageCount - 1).coerceAtLeast(0))
                volatileActivePageIndex = activePageIndex

                if (initialExtra != null && initialOffsetExtra != null && currentMode == ProgressStore.MODE_VERTICAL) {
                    currentScrollOffset = initialOffsetExtra
                    pendingRestoreOffset = initialOffsetExtra != 0
                } else if (initialExtra == null && sameChapter && !isFinishedRead && saved!!.scrollOffset != 0) {
                    currentScrollOffset = saved.scrollOffset
                    pendingRestoreOffset = true
                } else {
                    currentScrollOffset = 0
                    pendingRestoreOffset = false
                }

                readerErrorBox.visibility = View.GONE
                tvReaderTitle.text = seriesTitle
                tvReaderChapter.text = chapterName

                val screenWidth = resources.displayMetrics.widthPixels
                val screenHeight = resources.displayMetrics.heightPixels
                streamAdapter = ReaderStreamAdapter(
                    targetWidth = screenWidth,
                    minPlaceholderHeight = (screenHeight / 2).coerceAtLeast(360),
                    generation = gen
                )
                rvPages.adapter = streamAdapter

                val targetPos = adapterPosOf(loaded.chapterIdx, activePageIndex)
                initialRestoreAdapterPos = targetPos
                applyLayoutMode(scrollToPos = targetPos, offset = currentScrollOffset)
                updateChapterButtons()
                if (intent.getBooleanExtra("auto_show_hud", false)) {
                    intent.removeExtra("auto_show_hud")
                    hudOverlay.visibility = View.VISIBLE
                }
                updateHud()
                if (showAutoPagedNotice) {
                    showChapterNotice("Auto: Paged (Manga)")
                }

                // Quietly start preloading both prev & next chapters shortly after opening
                rvPages.postDelayed({
                    if (streamGeneration.get() == gen) {
                        ensureAdjacentChaptersLoaded()
                    }
                }, 150L)
            }
        }
    }

    private fun openChapterSource(
        chapterIdx: Int,
        isOnline: Boolean,
        mangaTitle: String,
        chapterUrl: String?,
        chapterLabel: String,
        chapterMemo: String?,
        uri: Uri?,
        isTree: Boolean
    ): LoadedChapter {
        var resolvedOfflineUri = uri
        if (resolvedOfflineUri == null && chapterLabel.isNotBlank()) {
            resolvedOfflineUri = runCatching {
                ChapterDownloader.getCachedChapterUri(mangaTitle, chapterLabel)
                    ?: if (isOnline) ChapterDownloader.getChapterUri(applicationContext, mangaTitle, chapterLabel) else null
            }.getOrNull()
        }
        var usedOffline = false
        val comic: ComicSource = if (resolvedOfflineUri != null) {
            runCatching {
                ComicSourceLoader.open(this, resolvedOfflineUri, isTree).also { usedOffline = true }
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
        } else if (isOnline && !chapterUrl.isNullOrBlank()) {
            val httpSource = ExtensionHost.getHttpSource(onlineSourceId, this, onlineSourceName)
                ?: error("Extension source unavailable")
            OnlineComicSource(
                appContext = applicationContext,
                source = httpSource,
                title = mangaTitle,
                chapterUrl = chapterUrl,
                chapterName = chapterLabel,
                chapterMemoJson = chapterMemo
            )
        } else {
            error("Missing file URI")
        }

        val chKey = buildChapterKey(chapterUrl, resolvedOfflineUri, chapterLabel)
        return LoadedChapter(
            chapterIdx = chapterIdx,
            chapterKey = chKey,
            chapterUrl = chapterUrl.orEmpty(),
            chapterName = chapterLabel,
            chapterMemo = chapterMemo,
            source = comic,
            isOffline = usedOffline
        )
    }

    private fun buildChapterKey(chapterUrl: String?, uri: Uri?, chapterLabel: String): String {
        val idPart = chapterUrl?.takeIf { it.isNotBlank() } ?: uri?.toString().orEmpty().ifBlank { chapterLabel }
        return "$onlineSourceId|$seriesId|$idPart"
    }

    private fun isWidePage(ch: LoadedChapter, pageIndex: Int): Boolean {
        val key = "${ch.chapterKey}|$pageIndex"
        if (widePageKeys.contains(key)) return true
        val cached = ReaderMemoryCache.getPage(ch.chapterKey, pageIndex, resources.displayMetrics.widthPixels)
        if (cached != null && cached.srcWidth > 0 && cached.srcHeight > 0) {
            val wide = cached.srcWidth > cached.srcHeight * 1.15f
            if (wide) widePageKeys.add(key)
            return wide
        }
        return false
    }

    private fun buildPageItemsForPage(ch: LoadedChapter, pageIndex: Int): List<ReaderItem.PageItem> {
        if (currentMode == ProgressStore.MODE_VERTICAL) {
            val cached = ReaderMemoryCache.getPage(ch.chapterKey, pageIndex, resources.displayMetrics.widthPixels)
            if (cached != null && cached.tiles.size > 1) {
                return cached.tiles.mapIndexed { tIdx, bmp ->
                    ReaderItem.PageItem(ch, pageIndex, tIdx, cached.tiles.size, bmp.width, bmp.height)
                }
            }
        } else if (isWidePage(ch, pageIndex)) {
            when (readerSettings.spreadMode) {
                // Virtual RTL spread split: RIGHT half first (index 0 in reverseLayout=true), then LEFT half.
                ReaderSettings.SPREAD_SPLIT_RTL -> return listOf(
                    ReaderItem.PageItem(ch, pageIndex, spreadHalf = ZoomableImageView.HALF_RIGHT),
                    ReaderItem.PageItem(ch, pageIndex, spreadHalf = ZoomableImageView.HALF_LEFT)
                )
                // Whole spread first for unbroken panoramic reveal, then RIGHT half -> LEFT half.
                ReaderSettings.SPREAD_WHOLE_SPLIT -> return listOf(
                    ReaderItem.PageItem(ch, pageIndex, spreadHalf = ZoomableImageView.HALF_WHOLE),
                    ReaderItem.PageItem(ch, pageIndex, spreadHalf = ZoomableImageView.HALF_RIGHT),
                    ReaderItem.PageItem(ch, pageIndex, spreadHalf = ZoomableImageView.HALF_LEFT)
                )
            }
        }
        return listOf(ReaderItem.PageItem(ch, pageIndex))
    }

    private fun rebuildAllStreamItemsFromLoaded() {
        streamItems.clear()
        if (loadedChapters.isEmpty()) return
        if (hasMultiChapters) {
            val firstCh = loadedChapters.first()
            val olderIdx = firstCh.chapterIdx + 1
            val hasOlder = olderIdx in chapterUrls.indices
            streamItems.add(
                ReaderItem.TransitionItem(
                    olderIdx = olderIdx,
                    newerIdx = firstCh.chapterIdx,
                    olderName = if (hasOlder) chapterNames.getOrElse(olderIdx) { "Ch. ${olderIdx + 1}" } else "",
                    newerName = firstCh.chapterName,
                    state = if (hasOlder) TransitionState.LOADING_PREV else TransitionState.START_OF_SERIES
                )
            )
        }
        loadedChapters.forEachIndexed { idx, ch ->
            for (i in 0 until ch.source.pageCount) {
                streamItems.addAll(buildPageItemsForPage(ch, i))
            }
            if (idx < loadedChapters.lastIndex) {
                val newer = loadedChapters[idx + 1]
                streamItems.add(
                    ReaderItem.TransitionItem(
                        olderIdx = ch.chapterIdx,
                        newerIdx = newer.chapterIdx,
                        olderName = ch.chapterName,
                        newerName = newer.chapterName,
                        state = TransitionState.READY
                    )
                )
            }
        }
        if (hasMultiChapters) {
            val lastCh = loadedChapters.last()
            val newerIdx = lastCh.chapterIdx - 1
            val hasNewer = newerIdx in chapterUrls.indices
            streamItems.add(
                ReaderItem.TransitionItem(
                    olderIdx = lastCh.chapterIdx,
                    newerIdx = newerIdx,
                    olderName = lastCh.chapterName,
                    newerName = if (hasNewer) chapterNames.getOrElse(newerIdx) { "Ch. ${newerIdx + 1}" } else "",
                    state = if (hasNewer) TransitionState.LOADING_NEXT else TransitionState.END_OF_SERIES
                )
            )
        }
    }

    private fun rebuildInitialItems(ch: LoadedChapter) {
        streamItems.clear()
        if (hasMultiChapters) {
            val olderIdx = ch.chapterIdx + 1
            val hasOlder = olderIdx in chapterUrls.indices
            streamItems.add(
                ReaderItem.TransitionItem(
                    olderIdx = olderIdx,
                    newerIdx = ch.chapterIdx,
                    olderName = if (hasOlder) chapterNames.getOrElse(olderIdx) { "Ch. ${olderIdx + 1}" } else "",
                    newerName = ch.chapterName,
                    state = if (hasOlder) TransitionState.LOADING_PREV else TransitionState.START_OF_SERIES
                )
            )
        }
        for (i in 0 until ch.source.pageCount) {
            streamItems.addAll(buildPageItemsForPage(ch, i))
        }
        if (hasMultiChapters) {
            val newerIdx = ch.chapterIdx - 1
            val hasNewer = newerIdx in chapterUrls.indices
            streamItems.add(
                ReaderItem.TransitionItem(
                    olderIdx = ch.chapterIdx,
                    newerIdx = newerIdx,
                    olderName = ch.chapterName,
                    newerName = if (hasNewer) chapterNames.getOrElse(newerIdx) { "Ch. ${newerIdx + 1}" } else "",
                    state = if (hasNewer) TransitionState.LOADING_NEXT else TransitionState.END_OF_SERIES
                )
            )
        }
    }

    private fun ensureAdjacentChaptersLoaded() {
        if (!hasMultiChapters) return
        val olderIdx = activeChapterIdx + 1
        val newerIdx = activeChapterIdx - 1
        if (olderIdx in chapterUrls.indices && loadedChapters.none { it.chapterIdx == olderIdx } && !chapterErrors.containsKey(olderIdx)) {
            if (loadedChapters.firstOrNull()?.chapterIdx == activeChapterIdx) {
                loadAdjacentChapter(olderIdx, isPrev = true)
            }
        }
        if (newerIdx in chapterUrls.indices && loadedChapters.none { it.chapterIdx == newerIdx } && !chapterErrors.containsKey(newerIdx)) {
            if (loadedChapters.lastOrNull()?.chapterIdx == activeChapterIdx) {
                loadAdjacentChapter(newerIdx, isPrev = false)
            }
        }
    }

    private fun loadAdjacentChapter(targetIdx: Int, isPrev: Boolean) {
        if (!hasMultiChapters || targetIdx !in chapterUrls.indices) return
        if (loadedChapters.any { it.chapterIdx == targetIdx }) return
        if (pendingPrependChapter?.chapterIdx == targetIdx) return
        if (!loadingChapterIndices.add(targetIdx)) return

        val gen = streamGeneration.get()
        val url = chapterUrls[targetIdx]
        val name = chapterNames.getOrElse(targetIdx) { "Ch. ${targetIdx + 1}" }
        val memo = chapterMemos.getOrNull(targetIdx)
        val targetWidth = resources.displayMetrics.widthPixels

        updateEdgeTransitionState(isPrev, if (isPrev) TransitionState.LOADING_PREV else TransitionState.LOADING_NEXT, null)

        chapterLoadExecutor.execute {
            val loadedRes = runCatching {
                openChapterSource(
                    chapterIdx = targetIdx,
                    isOnline = true,
                    mangaTitle = seriesTitle,
                    chapterUrl = url,
                    chapterLabel = name,
                    chapterMemo = memo,
                    uri = null,
                    isTree = false
                )
            }
            val loaded = loadedRes.getOrNull()
            runOnUiThread {
                loadingChapterIndices.remove(targetIdx)
                if (streamGeneration.get() != gen) {
                    loaded?.source?.close()
                    return@runOnUiThread
                }
                if (loaded == null || loaded.source.pageCount == 0) {
                    loaded?.source?.close()
                    val msg = loadedRes.exceptionOrNull()?.message ?: "Failed to load"
                    chapterErrors[targetIdx] = msg
                    updateEdgeTransitionState(
                        isPrev,
                        if (isPrev) TransitionState.ERROR_PREV else TransitionState.ERROR_NEXT,
                        msg
                    )
                    return@runOnUiThread
                }
                chapterErrors.remove(targetIdx)

                if (isPrev) {
                    if (loadedChapters.firstOrNull()?.chapterIdx != targetIdx - 1) {
                        loaded.source.close()
                        return@runOnUiThread
                    }
                    val lm = rvPages.layoutManager as? LinearLayoutManager
                    val firstVis = lm?.findFirstVisibleItemPosition() ?: 0
                    if (rvPages.scrollState == RecyclerView.SCROLL_STATE_IDLE || firstVis <= 1) {
                        commitPrependChapter(loaded)
                    } else {
                        pendingPrependChapter?.source?.close()
                        pendingPrependChapter = loaded
                    }
                } else {
                    if (loadedChapters.lastOrNull()?.chapterIdx != targetIdx + 1) {
                        loaded.source.close()
                        return@runOnUiThread
                    }
                    commitAppendChapter(loaded)
                }
            }
            if (loaded != null && loaded.source.pageCount > 0 && streamGeneration.get() == gen) {
                // Warm boundary page bytes on disk + exact heights in dimCache (0 MB bitmap RAM until nearby)
                prefetchExecutor.execute {
                    val count = loaded.source.pageCount
                    val boundaryIndices = if (isPrev) {
                        listOf(count - 1, count - 2).filter { it in 0 until count }
                    } else {
                        listOf(0, 1).filter { it in 0 until count }
                    }
                    for (p in boundaryIndices) {
                        if (streamGeneration.get() != gen) break
                        val online = loaded.source as? OnlineComicSource
                        if (online != null) {
                            online.prefetchAndMeasure(p, loaded.chapterKey)
                        } else if (!ReaderMemoryCache.hasDimensions(loaded.chapterKey, p)) {
                            PageDecoder.readBounds(loaded.source, p)?.let { (w, h) ->
                                ReaderMemoryCache.putDimensions(loaded.chapterKey, p, w, h)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun commitAppendChapter(loadedNext: LoadedChapter) {
        val adapter = streamAdapter ?: return
        if (streamItems.isEmpty()) return
        val oldLastIdx = streamItems.lastIndex
        val oldLastItem = streamItems[oldLastIdx] as? ReaderItem.TransitionItem ?: return
        streamItems[oldLastIdx] = oldLastItem.copy(state = TransitionState.READY, errorMessage = null)

        val additions = mutableListOf<ReaderItem>()
        for (i in 0 until loadedNext.source.pageCount) {
            additions.addAll(buildPageItemsForPage(loadedNext, i))
        }
        val nextNewerIdx = loadedNext.chapterIdx - 1
        val hasNewer = nextNewerIdx in chapterUrls.indices
        additions.add(
            ReaderItem.TransitionItem(
                olderIdx = loadedNext.chapterIdx,
                newerIdx = nextNewerIdx,
                olderName = loadedNext.chapterName,
                newerName = if (hasNewer) chapterNames.getOrElse(nextNewerIdx) { "Ch. ${nextNewerIdx + 1}" } else "",
                state = if (hasNewer) TransitionState.LOADING_NEXT else TransitionState.END_OF_SERIES
            )
        )
        loadedChapters.add(loadedNext)
        streamItems.addAll(additions)
        adapter.notifyItemChanged(oldLastIdx)
        adapter.notifyItemRangeInserted(oldLastIdx + 1, additions.size)
        adapter.prefetchAroundActive()
        Log.i("TinyMangaPerf", "ChapterStitched append: ${loadedNext.chapterName} (${loadedNext.source.pageCount} pages, offline=${loadedNext.isOffline})")
    }

    private fun commitPrependChapter(loadedPrev: LoadedChapter) {
        val adapter = streamAdapter ?: return
        val lm = rvPages.layoutManager as? LinearLayoutManager ?: return
        if (streamItems.isEmpty()) return
        val firstItem = streamItems[0] as? ReaderItem.TransitionItem ?: return

        // Find stable anchor child (prefer first visible PageItem)
        var anchorOldPos = RecyclerView.NO_POSITION
        var anchorTop = 0
        for (i in 0 until rvPages.childCount) {
            val child = rvPages.getChildAt(i) ?: continue
            val pos = rvPages.getChildAdapterPosition(child)
            if (pos != RecyclerView.NO_POSITION && streamItems.getOrNull(pos) is ReaderItem.PageItem) {
                anchorOldPos = pos
                anchorTop = child.top
                break
            }
        }
        if (anchorOldPos == RecyclerView.NO_POSITION) {
            val child0 = rvPages.getChildAt(0)
            anchorOldPos = child0?.let { rvPages.getChildAdapterPosition(it) } ?: 0
            anchorTop = child0?.top ?: 0
        }
        val wasWaitingAtTop = lm.findFirstVisibleItemPosition() == 0 && (rvPages.getChildAt(0)?.top ?: -999) >= -8

        val olderIdx = loadedPrev.chapterIdx + 1
        val hasOlder = olderIdx in chapterUrls.indices
        val prefix = mutableListOf<ReaderItem>()
        prefix.add(
            ReaderItem.TransitionItem(
                olderIdx = olderIdx,
                newerIdx = loadedPrev.chapterIdx,
                olderName = if (hasOlder) chapterNames.getOrElse(olderIdx) { "Ch. ${olderIdx + 1}" } else "",
                newerName = loadedPrev.chapterName,
                state = if (hasOlder) TransitionState.LOADING_PREV else TransitionState.START_OF_SERIES
            )
        )
        for (i in 0 until loadedPrev.source.pageCount) {
            prefix.addAll(buildPageItemsForPage(loadedPrev, i))
        }
        val insertCount = prefix.size
        streamItems[0] = firstItem.copy(state = TransitionState.READY, errorMessage = null)
        streamItems.addAll(0, prefix)
        loadedChapters.add(0, loadedPrev)
        if (initialRestoreAdapterPos != RecyclerView.NO_POSITION) {
            initialRestoreAdapterPos += insertCount
        }

        adapter.notifyItemRangeInserted(0, insertCount)
        adapter.notifyItemChanged(insertCount)

        if (currentMode == ProgressStore.MODE_VERTICAL && wasWaitingAtTop) {
            lm.scrollToPositionWithOffset(insertCount, (rvPages.height * 0.35f).toInt())
        } else {
            lm.scrollToPositionWithOffset(anchorOldPos + insertCount, anchorTop)
        }
        adapter.prefetchAroundActive()
        Log.i(
            "TinyMangaPerf",
            "ChapterStitched prepend: ${loadedPrev.chapterName} (${loadedPrev.source.pageCount} pages, offline=${loadedPrev.isOffline}, waitingAtTop=$wasWaitingAtTop, anchorShiftPx=0)"
        )
    }

    private fun trimDistantChaptersIfIdle() {
        if (loadedChapters.size <= 3) return
        val adapter = streamAdapter ?: return
        val lm = rvPages.layoutManager as? LinearLayoutManager ?: return
        val firstVis = lm.findFirstVisibleItemPosition()
        val lastVis = lm.findLastVisibleItemPosition()
        if (firstVis == RecyclerView.NO_POSITION || lastVis == RecyclerView.NO_POSITION) return

        // Trim distant older chapter at top (index 0)
        val firstCh = loadedChapters.firstOrNull()
        if (firstCh != null && abs(firstCh.chapterIdx - activeChapterIdx) > 1) {
            var removeCount = 1 // top transition
            while (removeCount < streamItems.size &&
                (streamItems[removeCount] as? ReaderItem.PageItem)?.chapter?.chapterIdx == firstCh.chapterIdx
            ) {
                removeCount++
            }
            if (firstVis >= removeCount) {
                val anchorChild = rvPages.getChildAt(0)
                val anchorPos = anchorChild?.let { rvPages.getChildAdapterPosition(it) } ?: firstVis
                val anchorTop = anchorChild?.top ?: 0

                loadedChapters.removeAt(0)
                repeat(removeCount) { streamItems.removeAt(0) }
                val newFirst = streamItems.firstOrNull() as? ReaderItem.TransitionItem
                if (newFirst != null) {
                    streamItems[0] = newFirst.copy(state = TransitionState.LOADING_PREV, errorMessage = null)
                }
                firstCh.source.close()
                flushAutoDeleteChapter(firstCh)
                adapter.notifyItemRangeRemoved(0, removeCount)
                adapter.notifyItemChanged(0)
                lm.scrollToPositionWithOffset((anchorPos - removeCount).coerceAtLeast(0), anchorTop)
                Log.i("TinyMangaPerf", "Trimmed distant top chapter: ${firstCh.chapterName}")
            }
        }

        // Trim distant newer chapter at bottom (lastIndex)
        val lastCh = loadedChapters.lastOrNull()
        if (lastCh != null && abs(lastCh.chapterIdx - activeChapterIdx) > 1) {
            var removeCount = 1 // bottom transition
            while (removeCount < streamItems.size &&
                (streamItems[streamItems.size - 1 - removeCount] as? ReaderItem.PageItem)?.chapter?.chapterIdx == lastCh.chapterIdx
            ) {
                removeCount++
            }
            val startIdx = streamItems.size - removeCount
            if (startIdx > 0 && lastVis < startIdx) {
                loadedChapters.removeAt(loadedChapters.lastIndex)
                repeat(removeCount) { streamItems.removeAt(streamItems.lastIndex) }
                val newLast = streamItems.lastOrNull() as? ReaderItem.TransitionItem
                if (newLast != null) {
                    streamItems[streamItems.lastIndex] = newLast.copy(state = TransitionState.LOADING_NEXT, errorMessage = null)
                }
                lastCh.source.close()
                flushAutoDeleteChapter(lastCh)
                adapter.notifyItemRangeRemoved(startIdx, removeCount)
                adapter.notifyItemChanged(streamItems.lastIndex)
                Log.i("TinyMangaPerf", "Trimmed distant bottom chapter: ${lastCh.chapterName}")
            }
        }
    }

    private fun updateEdgeTransitionState(isPrev: Boolean, state: TransitionState, errorMessage: String?) {
        val idx = if (isPrev) 0 else streamItems.lastIndex
        val item = streamItems.getOrNull(idx) as? ReaderItem.TransitionItem ?: return
        if (item.state == state && item.errorMessage == errorMessage) return
        streamItems[idx] = item.copy(state = state, errorMessage = errorMessage)
        streamAdapter?.notifyItemChanged(idx)
    }

    private fun jumpToChapter(targetIdx: Int) {
        if (!hasMultiChapters || targetIdx !in chapterUrls.indices) return
        val existingPos = adapterPosOf(targetIdx, 0)
        if (existingPos != RecyclerView.NO_POSITION) {
            val ch = loadedChapters.first { it.chapterIdx == targetIdx }
            activeChapterIdx = ch.chapterIdx
            activePageIndex = 0
            volatileActiveChapterIdx = activeChapterIdx
            volatileActivePageIndex = 0
            chapterName = ch.chapterName
            currentChapterUrl = ch.chapterUrl
            lastOpenChapterMemo = ch.chapterMemo
            tvReaderChapter.text = ch.chapterName
            updateChapterButtons()
            updateHud()
            showChapterNotice(ch.chapterName)
            (rvPages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(existingPos, 0)
            persistProgress()
            ensureAdjacentChaptersLoaded()
            return
        }
        val nextUrl = chapterUrls[targetIdx]
        val nextName = chapterNames.getOrElse(targetIdx) { "Ch. ${targetIdx + 1}" }
        val offlineUri = ChapterDownloader.getCachedChapterUri(seriesTitle, nextName)
        openInitialChapter(
            targetIdx = targetIdx,
            isOnline = offlineUri == null,
            mangaTitle = seriesTitle,
            chapterUrl = nextUrl,
            chapterLabel = nextName,
            chapterMemo = chapterMemos.getOrNull(targetIdx),
            uri = offlineUri,
            isTree = false
        )
    }

    private fun findFocalPageItem(rv: RecyclerView, lm: LinearLayoutManager): ReaderItem.PageItem? {
        if (currentMode == ProgressStore.MODE_VERTICAL) {
            if (!rv.canScrollVertically(1)) {
                for (i in rv.childCount - 1 downTo 0) {
                    val child = rv.getChildAt(i) ?: continue
                    val pos = rv.getChildAdapterPosition(child)
                    val item = streamItems.getOrNull(pos) as? ReaderItem.PageItem
                    if (item != null) return item
                }
            }
            val midY = rv.height / 2
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i) ?: continue
                if (child.top <= midY && child.bottom >= midY) {
                    val pos = rv.getChildAdapterPosition(child)
                    val item = streamItems.getOrNull(pos) as? ReaderItem.PageItem
                    if (item != null) return item
                }
            }
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i) ?: continue
                val pos = rv.getChildAdapterPosition(child)
                val item = streamItems.getOrNull(pos) as? ReaderItem.PageItem
                if (item != null) return item
            }
            return null
        }
        val first = lm.findFirstVisibleItemPosition()
        return streamItems.getOrNull(first) as? ReaderItem.PageItem
    }

    private fun adapterPosOf(chapterIdx: Int, pageIndex: Int): Int {
        for (i in streamItems.indices) {
            val item = streamItems[i]
            if (item is ReaderItem.PageItem && item.chapter.chapterIdx == chapterIdx && item.pageIndex == pageIndex) {
                return i
            }
        }
        return RecyclerView.NO_POSITION
    }

    private fun getActiveLoadedChapter(): LoadedChapter? =
        loadedChapters.firstOrNull { it.chapterIdx == activeChapterIdx } ?: loadedChapters.firstOrNull()

    private fun clearStreamSources() {
        loadedChapters.forEach { it.source.close() }
        loadedChapters.clear()
        pendingPrependChapter?.source?.close()
        pendingPrependChapter = null
    }

    private fun flushAutoDeleteChapter(ch: LoadedChapter) {
        val match = pendingAutoDelete.firstOrNull { it.first == ch.chapterName } ?: return
        pendingAutoDelete.remove(match)
        ChapterDownloader.deleteAsync(applicationContext, seriesTitle, match.first, knownOffline = match.second)
    }

    private fun flushAllPendingAutoDeletes(excludeChapterName: String? = null) {
        if (pendingAutoDelete.isEmpty() || seriesTitle.isBlank()) return
        val targets = pendingAutoDelete.filter { excludeChapterName == null || it.first != excludeChapterName }
        if (targets.isEmpty()) return
        pendingAutoDelete.removeAll(targets.toSet())
        val appCtx = applicationContext
        val title = seriesTitle
        for ((chName, isOff) in targets) {
            ChapterDownloader.deleteAsync(appCtx, title, chName, knownOffline = isOff)
        }
    }

    private fun backToDetail() {
        if (fromDetail) {
            finish()
            return
        }
        if (onlineSourceId != -1L && mangaUrl.isNotBlank()) {
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, onlineSourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, onlineSourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, mangaUrl)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, seriesTitle)
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, mangaThumb ?: "")
            })
        }
        finish()
    }

    private fun setupStripZoomDetectors() {
        stripScaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isStripPinching = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (currentMode != ProgressStore.MODE_VERTICAL) return false
                    val newScale = (stripScale * detector.scaleFactor).coerceIn(1f, 3.5f)
                    val ratio = newScale / stripScale
                    if (ratio != 1f) {
                        val fx = detector.focusX
                        val fy = detector.focusY
                        stripTx = fx - (fx - stripTx) * ratio
                        stripTy = fy - (fy - stripTy) * ratio
                        stripScale = newScale
                        applyStripTransform()
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isStripPinching = false
                    if (stripScale <= 1.02f) resetStripZoom()
                }
            }
        )

        stripGestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = false

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (currentMode != ProgressStore.MODE_VERTICAL) return false
                    if (stripScale > 1.05f) {
                        resetStripZoom()
                    } else {
                        val target = 2.0f
                        val ratio = target / stripScale
                        stripTx = e.x - (e.x - stripTx) * ratio
                        stripTy = e.y - (e.y - stripTy) * ratio
                        stripScale = target
                        applyStripTransform()
                    }
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (currentMode != ProgressStore.MODE_VERTICAL || stripScale <= 1.01f) return false
                    stripTx -= distanceX
                    applyStripTransform()
                    return false
                }
            }
        )
    }

    private fun isStripZoomed(): Boolean = stripScale > 1.01f

    private fun applyStripTransform() {
        val w = readerViewport.width.toFloat().takeIf { it > 0f } ?: rvPages.width.toFloat()
        val h = readerViewport.height.toFloat().takeIf { it > 0f } ?: rvPages.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val minTx = -(w * (stripScale - 1f)).coerceAtLeast(0f)
        val minTy = -(h * (stripScale - 1f)).coerceAtLeast(0f)
        stripTx = stripTx.coerceIn(minTx, 0f)
        stripTy = stripTy.coerceIn(minTy, 0f)
        rvPages.scaleX = stripScale
        rvPages.scaleY = stripScale
        rvPages.translationX = stripTx
        rvPages.translationY = stripTy
    }

    private fun resetStripZoom() {
        stripScale = 1f
        stripTx = 0f
        stripTy = 0f
        isStripPinching = false
        if (::rvPages.isInitialized) {
            rvPages.scaleX = 1f
            rvPages.scaleY = 1f
            rvPages.translationX = 0f
            rvPages.translationY = 0f
        }
    }

    private fun setReadingMode(mode: String) {
        autoFormatResolved = true
        if (currentMode == mode) return
        val keepCh = activeChapterIdx
        val keepPage = activePageIndex
        currentMode = mode
        rebuildAllStreamItemsFromLoaded()
        streamAdapter?.notifyDataSetChanged()
        val targetPos = adapterPosOf(keepCh, keepPage)
        applyLayoutMode(scrollToPos = targetPos, offset = 0)
        updateHud()
        persistProgress()
    }

    private fun checkAndMarkChapterCompleted(ch: LoadedChapter, pageIdx: Int) {
        if (ch.chapterUrl.isBlank() || ch.chapterUrl in markedReadUrls) return
        val total = ch.source.pageCount
        if (total <= 0) return
        val finished = if (currentMode == ProgressStore.MODE_VERTICAL) {
            total == 1 || pageIdx >= total - 1
        } else {
            pageIdx >= total - 1
        }
        if (finished) {
            markChapterReadOnce(ch)
        }
    }

    private fun markChapterReadOnce(ch: LoadedChapter) {
        if (ch.chapterUrl.isBlank() || !markedReadUrls.add(ch.chapterUrl)) return
        LibraryStore.markChapterRead(
            context = this,
            seriesId = seriesId,
            chapterUrl = ch.chapterUrl,
            read = true,
            chapterName = ch.chapterName,
            hiddenOverride = openedInHomeworkMode
        )
        if (seriesTitle.isNotBlank() && ChapterDownloader.isAutoDeleteAfterRead(this)) {
            pendingAutoDelete.add(ch.chapterName to ch.isOffline)
        }
        Log.i("TinyMangaPerf", "Marked chapter read: ${ch.chapterName}")
    }

    private fun updateChapterButtons() {
        val hasList = chapterUrls.size > 1 && activeChapterIdx in chapterUrls.indices
        val hasPrev = hasList && activeChapterIdx < chapterUrls.lastIndex
        val hasNext = hasList && activeChapterIdx > 0
        btnPrevChapter.visibility = if (hasList) View.VISIBLE else View.GONE
        btnPrevChapter.isEnabled = hasPrev
        btnPrevChapter.alpha = if (hasPrev) 1.0f else 0.28f
        btnNextChapter.visibility = if (hasList) View.VISIBLE else View.GONE
        btnNextChapter.isEnabled = hasNext
        btnNextChapter.alpha = if (hasNext) 1.0f else 0.28f
    }

    private fun restoreChapterListAsync(sourceId: Long, mangaUrl: String) {
        if (sourceId == -1L || mangaUrl.isBlank()) return
        chapterLoadExecutor.execute {
            val refs = runCatching {
                ChapterCache.load(applicationContext, sourceId, mangaUrl)?.chapters?.map {
                    ChapterSessionStore.ChapterRef(it.url, it.name, it.memo?.toString())
                }.orEmpty()
            }.getOrDefault(emptyList())
            if (refs.isEmpty()) return@execute
            runOnUiThread {
                if (isFinishing || isDestroyed || onlineSourceId != sourceId || this.mangaUrl != mangaUrl) return@runOnUiThread
                chapterUrls = refs.map { it.url }
                chapterNames = refs.map { it.name }
                chapterMemos = refs.map { it.memo.orEmpty() }
                if (loadedChapters.isNotEmpty()) {
                    val anchorChapter = activeChapterIdx
                    val anchorPage = activePageIndex
                    rebuildAllStreamItemsFromLoaded()
                    streamAdapter?.notifyDataSetChanged()
                    val pos = adapterPosOf(anchorChapter, anchorPage)
                    initialRestoreAdapterPos = pos
                    applyLayoutMode(scrollToPos = pos, offset = currentScrollOffset)
                }
                updateChapterButtons()
                ensureAdjacentChaptersLoaded()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        persistProgress()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        // Save the visible page and its offset before the adapter is rebuilt for the new size.
        persistProgress()
        val anchorChapterIdx = activeChapterIdx
        val anchorPageIndex = activePageIndex
        val anchorOffset = currentScrollOffset
        super.onConfigurationChanged(newConfig)
        // Recompute targetWidth on rotation so tiles render crisp at the new width.
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val scaledOffset = if (currentMode == ProgressStore.MODE_VERTICAL && lastReaderWidthPx > 0) {
            (anchorOffset.toLong() * screenWidth / lastReaderWidthPx).toInt()
        } else {
            0
        }
        lastReaderWidthPx = screenWidth
        if (streamAdapter != null && loadedChapters.isNotEmpty()) {
            rebuildAllStreamItemsFromLoaded()
            val newAdapter = ReaderStreamAdapter(
                targetWidth = screenWidth,
                minPlaceholderHeight = (screenHeight / 2).coerceAtLeast(360),
                generation = streamGeneration.get()
            )
            rvPages.adapter = newAdapter
            streamAdapter = newAdapter
            val targetPos = adapterPosOf(anchorChapterIdx, anchorPageIndex)
            initialRestoreAdapterPos = targetPos
            currentScrollOffset = scaledOffset
            pendingRestoreOffset = currentMode == ProgressStore.MODE_VERTICAL && scaledOffset != 0
            applyLayoutMode(scrollToPos = targetPos, offset = currentScrollOffset)
        }
        // Re-apply insets for the new orientation.
        ViewCompat.requestApplyInsets(readerViewport)
        rvPages.post {
            if (!isFinishing && !isDestroyed && streamAdapter != null) {
                persistProgress()
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) LastScreenStore.clearReader(this)
        super.onDestroy()
        hideChapterNoticeRunnable?.let { uiHandler.removeCallbacks(it) }
        streamGeneration.incrementAndGet()
        inFlightDecodes.clear()
        inFlightPrefetches.clear()
        decodeExecutor.shutdownNow()
        chapterLoadExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
        val chaptersToClose = loadedChapters.toList()
        loadedChapters.clear()
        streamItems.clear()
        val decExec = decodeExecutor
        val chExec = chapterLoadExecutor
        val preExec = prefetchExecutor
        // Wait for in-flight decodes to finish before closing archives off the main thread so
        // closing the reader never stalls UI reopen/return transitions.
        Thread({
            try {
                decExec.awaitTermination(500, TimeUnit.MILLISECONDS)
                chExec.awaitTermination(500, TimeUnit.MILLISECONDS)
                preExec.awaitTermination(500, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            for (ch in chaptersToClose) {
                runCatching { ch.source.close() }
            }
        }, "tm-reader-close").apply {
            isDaemon = true
            start()
        }
        flushAllPendingAutoDeletes()
    }

    private fun applyLayoutMode(scrollToPos: Int = RecyclerView.NO_POSITION, offset: Int = 0) {
        snapHelper?.attachToRecyclerView(null)
        snapHelper = null
        resetStripZoom()

        val lm = when (currentMode) {
            ProgressStore.MODE_RTL, ProgressStore.MODE_LTR -> {
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, true).also {
                    it.isItemPrefetchEnabled = true
                    it.initialPrefetchItemCount = 4
                    snapHelper = PagerSnapHelper().also { s -> s.attachToRecyclerView(rvPages) }
                }
            }
            else -> {
                LinearLayoutManager(this, LinearLayoutManager.VERTICAL, false).also {
                    it.isItemPrefetchEnabled = true
                    it.initialPrefetchItemCount = 4
                }
            }
        }
        rvPages.layoutManager = lm
        streamAdapter?.setVertical(currentMode == ProgressStore.MODE_VERTICAL)
        if (scrollToPos != RecyclerView.NO_POSITION) {
            val targetPage = streamItems.getOrNull(scrollToPos) as? ReaderItem.PageItem
            val deferVerticalOffset = currentMode == ProgressStore.MODE_VERTICAL &&
                pendingRestoreOffset && targetPage?.tileIndex == -1
            if (deferVerticalOffset) {
                // Placeholder pages have an estimated height. Decode first so a large saved
                // offset cannot make LinearLayoutManager jump several pages past the anchor.
                lm.scrollToPositionWithOffset(scrollToPos, 0)
            } else {
                lm.scrollToPositionWithOffset(
                    scrollToPos,
                    if (currentMode == ProgressStore.MODE_VERTICAL) offset else 0
                )
                if (currentMode == ProgressStore.MODE_VERTICAL && pendingRestoreOffset) {
                    pendingRestoreOffset = false
                }
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (!readerSettings.volumePaging) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_UP) {
                volumeKeyDownConsumed = false
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN) {
                // Debounce held keys & Bluetooth clicker repeat bursts: one page per press.
                if (event.repeatCount > 0 || volumeKeyDownConsumed) return true
                volumeKeyDownConsumed = true
                val forward = if (readerSettings.invertVolumeKeys) {
                    code == KeyEvent.KEYCODE_VOLUME_UP
                } else {
                    code == KeyEvent.KEYCODE_VOLUME_DOWN
                }
                if (currentMode == ProgressStore.MODE_VERTICAL) {
                    val stepPx = (rvPages.height * 0.75f).toInt().coerceAtLeast(300)
                    rvPages.smoothScrollBy(0, if (forward) stepPx else -stepPx)
                } else {
                    stepPage(if (forward) 1 else -1)
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun dispatchReaderSingleTap(e: MotionEvent): Boolean {
        val child = rvPages.findChildViewUnder(e.x, e.y)
        if (child is ZoomableImageView && child.loadFailed) {
            val pos = rvPages.getChildAdapterPosition(child)
            val item = streamItems.getOrNull(pos) as? ReaderItem.PageItem
            if (item != null && pos != RecyclerView.NO_POSITION) {
                retryFailedPage(item, pos)
                return true
            }
        }
        val retryBtn = child?.findViewById<View>(R.id.btnTransitionRetry)
        if (retryBtn != null && retryBtn.visibility == View.VISIBLE) {
            val hitRect = Rect()
            retryBtn.getGlobalVisibleRect(hitRect)
            if (hitRect.contains(e.rawX.toInt(), e.rawY.toInt())) {
                return false
            }
        }
        return dispatchReaderTapCoords(e.x, e.y)
    }

    private fun dispatchReaderTapCoords(x: Float, y: Float): Boolean {
        val w = rvPages.width
        val h = rvPages.height
        if (w <= 0 || h <= 0) return false
        val rx = x / w.toFloat()
        val ry = y / h.toFloat()
        val zone = if (currentMode == ProgressStore.MODE_VERTICAL) {
            when {
                rx < 0.28f -> -1
                rx > 0.72f -> 1
                else -> 0
            }
        } else {
            resolvePagedTapZone(rx, ry)
        }
        handleTapZone(zone)
        return true
    }

    /**
     * Resolves paged tap zones into semantic action: -1 = PREV, 0 = MENU, 1 = NEXT, Int.MIN_VALUE = IGNORE.
     * Supports L-shaped (one-handed right-thumb), Default RTL, Edge, R&L, Disabled + Horizontal Invert.
     */
    private fun resolvePagedTapZone(rx: Float, ry: Float): Int {
        val layout = readerSettings.tapZoneLayout
        if (layout == ReaderSettings.TAP_DISABLED) {
            return if (rx in 0.28f..0.72f && ry in 0.25f..0.75f) 0 else Int.MIN_VALUE
        }
        val x = if (readerSettings.invertTapHorizontal) 1f - rx else rx
        return when (layout) {
            ReaderSettings.TAP_L_SHAPED -> when {
                ry in 0.30f..0.68f && x in 0.30f..0.70f -> 0
                ry >= 0.68f || x >= 0.70f -> 1 // Bottom + right column = NEXT (thumb reachable)
                else -> -1 // Top + left = PREV
            }
            ReaderSettings.TAP_EDGE -> when {
                x < 0.20f -> 1
                x > 0.80f -> -1
                else -> 0
            }
            ReaderSettings.TAP_RIGHT_LEFT -> when {
                x < 0.40f -> 1
                x > 0.60f -> -1
                else -> 0
            }
            else -> when {
                // Default RTL: left advances, right goes back
                x < 0.28f -> 1
                x > 0.72f -> -1
                else -> 0
            }
        }
    }

    private fun focusedPagedView(): ZoomableImageView? {
        if (currentMode == ProgressStore.MODE_VERTICAL) return null
        val lm = rvPages.layoutManager as? LinearLayoutManager ?: return null
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return null
        return lm.findViewByPosition(first) as? ZoomableImageView
    }

    private fun isAnyPageZoomed(): Boolean {
        if (isStripZoomed()) return true
        if (currentMode != ProgressStore.MODE_VERTICAL && readerSettings.steppingMode != ReaderSettings.STEP_OFF) {
            return false // Allow tap zones to drive overlap stepping cleanly.
        }
        for (i in 0 until rvPages.childCount) {
            val child = rvPages.getChildAt(i) as? ZoomableImageView ?: continue
            if (child.isZoomed && !child.isAutoSpreadPan) return true
        }
        return false
    }

    private fun handleTapZone(zone: Int) {
        if (zone == Int.MIN_VALUE) return
        if (zone == 0) {
            toggleHud()
            return
        }
        if (isAnyPageZoomed()) return
        if (currentMode == ProgressStore.MODE_VERTICAL) {
            val stepPx = (rvPages.height * 0.75f).toInt().coerceAtLeast(300)
            rvPages.smoothScrollBy(0, if (zone < 0) -stepPx else stepPx)
            return
        }
        stepPage(zone)
    }

    private fun stepPage(delta: Int) {
        // Deterministic 2-Half / 2x2 RTL overlap stepping consumes taps within the page first.
        if (currentMode != ProgressStore.MODE_VERTICAL && readerSettings.steppingMode != ReaderSettings.STEP_OFF) {
            val view = focusedPagedView()
            if (view != null && view.stepWithinPage(delta)) return
        }
        // Uncut Fit-Height wide spreads pan RTL via tap/volume keys before turning the page.
        if (currentMode != ProgressStore.MODE_VERTICAL) {
            val view = focusedPagedView()
            if (view != null && view.panAutoSpreadStep(delta)) return
        }
        val lm = rvPages.layoutManager as? LinearLayoutManager ?: return
        val cur = lm.findFirstVisibleItemPosition().takeIf { it != RecyclerView.NO_POSITION } ?: return
        val target = cur + delta
        if (target in streamItems.indices) {
            rvPages.scrollToPosition(target)
            rvPages.post {
                if (!isFinishing && !isDestroyed) persistProgress()
            }
        } else {
            toggleHud()
        }
    }

    private fun toggleTemporaryRotate() {
        tempLandscapeActive = !tempLandscapeActive
        requestedOrientation = if (tempLandscapeActive) {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        btnRotateSpread.text = if (tempLandscapeActive) "PORTRAIT ↺" else "ROTATE ↻"
    }

    private fun applyReaderVisualEffects() {
        val bg = readerSettings.backdropColor
        readerViewport.setBackgroundColor(bg)
        rvPages.setBackgroundColor(bg)
        currentColorFilter = ImageEffects.buildColorFilter(
            crispInk = readerSettings.crispInk,
            warmPaper = readerSettings.warmPaper,
            invertColors = readerSettings.invertColors
        )
        // AGSL RenderEffect CAS sharpening (API 33+): always recreate & reattach on change.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            rvPages.setRenderEffect(ImageEffects.createCasRenderEffect(readerSettings.casSharpenPercent))
        }
        for (i in 0 until rvPages.childCount) {
            val iv = rvPages.getChildAt(i) as? ZoomableImageView ?: continue
            iv.setColorFilter(currentColorFilter)
            iv.doubleTapZoomEnabled = readerSettings.doubleTapZoom
            iv.zoomOriginTopRight = currentMode != ProgressStore.MODE_VERTICAL
            iv.fitHeightWideSpreads = currentMode != ProgressStore.MODE_VERTICAL &&
                readerSettings.spreadMode == ReaderSettings.SPREAD_FIT_HEIGHT_PAN
            iv.setSteppingMode(readerSettings.steppingMode)
        }
    }

    private fun showMangaOptionsSheet() {
        val d = resources.displayMetrics.density
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (6 * d).toInt(), (14 * d).toInt(), (16 * d).toInt())
        }
        val title = TextView(this).apply {
            text = "MANGA READING OPTIONS"
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.12f
            setTextColor(0xFF71717A.toInt())
            setPadding(0, (4 * d).toInt(), 0, (10 * d).toInt())
        }
        content.addView(title)

        fun addSectionHeader(label: String, topMarginDp: Int = 6) {
            content.addView(TextView(this).apply {
                text = label.uppercase()
                textSize = 9.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                letterSpacing = 0.12f
                setTextColor(0xFFA1A1AA.toInt())
                setPadding(0, (topMarginDp * d).toInt(), 0, (6 * d).toInt())
            })
        }

        fun update(transform: (ReaderSettings.Snapshot) -> ReaderSettings.Snapshot, rebuildStream: Boolean = false) {
            readerSettings = transform(readerSettings)
            ReaderSettings.save(this, readerSettings, seriesId)
            applyReaderVisualEffects()
            if (rebuildStream && loadedChapters.isNotEmpty()) {
                val keepCh = activeChapterIdx
                val keepPage = activePageIndex
                rebuildAllStreamItemsFromLoaded()
                streamAdapter?.notifyDataSetChanged()
                val pos = adapterPosOf(keepCh, keepPage)
                if (pos != RecyclerView.NO_POSITION) {
                    (rvPages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(pos, 0)
                }
            }
            updateHud()
        }

        fun addToggle(labelFn: () -> String, hint: String, onTap: () -> Unit) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_btn)
                setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * d).toInt() }
            }
            val tvTitle = TextView(this).apply {
                text = labelFn()
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFFFAFAFA.toInt())
            }
            val tvHint = TextView(this).apply {
                text = hint
                textSize = 9.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFF71717A.toInt())
                setPadding(0, (2 * d).toInt(), 0, 0)
            }
            row.addView(tvTitle)
            row.addView(tvHint)
            row.setOnClickListener {
                onTap()
                tvTitle.text = labelFn()
            }
            content.addView(row)
        }

        addSectionHeader("THIS MANGA · $seriesTitle", topMarginDp = 2)
        addToggle(
            { "Border Auto-Crop (Paged): ${if (readerSettings.autoCropBorders) "ON" else "OFF"}" },
            "Trims blank margins so text looks bigger"
        ) {
            update({ it.copy(autoCropBorders = !it.autoCropBorders) }, rebuildStream = true)
        }
        addToggle(
            { "Wide Spreads: ${ReaderSettings.spreadLabel(readerSettings.spreadMode)}" },
            "Fit-Height Pan keeps art uncut; swipe or tap R->L"
        ) {
            update({ it.copy(spreadMode = ReaderSettings.nextSpreadMode(it.spreadMode)) }, rebuildStream = true)
        }
        addToggle(
            { "Overlap Stepping: ${ReaderSettings.steppingLabel(readerSettings.steppingMode)}" },
            "2-Half & 2x2 adapt to portrait and landscape"
        ) {
            update({ it.copy(steppingMode = ReaderSettings.nextStepping(it.steppingMode)) })
        }
        addToggle(
            { "Crisp Ink Contrast: ${if (readerSettings.crispInk) "ON" else "OFF"}" },
            "Only for faded scans (crushes clean gray tones)"
        ) {
            update({ it.copy(crispInk = !it.crispInk) })
        }

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val casLabel = TextView(this).apply {
                text = "CAS Sharpen (AGSL): ${readerSettings.casSharpenPercent}%"
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFFA1A1AA.toInt())
                setPadding(0, (4 * d).toInt(), 0, (1 * d).toInt())
            }
            val casHint = TextView(this).apply {
                text = "Sharpens soft text without halos (25-45% best)"
                textSize = 9.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFF71717A.toInt())
                setPadding(0, 0, 0, (4 * d).toInt())
            }
            val casSeek = android.widget.SeekBar(this).apply {
                max = 100
                progress = readerSettings.casSharpenPercent
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                        casLabel.text = "CAS Sharpen (AGSL): $p%"
                        if (fromUser) {
                            update({ it.copy(casSharpenPercent = p) })
                        }
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
                })
            }
            content.addView(casLabel)
            content.addView(casHint)
            content.addView(casSeek)
        }

        addSectionHeader("GLOBAL · ALL TITLES", topMarginDp = 12)
        addToggle(
            { "Auto-Detect Manga (Paged): ${if (readerSettings.autoDetectManga) "ON" else "OFF"}" },
            "Opens new B&W manga in Paged RTL, webtoons Vertical"
        ) {
            update({ it.copy(autoDetectManga = !it.autoDetectManga) })
        }
        addToggle(
            { "Tap Zones: ${ReaderSettings.tapZoneLabel(readerSettings.tapZoneLayout)}" },
            "L-Shaped: bottom + right = Next (one-hand)"
        ) {
            update({ it.copy(tapZoneLayout = ReaderSettings.nextTapZone(it.tapZoneLayout)) })
        }
        addToggle(
            { "Invert Tap Horizontal: ${if (readerSettings.invertTapHorizontal) "ON" else "OFF"}" },
            "Flips left/right tap zones for left hand"
        ) {
            update({ it.copy(invertTapHorizontal = !it.invertTapHorizontal) })
        }
        addToggle(
            { "Double-Tap Zoom: ${if (readerSettings.doubleTapZoom) "ON" else "OFF (Instant Tap)"}" },
            "Off = zero 300ms tap-turn delay"
        ) {
            update({ it.copy(doubleTapZoom = !it.doubleTapZoom) })
        }
        addToggle(
            { "Volume-Key Paging: ${if (readerSettings.volumePaging) "ON" else "OFF"}" },
            "Vol buttons & BT clickers turn 1 page/press"
        ) {
            update({ it.copy(volumePaging = !it.volumePaging) })
        }
        addToggle(
            { "Invert Volume Keys: ${if (readerSettings.invertVolumeKeys) "ON" else "OFF"}" },
            "Swaps Vol Up / Vol Down page direction"
        ) {
            update({ it.copy(invertVolumeKeys = !it.invertVolumeKeys) })
        }
        addToggle(
            { "Warm Paper Tint: ${if (readerSettings.warmPaper) "ON" else "OFF"}" },
            "Soft sepia filter for 3 AM reading"
        ) {
            update({ it.copy(warmPaper = !it.warmPaper) })
        }
        addToggle(
            { "Invert Colors: ${if (readerSettings.invertColors) "ON" else "OFF"}" },
            "Turns white pages black (inverts art too)"
        ) {
            update({ it.copy(invertColors = !it.invertColors) })
        }
        addToggle(
            { "Backdrop: ${if (readerSettings.backdropMode == ReaderSettings.BACKDROP_DARK_GRAY) "#121212 (Anti-Smear)" else "#000000 (Pure Black)"}" },
            "#121212 cuts OLED purple smearing on scroll"
        ) {
            update({
                it.copy(
                    backdropMode = if (it.backdropMode == ReaderSettings.BACKDROP_DARK_GRAY)
                        ReaderSettings.BACKDROP_BLACK else ReaderSettings.BACKDROP_DARK_GRAY
                )
            })
        }

        val maxH = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val scroll = UiSheet.MaxHeightScrollView(this, maxH).apply {
            addView(content)
        }
        UiSheet.createBottomSheet(this, scroll).show()
    }

    private fun toggleHud() {
        val show = hudOverlay.visibility != View.VISIBLE
        hudOverlay.animate().cancel()
        if (show) {
            hudOverlay.alpha = 0f
            hudOverlay.visibility = View.VISIBLE
            hudOverlay.animate().alpha(1f).setDuration(140L).start()
        } else {
            applyImmersiveMode(hideBars = true)
            hudOverlay.animate().alpha(0f).setDuration(140L).withEndAction {
                hudOverlay.visibility = View.GONE
                hudOverlay.alpha = 1f
                updateHud()
            }.start()
        }
        updateHud()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode(hideBars = hudOverlay.visibility != View.VISIBLE)
        }
    }

    private fun openCurrentChapterInWebView() {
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

    private fun retryFailedPage(item: ReaderItem.PageItem, adapterPos: Int) {
        val targetWidth = resources.displayMetrics.widthPixels
        val key = ReaderMemoryCache.pageKey(item.chapter.chapterKey, item.pageIndex, targetWidth)
        inFlightDecodes.remove(key)
        prefetchExecutor.execute {
            (item.chapter.source as? OnlineComicSource)?.prepareRetry(item.pageIndex)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    streamAdapter?.notifyItemChanged(adapterPos)
                }
            }
        }
    }

    private fun applyImmersiveMode(hideBars: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hideBars) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun applyNightDim(percent: Int, persist: Boolean) {
        val clamped = percent.coerceIn(0, 70)
        nightDimPercent = clamped
        if (clamped > 0) lastNonZeroDim = clamped
        nightDimOverlay.visibility = if (clamped > 0) View.VISIBLE else View.GONE
        nightDimOverlay.alpha = clamped / 100f
        if (seekNightDim.progress != clamped) seekNightDim.progress = clamped
        tvDimValue.text = "$clamped%"
        tvDimLabel.setTextColor(if (clamped > 0) 0xFFFAFAFA.toInt() else 0xFFA1A1AA.toInt())
        if (persist) {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putInt(KEY_NIGHT_DIM, clamped)
                .apply()
        }
    }

    private fun showChapterNotice(chapterLabel: String) {
        val clean = chapterLabel.trim().replace(TRAILING_ZERO_REGEX, "$1")
        if (clean.isEmpty()) return
        hideChapterNoticeRunnable?.let { uiHandler.removeCallbacks(it) }
        tvChapterNotice.animate().cancel()
        tvChapterNotice.text = clean
        tvChapterNotice.alpha = 0f
        tvChapterNotice.visibility = View.VISIBLE
        tvChapterNotice.animate().alpha(1f).setDuration(140L).start()
        val r = Runnable {
            tvChapterNotice.animate().alpha(0f).setDuration(220L).withEndAction {
                tvChapterNotice.visibility = View.GONE
            }.start()
        }
        hideChapterNoticeRunnable = r
        uiHandler.postDelayed(r, 2000L)
    }

    private fun updateHud() {
        val total = getActiveLoadedChapter()?.source?.pageCount ?: 0
        tvRailCurrent.text = if (total > 0) "${activePageIndex + 1}" else "0"
        tvRailTotal.text = "$total"
        verticalScrubber.max = (total - 1).coerceAtLeast(0)
        verticalScrubber.progress = activePageIndex.coerceIn(0, verticalScrubber.max)
        val isVert = currentMode == ProgressStore.MODE_VERTICAL
        val hudHidden = hudOverlay.visibility != View.VISIBLE
        pagedThumbDock.visibility = if (!isVert && hudHidden) View.VISIBLE else View.GONE
        val activeCh = getActiveLoadedChapter()
        val showRotate = !isVert && hudHidden && activeCh != null && isWidePage(activeCh, activePageIndex)
        btnRotateSpread.visibility = if (showRotate) View.VISIBLE else View.GONE
        btnRotateSpread.text = if (tempLandscapeActive) "PORTRAIT ↺" else "ROTATE ↻"
        btnModeVertical.setBackgroundResource(if (isVert) R.drawable.bg_btn_primary else R.drawable.bg_btn)
        btnModeVertical.setTextColor(if (isVert) 0xFF000000.toInt() else 0xFF71717A.toInt())
        btnModeVertical.setTypeface(null, if (isVert) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        btnModePaged.setBackgroundResource(if (!isVert) R.drawable.bg_btn_primary else R.drawable.bg_btn)
        btnModePaged.setTextColor(if (!isVert) 0xFF000000.toInt() else 0xFF71717A.toInt())
        btnModePaged.setTypeface(null, if (!isVert) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun persistProgress() {
        val activeCh = getActiveLoadedChapter() ?: return
        if (activeCh.source.pageCount == 0) return
        var savedCh = activeCh
        var savedPage = activePageIndex.coerceIn(0, activeCh.source.pageCount - 1)
        val lm = rvPages.layoutManager as? LinearLayoutManager
        val targetWidth = resources.displayMetrics.widthPixels
        var scrollOffset = currentScrollOffset
        if (currentMode == ProgressStore.MODE_VERTICAL && pendingRestoreOffset) {
            // Keep the pending anchor/offset until the deferred decode restores it.
            scrollOffset = currentScrollOffset
        } else if (currentMode == ProgressStore.MODE_VERTICAL && lm != null) {
            var anchor: ReaderItem.PageItem? = null
            var anchorPos = RecyclerView.NO_POSITION
            var anchorTop = Int.MAX_VALUE
            for (i in 0 until rvPages.childCount) {
                val child = rvPages.getChildAt(i) ?: continue
                if (child.bottom <= rvPages.paddingTop) continue
                val pos = rvPages.getChildAdapterPosition(child)
                val item = streamItems.getOrNull(pos) as? ReaderItem.PageItem ?: continue
                if (child.top < anchorTop) {
                    anchor = item
                    anchorPos = pos
                    anchorTop = child.top
                }
            }
            val visibleAnchor = anchor
            if (visibleAnchor != null) {
                savedCh = visibleAnchor.chapter
                savedPage = visibleAnchor.pageIndex.coerceIn(0, visibleAnchor.chapter.source.pageCount - 1)
                val firstPos = adapterPosOf(savedCh.chapterIdx, savedPage)
                var previousTileHeight = 0
                if (firstPos != RecyclerView.NO_POSITION && visibleAnchor.tileIndex > 0) {
                    for (p in firstPos until anchorPos) {
                        val previousTile = streamItems.getOrNull(p) as? ReaderItem.PageItem ?: continue
                        if (previousTile.tileSrcWidth > 0) {
                            previousTileHeight += ((previousTile.tileSrcHeight.toLong() * targetWidth) / previousTile.tileSrcWidth)
                                .toInt().coerceAtLeast(1)
                        }
                    }
                }
                scrollOffset = anchorTop - previousTileHeight
            }
        } else {
            scrollOffset = 0
        }
        currentScrollOffset = scrollOffset
        ProgressStore.save(
            this,
            ReadingProgress(
                id = seriesId,
                title = seriesTitle,
                chapter = savedCh.chapterName,
                page = savedPage,
                mode = currentMode,
                updatedAt = ProgressStore.nowIso(),
                localUri = rawUriString,
                sourceId = onlineSourceId,
                sourceName = onlineSourceName,
                mangaUrl = mangaUrl,
                thumbnailUrl = mangaThumb,
                chapterUrl = savedCh.chapterUrl,
                scrollOffset = scrollOffset,
                totalPages = savedCh.source.pageCount,
                hidden = openedInHomeworkMode
            ),
            hiddenOverride = openedInHomeworkMode
        )
        val resumeUri = when {
            onlineSourceId == -1L -> rawUriString
            savedCh.isOffline -> ChapterDownloader.getCachedChapterUri(seriesTitle, savedCh.chapterName)?.toString()
            else -> null
        }
        LastScreenStore.saveReader(
            context = this,
            uri = resumeUri,
            isTree = onlineSourceId == -1L && lastOpenIsTree,
            sourceId = onlineSourceId,
            sourceName = onlineSourceName,
            mangaUrl = mangaUrl,
            mangaThumb = mangaThumb,
            chapterUrl = savedCh.chapterUrl,
            chapterName = savedCh.chapterName,
            chapterMemo = savedCh.chapterMemo,
            mangaTitle = seriesTitle,
            chapterIndex = savedCh.chapterIdx,
            fromDetail = fromDetail,
            page = savedPage,
            mode = currentMode,
            scrollOffset = scrollOffset
        )
    }

    private fun showMessage(text: String, allowRetry: Boolean, allowWebView: Boolean = false) {
        tvReaderMessage.text = text
        btnReaderRetry.visibility = if (allowRetry) View.VISIBLE else View.GONE
        btnReaderWebView.visibility = if (allowWebView) View.VISIBLE else View.GONE
        readerErrorBox.visibility = View.VISIBLE
    }

    private fun getOrDecodeAsync(
        ch: LoadedChapter,
        pageIdx: Int,
        targetWidth: Int,
        generation: Int,
        prefetch: Boolean
    ): CompletableFuture<DecodedPage?> {
        val cached = ReaderMemoryCache.getPage(ch.chapterKey, pageIdx, targetWidth)
        if (cached != null) {
            return CompletableFuture.completedFuture(cached)
        }
        val key = ReaderMemoryCache.pageKey(ch.chapterKey, pageIdx, targetWidth)
        inFlightDecodes[key]?.let { return it }
        val created = CompletableFuture<DecodedPage?>()
        val existing = inFlightDecodes.putIfAbsent(key, created)
        if (existing != null) return existing

        val prio = if (prefetch) 1 else 0
        val runnable = PrioritizedDecodeRunnable(prio, decodeSeq.incrementAndGet()) {
            var decoded: DecodedPage? = null
            try {
                if (streamGeneration.get() != generation) return@PrioritizedDecodeRunnable
                // Cancel stale decodes: skip pages that have scrolled out of view
                val chIdx = ch.chapterIdx
                val idx = pageIdx
                val activeChIdx = volatileActiveChapterIdx
                val activePage = volatileActivePageIndex
                if (chIdx != activeChIdx && abs(chIdx - activeChIdx) > 1) return@PrioritizedDecodeRunnable
                if (chIdx == activeChIdx && abs(idx - activePage) > 5) return@PrioritizedDecodeRunnable
                if (prefetch) {
                    val chDist = abs(ch.chapterIdx - volatileActiveChapterIdx)
                    val tooFar = (ch.chapterIdx != volatileActiveChapterIdx && chDist > 1) ||
                        (ch.chapterIdx == volatileActiveChapterIdx && abs(pageIdx - volatileActivePageIndex) > 5)
                    if (tooFar) return@PrioritizedDecodeRunnable
                }
                decoded = PageDecoder.decode(ch.source, pageIdx, targetWidth)
                if (decoded != null && streamGeneration.get() == generation) {
                    if (decoded.srcWidth > 0 && decoded.srcHeight > 0 && decoded.srcWidth > decoded.srcHeight * 1.15f) {
                        widePageKeys.add("${ch.chapterKey}|$pageIdx")
                    }
                    if (currentMode != ProgressStore.MODE_VERTICAL && readerSettings.autoCropBorders) {
                        BorderCropper.detectAndCache(ch.chapterKey, pageIdx, decoded)
                    }
                    ReaderMemoryCache.putPage(ch.chapterKey, pageIdx, targetWidth, decoded)
                    if (!autoFormatResolved && ch.chapterIdx == activeChapterIdx && pageIdx in 0..3) {
                        autoDetectSignals.putIfAbsent(pageIdx, MangaFormatDetector.analyzePage(decoded))
                        val decision = MangaFormatDetector.decideFromPages(
                            autoDetectSignals.values.toList(),
                            ch.source.pageCount
                        )
                        if (decision != null && !autoFormatResolved) {
                            autoFormatResolved = true
                            val sampleCount = autoDetectSignals.size
                            if (decision == ProgressStore.MODE_RTL && readerSettings.autoCropBorders) {
                                for (pIdx in autoDetectSignals.keys) {
                                    ReaderMemoryCache.getPage(ch.chapterKey, pIdx, targetWidth)?.let { cachedP ->
                                        BorderCropper.detectAndCache(ch.chapterKey, pIdx, cachedP)
                                    }
                                }
                            }
                            runOnUiThread {
                                if (streamGeneration.get() == generation && !isFinishing && !isDestroyed) {
                                    Log.i("TinyMangaPerf", "AutoDetectManga($seriesId): pages -> $decision (samples=$sampleCount)")
                                    if (decision == ProgressStore.MODE_RTL &&
                                        currentMode != ProgressStore.MODE_RTL &&
                                        activePageIndex <= 2
                                    ) {
                                        setReadingMode(ProgressStore.MODE_RTL)
                                        showChapterNotice("Auto: Paged (Manga)")
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                inFlightDecodes.remove(key, created)
                created.complete(decoded)
            }
        }
        decodeExecutor.execute(runnable)
        return created
    }

    private inner class ReaderStreamAdapter(
        private val targetWidth: Int,
        private val minPlaceholderHeight: Int,
        private val generation: Int
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var isVertical: Boolean = true

        init {
            setHasStableIds(true)
        }

        override fun getItemCount(): Int = streamItems.size

        override fun getItemId(position: Int): Long = streamItems[position].stableId

        override fun getItemViewType(position: Int): Int = when (streamItems[position]) {
            is ReaderItem.PageItem -> VIEW_TYPE_PAGE
            is ReaderItem.TransitionItem -> VIEW_TYPE_TRANSITION
        }

        fun setVertical(vertical: Boolean) {
            if (isVertical != vertical) {
                isVertical = vertical
                notifyDataSetChanged()
            }
        }

        private fun getOrDecodeAsync(ch: LoadedChapter, pageIdx: Int, prefetch: Boolean): CompletableFuture<DecodedPage?> =
            this@ReaderActivity.getOrDecodeAsync(ch, pageIdx, targetWidth, generation, prefetch)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == VIEW_TYPE_TRANSITION) {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_reader_transition, parent, false)
                TransitionVH(view)
            } else {
                val iv = ZoomableImageView(parent.context)
                iv.onZoomedSingleTap = { rx, ry -> dispatchReaderTapCoords(rx, ry) }
                PageVH(iv)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = streamItems[position]) {
                is ReaderItem.TransitionItem -> bindTransition(holder as TransitionVH, item)
                is ReaderItem.PageItem -> bindPage(holder as PageVH, item, position)
            }
        }

        private fun bindTransition(holder: TransitionVH, item: ReaderItem.TransitionItem) {
            val collapse = isVertical && item.state == TransitionState.READY
            if (collapse) {
                holder.root.visibility = View.GONE
                holder.root.minimumHeight = 0
                val lp = holder.root.layoutParams
                if (lp == null || lp.height != 0) {
                    holder.root.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0)
                }
                return
            }
            holder.root.visibility = View.VISIBLE
            val minH = if (isVertical) (84 * holder.root.resources.displayMetrics.density).toInt() else 0
            holder.root.minimumHeight = minH
            val desiredH = if (isVertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = holder.root.layoutParams
            if (lp == null || lp.height != desiredH) {
                holder.root.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredH)
            }
            holder.pb.visibility = View.GONE
            holder.btnRetry.visibility = View.GONE
            holder.btnRetry.setOnClickListener(null)

            when (item.state) {
                TransitionState.READY -> {
                    holder.tvTop.text = "End of ${item.olderName}"
                    holder.tvMain.text = "Next · ${item.newerName}"
                }
                TransitionState.LOADING_PREV -> {
                    holder.tvTop.text = "Loading previous"
                    holder.tvMain.text = item.olderName.ifBlank { "Previous chapter" }
                    holder.pb.visibility = View.VISIBLE
                }
                TransitionState.LOADING_NEXT -> {
                    holder.tvTop.text = "Loading next"
                    holder.tvMain.text = item.newerName.ifBlank { "Next chapter" }
                    holder.pb.visibility = View.VISIBLE
                }
                TransitionState.ERROR_PREV -> {
                    holder.tvTop.text = "Could not load previous"
                    holder.tvMain.text = item.olderName.ifBlank { "Previous chapter" }
                    holder.btnRetry.visibility = View.VISIBLE
                    holder.btnRetry.setOnClickListener {
                        chapterErrors.remove(item.olderIdx)
                        loadAdjacentChapter(item.olderIdx, isPrev = true)
                    }
                }
                TransitionState.ERROR_NEXT -> {
                    holder.tvTop.text = "Could not load next"
                    holder.tvMain.text = item.newerName.ifBlank { "Next chapter" }
                    holder.btnRetry.visibility = View.VISIBLE
                    holder.btnRetry.setOnClickListener {
                        chapterErrors.remove(item.newerIdx)
                        loadAdjacentChapter(item.newerIdx, isPrev = false)
                    }
                }
                TransitionState.START_OF_SERIES -> {
                    holder.tvTop.text = "Start of series"
                    holder.tvMain.text = item.newerName
                }
                TransitionState.END_OF_SERIES -> {
                    holder.tvTop.text = "Latest chapter"
                    holder.tvMain.text = item.olderName
                }
            }
        }

        private fun expandPlaceholderToTiles(
            item: ReaderItem.PageItem,
            decoded: DecodedPage,
            holder: PageVH
        ) {
            if (!isVertical || item.tileIndex != -1 || decoded.tiles.size <= 1) return
            val curPos = holder.bindingAdapterPosition
            if (curPos !in streamItems.indices || streamItems[curPos] !== item) return
            val ch = item.chapter
            val pageIdx = item.pageIndex
            val oldTop = holder.imageView.top
            val oldBottom = holder.imageView.bottom
            val oldH = holder.imageView.height
            val wasAttached = holder.imageView.isAttachedToWindow

            val tileItems = decoded.tiles.mapIndexed { tIdx, bmp ->
                ReaderItem.PageItem(ch, pageIdx, tIdx, decoded.tiles.size, bmp.width, bmp.height)
            }
            val tileHeights = tileItems.map { ti ->
                ((ti.tileSrcHeight.toLong() * targetWidth) / ti.tileSrcWidth).toInt().coerceAtLeast(1)
            }
            val newTotalH = tileHeights.sum()

            streamItems[curPos] = tileItems[0]
            streamItems.addAll(curPos + 1, tileItems.subList(1, tileItems.size))
            notifyItemChanged(curPos)
            notifyItemRangeInserted(curPos + 1, tileItems.size - 1)

            val lm = rvPages.layoutManager as? LinearLayoutManager
            if (pendingRestoreOffset && curPos == initialRestoreAdapterPos && lm != null) {
                pendingRestoreOffset = false
                val targetAbs = (-currentScrollOffset).coerceAtLeast(0)
                var acc = 0
                for (t in tileHeights.indices) {
                    val th = tileHeights[t]
                    if (acc + th > targetAbs || t == tileHeights.lastIndex) {
                        lm.scrollToPositionWithOffset(curPos + t, currentScrollOffset + acc)
                        break
                    }
                    acc += th
                }
            } else if (lm != null && wasAttached && oldH > 0 && oldTop < 0 && newTotalH != oldH) {
                lm.scrollToPositionWithOffset(curPos + tileItems.lastIndex, oldBottom - tileHeights.last())
                Log.i("TinyMangaPerf", "HeightCompensated pos=$curPos delta=${newTotalH - oldH}px")
            }

            if (firstPageLogged.compareAndSet(false, true)) {
                Log.i(
                    "TinyMangaPerf",
                    "ReaderFirstPage: ${SystemClock.elapsedRealtime() - openStartMs}ms (tiled=${tileItems.size}, hits=${ReaderMemoryCache.hits.get()}, misses=${ReaderMemoryCache.misses.get()})"
                )
            }
            schedulePrefetchIfActive(ch.chapterIdx, pageIdx)
        }

        private fun bindPage(holder: PageVH, item: ReaderItem.PageItem, @Suppress("UNUSED_PARAMETER") adapterPos: Int) {
            val ch = item.chapter
            val pageIdx = item.pageIndex
            val desiredH = if (isVertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            val lp = holder.imageView.layoutParams
            if (lp == null || lp.height != desiredH) {
                holder.imageView.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredH)
            }
            val estH = if (isVertical) {
                if (item.tileIndex >= 0 && item.tileSrcWidth > 0) {
                    ((item.tileSrcHeight.toLong() * targetWidth) / item.tileSrcWidth).toInt().coerceAtLeast(1)
                } else {
                    ReaderMemoryCache.getEstimatedHeight(ch.chapterKey, pageIdx, targetWidth) ?: minPlaceholderHeight
                }
            } else {
                0
            }
            if (holder.imageView.minimumHeight != estH) {
                holder.imageView.minimumHeight = estH
            }
            holder.imageView.placeholderLabel = if (item.tileIndex <= 0) "${pageIdx + 1}" else null
            holder.imageView.tag = item.stableId
            holder.imageView.setColorFilter(currentColorFilter)
            holder.imageView.doubleTapZoomEnabled = readerSettings.doubleTapZoom
            holder.imageView.zoomOriginTopRight = !isVertical
            holder.imageView.fitHeightWideSpreads = !isVertical &&
                readerSettings.spreadMode == ReaderSettings.SPREAD_FIT_HEIGHT_PAN
            holder.imageView.setSteppingMode(if (isVertical) ReaderSettings.STEP_OFF else readerSettings.steppingMode)
            val crop = if (!isVertical && readerSettings.autoCropBorders) {
                BorderCropper.getCached(ch.chapterKey, pageIdx)
            } else {
                null
            }
            holder.imageView.setCropAndHalf(crop, if (isVertical) ZoomableImageView.HALF_WHOLE else item.spreadHalf)

            val cached = ReaderMemoryCache.getPage(ch.chapterKey, pageIdx, targetWidth)
            if (cached != null) {
                if (isVertical && item.tileIndex >= 0) {
                    holder.imageView.setSingleTile(
                        cached.tiles.getOrNull(item.tileIndex),
                        item.tileSrcWidth,
                        item.tileSrcHeight,
                        true
                    )
                    if (firstPageLogged.compareAndSet(false, true)) {
                        Log.i(
                            "TinyMangaPerf",
                            "ReaderFirstPage: ${SystemClock.elapsedRealtime() - openStartMs}ms (ramHit=true, tile=${item.tileIndex})"
                        )
                    }
                    schedulePrefetchIfActive(ch.chapterIdx, pageIdx)
                    return
                }
                if (isVertical && item.tileIndex == -1 && cached.tiles.size > 1) {
                    holder.imageView.setSingleTile(cached.tiles[0], cached.tiles[0].width, cached.tiles[0].height, true)
                    rvPages.post {
                        if (streamGeneration.get() == generation && holder.imageView.tag == item.stableId) {
                            expandPlaceholderToTiles(item, cached, holder)
                        }
                    }
                    return
                }
                holder.imageView.setPage(cached, isVertical)
                if (firstPageLogged.compareAndSet(false, true)) {
                    Log.i(
                        "TinyMangaPerf",
                        "ReaderFirstPage: ${SystemClock.elapsedRealtime() - openStartMs}ms (ramHit=true, pageListCached=${(ch.source as? OnlineComicSource)?.pageListFromCache})"
                    )
                }
                schedulePrefetchIfActive(ch.chapterIdx, pageIdx)
                return
            }

            holder.imageView.setLoadFailed(false)
            if (isVertical && item.tileIndex >= 0) {
                holder.imageView.setSingleTile(null, item.tileSrcWidth, item.tileSrcHeight, true)
            } else {
                holder.imageView.setPage(null, isVertical)
            }
            val isActivePage = ch.chapterIdx == activeChapterIdx && pageIdx == activePageIndex
            getOrDecodeAsync(ch, pageIdx, prefetch = !isActivePage).whenComplete { decoded, _ ->
                if (streamGeneration.get() != generation) return@whenComplete
                holder.imageView.post {
                    if (holder.imageView.tag != item.stableId ||
                        streamGeneration.get() != generation
                    ) {
                        return@post
                    }
                    if (decoded == null || !decoded.isValid) {
                        holder.imageView.setLoadFailed(true)
                        return@post
                    }
                    if (isVertical && item.tileIndex >= 0) {
                        holder.imageView.setSingleTile(
                            decoded.tiles.getOrNull(item.tileIndex),
                            item.tileSrcWidth,
                            item.tileSrcHeight,
                            true
                        )
                        schedulePrefetchIfActive(ch.chapterIdx, pageIdx)
                        return@post
                    }
                    if (isVertical && item.tileIndex == -1 && decoded.tiles.size > 1) {
                        expandPlaceholderToTiles(item, decoded, holder)
                        return@post
                    }
                    val curPos = holder.bindingAdapterPosition
                    val oldTop = holder.imageView.top
                    val oldBottom = holder.imageView.bottom
                    val oldH = holder.imageView.height
                    val newH = if (isVertical && decoded.totalWidth > 0) {
                        ((decoded.totalHeight.toLong() * targetWidth) / decoded.totalWidth).toInt().coerceAtLeast(1)
                    } else {
                        0
                    }
                    if (isVertical && newH > 0) {
                        holder.imageView.minimumHeight = newH
                    }
                    if (!isVertical && readerSettings.autoCropBorders) {
                        holder.imageView.setCropAndHalf(
                            BorderCropper.getCached(ch.chapterKey, pageIdx),
                            item.spreadHalf
                        )
                    }
                    if (!isVertical && item.spreadHalf == ZoomableImageView.HALF_WHOLE && isWidePage(ch, pageIdx)) {
                        val curPosSplit = holder.bindingAdapterPosition
                        if (curPosSplit in streamItems.indices && streamItems[curPosSplit] === item) {
                            when (readerSettings.spreadMode) {
                                ReaderSettings.SPREAD_SPLIT_RTL -> {
                                    streamItems[curPosSplit] = item.copy(spreadHalf = ZoomableImageView.HALF_RIGHT)
                                    streamItems.add(curPosSplit + 1, item.copy(spreadHalf = ZoomableImageView.HALF_LEFT))
                                    notifyItemChanged(curPosSplit)
                                    notifyItemInserted(curPosSplit + 1)
                                    updateHud()
                                    return@post
                                }
                                ReaderSettings.SPREAD_WHOLE_SPLIT -> {
                                    val nextItem = streamItems.getOrNull(curPosSplit + 1) as? ReaderItem.PageItem
                                    val alreadyInserted = nextItem != null &&
                                        nextItem.chapter.chapterIdx == ch.chapterIdx &&
                                        nextItem.pageIndex == pageIdx &&
                                        nextItem.spreadHalf == ZoomableImageView.HALF_RIGHT
                                    if (!alreadyInserted) {
                                        streamItems.add(curPosSplit + 1, item.copy(spreadHalf = ZoomableImageView.HALF_RIGHT))
                                        streamItems.add(curPosSplit + 2, item.copy(spreadHalf = ZoomableImageView.HALF_LEFT))
                                        notifyItemRangeInserted(curPosSplit + 1, 2)
                                        updateHud()
                                    }
                                }
                            }
                        }
                    }
                    holder.imageView.setPage(decoded, isVertical)
                    if (!isVertical && ch.chapterIdx == activeChapterIdx && pageIdx == activePageIndex) {
                        updateHud()
                    }

                    val lm = rvPages.layoutManager as? LinearLayoutManager
                    if (isVertical && lm != null && curPos != RecyclerView.NO_POSITION &&
                        holder.imageView.isAttachedToWindow && oldH > 0 && oldTop < 0 && newH != oldH
                    ) {
                        lm.scrollToPositionWithOffset(curPos, oldBottom - newH)
                        Log.i("TinyMangaPerf", "HeightCompensated pos=$curPos delta=${newH - oldH}px")
                    } else if (isVertical && pendingRestoreOffset && curPos == initialRestoreAdapterPos && lm != null) {
                        pendingRestoreOffset = false
                        lm.scrollToPositionWithOffset(curPos, currentScrollOffset)
                    }

                    if (firstPageLogged.compareAndSet(false, true)) {
                        Log.i(
                            "TinyMangaPerf",
                            "ReaderFirstPage: ${SystemClock.elapsedRealtime() - openStartMs}ms (ramHit=false, hits=${ReaderMemoryCache.hits.get()}, misses=${ReaderMemoryCache.misses.get()})"
                        )
                    }
                    schedulePrefetchIfActive(ch.chapterIdx, pageIdx)
                }
            }
        }

        private fun schedulePrefetchIfActive(chapterIdx: Int, pageIdx: Int) {
            if (chapterIdx == activeChapterIdx && pageIdx == activePageIndex) {
                schedulePrefetch(chapterIdx, pageIdx)
            }
        }

        fun prefetchAroundActive() {
            schedulePrefetch(activeChapterIdx, activePageIndex)
        }

        private fun findPrefetchTarget(fromChapterIdx: Int, fromPageIdx: Int, pageDelta: Int): Pair<LoadedChapter, Int>? {
            val chPos = loadedChapters.indexOfFirst { it.chapterIdx == fromChapterIdx }
            if (chPos < 0) return null
            val ch = loadedChapters[chPos]
            val target = fromPageIdx + pageDelta
            if (target in 0 until ch.source.pageCount) return ch to target
            // Never prefetch backward into a previously loaded chapter (its boundary pages are already warmed).
            if (pageDelta <= 0) return null
            return findRelativePage(fromChapterIdx, fromPageIdx, pageDelta)
        }

        private fun findRelativePage(fromChapterIdx: Int, fromPageIdx: Int, pageDelta: Int): Pair<LoadedChapter, Int>? {
            var chPos = loadedChapters.indexOfFirst { it.chapterIdx == fromChapterIdx }
            if (chPos < 0) return null
            var pIdx = fromPageIdx
            var remaining = abs(pageDelta)
            val dir = if (pageDelta >= 0) 1 else -1
            while (remaining > 0) {
                pIdx += dir
                val ch = loadedChapters[chPos]
                if (pIdx < 0) {
                    chPos--
                    if (chPos < 0) return null
                    pIdx = loadedChapters[chPos].source.pageCount - 1
                } else if (pIdx >= ch.source.pageCount) {
                    chPos++
                    if (chPos > loadedChapters.lastIndex) return null
                    pIdx = 0
                }
                remaining--
            }
            return loadedChapters[chPos] to pIdx
        }

        private fun schedulePrefetch(fromChapterIdx: Int, fromPageIdx: Int) {
            val scrollingUp = lastScrollDy < 0
            val isFastFling = SystemClock.elapsedRealtime() < fastFlingUntilMs
            val decodeOffsets = when {
                isFastFling && scrollingUp -> intArrayOf(-1, -2, -3, 1)
                isFastFling -> intArrayOf(1, 2, 3, -1)
                scrollingUp -> intArrayOf(-1, -2, 1)
                else -> intArrayOf(1, 2, -1)
            }
            val netOffsets = when {
                isFastFling && scrollingUp -> intArrayOf(-4, -5, -6)
                isFastFling -> intArrayOf(4, 5, 6)
                scrollingUp -> intArrayOf(-3, -4, -5)
                else -> intArrayOf(3, 4, 5)
            }

            for (offset in decodeOffsets) {
                val (ch, pIdx) = findPrefetchTarget(fromChapterIdx, fromPageIdx, offset) ?: continue
                if (ReaderMemoryCache.getPage(ch.chapterKey, pIdx, targetWidth) == null) {
                    getOrDecodeAsync(ch, pIdx, prefetch = true)
                }
            }
            for (offset in netOffsets) {
                val (ch, pIdx) = findPrefetchTarget(fromChapterIdx, fromPageIdx, offset) ?: continue
                val online = ch.source as? OnlineComicSource ?: continue
                val pfKey = ReaderMemoryCache.dimKey(ch.chapterKey, pIdx)
                if (!inFlightPrefetches.add(pfKey)) continue
                prefetchExecutor.execute {
                    try {
                        if (streamGeneration.get() == generation) {
                            online.prefetchAndMeasure(pIdx, ch.chapterKey)
                        }
                    } finally {
                        inFlightPrefetches.remove(pfKey)
                    }
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is PageVH) {
                holder.imageView.tag = null
                holder.imageView.setPage(null, isVertical)
            }
        }

        inner class PageVH(val imageView: ZoomableImageView) : RecyclerView.ViewHolder(imageView)

        inner class TransitionVH(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.transitionRoot)
            val tvTop: TextView = view.findViewById(R.id.tvTransitionTop)
            val tvMain: TextView = view.findViewById(R.id.tvTransitionMain)
            val pb: ProgressBar = view.findViewById(R.id.pbTransition)
            val btnRetry: Button = view.findViewById(R.id.btnTransitionRetry)
        }
    }
}
