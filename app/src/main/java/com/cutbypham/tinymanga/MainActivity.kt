package com.cutbypham.tinymanga

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private enum class Tab { LIBRARY, HISTORY, BROWSE, MORE }

    private val executor = Executors.newFixedThreadPool(3, AppThreads.factory("tm-main"))
    private val imageExecutor = Executors.newFixedThreadPool(4, AppThreads.factory("tm-main-img"))
    /** Dedicated search executor so searches never starve the shared 3-thread main executor. */
    private val searchExecutor = Executors.newFixedThreadPool(4, AppThreads.factory("tm-search"))
    private val mainHandler = Handler(Looper.getMainLooper())
    private var libExtSearchRunnable: Runnable? = null
    private val libExtSearchToken = AtomicInteger(0)
    /** Currently running search pool + latch, so a newer query can cancel the older one. */
    private var activeSearchPool: ExecutorService? = null
    private var activeSearchLatch: CountDownLatch? = null
    /** Debounced UI refresh so rapid search keystrokes don't re-filter on every frame. */
    private val searchDebounceRunnable = Runnable {
        when (currentTab) {
            Tab.LIBRARY -> {
                refreshUi()
                scheduleLibraryExtensionSearch(searchQuery)
            }
            Tab.HISTORY -> refreshUi()
            Tab.BROWSE -> {
                if (searchQuery.isEmpty() && globalSearchActive) {
                    exitBrowseGlobalSearch()
                }
                refreshUi()
            }
            Tab.MORE -> Unit
        }
    }
    private var hasResumedOnce = false
    private var isImeVisible = false
    private var currentImeBottom = 0
    private var lastRenderedTab: Tab? = null
    private var lastRenderedLibVer: Long = -1L
    private var lastRenderedProgVer: Long = -1L
    private var lastRenderedExtVer: Long = -1L
    private var lastRenderedHw: Boolean? = null
    private var lastRenderedSearchOpen: Boolean? = null
    private var lastRenderedQuery: String? = null
    private var lastRenderedSelCount: Int = -1

    private var currentTab = Tab.LIBRARY
    private var lastHistoryTabTapMs: Long = 0L
    private var searchQuery: String = ""
    private var searchOpen: Boolean = false
    private var globalSearchActive: Boolean = false
    private var cachedRepoExtensions: List<RepoExtensionItem> = emptyList()
    private var repoLoading = false
    @Volatile private var isUpdatingLibrary = false

    private lateinit var tvHeaderTitle: TextView
    private lateinit var tvHomeworkBadge: TextView
    private lateinit var tvHeaderMeta: TextView
    private lateinit var btnHeaderClearHistory: ImageButton
    private lateinit var undoHistoryBar: LinearLayout
    private lateinit var tvUndoHistoryMsg: TextView
    private lateinit var btnUndoHistory: Button
    private var undoHistorySnapshot: List<ReadingProgress> = emptyList()
    private var hideUndoHistoryRunnable: Runnable? = null
    private var versionTapCount: Int = 0
    private var lastVersionTapMs: Long = 0L
    private val profileListener: (Boolean) -> Unit = { _ ->
        selectedLibraryIds.clear()
        lastLibSelectedPos = -1
        selectedHistoryIds.clear()
        lastHistSelectedPos = -1
        hideUndoHistoryBanner()
        if (searchOpen) closeSearch() else refreshUi()
    }
    private lateinit var mainThumbDock: LinearLayout
    private lateinit var btnDockSearch: ImageButton
    private lateinit var mainSearchDock: LinearLayout
    private lateinit var btnSearchClose: ImageButton
    private lateinit var etMainSearch: EditText
    private lateinit var btnGlobalSearchCta: Button
    private lateinit var tvUpdateBanner: TextView
    private lateinit var tvStorageStatus: TextView
    private lateinit var tvBackupStatus: TextView
    private lateinit var btnToggleAutoBackup: Button
    private lateinit var tvAppUpdateStatus: TextView
    private lateinit var tvAppVersion: TextView
    private lateinit var tvCacheStatus: TextView
    private lateinit var tvDownloadsStatus: TextView
    private lateinit var btnToggleAutoDeleteDl: Button
    private lateinit var tvAutoUpdateStatus: TextView
    private lateinit var btnToggleAutoUpdate: Button
    private lateinit var panelLibrary: LinearLayout
    private lateinit var swipeRefreshLibrary: SwipeRefreshLayout
    private lateinit var rvLibrary: RecyclerView
    private lateinit var rvRecent: RecyclerView
    private lateinit var rvBrowseTab: RecyclerView
    private var panelMore: ScrollView? = null
    private lateinit var tvEmptyState: TextView

    private lateinit var ivTabLibrary: ImageView
    private lateinit var ivTabHistory: ImageView
    private lateinit var ivTabBrowse: ImageView
    private lateinit var ivTabMore: ImageView
    private lateinit var mainTopBar: LinearLayout
    private lateinit var libSelectionBar: LinearLayout
    private lateinit var tvLibSelCount: TextView
    private lateinit var mainBottomNav: LinearLayout
    private lateinit var libSelectionDock: LinearLayout
    private lateinit var btnLibBatchUpdate: Button
    private lateinit var btnLibBatchRead: Button
    private lateinit var btnLibBatchRemove: Button
    private val selectedLibraryIds = linkedSetOf<String>()
    private var lastLibSelectedPos: Int = -1
    private var displayedLibraryEntries: List<LibraryEntry> = emptyList()
    private val selectedHistoryIds = linkedSetOf<String>()
    private var lastHistSelectedPos: Int = -1
    private var displayedHistoryItems: List<ReadingProgress> = emptyList()

    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var recentAdapter: RecentAdapter
    private lateinit var browseAdapter: BrowseListAdapter
    private lateinit var globalSearchAdapter: GlobalSearchAdapter

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            Toast.makeText(this, "Exporting backup...", Toast.LENGTH_SHORT).show()
            executor.execute {
                val res = BackupManager.exportToUri(this, uri)
                runOnUiThread {
                    val summary = res.getOrNull()
                    if (summary != null) {
                        Toast.makeText(
                            this,
                            "Exported ${summary.libraryCount} manga, ${summary.historyCount} history",
                            Toast.LENGTH_LONG
                        ).show()
                        refreshBackupStatus()
                    } else {
                        Toast.makeText(
                            this,
                            "Export failed: ${res.exceptionOrNull()?.message.orEmpty()}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private val pickBackupFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            StorageManager.setStorageTreeUri(this, uri)
            ChapterDownloader.clearCache()
            refreshBackupStatus()
            refreshDownloadsStatus()
            executor.execute {
                StorageManager.ensureSubfolders(this)
                val res = BackupManager.runAutoBackupBlocking(this, force = true)
                runOnUiThread {
                    refreshBackupStatus()
                    refreshDownloadsStatus()
                    if (res.isSuccess) {
                        Toast.makeText(this, "Storage folder set (autobackup/ & downloads/)", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            Toast.makeText(this, "Importing backup...", Toast.LENGTH_SHORT).show()
            executor.execute {
                val res = KomikkuBackupImporter.importFromUri(this, uri)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val summary = res.getOrNull()
                    if (summary != null) {
                        Toast.makeText(
                            this,
                            "Imported ${summary.libraryCount} manga, ${summary.historyCount} history",
                            Toast.LENGTH_LONG
                        ).show()
                        switchTab(Tab.LIBRARY)
                    } else {
                        Toast.makeText(
                            this,
                            "Import failed: ${res.exceptionOrNull()?.message.orEmpty()}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val createStartMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        WindowInsetsHelper.enableEdgeToEdge(this)
        setContentView(R.layout.activity_main)
        currentTab = when (LastScreenStore.lastMainTab(this)) {
            Tab.HISTORY.name -> Tab.HISTORY
            Tab.BROWSE.name -> Tab.BROWSE
            Tab.MORE.name -> Tab.MORE
            else -> Tab.LIBRARY
        }

        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        tvHomeworkBadge = findViewById(R.id.tvHomeworkBadge)
        tvHomeworkBadge.setOnClickListener {
            ProfileManager.lockToMain(force = true)
            Toast.makeText(this, "Back to Main", Toast.LENGTH_SHORT).show()
        }
        tvHeaderMeta = findViewById(R.id.tvHeaderMeta)
        ProfileManager.addListener(profileListener)
        btnHeaderClearHistory = findViewById(R.id.btnHeaderClearHistory)
        undoHistoryBar = findViewById(R.id.undoHistoryBar)
        tvUndoHistoryMsg = findViewById(R.id.tvUndoHistoryMsg)
        btnUndoHistory = findViewById(R.id.btnUndoHistory)
        btnUndoHistory.setOnClickListener {
            val restore = undoHistorySnapshot
            hideUndoHistoryBanner()
            if (restore.isNotEmpty()) {
                ProgressStore.restoreAll(this, restore)
                refreshUi()
            }
        }
        mainThumbDock = findViewById(R.id.mainThumbDock)
        btnDockSearch = findViewById(R.id.btnDockSearch)
        mainSearchDock = findViewById(R.id.mainSearchDock)
        btnSearchClose = findViewById(R.id.btnSearchClose)
        etMainSearch = findViewById(R.id.etMainSearch)
        btnGlobalSearchCta = findViewById(R.id.btnGlobalSearchCta)
        tvUpdateBanner = findViewById(R.id.tvUpdateBanner)
        panelLibrary = findViewById(R.id.panelLibrary)
        swipeRefreshLibrary = findViewById(R.id.swipeRefreshLibrary)
        swipeRefreshLibrary.setProgressBackgroundColorSchemeColor(0xFF141417.toInt())
        swipeRefreshLibrary.setColorSchemeColors(0xFFFAFAFA.toInt())
        swipeRefreshLibrary.setOnRefreshListener {
            swipeRefreshLibrary.isRefreshing = false
            checkLibraryUpdates()
        }
        rvLibrary = findViewById(R.id.rvLibrary)
        rvRecent = findViewById(R.id.rvRecent)
        rvBrowseTab = findViewById(R.id.rvBrowseTab)
        tvEmptyState = findViewById(R.id.tvEmptyState)

        ivTabLibrary = findViewById(R.id.ivTabLibrary)
        ivTabHistory = findViewById(R.id.ivTabHistory)
        ivTabBrowse = findViewById(R.id.ivTabBrowse)
        ivTabMore = findViewById(R.id.ivTabMore)
        mainTopBar = findViewById(R.id.mainTopBar)
        libSelectionBar = findViewById(R.id.libSelectionBar)
        tvLibSelCount = findViewById(R.id.tvLibSelCount)
        mainBottomNav = findViewById(R.id.mainBottomNav)
        libSelectionDock = findViewById(R.id.libSelectionDock)

        // Unified edge-to-edge + IME insets across Android 13 (API 33) and Android 15+ (API 35+)
        val mainRoot = window.decorView.findViewById<View>(android.R.id.content)
        WindowInsetsHelper.applySystemBarInsets(
            root = mainRoot,
            topViews = listOf(mainTopBar),
            bottomViews = listOf(mainBottomNav, libSelectionDock),
            onImeChanged = { visible, imeBottom, _ ->
                if (isImeVisible != visible || currentImeBottom != imeBottom) {
                    isImeVisible = visible
                    currentImeBottom = imeBottom
                    updateSearchKeyboardDock()
                }
            }
        )
        ViewCompat.requestApplyInsets(mainRoot)

        findViewById<ImageButton>(R.id.btnLibSelClose).setOnClickListener {
            selectedLibraryIds.clear()
            lastLibSelectedPos = -1
            selectedHistoryIds.clear()
            lastHistSelectedPos = -1
            refreshUi()
        }
        findViewById<Button>(R.id.btnLibSelAll).setOnClickListener {
            if (currentTab == Tab.HISTORY) {
                selectedHistoryIds.clear()
                displayedHistoryItems.forEach { selectedHistoryIds.add(it.id) }
            } else {
                selectedLibraryIds.clear()
                displayedLibraryEntries.forEach { selectedLibraryIds.add(it.id) }
            }
            refreshUi()
        }
        findViewById<Button>(R.id.btnLibSelInvert).setOnClickListener {
            if (currentTab == Tab.HISTORY) {
                val next = linkedSetOf<String>()
                displayedHistoryItems.forEach { if (it.id !in selectedHistoryIds) next.add(it.id) }
                selectedHistoryIds.clear()
                selectedHistoryIds.addAll(next)
            } else {
                val next = linkedSetOf<String>()
                displayedLibraryEntries.forEach { if (it.id !in selectedLibraryIds) next.add(it.id) }
                selectedLibraryIds.clear()
                selectedLibraryIds.addAll(next)
            }
            refreshUi()
        }
        btnLibBatchUpdate = findViewById(R.id.btnLibBatchUpdate)
        btnLibBatchRead = findViewById(R.id.btnLibBatchRead)
        btnLibBatchRemove = findViewById(R.id.btnLibBatchRemove)
        btnLibBatchUpdate.setOnClickListener { batchUpdateSelectedLibrary() }
        btnLibBatchRead.setOnClickListener { batchMarkSelectedLibraryRead() }
        btnLibBatchRemove.setOnClickListener {
            if (currentTab == Tab.HISTORY) batchRemoveSelectedHistory()
            else batchRemoveSelectedLibrary()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selectedLibraryIds.isNotEmpty() -> {
                        selectedLibraryIds.clear()
                        lastLibSelectedPos = -1
                        refreshUi()
                    }
                    selectedHistoryIds.isNotEmpty() -> {
                        selectedHistoryIds.clear()
                        lastHistSelectedPos = -1
                        refreshUi()
                    }
                    searchOpen -> closeSearch()
                    else -> {
                        if (isTaskRoot) {
                            // Keep MainActivity warm in memory for instant reopen (onStop still auto-locks Homework mode)
                            moveTaskToBack(true)
                        } else {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            }
        })

        libraryAdapter = LibraryAdapter(
            executor = imageExecutor,
            isSelecting = { selectedLibraryIds.isNotEmpty() },
            isSelected = { entry -> entry.id in selectedLibraryIds },
            onClick = { entry, pos ->
                if (selectedLibraryIds.isNotEmpty()) {
                    if (!selectedLibraryIds.remove(entry.id)) selectedLibraryIds.add(entry.id)
                    lastLibSelectedPos = pos
                    if (selectedLibraryIds.isNotEmpty()) {
                        tvLibSelCount.text = "${selectedLibraryIds.size} SELECTED"
                        libraryAdapter.notifyItemChanged(pos)
                    } else {
                        refreshUi()
                    }
                } else {
                    openLibraryEntry(entry)
                }
            },
            onPlayClick = { entry -> quickPlayLibraryEntry(entry, autoShowHud = false) },
            onLongClick = { entry, pos ->
                if (selectedLibraryIds.isEmpty()) {
                    selectedLibraryIds.add(entry.id)
                    lastLibSelectedPos = pos
                } else if (lastLibSelectedPos in displayedLibraryEntries.indices && pos in displayedLibraryEntries.indices) {
                    val from = minOf(lastLibSelectedPos, pos)
                    val to = maxOf(lastLibSelectedPos, pos)
                    for (i in from..to) selectedLibraryIds.add(displayedLibraryEntries[i].id)
                    lastLibSelectedPos = pos
                } else {
                    if (!selectedLibraryIds.remove(entry.id)) selectedLibraryIds.add(entry.id)
                    lastLibSelectedPos = pos
                }
                refreshUi()
            },
            onExtHitClick = { hit -> openSearchHit(hit) }
        )
        rvLibrary.setHasFixedSize(true)
        rvLibrary.itemAnimator = null
        rvLibrary.setItemViewCacheSize(12)
        val libGlm = GridLayoutManager(this, 6)
        libGlm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = when (libraryAdapter.getItemViewType(position)) {
                LibraryAdapter.TYPE_LIBRARY -> 3
                LibraryAdapter.TYPE_EXT_HIT -> 2
                else -> 6
            }
        }
        rvLibrary.layoutManager = libGlm
        rvLibrary.adapter = libraryAdapter

        recentAdapter = RecentAdapter(
            executor = imageExecutor,
            isSelecting = { selectedHistoryIds.isNotEmpty() },
            isSelected = { item -> item.id in selectedHistoryIds },
            onClick = { item, pos ->
                if (selectedHistoryIds.isNotEmpty()) {
                    if (!selectedHistoryIds.remove(item.id)) selectedHistoryIds.add(item.id)
                    lastHistSelectedPos = pos
                    if (selectedHistoryIds.isNotEmpty()) {
                        tvLibSelCount.text = "${selectedHistoryIds.size} SELECTED"
                        recentAdapter.notifyItemChanged(pos)
                    } else {
                        refreshUi()
                    }
                } else {
                    openHistoryItem(item, autoResume = false)
                }
            },
            onPlayClick = { item -> openHistoryItem(item, autoResume = true) },
            onLongClick = { item, pos ->
                if (selectedHistoryIds.isEmpty()) {
                    selectedHistoryIds.add(item.id)
                    lastHistSelectedPos = pos
                } else if (lastHistSelectedPos in displayedHistoryItems.indices && pos in displayedHistoryItems.indices) {
                    val from = minOf(lastHistSelectedPos, pos)
                    val to = maxOf(lastHistSelectedPos, pos)
                    for (i in from..to) selectedHistoryIds.add(displayedHistoryItems[i].id)
                    lastHistSelectedPos = pos
                } else {
                    if (!selectedHistoryIds.remove(item.id)) selectedHistoryIds.add(item.id)
                    lastHistSelectedPos = pos
                }
                refreshUi()
            }
        )
        rvRecent.setHasFixedSize(true)
        rvRecent.itemAnimator = null
        rvRecent.setItemViewCacheSize(12)
        rvRecent.layoutManager = LinearLayoutManager(this)
        rvRecent.adapter = recentAdapter

        browseAdapter = BrowseListAdapter(
            executor = imageExecutor,
            onExtClick = { ext -> openExtension(ext) },
            onSettingsClick = { ext -> openExtensionSettings(ext) },
            onInstallClick = { item -> downloadAndInstall(item) },
            onInstalledMoreClick = { ext, repoMatch ->
                val actions = mutableListOf<SheetAction>()
                actions.add(SheetAction("Open Source") { openExtension(ext) })
                if (repoMatch != null && repoMatch.versionCode > ext.versionCode) {
                    actions.add(SheetAction("Update to v${repoMatch.version}") { downloadAndInstall(repoMatch) })
                }
                if (ext.sources.any { it is ConfigurableSource }) {
                    actions.add(SheetAction("Extension Settings") { openExtensionSettings(ext) })
                }
                if (ProfileManager.isHomeworkMode) {
                    val isHidden = ProfileManager.isExtensionHidden(this, ext.pkgName)
                    actions.add(SheetAction(if (isHidden) "Show in Main" else "Hide from Main (Homework only)") {
                        ProfileManager.setExtensionHidden(this, ext.pkgName, !isHidden)
                        refreshUi()
                        Toast.makeText(
                            this,
                            if (isHidden) "${ext.displayName} visible in Main" else "${ext.displayName} hidden from Main",
                            Toast.LENGTH_SHORT
                        ).show()
                    })
                }
                actions.add(SheetAction("Uninstall", destructive = true) { uninstallExtension(ext) })
                UiSheet.showActionSheet(this, ext.displayName, actions)
            },
            onAvailableMoreClick = { item ->
                val actions = mutableListOf<SheetAction>()
                actions.add(SheetAction("Install") { downloadAndInstall(item) })
                if (item.baseUrl.isNotBlank()) {
                    actions.add(SheetAction("Open Website") {
                        startActivity(Intent(this, WebViewActivity::class.java).apply {
                            putExtra(WebViewActivity.EXTRA_URL, item.baseUrl)
                        })
                    })
                }
                UiSheet.showActionSheet(this, item.name, actions)
            }
        )
        globalSearchAdapter = GlobalSearchAdapter(imageExecutor) { hit -> openSearchHit(hit) }
        rvBrowseTab.setHasFixedSize(true)
        rvBrowseTab.itemAnimator = null
        rvBrowseTab.setItemViewCacheSize(12)
        rvBrowseTab.layoutManager = LinearLayoutManager(this)
        rvBrowseTab.adapter = browseAdapter

        btnGlobalSearchCta.setOnClickListener {
            val q = etMainSearch.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                hideKeyboard(etMainSearch)
                runGlobalSearch(q)
            }
        }
        btnDockSearch.setOnClickListener { openSearch() }
        btnSearchClose.setOnClickListener { closeSearch() }
        btnHeaderClearHistory.setOnClickListener {
            val snapshot = ProgressStore.loadAll(this).values.toList()
            if (snapshot.isEmpty()) return@setOnClickListener
            ProgressStore.removeAll(this, snapshot.map { it.id })
            selectedHistoryIds.clear()
            lastHistSelectedPos = -1
            refreshUi()
            showUndoHistoryBanner(snapshot)
        }

        etMainSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                mainHandler.removeCallbacks(searchDebounceRunnable)
                mainHandler.postDelayed(searchDebounceRunnable, 120L)
            }
        })
        etMainSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                val q = etMainSearch.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) {
                    when (currentTab) {
                        Tab.BROWSE -> runGlobalSearch(q)
                        Tab.LIBRARY -> runLibraryExtensionSearch(q)
                        else -> Unit
                    }
                }
                true
            } else {
                false
            }
        }

        findViewById<LinearLayout>(R.id.tabLibrary).setOnClickListener {
            lastHistoryTabTapMs = 0L
            switchTab(Tab.LIBRARY)
        }
        findViewById<LinearLayout>(R.id.tabHistory).setOnClickListener {
            if (selectedHistoryIds.isNotEmpty()) return@setOnClickListener
            val now = SystemClock.elapsedRealtime()
            if (now - lastHistoryTabTapMs <= 450L) {
                lastHistoryTabTapMs = 0L
                resumeLastUnfinishedHistory()
                return@setOnClickListener
            }
            lastHistoryTabTapMs = now
            switchTab(Tab.HISTORY)
        }
        findViewById<LinearLayout>(R.id.tabBrowse).setOnClickListener {
            lastHistoryTabTapMs = 0L
            switchTab(Tab.BROWSE)
        }
        findViewById<LinearLayout>(R.id.tabMore).setOnClickListener {
            lastHistoryTabTapMs = 0L
            switchTab(Tab.MORE)
        }

        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                BackgroundPreloader.start(this)
                BackupManager.maybeAutoBackupAsync(this)
                maybeAutoUpdateLibrary()
                checkAppUpdateSilently()
            }
        }, 1500L)
        requestNotifPermissionOnce()
        handleAutoOpen(intent)
        if (savedInstanceState == null &&
            intent.action == Intent.ACTION_MAIN &&
            intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            (intent.extras == null || intent.extras?.isEmpty == true) &&
            LastScreenStore.isReaderLastScreen(this)
        ) {
            mainRoot.post {
                if (isFinishing || isDestroyed) return@post
                val readerIntent = LastScreenStore.readerIntent(this)
                if (readerIntent != null) startActivity(readerIntent)
                else LastScreenStore.clearReader(this)
            }
        }
        Log.i("TinyMangaPerf", "MainCreate: ${SystemClock.elapsedRealtime() - createStartMs}ms")
        window.decorView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                window.decorView.viewTreeObserver.removeOnPreDrawListener(this)
                val now = SystemClock.elapsedRealtime()
                Log.i("TinyMangaPerf", "MainFirstFrame: ${now - createStartMs}ms (sinceApp=${now - TinyMangaApp.appCreateStartMs}ms)")
                return true
            }
        })
    }

    private fun ensureMorePanelInflated(): ScrollView {
        panelMore?.let { return it }
        val inflated = findViewById<ViewStub>(R.id.stubPanelMore).inflate() as ScrollView
        panelMore = inflated
        tvStorageStatus = inflated.findViewById(R.id.tvStorageStatus)
        tvBackupStatus = inflated.findViewById(R.id.tvBackupStatus)
        btnToggleAutoBackup = inflated.findViewById(R.id.btnToggleAutoBackup)
        tvAppUpdateStatus = inflated.findViewById(R.id.tvAppUpdateStatus)
        tvAppVersion = inflated.findViewById(R.id.tvAppVersion)
        tvAppVersion.text = "TINY-MANGA V${BuildConfig.VERSION_NAME}"
        tvAppVersion.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastVersionTapMs > 2000L) versionTapCount = 0
            lastVersionTapMs = now
            versionTapCount++
            if (versionTapCount >= 3) {
                versionTapCount = 0
                if (ProfileManager.isHomeworkMode) {
                    ProfileManager.lockToMain(force = true)
                    Toast.makeText(this, "Back to Main", Toast.LENGTH_SHORT).show()
                } else {
                    ProfileManager.enterHomeworkMode()
                    Toast.makeText(this, "Homework mode unlocked", Toast.LENGTH_SHORT).show()
                    switchTab(Tab.LIBRARY)
                }
            }
        }
        tvCacheStatus = inflated.findViewById(R.id.tvCacheStatus)
        tvDownloadsStatus = inflated.findViewById(R.id.tvDownloadsStatus)
        btnToggleAutoDeleteDl = inflated.findViewById(R.id.btnToggleAutoDeleteDl)
        tvAutoUpdateStatus = inflated.findViewById(R.id.tvAutoUpdateStatus)
        btnToggleAutoUpdate = inflated.findViewById(R.id.btnToggleAutoUpdate)

        inflated.findViewById<Button>(R.id.btnExportBackup).setOnClickListener {
            exportBackupLauncher.launch(BackupManager.suggestedFileName())
        }
        inflated.findViewById<Button>(R.id.btnImportBackup).setOnClickListener {
            importBackupLauncher.launch(arrayOf("*/*"))
        }
        btnToggleAutoBackup.setOnClickListener {
            val next = !BackupManager.isAutoBackupEnabled(this)
            BackupManager.setAutoBackupEnabled(this, next)
            refreshBackupStatus()
        }
        inflated.findViewById<Button>(R.id.btnStorageLocation).setOnClickListener {
            pickBackupFolderLauncher.launch(null)
        }
        btnToggleAutoUpdate.setOnClickListener {
            val next = !LibraryUpdater.isAutoUpdateEnabled(this)
            LibraryUpdater.setAutoUpdateEnabled(this, next)
            refreshAutoUpdateStatus()
        }
        inflated.findViewById<Button>(R.id.btnCheckAppUpdate).setOnClickListener {
            checkAppUpdateInteractive()
        }
        btnToggleAutoDeleteDl.setOnClickListener {
            val next = !ChapterDownloader.isAutoDeleteAfterRead(this)
            ChapterDownloader.setAutoDeleteAfterRead(this, next)
            refreshDownloadsStatus()
        }
        inflated.findViewById<Button>(R.id.btnClearReadDownloads).setOnClickListener {
            val appCtx = applicationContext
            executor.execute {
                val res = ChapterDownloader.clearReadAndOrphanedDownloads(appCtx)
                runOnUiThread {
                    refreshDownloadsStatus()
                    val msg = if (res.deletedChapters > 0) {
                        "Deleted ${res.deletedChapters} read/orphaned chapter(s) (%.1f MB)".format(
                            Locale.ENGLISH,
                            res.freedBytes / (1024.0 * 1024.0)
                        )
                    } else {
                        "No read or orphaned downloads"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
        inflated.findViewById<Button>(R.id.btnClearAllDownloads).setOnClickListener {
            UiSheet.showActionSheet(
                this,
                "Clear all downloads?",
                listOf(
                    SheetAction("Delete all downloaded chapters", destructive = true) {
                        val appCtx = applicationContext
                        executor.execute {
                            val res = ChapterDownloader.clearAllDownloads(appCtx)
                            runOnUiThread {
                                refreshDownloadsStatus()
                                val msg = if (res.deletedChapters > 0) {
                                    "Cleared ${res.deletedChapters} downloaded chapter(s) (%.1f MB)".format(
                                        Locale.ENGLISH,
                                        res.freedBytes / (1024.0 * 1024.0)
                                    )
                                } else {
                                    "No downloaded chapters"
                                }
                                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                )
            )
        }
        inflated.findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            executor.execute {
                ImageCache.clearAll(this)
                ChapterCache.clearAll(this)
                runOnUiThread {
                    Toast.makeText(this, "Image & chapter caches cleared", Toast.LENGTH_SHORT).show()
                    refreshCacheStatus()
                }
            }
        }
        return inflated
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutoOpen(intent)
    }

    private fun handleAutoOpen(intent: Intent?) {
        if (intent == null) return
        if (handleRepoDeepLink(intent)) return

        intent.getStringExtra("auto_tab")?.trim()?.lowercase(Locale.ROOT)?.let { tab ->
            when (tab) {
                "library" -> switchTab(Tab.LIBRARY)
                "history" -> switchTab(Tab.HISTORY)
                "browse", "extensions" -> switchTab(Tab.BROWSE)
                "more", "local" -> switchTab(Tab.MORE)
            }
        }

        if (intent.getBooleanExtra(AppUpdateChecker.EXTRA_SHOW_UPDATE_DIALOG, false)) {
            intent.removeExtra(AppUpdateChecker.EXTRA_SHOW_UPDATE_DIALOG)
            val pending = AppUpdateChecker.pendingRelease
            if (pending != null) showAppUpdateDialog(pending)
            else checkAppUpdateInteractive()
            return
        }

        // auto_* demo/debug intents are debug-build only. Any third-party app can
        // target exported MainActivity, so never let them drive navigation in release.
        if (!BuildConfig.DEBUG) return

        if (intent.getBooleanExtra("auto_lib_select_demo", false)) {
            intent.removeExtra("auto_lib_select_demo")
            val entries = LibraryStore.loadAll(this).values
                .sortedWith(compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }.thenBy { if (it.unreadCount > 0) it.unreadCount else Int.MAX_VALUE }.thenBy { it.title.lowercase() })
            selectedLibraryIds.clear()
            entries.take(2).forEach { selectedLibraryIds.add(it.id) }
            lastLibSelectedPos = (entries.take(2).size - 1).coerceAtLeast(0)
            refreshUi()
            return
        }

        if (intent.getBooleanExtra("auto_focus_search", false)) {
            intent.removeExtra("auto_focus_search")
            openSearch()
            return
        }

        intent.getStringExtra("auto_search")?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
            searchOpen = true
            searchQuery = q
            etMainSearch.setText(q)
            refreshUi()
            if (currentTab == Tab.LIBRARY) runLibraryExtensionSearch(q)
            return
        }

        intent.getStringExtra("auto_quick_play")?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            val entry = LibraryStore.loadAll(this).values.firstOrNull {
                it.title.contains(query, ignoreCase = true)
            }
            if (entry != null) {
                quickPlayLibraryEntry(entry, autoShowHud = intent.getBooleanExtra("auto_show_hud", false))
            } else {
                Toast.makeText(this, "No library entry matching \"$query\"", Toast.LENGTH_LONG).show()
            }
            return
        }

        intent.getStringExtra("auto_library_title")?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            val entry = LibraryStore.loadAll(this).values.firstOrNull {
                it.title.contains(query, ignoreCase = true)
            }
            if (entry != null) {
                openLibraryEntry(
                    entry = entry,
                    autoResume = intent.getBooleanExtra("auto_resume", false),
                    autoShowHud = intent.getBooleanExtra("auto_show_hud", false)
                )
            } else {
                Toast.makeText(this, "No library entry matching \"$query\"", Toast.LENGTH_LONG).show()
            }
            return
        }

        intent.getStringExtra("auto_prefs")?.trim()?.takeIf { it.isNotEmpty() }?.let { query ->
            val allSources = ExtensionHost.listInstalled(this).flatMap { it.sources }
            val match = allSources.firstOrNull {
                it.name.contains(query, ignoreCase = true) && it.lang.equals("en", ignoreCase = true)
            } ?: allSources.firstOrNull { it.name.contains(query, ignoreCase = true) }
            if (match != null) {
                startActivity(Intent(this, SourcePreferencesActivity::class.java).apply {
                    putExtra(SourcePreferencesActivity.EXTRA_SOURCE_ID, match.id)
                    putExtra(SourcePreferencesActivity.EXTRA_SOURCE_NAME, "${match.name} Settings")
                })
            } else {
                Toast.makeText(this, "No extension matching \"$query\"", Toast.LENGTH_LONG).show()
            }
            return
        }

        val target = intent.getStringExtra("auto_open")?.trim() ?: return
        if (target.isEmpty()) return
        val exts = ExtensionHost.listInstalled(this)
        val allSources = exts.flatMap { it.sources }
        val match = allSources.firstOrNull {
            it.name.contains(target, ignoreCase = true) && it.lang.equals("en", ignoreCase = true)
        } ?: allSources.firstOrNull { it.name.contains(target, ignoreCase = true) }
        if (match != null) {
            val openFirst = intent.getBooleanExtra("auto_open_first", false)
            startActivity(Intent(this, BrowseActivity::class.java).apply {
                putExtra(BrowseActivity.EXTRA_SOURCE_ID, match.id)
                putExtra(BrowseActivity.EXTRA_SOURCE_NAME, match.name)
                if (openFirst) putExtra("auto_open_first", true)
            })
        } else {
            Toast.makeText(this, "No extension matching \"$target\"", Toast.LENGTH_LONG).show()
        }
    }

    private fun maybeAutoUpdateLibrary() {
        if (!LibraryUpdater.isAutoUpdateEnabled(this)) return
        val elapsed = System.currentTimeMillis() - LibraryUpdater.getLastAutoUpdateMs(this)
        if (elapsed < LibraryUpdater.AUTO_UPDATE_INTERVAL_MS) return
        if (isUpdatingLibrary || LibraryStore.loadAll(this).isEmpty()) return
        isUpdatingLibrary = true
        executor.execute {
            try {
                LibraryUpdater.updateAllBlocking(applicationContext)
            } finally {
                isUpdatingLibrary = false
            }
            runOnUiThread {
                if (currentTab == Tab.LIBRARY) refreshUi()
                if (currentTab == Tab.MORE) refreshAutoUpdateStatus()
            }
        }
    }

    private fun hideLibExtHits() {
        libExtSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        libExtSearchToken.incrementAndGet()
        if (::libraryAdapter.isInitialized) libraryAdapter.clearExtSection()
    }

    private fun scheduleLibraryExtensionSearch(query: String) {
        libExtSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        if (query.length < 2) {
            hideLibExtHits()
            return
        }
        val r = Runnable { runLibraryExtensionSearch(query) }
        libExtSearchRunnable = r
        mainHandler.postDelayed(r, 450L)
    }

    private fun collectGlobalSearchSources(): List<CatalogueSource> {
        val seenIds = mutableSetOf<Long>()
        val result = mutableListOf<CatalogueSource>()
        for (ext in ProfileManager.getVisibleExtensions(this, ExtensionHost.listInstalled(this))) {
            val catalogue = ext.sources.filterIsInstance<CatalogueSource>()
            if (catalogue.isEmpty()) continue
            val en = catalogue.filter { it.lang.equals("en", ignoreCase = true) }
            val pick = if (en.isNotEmpty()) en else catalogue
            for (src in pick) {
                if (seenIds.add(src.id)) {
                    result.add(src)
                }
            }
        }
        return result
    }

    private fun runLibraryExtensionSearch(query: String) {
        val token = libExtSearchToken.incrementAndGet()
        val sources = collectGlobalSearchSources()
        if (sources.isEmpty()) return

        val allLibIds = LibraryStore.loadAll(this).keys
        val shownLibIds = displayedLibraryEntries.map { it.id }.toSet()
        libraryAdapter.submitExtSection("SEARCHING EXTENSIONS...", emptyList(), query, allLibIds)

        // Cancel any in-flight search from a previous token.
        activeSearchPool?.shutdownNow()
        activeSearchLatch = null

        searchExecutor.execute {
            val pool = Executors.newFixedThreadPool(minOf(3, sources.size))
            activeSearchPool = pool
            val latch = CountDownLatch(sources.size)
            activeSearchLatch = latch
            val hits = java.util.Collections.synchronizedList(mutableListOf<GlobalSearchHit>())
            val seenKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val doneCount = AtomicInteger(0)
            for (src in sources) {
                pool.execute {
                    runCatching {
                        val mp = runBlocking {
                            withTimeout(25_000L) {
                                src.getSearchManga(1, query, src.getFilterList())
                            }
                        }
                        for (m in mp.mangas.take(12)) {
                            val norm = ProgressStore.normalizeId(m.title)
                            if (norm in shownLibIds) continue
                            if (seenKeys.add("${src.id}|${m.url}")) {
                                hits.add(GlobalSearchHit(src.id, src.name, m))
                            }
                        }
                    }
                    val done = doneCount.incrementAndGet()
                    val snapshot = hits.toList().sortedByDescending {
                        FuzzyMatcher.match(it.manga.title, query)?.score ?: 0
                    }
                    runOnUiThread {
                        if (token != libExtSearchToken.get() || currentTab != Tab.LIBRARY || searchQuery != query) {
                            return@runOnUiThread
                        }
                        val header = when {
                            done < sources.size -> "SEARCHING EXTENSIONS ($done/${sources.size}) · ${snapshot.size}"
                            snapshot.isEmpty() -> "NO EXTENSION RESULTS FOR \"${query.uppercase()}\""
                            else -> "FROM EXTENSIONS (${snapshot.size})"
                        }
                        libraryAdapter.submitExtSection(header, snapshot, query, allLibIds)
                    }
                    latch.countDown()
                }
            }
            try {
                latch.await(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                pool.shutdownNow()
                if (activeSearchPool === pool) activeSearchPool = null
                if (activeSearchLatch === latch) activeSearchLatch = null
            }
        }
    }

    private fun openSearchHit(hit: GlobalSearchHit) {
        ExtensionHost.pendingManga = hit.manga
        startActivity(Intent(this, MangaDetailActivity::class.java).apply {
            putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, hit.sourceId)
            putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, hit.sourceName)
            putExtra(MangaDetailActivity.EXTRA_MANGA_URL, hit.manga.url)
            putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, hit.manga.title)
            putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, hit.manga.description ?: "")
            putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, hit.manga.thumbnail_url ?: "")
            putExtra(MangaDetailActivity.EXTRA_MANGA_MEMO, hit.manga.memo?.toString() ?: "")
        })
    }

    private fun openExtension(ext: InstalledExtension) {
        if (ext.sources.isEmpty()) {
            Toast.makeText(this, ext.status, Toast.LENGTH_LONG).show()
            return
        }
        val enSources = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
        val candidates = if (enSources.isNotEmpty()) enSources else ext.sources
        if (candidates.size == 1) {
            val s = candidates.first()
            startActivity(Intent(this, BrowseActivity::class.java).apply {
                putExtra(BrowseActivity.EXTRA_SOURCE_ID, s.id)
                putExtra(BrowseActivity.EXTRA_SOURCE_NAME, s.name)
            })
        } else {
            UiSheet.showActionSheet(
                this,
                ext.name,
                candidates.map { s ->
                    SheetAction("${s.name} (${s.lang.uppercase()})") {
                        startActivity(Intent(this, BrowseActivity::class.java).apply {
                            putExtra(BrowseActivity.EXTRA_SOURCE_ID, s.id)
                            putExtra(BrowseActivity.EXTRA_SOURCE_NAME, s.name)
                        })
                    }
                }
            )
        }
    }

    private fun openExtensionSettings(ext: InstalledExtension) {
        val enSources = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
        val s = (if (enSources.isNotEmpty()) enSources else ext.sources).firstOrNull()
        if (s is ConfigurableSource) {
            startActivity(Intent(this, SourcePreferencesActivity::class.java).apply {
                putExtra(SourcePreferencesActivity.EXTRA_SOURCE_ID, s.id)
                putExtra(SourcePreferencesActivity.EXTRA_SOURCE_NAME, "${s.name} Settings")
            })
        } else {
            Toast.makeText(this, "No settings for ${ext.name}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun uninstallExtension(ext: InstalledExtension) {
        if (ProfileManager.isHomeworkMode) {
            ProfileManager.pauseAutoLockForInstall(this, null)
        }
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${ext.pkgName}"))
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, "Cannot uninstall: ${it.message}", Toast.LENGTH_SHORT).show() }
    }

    private fun loadRepoExtensionsIfNeeded(forceRefresh: Boolean = false) {
        if (repoLoading) return
        if (ExtensionRepoClient.getRepos(this).isEmpty()) return
        if (!forceRefresh && cachedRepoExtensions.isNotEmpty()) return
        repoLoading = true
        if (currentTab == Tab.BROWSE && !globalSearchActive) refreshUi()
        executor.execute {
            val list = ExtensionRepoClient.fetchAllCached(applicationContext, forceRefresh)
            runOnUiThread {
                repoLoading = false
                cachedRepoExtensions = list
                if (currentTab == Tab.BROWSE && !globalSearchActive) refreshUi()
            }
        }
    }

    private val globalSearchToken = AtomicInteger(0)

    private fun runGlobalSearch(query: String) {
        val sources = collectGlobalSearchSources()
        if (sources.isEmpty()) {
            Toast.makeText(this, "No extensions installed", Toast.LENGTH_SHORT).show()
            return
        }
        val token = globalSearchToken.incrementAndGet()
        globalSearchActive = true
        btnGlobalSearchCta.visibility = View.GONE
        tvUpdateBanner.visibility = View.VISIBLE
        tvUpdateBanner.setOnClickListener(null)
        tvUpdateBanner.text = "Searching 0/${sources.size} source(s) for \"$query\"..."
        tvEmptyState.visibility = View.GONE
        if (rvBrowseTab.layoutManager !is GridLayoutManager) {
            rvBrowseTab.layoutManager = GridLayoutManager(this, 3)
        }
        rvBrowseTab.adapter = globalSearchAdapter
        globalSearchAdapter.submit(emptyList(), query)

        // Cancel any in-flight search from a previous token.
        activeSearchPool?.shutdownNow()
        activeSearchLatch = null

        searchExecutor.execute {
            val pool = Executors.newFixedThreadPool(minOf(4, sources.size))
            activeSearchPool = pool
            val latch = CountDownLatch(sources.size)
            activeSearchLatch = latch
            val hits = java.util.Collections.synchronizedList(mutableListOf<GlobalSearchHit>())
            val doneCount = AtomicInteger(0)
            val failCount = AtomicInteger(0)
            for (src in sources) {
                pool.execute {
                    val outcome = runCatching {
                        runBlocking {
                            withTimeout(25_000L) {
                                val filters = runCatching { src.getFilterList() }
                                    .getOrElse { eu.kanade.tachiyomi.source.model.FilterList() }
                                src.getSearchManga(1, query, filters)
                            }
                        }
                    }
                    val mp = outcome.getOrNull()
                    if (mp != null) {
                        for (m in mp.mangas.take(10)) {
                            hits.add(GlobalSearchHit(src.id, src.name, m))
                        }
                    } else {
                        failCount.incrementAndGet()
                        android.util.Log.w("TinyMangaSearch", "Global search failed for ${src.name}", outcome.exceptionOrNull())
                    }
                    val done = doneCount.incrementAndGet()
                    val snapshot = hits.toList().sortedByDescending {
                        FuzzyMatcher.match(it.manga.title, query)?.score ?: 0
                    }
                    runOnUiThread {
                        if (token != globalSearchToken.get() || !globalSearchActive) return@runOnUiThread
                        globalSearchAdapter.submit(snapshot, query)
                        val failed = failCount.get()
                        val failNote = if (failed > 0) " · $failed failed" else ""
                        if (done < sources.size) {
                            tvUpdateBanner.visibility = View.VISIBLE
                            tvUpdateBanner.text = "Searching $done/${sources.size} sources · ${snapshot.size} results$failNote"
                        } else {
                            tvUpdateBanner.visibility = if (snapshot.isEmpty() || failed > 0) View.VISIBLE else View.GONE
                            tvUpdateBanner.text = "${snapshot.size} result(s) across ${sources.size} source(s)$failNote"
                            tvEmptyState.visibility = if (snapshot.isEmpty()) View.VISIBLE else View.GONE
                            tvEmptyState.text = "No results for \"$query\" across ${sources.size} source(s)."
                        }
                    }
                    latch.countDown()
                }
            }
            try {
                latch.await(20, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                pool.shutdownNow()
                if (activeSearchPool === pool) activeSearchPool = null
                if (activeSearchLatch === latch) activeSearchLatch = null
            }
        }
    }

    private fun showRepoDialog() {
        val repos = ExtensionRepoClient.getRepos(this)
        val actions = mutableListOf(SheetAction("Add repo URL (index.pb)") { promptAddRepoUrl() })
        if (repos.isNotEmpty()) {
            actions.add(SheetAction("Refresh repo list") { loadRepoExtensionsIfNeeded(forceRefresh = true) })
        }
        repos.forEach { repo ->
            actions.add(SheetAction("Remove: $repo", destructive = true) {
                ExtensionRepoClient.removeRepo(this, repo)
                cachedRepoExtensions = emptyList()
                refreshUi()
            })
        }
        UiSheet.showActionSheet(this, "Extension Repos", actions)
    }

    private fun handleRepoDeepLink(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_VIEW) return false
        val data = intent.data ?: return false
        val schemeOk = data.scheme.equals("mihon", ignoreCase = true) ||
            data.scheme.equals("tachiyomi", ignoreCase = true)
        val hostOk = data.host.equals("extension-store", ignoreCase = true) ||
            data.host.equals("add-repo", ignoreCase = true)
        if (!schemeOk || !hostOk) return false

        val rawUrl = data.getQueryParameter("url")?.trim().orEmpty()
        intent.data = null
        if (!rawUrl.startsWith("http://", ignoreCase = true) &&
            !rawUrl.startsWith("https://", ignoreCase = true)
        ) {
            Toast.makeText(this, "Invalid repo URL", Toast.LENGTH_SHORT).show()
            return true
        }

        switchTab(Tab.BROWSE)
        val normalized = ExtensionRepoClient.normalizeRepoUrl(rawUrl)
        if (normalized in ExtensionRepoClient.getRepos(this)) {
            Toast.makeText(this, "Repo already added — refreshing...", Toast.LENGTH_SHORT).show()
            loadRepoExtensionsIfNeeded(forceRefresh = true)
            return true
        }

        AlertDialog.Builder(this)
            .setTitle("Add Extension Repo?")
            .setMessage("Add this extension repo to tiny-manga?\n\n$normalized")
            .setPositiveButton("Add") { _, _ ->
                ExtensionRepoClient.addRepo(this, normalized)
                cachedRepoExtensions = emptyList()
                loadRepoExtensionsIfNeeded(forceRefresh = true)
                Toast.makeText(this, "Repo added — loading extensions...", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
        return true
    }

    private fun promptAddRepoUrl() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, (12 * d).toInt())
        }
        body.addView(TextView(this).apply {
            text = "ADD REPO URL"
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            letterSpacing = 0.12f
            setTextColor(0xFF71717A.toInt())
            setPadding(0, 0, 0, (10 * d).toInt())
        })
        val input = EditText(this).apply {
            hint = "https://.../index.pb"
            setTextColor(0xFFFAFAFA.toInt())
            setHintTextColor(0xFF52525B.toInt())
            setBackgroundResource(R.drawable.bg_input)
            textSize = 12.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (12 * d).toInt() }
        }
        body.addView(input)
        lateinit var dialog: android.app.Dialog
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            addView(Button(this@MainActivity).apply {
                text = "CANCEL"
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(0xFFA1A1AA.toInt())
                setBackgroundResource(R.drawable.bg_btn)
                minWidth = 0
                setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * d).toInt()).apply {
                    marginEnd = (8 * d).toInt()
                }
                setOnClickListener { dialog.dismiss() }
            })
            addView(Button(this@MainActivity).apply {
                text = "ADD"
                textSize = 10.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(0xFF000000.toInt())
                setBackgroundResource(R.drawable.bg_btn_primary)
                minWidth = 0
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * d).toInt())
                setOnClickListener {
                    val url = input.text?.toString()?.trim().orEmpty()
                    if (url.startsWith("http")) {
                        ExtensionRepoClient.addRepo(this@MainActivity, url)
                        cachedRepoExtensions = emptyList()
                        loadRepoExtensionsIfNeeded(forceRefresh = true)
                        Toast.makeText(this@MainActivity, "Repo added — loading extensions...", Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    } else {
                        Toast.makeText(this@MainActivity, "Enter a valid http(s) URL", Toast.LENGTH_SHORT).show()
                    }
                }
            })
        }
        body.addView(btnRow)
        dialog = UiSheet.createBottomSheet(this, body)
        dialog.show()
        input.post { showKeyboard(input) }
    }

    private fun downloadAndInstall(item: RepoExtensionItem) {
        Toast.makeText(this, "Downloading ${item.name}...", Toast.LENGTH_SHORT).show()
        executor.execute {
            val res = ExtensionRepoClient.downloadApk(this, item)
            runOnUiThread {
                val apk = res.getOrNull()
                if (apk == null) {
                    Toast.makeText(this, "Download failed: ${res.exceptionOrNull()?.message.orEmpty()}", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
                if (ProfileManager.isHomeworkMode) {
                    ProfileManager.pauseAutoLockForInstall(this, item.pkg)
                }
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runCatching { startActivity(installIntent) }
                    .onFailure { Toast.makeText(this, "Cannot launch installer: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun quickPlayLibraryEntry(entry: LibraryEntry, autoShowHud: Boolean) {
        val cached = ChapterCache.load(this, entry.sourceId, entry.mangaUrl)
        if (cached != null && cached.chapters.isNotEmpty()) {
            val target = SourceChapterFetcher.pickResumeChapter(cached.chapters) {
                SourceChapterFetcher.isChapterRead(it, entry.readChapterUrls, entry.readChapterKeys)
            }
            if (target != null) {
                val realIdx = cached.chapters.indexOf(target).coerceAtLeast(0)
                val chapterRefs = cached.chapters.map { ChapterSessionStore.ChapterRef(it.url, it.name, it.memo?.toString()) }
                val sessionToken = System.currentTimeMillis().toString()
                ChapterSessionStore.put(sessionToken, chapterRefs)
                val offlineUri = ChapterDownloader.getCachedChapterUri(entry.title, target.name)
                startActivity(Intent(this, ReaderActivity::class.java).apply {
                    if (offlineUri != null) {
                        putExtra(ReaderActivity.EXTRA_URI, offlineUri.toString())
                        putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                    }
                    putExtra(ReaderActivity.EXTRA_SOURCE_ID, entry.sourceId)
                    putExtra(ReaderActivity.EXTRA_SOURCE_NAME, entry.sourceName)
                    putExtra(ReaderActivity.EXTRA_MANGA_URL, entry.mangaUrl)
                    putExtra(ReaderActivity.EXTRA_MANGA_THUMB, entry.thumbnailUrl ?: "")
                    putExtra(ReaderActivity.EXTRA_CHAPTER_URL, target.url)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, target.name)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, target.memo?.toString() ?: "")
                    putExtra(ReaderActivity.EXTRA_MANGA_TITLE, entry.title)
                    putExtra(ReaderActivity.EXTRA_SESSION_TOKEN, sessionToken)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, realIdx)
                    putExtra(ReaderActivity.EXTRA_FROM_DETAIL, false)
                    if (autoShowHud) putExtra("auto_show_hud", true)
                })
                return
            }
        }
        Toast.makeText(this, "Resuming ${entry.title}...", Toast.LENGTH_SHORT).show()
        openLibraryEntry(entry, autoResume = true, autoShowHud = autoShowHud)
    }

    private fun batchUpdateSelectedLibrary() {
        val lib = LibraryStore.loadAll(this)
        val targets = selectedLibraryIds.mapNotNull { lib[it] }
        selectedLibraryIds.clear()
        lastLibSelectedPos = -1
        refreshUi()
        if (targets.isEmpty() || isUpdatingLibrary) return
        isUpdatingLibrary = true
        tvUpdateBanner.visibility = View.VISIBLE
        tvUpdateBanner.text = "Updating ${targets.size} selected: 0/${targets.size} · TAP TO CANCEL"
        tvUpdateBanner.setOnClickListener {
            LibraryUpdater.cancelUpdate()
            tvUpdateBanner.text = "Cancelling update..."
        }
        executor.execute {
            val summary = LibraryUpdater.updateEntriesBlocking(applicationContext, targets) { done, count ->
                if (!LibraryUpdater.isCancelled()) {
                    runOnUiThread { tvUpdateBanner.text = "Updating ${targets.size} selected: $done/$count · TAP TO CANCEL" }
                }
            }
            isUpdatingLibrary = false
            runOnUiThread {
                tvUpdateBanner.setOnClickListener(null)
                tvUpdateBanner.visibility = View.GONE
                AppUpdateChecker.pendingRelease?.let { info ->
                    tvUpdateBanner.visibility = View.VISIBLE
                    tvUpdateBanner.text = "UPDATE AVAILABLE: ${info.tagName} — TAP TO INSTALL"
                    tvUpdateBanner.setOnClickListener { showAppUpdateDialog(info) }
                }
                refreshUi()
                val msg = when {
                    summary.cancelled -> "Update cancelled"
                    summary.foundNew > 0 -> "Found ${summary.foundNew} new chapter(s)"
                    else -> "All caught up"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun batchMarkSelectedLibraryRead() {
        val lib = LibraryStore.loadAll(this)
        val targets = selectedLibraryIds.mapNotNull { lib[it] }
        targets.forEach { entry ->
            val cached = ChapterCache.load(this, entry.sourceId, entry.mangaUrl)
            if (cached != null && cached.chapters.isNotEmpty()) {
                LibraryStore.markChaptersRead(
                    context = this,
                    seriesId = entry.id,
                    chapters = cached.chapters.map { it.url to it.name },
                    read = true,
                    chapterNumbers = cached.chapters.map { it.chapter_number },
                    exactKnownChapters = cached.chapters.size,
                    exactUnreadCount = 0
                )
            } else {
                LibraryStore.upsert(this, entry.copy(unreadCount = 0, updatedAt = ProgressStore.nowIso()))
            }
        }
        selectedLibraryIds.clear()
        lastLibSelectedPos = -1
        refreshUi()
        Toast.makeText(this, "Marked ${targets.size} manga read", Toast.LENGTH_SHORT).show()
    }

    private fun showUndoHistoryBanner(removed: List<ReadingProgress>) {
        if (removed.isEmpty()) return
        hideUndoHistoryRunnable?.let { mainHandler.removeCallbacks(it) }
        undoHistorySnapshot = removed
        tvUndoHistoryMsg.text = if (removed.size == 1) "REMOVED 1 ITEM" else "CLEARED ${removed.size} ITEMS"
        undoHistoryBar.animate().cancel()
        undoHistoryBar.alpha = 0f
        undoHistoryBar.visibility = View.VISIBLE
        undoHistoryBar.animate().alpha(1f).setDuration(140L).start()
        val r = Runnable {
            undoHistoryBar.animate().alpha(0f).setDuration(180L).withEndAction {
                undoHistoryBar.visibility = View.GONE
                undoHistoryBar.alpha = 1f
                undoHistorySnapshot = emptyList()
            }.start()
        }
        hideUndoHistoryRunnable = r
        mainHandler.postDelayed(r, 3000L)
    }

    private fun hideUndoHistoryBanner() {
        hideUndoHistoryRunnable?.let { mainHandler.removeCallbacks(it) }
        hideUndoHistoryRunnable = null
        undoHistoryBar.animate().cancel()
        undoHistoryBar.visibility = View.GONE
        undoHistoryBar.alpha = 1f
        undoHistorySnapshot = emptyList()
    }

    private fun batchRemoveSelectedHistory() {
        val ids = selectedHistoryIds.toSet()
        if (ids.isEmpty()) return
        val snapshot = ProgressStore.loadAll(this).values.filter { it.id in ids }
        ProgressStore.removeAll(this, ids)
        selectedHistoryIds.clear()
        lastHistSelectedPos = -1
        refreshUi()
        showUndoHistoryBanner(snapshot)
    }

    private fun batchRemoveSelectedLibrary() {
        val ids = selectedLibraryIds.toList()
        if (ids.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Remove ${ids.size} manga?")
            .setMessage("Remove the selected manga from your Library?")
            .setPositiveButton("Remove") { _, _ ->
                ids.forEach { LibraryStore.remove(this, it) }
                selectedLibraryIds.clear()
                lastLibSelectedPos = -1
                refreshUi()
                Toast.makeText(this, "Removed ${ids.size} manga", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openLibraryEntry(
        entry: LibraryEntry,
        autoResume: Boolean = false,
        autoShowHud: Boolean = false
    ) {
        startActivity(Intent(this, MangaDetailActivity::class.java).apply {
            putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, entry.sourceId)
            putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, entry.sourceName)
            putExtra(MangaDetailActivity.EXTRA_MANGA_URL, entry.mangaUrl)
            putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, entry.title)
            putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, entry.thumbnailUrl ?: "")
            if (autoResume) putExtra("auto_resume", true)
            if (autoShowHud) putExtra("auto_show_hud", true)
            if (intent.getBooleanExtra("auto_select_demo", false)) {
                intent.removeExtra("auto_select_demo")
                putExtra("auto_select_demo", true)
            }
        })
    }

    private fun openHistoryItem(item: ReadingProgress, autoResume: Boolean) {
        val libEntry = LibraryStore.loadAll(this)[item.id]
        if (libEntry != null) {
            if (autoResume) {
                quickPlayLibraryEntry(libEntry, autoShowHud = false)
            } else {
                openLibraryEntry(libEntry, autoResume = false)
            }
            return
        }
        if (item.sourceId != -1L && item.mangaUrl.isNotBlank()) {
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, item.sourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, item.sourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, item.mangaUrl)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, item.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, item.thumbnailUrl ?: "")
                if (autoResume) putExtra("auto_resume", true)
            })
            return
        }
        Toast.makeText(
            this,
            "Source info unavailable — re-import backup or open from Library",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun checkLibraryUpdates() {
        swipeRefreshLibrary.isRefreshing = false
        if (isUpdatingLibrary) {
            Toast.makeText(this, "Update already running...", Toast.LENGTH_SHORT).show()
            return
        }
        val total = LibraryStore.loadAll(this).size
        if (total == 0) {
            Toast.makeText(this, "Library is empty", Toast.LENGTH_SHORT).show()
            return
        }
        isUpdatingLibrary = true
        tvUpdateBanner.visibility = View.VISIBLE
        tvUpdateBanner.text = "Updating library: 0/$total · TAP TO CANCEL"
        tvUpdateBanner.setOnClickListener {
            LibraryUpdater.cancelUpdate()
            tvUpdateBanner.text = "Cancelling update..."
        }
        executor.execute {
            val summary = try {
                LibraryUpdater.updateAllBlocking(applicationContext) { done, count ->
                    if (!LibraryUpdater.isCancelled()) {
                        runOnUiThread {
                            tvUpdateBanner.text = "Updating library: $done/$count · TAP TO CANCEL"
                        }
                    }
                }
            } finally {
                isUpdatingLibrary = false
            }
            runOnUiThread {
                swipeRefreshLibrary.isRefreshing = false
                tvUpdateBanner.setOnClickListener(null)
                tvUpdateBanner.visibility = View.GONE
                AppUpdateChecker.pendingRelease?.let { info ->
                    tvUpdateBanner.visibility = View.VISIBLE
                    tvUpdateBanner.text = "UPDATE AVAILABLE: ${info.tagName} — TAP TO INSTALL"
                    tvUpdateBanner.setOnClickListener { showAppUpdateDialog(info) }
                }
                refreshUi()
                val msg = if (summary.cancelled) {
                    "Update cancelled"
                } else {
                    buildString {
                        append(if (summary.foundNew > 0) "Found ${summary.foundNew} new chapter(s)" else "All caught up")
                        if (summary.missingSources > 0) append(" (${summary.missingSources} missing source)")
                    }
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val wasFirstResume = !hasResumedOnce
        hasResumedOnce = true

        val selCount = selectedLibraryIds.size + selectedHistoryIds.size
        val stateUnchanged = currentTab != Tab.MORE &&
            lastRenderedTab == currentTab &&
            lastRenderedLibVer == LibraryStore.version &&
            lastRenderedProgVer == ProgressStore.version &&
            lastRenderedExtVer == ExtensionHost.version &&
            lastRenderedHw == ProfileManager.isHomeworkMode &&
            lastRenderedSearchOpen == searchOpen &&
            lastRenderedQuery == searchQuery &&
            lastRenderedSelCount == selCount

        if (!stateUnchanged) {
            refreshUi()
        } else {
            updateSearchKeyboardDock()
        }

        val shouldScanExtensions = wasFirstResume ||
            ExtensionHost.consumeDirtyOrStale(
                maxAgeMs = if (currentTab == Tab.BROWSE) 60_000L else Long.MAX_VALUE
            ) ||
            ProfileManager.isAutoLockPausedForInstall()

        if (shouldScanExtensions) {
            ExtensionHost.refreshAsync(applicationContext, forceRefresh = !wasFirstResume) { next, changed ->
                ProfileManager.onMainResumedAfterInstall(applicationContext, next)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed &&
                        (changed || ExtensionHost.version != lastRenderedExtVer)
                    ) {
                        refreshUi()
                    }
                }
            }
        }
        if (currentTab == Tab.BROWSE) loadRepoExtensionsIfNeeded(forceRefresh = false)
    }

    private fun updateSearchKeyboardDock() {
        val selecting = (currentTab == Tab.LIBRARY && selectedLibraryIds.isNotEmpty()) ||
            (currentTab == Tab.HISTORY && selectedHistoryIds.isNotEmpty())
        val showSearch = currentTab != Tab.MORE && searchOpen && !selecting
        val dockOverKeyboard = showSearch && isImeVisible && currentImeBottom > 0
        mainBottomNav.visibility = if (selecting || dockOverKeyboard) View.GONE else View.VISIBLE
        val targetBottom = if (dockOverKeyboard) currentImeBottom else 0
        if (mainSearchDock.paddingBottom != targetBottom) {
            mainSearchDock.setPadding(
                mainSearchDock.paddingLeft,
                mainSearchDock.paddingTop,
                mainSearchDock.paddingRight,
                targetBottom
            )
        }
    }

    override fun onDestroy() {
        ProfileManager.removeListener(profileListener)
        hideUndoHistoryRunnable?.let { mainHandler.removeCallbacks(it) }
        libExtSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        executor.shutdownNow()
        imageExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun exitBrowseGlobalSearch() {
        globalSearchToken.incrementAndGet()
        globalSearchActive = false
        tvUpdateBanner.visibility = View.GONE
        if (rvBrowseTab.layoutManager is GridLayoutManager) {
            rvBrowseTab.layoutManager = LinearLayoutManager(this)
        }
        if (rvBrowseTab.adapter !== browseAdapter) {
            rvBrowseTab.adapter = browseAdapter
        }
    }

    private fun openSearch() {
        if (currentTab == Tab.MORE) return
        searchOpen = true
        refreshUi()
        etMainSearch.post { showKeyboard(etMainSearch) }
    }

    private fun closeSearch() {
        searchOpen = false
        searchQuery = ""
        etMainSearch.setText("")
        btnGlobalSearchCta.visibility = View.GONE
        if (globalSearchActive || currentTab == Tab.BROWSE) {
            exitBrowseGlobalSearch()
        }
        hideLibExtHits()
        etMainSearch.clearFocus()
        hideKeyboard(etMainSearch)
        refreshUi()
    }

    private fun resumeLastUnfinishedHistory() {
        val history = ProgressStore.loadAll(this).values.sortedByDescending { it.updatedAt }
        if (history.isEmpty()) {
            Toast.makeText(this, "No reading history yet", Toast.LENGTH_SHORT).show()
            return
        }
        val libMap = LibraryStore.loadAll(this)
        fun isProgressChapterRead(item: ReadingProgress, lib: LibraryEntry?): Boolean {
            if (lib == null) return false
            val tmp = eu.kanade.tachiyomi.source.model.SChapter.create().apply {
                url = item.chapterUrl
                name = item.chapter
                chapter_number = -1f
            }
            return SourceChapterFetcher.isChapterRead(tmp, lib.readChapterUrls, lib.readChapterKeys)
        }

        fun isUnfinished(index: Int, item: ReadingProgress, lib: LibraryEntry?): Boolean {
            if (item.totalPages > 0) {
                return item.totalPages > 1 && item.page < item.totalPages - 1
            }
            return if (lib != null) {
                !isProgressChapterRead(item, lib)
            } else {
                index == 0
            }
        }

        val unfinished = history.withIndex()
            .firstOrNull { (idx, item) -> isUnfinished(idx, item, libMap[item.id]) }
            ?.value
        if (unfinished != null) {
            resumeExactHistoryItem(unfinished, libMap[unfinished.id])
            return
        }

        val nextWithUnread = history.firstOrNull { (libMap[it.id]?.unreadCount ?: 0) > 0 }
        if (nextWithUnread != null) {
            openHistoryItem(nextWithUnread, autoResume = true)
            return
        }

        Toast.makeText(this, "No unfinished chapters in history", Toast.LENGTH_SHORT).show()
    }

    private fun resumeExactHistoryItem(item: ReadingProgress, lib: LibraryEntry?) {
        val srcId = if (item.sourceId != -1L) item.sourceId else (lib?.sourceId ?: -1L)
        val srcName = item.sourceName.ifBlank { lib?.sourceName.orEmpty() }
        val mUrl = item.mangaUrl.ifBlank { lib?.mangaUrl.orEmpty() }
        val thumb = item.thumbnailUrl ?: lib?.thumbnailUrl

        if (srcId != -1L && mUrl.isNotBlank()) {
            val cached = ChapterCache.load(this, srcId, mUrl)
            if (cached != null && cached.chapters.isNotEmpty()) {
                val target = cached.chapters.firstOrNull {
                    item.chapterUrl.isNotBlank() && it.url == item.chapterUrl
                } ?: cached.chapters.firstOrNull {
                    ProgressStore.normalizeId(it.name) == ProgressStore.normalizeId(item.chapter)
                }
                if (target != null) {
                    val realIdx = cached.chapters.indexOf(target).coerceAtLeast(0)
                    val chapterRefs = cached.chapters.map { ChapterSessionStore.ChapterRef(it.url, it.name, it.memo?.toString()) }
                    val sessionToken = System.currentTimeMillis().toString()
                    ChapterSessionStore.put(sessionToken, chapterRefs)
                    val offlineUri = ChapterDownloader.getCachedChapterUri(item.title, target.name)
                    startActivity(Intent(this, ReaderActivity::class.java).apply {
                        if (offlineUri != null) {
                            putExtra(ReaderActivity.EXTRA_URI, offlineUri.toString())
                            putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                        }
                        putExtra(ReaderActivity.EXTRA_SOURCE_ID, srcId)
                        putExtra(ReaderActivity.EXTRA_SOURCE_NAME, srcName)
                        putExtra(ReaderActivity.EXTRA_MANGA_URL, mUrl)
                        putExtra(ReaderActivity.EXTRA_MANGA_THUMB, thumb ?: "")
                        putExtra(ReaderActivity.EXTRA_CHAPTER_URL, target.url)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, target.name)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, target.memo?.toString() ?: "")
                        putExtra(ReaderActivity.EXTRA_MANGA_TITLE, item.title)
                        putExtra(ReaderActivity.EXTRA_SESSION_TOKEN, sessionToken)
                        putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, realIdx)
                        putExtra(ReaderActivity.EXTRA_FROM_DETAIL, false)
                    })
                    return
                }
            }
            if (item.chapterUrl.isNotBlank()) {
                startActivity(Intent(this, ReaderActivity::class.java).apply {
                    putExtra(ReaderActivity.EXTRA_SOURCE_ID, srcId)
                    putExtra(ReaderActivity.EXTRA_SOURCE_NAME, srcName)
                    putExtra(ReaderActivity.EXTRA_MANGA_URL, mUrl)
                    putExtra(ReaderActivity.EXTRA_MANGA_THUMB, thumb ?: "")
                    putExtra(ReaderActivity.EXTRA_CHAPTER_URL, item.chapterUrl)
                    putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, item.chapter)
                    putExtra(ReaderActivity.EXTRA_MANGA_TITLE, item.title)
                    putExtra(ReaderActivity.EXTRA_FROM_DETAIL, false)
                })
                return
            }
        } else if (!item.localUri.isNullOrBlank()) {
            startActivity(Intent(this, ReaderActivity::class.java).apply {
                putExtra(ReaderActivity.EXTRA_URI, item.localUri)
                putExtra(ReaderActivity.EXTRA_IS_TREE, false)
                putExtra(ReaderActivity.EXTRA_MANGA_TITLE, item.title)
                putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, item.chapter)
            })
            return
        }

        openHistoryItem(item, autoResume = true)
    }

    private fun switchTab(tab: Tab) {
        if (currentTab == tab) {
            when (tab) {
                Tab.LIBRARY -> if (selectedLibraryIds.isEmpty() && rvLibrary.canScrollVertically(-1)) {
                    rvLibrary.smoothScrollToPosition(0)
                }
                Tab.HISTORY -> if (rvRecent.canScrollVertically(-1)) {
                    rvRecent.smoothScrollToPosition(0)
                }
                Tab.BROWSE -> if (rvBrowseTab.canScrollVertically(-1)) {
                    rvBrowseTab.smoothScrollToPosition(0)
                }
                Tab.MORE -> Unit
            }
            return
        }
        currentTab = tab
        LastScreenStore.saveMainTab(this, tab.name)
        if (tab != Tab.BROWSE && globalSearchActive) {
            exitBrowseGlobalSearch()
        }
        if (tab != Tab.LIBRARY) {
            hideLibExtHits()
            selectedLibraryIds.clear()
            lastLibSelectedPos = -1
        }
        if (tab != Tab.HISTORY) {
            selectedHistoryIds.clear()
            lastHistSelectedPos = -1
        }
        if (searchOpen && tab == Tab.MORE) {
            etMainSearch.clearFocus()
            hideKeyboard(etMainSearch)
        }
        refreshUi()
        if (tab == Tab.BROWSE) loadRepoExtensionsIfNeeded(forceRefresh = false)
    }

    private fun refreshBackupStatus() {
        if (panelMore == null) return
        tvStorageStatus.text = if (StorageManager.hasStorageFolder(this)) {
            "${StorageManager.getStorageLabel(this)} · autobackup/ & downloads/"
        } else {
            "Not set — tap below to choose a folder"
        }
        val enabled = BackupManager.isAutoBackupEnabled(this)
        btnToggleAutoBackup.text = "AUTO-BACKUP (24H): ${if (enabled) "ON" else "OFF"}"
        val lastMs = BackupManager.getLastBackupMs(this)
        tvBackupStatus.text = if (lastMs > 0L) {
            val fmt = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH)
            val txt = Instant.ofEpochMilli(lastMs).atZone(ZoneId.systemDefault()).format(fmt)
            "Last backup: $txt · Every 24 hours"
        } else {
            "Auto-backup every 24 hours"
        }
    }

    private fun refreshAppUpdateStatus() {
        if (panelMore == null) return
        val pending = AppUpdateChecker.pendingRelease
        tvAppUpdateStatus.text = if (pending != null) {
            "Update available: ${pending.tagName} (current v${BuildConfig.VERSION_NAME})"
        } else {
            "v${BuildConfig.VERSION_NAME} · GitHub Releases"
        }
    }

    private fun requestNotifPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val prefs = getSharedPreferences("tiny_manga_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("asked_notif_perm", false)) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            prefs.edit().putBoolean("asked_notif_perm", true).apply()
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun checkAppUpdateSilently() {
        executor.execute {
            val res = AppUpdateChecker.checkLatestRelease(applicationContext, force = false)
            val info = res.getOrNull() ?: return@execute
            runOnUiThread {
                tvUpdateBanner.visibility = View.VISIBLE
                tvUpdateBanner.text = "UPDATE AVAILABLE: ${info.tagName} — TAP TO INSTALL"
                tvUpdateBanner.setOnClickListener { showAppUpdateDialog(info) }
                if (currentTab == Tab.MORE) refreshAppUpdateStatus()
            }
        }
    }

    private fun checkAppUpdateInteractive() {
        tvAppUpdateStatus.text = "Checking GitHub Releases..."
        executor.execute {
            val res = AppUpdateChecker.checkLatestRelease(applicationContext, force = true)
            runOnUiThread {
                refreshAppUpdateStatus()
                val info = res.getOrNull()
                when {
                    res.isFailure -> Toast.makeText(
                        this,
                        "Update check failed: ${res.exceptionOrNull()?.message.orEmpty()}",
                        Toast.LENGTH_SHORT
                    ).show()
                    info != null -> showAppUpdateDialog(info)
                    else -> Toast.makeText(
                        this,
                        "Up to date (v${BuildConfig.VERSION_NAME})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showAppUpdateDialog(info: AppReleaseInfo) {
        val msg = info.notes.ifBlank { "A new version (${info.tagName}) is available on GitHub Releases." }
        AlertDialog.Builder(this)
            .setTitle("Update ${info.tagName}")
            .setMessage(msg)
            .setPositiveButton(if (info.apkUrl != null) "Download & Install" else "Open GitHub") { _, _ ->
                if (info.apkUrl != null) {
                    Toast.makeText(this, "Downloading ${info.tagName}...", Toast.LENGTH_SHORT).show()
                    executor.execute {
                        val dl = AppUpdateChecker.downloadApk(applicationContext, info)
                        runOnUiThread {
                            val apk = dl.getOrNull()
                            if (apk == null) {
                                Toast.makeText(
                                    this,
                                    "Download failed: ${dl.exceptionOrNull()?.message.orEmpty()}",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@runOnUiThread
                            }
                            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
                            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { startActivity(installIntent) }
                                .onFailure {
                                    Toast.makeText(this, "Cannot launch installer: ${it.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    }
                } else {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.htmlUrl))) }
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun showKeyboard(view: View) {
        view.requestFocus()
        WindowInsetsControllerCompat(window, view).show(WindowInsetsCompat.Type.ime())
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun refreshDownloadsStatus() {
        if (panelMore == null) return
        val enabled = ChapterDownloader.isAutoDeleteAfterRead(this)
        btnToggleAutoDeleteDl.text = "Auto-delete after reading: ${if (enabled) "ON" else "OFF"}"
        val appCtx = applicationContext
        executor.execute {
            val stats = ChapterDownloader.getDownloadsStats(appCtx)
            runOnUiThread {
                tvDownloadsStatus.text = if (!stats.hasStorageFolder) {
                    "Set Storage Location first"
                } else {
                    "downloads/ · %.1f MB (%d %s)".format(
                        Locale.ENGLISH,
                        stats.totalBytes / (1024.0 * 1024.0),
                        stats.chapterCount,
                        if (stats.chapterCount == 1) "chapter" else "chapters"
                    )
                }
            }
        }
    }

    private fun refreshCacheStatus() {
        if (panelMore == null) return
        val appCtx = applicationContext
        executor.execute {
            val bytes = ImageCache.cacheSizeBytes(appCtx)
            val mb = bytes / (1024.0 * 1024.0)
            runOnUiThread {
                tvCacheStatus.text = "Image & page cache: %.1f MB / ${ImageCache.TOTAL_CAP_MB} MB".format(Locale.ENGLISH, mb)
            }
        }
    }

    private fun refreshAutoUpdateStatus() {
        if (panelMore == null) return
        val enabled = LibraryUpdater.isAutoUpdateEnabled(this)
        btnToggleAutoUpdate.text = "Auto-update library (24h): ${if (enabled) "ON" else "OFF"}"
        val lastMs = LibraryUpdater.getLastAutoUpdateMs(this)
        tvAutoUpdateStatus.text = if (lastMs > 0L) {
            val fmt = DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH)
            val txt = Instant.ofEpochMilli(lastMs).atZone(ZoneId.systemDefault()).format(fmt)
            "Every 24 hours · Last checked: $txt"
        } else {
            "Checks for new chapters every 24 hours"
        }
    }

    private fun refreshUi() {
        val dimColor = 0xFF52525B.toInt()
        val activeIcon = 0xFFFFFFFF.toInt()

        fun styleTab(tab: Tab, iv: ImageView) {
            iv.setColorFilter(if (currentTab == tab) activeIcon else dimColor)
        }

        styleTab(Tab.LIBRARY, ivTabLibrary)
        styleTab(Tab.HISTORY, ivTabHistory)
        styleTab(Tab.BROWSE, ivTabBrowse)
        styleTab(Tab.MORE, ivTabMore)

        val selectingLib = currentTab == Tab.LIBRARY && selectedLibraryIds.isNotEmpty()
        val selectingHist = currentTab == Tab.HISTORY && selectedHistoryIds.isNotEmpty()
        val selecting = selectingLib || selectingHist
        swipeRefreshLibrary.isEnabled = !selectingLib
        mainTopBar.visibility = View.VISIBLE
        tvHomeworkBadge.visibility = if (ProfileManager.isHomeworkMode) View.VISIBLE else View.GONE
        mainBottomNav.visibility = if (selecting) View.GONE else View.VISIBLE
        libSelectionDock.visibility = if (selecting) View.VISIBLE else View.GONE
        if (selectingLib) {
            tvLibSelCount.text = "${selectedLibraryIds.size} SELECTED"
        } else if (selectingHist) {
            tvLibSelCount.text = "${selectedHistoryIds.size} SELECTED"
        }
        btnLibBatchUpdate.visibility = if (selectingLib) View.VISIBLE else View.GONE
        btnLibBatchRead.visibility = if (selectingLib) View.VISIBLE else View.GONE
        btnLibBatchRemove.text = if (selectingHist) "REMOVE FROM HISTORY" else "REMOVE"
        btnLibBatchRemove.setTextColor(if (selectingHist) 0xFFEF4444.toInt() else 0xFFFAFAFA.toInt())

        panelLibrary.visibility = View.GONE
        rvRecent.visibility = View.GONE
        rvBrowseTab.visibility = View.GONE
        panelMore?.visibility = View.GONE
        tvEmptyState.visibility = View.GONE
        btnHeaderClearHistory.visibility = View.GONE

        val showSearch = currentTab != Tab.MORE && searchOpen && !selecting
        mainSearchDock.visibility = if (showSearch) View.VISIBLE else View.GONE
        mainThumbDock.visibility = if (currentTab == Tab.MORE || selecting || showSearch) View.GONE else View.VISIBLE
        updateSearchKeyboardDock()
        btnDockSearch.visibility = View.VISIBLE
        val libPadBottom = ((if (showSearch || selectingLib) 10 else 72) * resources.displayMetrics.density).toInt()
        if (rvLibrary.paddingBottom != libPadBottom) {
            rvLibrary.setPadding(rvLibrary.paddingLeft, rvLibrary.paddingTop, rvLibrary.paddingRight, libPadBottom)
        }
        val histPadBottom = ((if (showSearch || selectingHist) 10 else 72) * resources.displayMetrics.density).toInt()
        if (rvRecent.paddingBottom != histPadBottom) {
            rvRecent.setPadding(rvRecent.paddingLeft, rvRecent.paddingTop, rvRecent.paddingRight, histPadBottom)
        }
        val browsePadBottom = ((if (showSearch) 10 else 72) * resources.displayMetrics.density).toInt()
        if (rvBrowseTab.paddingBottom != browsePadBottom) {
            rvBrowseTab.setPadding(rvBrowseTab.paddingLeft, rvBrowseTab.paddingTop, rvBrowseTab.paddingRight, browsePadBottom)
        }
        if (selectingLib) libraryAdapter.clearExtSection()
        val showGlobalCta = currentTab == Tab.BROWSE && showSearch && searchQuery.isNotBlank() && !globalSearchActive
        btnGlobalSearchCta.visibility = if (showGlobalCta) View.VISIBLE else View.GONE
        if (showGlobalCta) {
            btnGlobalSearchCta.text = "SEARCH ALL SOURCES: \"$searchQuery\""
        }
        etMainSearch.hint = when (currentTab) {
            Tab.HISTORY -> "Fuzzy filter history..."
            Tab.BROWSE -> "Search extensions or manga..."
            else -> "Search library & extensions..."
        }

        when (currentTab) {
            Tab.LIBRARY -> {
                tvHeaderTitle.text = "Library"
                val all = LibraryStore.loadAll(this).values
                val matched: List<Pair<LibraryEntry, IntArray>> = if (searchQuery.isBlank()) {
                    // Always sort unread ascending (smallest non-zero unread on top)
                    all.sortedWith(
                        compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                            .thenBy { it.unreadCount }
                            .thenBy { it.title.lowercase() }
                    ).map { it to IntArray(0) }
                } else {
                    all.mapNotNull { entry ->
                        FuzzyMatcher.match(entry.title, searchQuery)?.let { m -> entry to m }
                    }.sortedByDescending { it.second.score }
                        .map { it.first to it.second.indices }
                }
                tvHeaderMeta.text = "${matched.size} TITLES"
                displayedLibraryEntries = matched.map { it.first }
                libraryAdapter.submit(matched)
                panelLibrary.visibility = View.VISIBLE
                if (matched.isEmpty() && searchQuery.isBlank()) {
                    tvEmptyState.text = "Library is empty.\nOpen Browse to add favorites, or import a .tachibk backup from More."
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.HISTORY -> {
                tvHeaderTitle.text = "History"
                val libMap = LibraryStore.loadAll(this)
                val rawItems = ProgressStore.loadAll(this).values.sortedByDescending { it.updatedAt }
                val matched: List<Pair<ReadingProgress, IntArray>> = if (searchQuery.isBlank()) {
                    rawItems.map { it to IntArray(0) }
                } else {
                    rawItems.mapNotNull { item ->
                        FuzzyMatcher.match(item.title, searchQuery)?.let { m -> item to m }
                    }.sortedByDescending { it.second.score }
                        .map { it.first to it.second.indices }
                }
                tvHeaderMeta.text = "${matched.size} ITEMS"
                btnHeaderClearHistory.visibility = if (!selectingHist && rawItems.isNotEmpty()) View.VISIBLE else View.GONE
                displayedHistoryItems = matched.map { it.first }
                recentAdapter.submit(matched, libMap)
                rvRecent.visibility = View.VISIBLE
                if (matched.isEmpty()) {
                    tvEmptyState.text = getString(R.string.empty_recent)
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.BROWSE -> {
                tvHeaderTitle.text = "Browse"
                rvBrowseTab.visibility = View.VISIBLE
                if (!globalSearchActive) {
                    val allInstalled = ExtensionHost.getLastInstalled()
                    val installed = ProfileManager.getVisibleExtensions(this, allInstalled)
                    tvHeaderMeta.text = "${installed.size} INSTALLED"
                    val installedPkgs = allInstalled.map { it.pkgName }.toSet()
                    val repoByPkg = cachedRepoExtensions.associateBy { it.pkg }

                    val rows = mutableListOf<BrowseRow>()
                    val instMatches = if (searchQuery.isBlank()) {
                        installed.map { it to IntArray(0) }
                    } else {
                        installed.mapNotNull { ext ->
                            FuzzyMatcher.match(ext.displayName, searchQuery)?.let { m -> ext to m }
                        }.sortedByDescending { it.second.score }
                            .map { it.first to it.second.indices }
                    }
                    if (instMatches.isNotEmpty()) {
                        rows.add(BrowseRow.Header("INSTALLED (${instMatches.size})"))
                        for ((ext, idxs) in instMatches) {
                            rows.add(BrowseRow.Installed(ext, idxs, repoByPkg[ext.pkgName]))
                        }
                    }

                    val repos = ExtensionRepoClient.getRepos(this)
                    val availFiltered = cachedRepoExtensions.filter { it.pkg !in installedPkgs }
                    val engAndMulti = availFiltered.filter {
                        it.lang.equals("en", ignoreCase = true) || it.lang.equals("all", ignoreCase = true)
                    }
                    val combined = (if (engAndMulti.isNotEmpty()) engAndMulti else availFiltered)
                        .distinctBy { it.pkg }
                        .sortedBy { it.name.lowercase() }
                    when {
                        repoLoading -> rows.add(BrowseRow.Header("LOADING REPOS...", "+ REPO") { showRepoDialog() })
                        repos.isEmpty() -> rows.add(BrowseRow.Header("NO REPO ADDED", "+ ADD REPO") { showRepoDialog() })
                        cachedRepoExtensions.isEmpty() -> rows.add(BrowseRow.Header("REPO LOAD FAILED", "+ REPO") { showRepoDialog() })
                        searchQuery.isBlank() -> {
                            rows.add(BrowseRow.Header("AVAILABLE (${combined.size})", "+ REPO") { showRepoDialog() })
                            for (item in combined) rows.add(BrowseRow.Available(item, IntArray(0)))
                        }
                        else -> {
                            val availMatches = combined.mapNotNull { item ->
                                val hay = "${item.name} ${ExtensionRepoClient.languageLabel(item.lang)} ${item.lang}"
                                FuzzyMatcher.match(hay, searchQuery)?.let { m -> item to m }
                            }.sortedByDescending { it.second.score }
                                .map { it.first to FuzzyMatcher.match(it.first.name, searchQuery)?.indices.orEmptyArray() }
                            val label = if (availMatches.isEmpty()) "NO MATCHES" else "AVAILABLE (${availMatches.size})"
                            rows.add(BrowseRow.Header(label, "+ REPO") { showRepoDialog() })
                            for ((item, idxs) in availMatches) {
                                rows.add(BrowseRow.Available(item, idxs))
                            }
                        }
                    }

                    if (rvBrowseTab.layoutManager is GridLayoutManager) {
                        rvBrowseTab.layoutManager = LinearLayoutManager(this)
                    }
                    if (rvBrowseTab.adapter !== browseAdapter) {
                        rvBrowseTab.adapter = browseAdapter
                    }
                    browseAdapter.submit(rows)
                    if (rows.isEmpty()) {
                        tvEmptyState.text = getString(R.string.empty_extensions)
                        tvEmptyState.visibility = View.VISIBLE
                    }
                }
            }
            Tab.MORE -> {
                tvHeaderTitle.text = "Settings"
                tvHeaderMeta.text = "V${BuildConfig.VERSION_NAME}"
                ensureMorePanelInflated().visibility = View.VISIBLE
                refreshBackupStatus()
                refreshAutoUpdateStatus()
                refreshAppUpdateStatus()
                refreshDownloadsStatus()
                refreshCacheStatus()
            }
        }
        lastRenderedTab = currentTab
        lastRenderedLibVer = LibraryStore.version
        lastRenderedProgVer = ProgressStore.version
        lastRenderedExtVer = ExtensionHost.version
        lastRenderedHw = ProfileManager.isHomeworkMode
        lastRenderedSearchOpen = searchOpen
        lastRenderedQuery = searchQuery
        lastRenderedSelCount = selectedLibraryIds.size + selectedHistoryIds.size
    }

    private fun IntArray?.orEmptyArray(): IntArray = this ?: IntArray(0)

    private fun persistReadWritePermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    private class LibraryAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val isSelecting: () -> Boolean,
        private val isSelected: (LibraryEntry) -> Boolean,
        private val onClick: (LibraryEntry, Int) -> Unit,
        private val onPlayClick: (LibraryEntry) -> Unit,
        private val onLongClick: (LibraryEntry, Int) -> Unit,
        private val onExtHitClick: (GlobalSearchHit) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            const val TYPE_LIBRARY = 0
            const val TYPE_EXT_HEADER = 1
            const val TYPE_EXT_HIT = 2
        }

        private var items: List<Pair<LibraryEntry, IntArray>> = emptyList()
        private var lastSelSnap: Set<String> = emptySet()
        private var extHeader: String? = null
        private var extHits: List<GlobalSearchHit> = emptyList()
        private var extQuery: String = ""
        private var allLibraryIds: Set<String> = emptySet()

        init {
            setHasStableIds(true)
        }

        override fun getItemViewType(position: Int): Int = when {
            position < items.size -> TYPE_LIBRARY
            extHeader != null && position == items.size -> TYPE_EXT_HEADER
            else -> TYPE_EXT_HIT
        }

        override fun getItemId(position: Int): Long = when (getItemViewType(position)) {
            TYPE_LIBRARY -> (1L shl 56) or (items[position].first.id.hashCode().toLong() and 0xFFFFFFFFL)
            TYPE_EXT_HEADER -> (2L shl 56) or (extHeader.hashCode().toLong() and 0xFFFFFFFFL)
            else -> {
                val idx = position - items.size - (if (extHeader != null) 1 else 0)
                (3L shl 56) or ((extHits[idx].sourceId.toString() + extHits[idx].manga.url).hashCode().toLong() and 0xFFFFFFFFL)
            }
        }

        fun submit(newItems: List<Pair<LibraryEntry, IntArray>>) {
            val selSnap = if (isSelecting()) newItems.mapNotNull { (e, _) -> if (isSelected(e)) e.id else null }.toSet() else emptySet()
            val unchanged = items.size == newItems.size &&
                selSnap == lastSelSnap &&
                items.indices.all { i ->
                    items[i].first == newItems[i].first && items[i].second.contentEquals(newItems[i].second)
                }
            if (unchanged) return
            items = newItems
            lastSelSnap = selSnap
            notifyDataSetChanged()
        }

        fun submitExtSection(header: String?, hits: List<GlobalSearchHit>, query: String, libIds: Set<String>) {
            extHeader = header
            extHits = hits
            extQuery = query
            allLibraryIds = libIds
            notifyDataSetChanged()
        }

        fun clearExtSection() {
            if (extHeader == null && extHits.isEmpty()) return
            extHeader = null
            extHits = emptyList()
            extQuery = ""
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_LIBRARY -> VH(inf.inflate(R.layout.item_library_card, parent, false))
                TYPE_EXT_HEADER -> {
                    val tv = inf.inflate(R.layout.item_section_header, parent, false) as TextView
                    val padH = (6 * parent.resources.displayMetrics.density).toInt()
                    tv.setPadding(padH, tv.paddingTop, padH, tv.paddingBottom)
                    HeaderVH(tv)
                }
                else -> {
                    val v = inf.inflate(R.layout.item_library_card, parent, false)
                    ExtHitVH(v)
                }
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is HeaderVH -> holder.title.text = extHeader.orEmpty()
                is ExtHitVH -> {
                    val idx = position - items.size - (if (extHeader != null) 1 else 0)
                    val hit = extHits[idx]
                    val indices = FuzzyMatcher.match(hit.manga.title, extQuery)?.indices ?: IntArray(0)
                    holder.title.text = FuzzyMatcher.highlight(hit.manga.title, indices)
                    val inLib = ProgressStore.normalizeId(hit.manga.title) in allLibraryIds
                    if (inLib) {
                        holder.unread.visibility = View.VISIBLE
                        holder.unread.text = "SAVED"
                        holder.cover.alpha = 0.4f
                        holder.title.alpha = 0.6f
                    } else {
                        holder.unread.visibility = View.GONE
                        holder.cover.alpha = 1.0f
                        holder.title.alpha = 1.0f
                    }
                    val thumb = hit.manga.thumbnail_url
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
                                val bmp = ImageCache.loadCoverBitmapLazy(ctx, thumb, 360) {
                                    val httpSrc = ExtensionHost.getHttpSource(hit.sourceId, ctx, hit.sourceName)
                                    val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                                    val headers = runCatching { httpSrc?.headers }.getOrNull()
                                    client to headers
                                }
                                holder.cover.post {
                                    if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                    ChapterPrefetcher.attachTouchPrefetch(holder.itemView) {
                        val ctx = holder.itemView.context.applicationContext
                        ChapterPrefetcher.prefetchIfNeeded(
                            context = ctx,
                            sourceProvider = { ExtensionHost.getSource(hit.sourceId, ctx, hit.sourceName) },
                            sourceId = hit.sourceId,
                            manga = hit.manga
                        )
                    }
                    holder.itemView.setOnClickListener { onExtHitClick(hit) }
                }
                is VH -> {
                    val (item, indices) = items[position]
                    val selected = isSelected(item)
                    holder.title.text = FuzzyMatcher.highlight(item.title, indices)
                    holder.unread.visibility = if (item.unreadCount > 0) View.VISIBLE else View.GONE
                    holder.unread.text = item.unreadCount.toString()
                    holder.playBtn.visibility = if (isSelecting()) View.GONE else View.VISIBLE
                    holder.playBtn.setOnClickListener { onPlayClick(item) }
                    holder.selectedOverlay.visibility = if (selected) View.VISIBLE else View.GONE
                    holder.checkBadge.visibility = if (selected) View.VISIBLE else View.GONE

                    holder.cover.tag = item.thumbnailUrl
                    val thumb = item.thumbnailUrl
                    val memBmp = if (!thumb.isNullOrBlank()) ImageCache.getMemoryCover(thumb) else null
                    if (memBmp != null) {
                        holder.cover.setImageBitmap(memBmp)
                    } else {
                        holder.cover.setImageBitmap(null)
                        if (!thumb.isNullOrBlank()) {
                            val ctx = holder.itemView.context.applicationContext
                            executor.execute {
                                if (holder.cover.tag != thumb) return@execute
                                val bmp = ImageCache.loadCoverBitmapLazy(ctx, thumb, 480) {
                                    val httpSrc = ExtensionHost.getHttpSource(item.sourceId, ctx, item.sourceName)
                                    val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                                    val headers = runCatching { httpSrc?.headers }.getOrNull()
                                    client to headers
                                }
                                holder.cover.post {
                                    if (holder.cover.tag == thumb && bmp != null) {
                                        holder.cover.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                    ChapterPrefetcher.attachTouchPrefetch(
                        view = holder.itemView,
                        isEnabled = { !isSelecting() }
                    ) {
                        val ctx = holder.itemView.context.applicationContext
                        val m = SManga.create().apply {
                            url = item.mangaUrl
                            title = item.title
                            thumbnail_url = item.thumbnailUrl
                        }
                        ChapterPrefetcher.prefetchIfNeeded(
                            context = ctx,
                            sourceProvider = { ExtensionHost.getSource(item.sourceId, ctx, item.sourceName) },
                            sourceId = item.sourceId,
                            manga = m,
                            readUrls = item.readChapterUrls,
                            readKeys = item.readChapterKeys
                        )
                    }
                    holder.itemView.setOnClickListener { onClick(item, position) }
                    holder.itemView.setOnLongClickListener {
                        onLongClick(item, position)
                        true
                    }
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is VH || holder is ExtHitVH) {
                ChapterPrefetcher.cancelPending(holder.itemView)
            }
        }

        override fun getItemCount(): Int = items.size + (if (extHeader != null) 1 else 0) + extHits.size

        class HeaderVH(val title: TextView) : RecyclerView.ViewHolder(title)

        class ExtHitVH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
            init {
                val d = view.resources.displayMetrics.density
                cover.layoutParams = cover.layoutParams.apply { height = (176 * d).toInt() }
                title.textSize = 11.5f
                view.findViewById<View>(R.id.btnCardPlay).visibility = View.GONE
                view.findViewById<View>(R.id.viewCardSelected).visibility = View.GONE
                view.findViewById<View>(R.id.tvCardCheck).visibility = View.GONE
            }
        }

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
            val playBtn: ImageButton = view.findViewById(R.id.btnCardPlay)
            val selectedOverlay: View = view.findViewById(R.id.viewCardSelected)
            val checkBadge: TextView = view.findViewById(R.id.tvCardCheck)
        }
    }

    private class RecentAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val isSelecting: () -> Boolean,
        private val isSelected: (ReadingProgress) -> Boolean,
        private val onClick: (ReadingProgress, Int) -> Unit,
        private val onPlayClick: (ReadingProgress) -> Unit,
        private val onLongClick: (ReadingProgress, Int) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {

        companion object {
            private val TRAILING_ZERO_REGEX = Regex("(\\d+)\\.0\\b")
        }

        private var items: List<Pair<ReadingProgress, IntArray>> = emptyList()
        private var libMap: Map<String, LibraryEntry> = emptyMap()
        private var selectableBgResId: Int = 0

        private val dateFmt = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
        private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].first.id.hashCode().toLong()

        fun submit(newItems: List<Pair<ReadingProgress, IntArray>>, library: Map<String, LibraryEntry>) {
            items = newItems
            libMap = library
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_history, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val (item, indices) = items[position]
            val lib = libMap[item.id]
            val selected = isSelected(item)
            val selecting = isSelecting()
            if (selected) {
                holder.itemView.setBackgroundColor(0xFF1A1A1D.toInt())
                holder.title.text = "✓ ${item.title}"
                holder.title.setTextColor(0xFFFFFFFF.toInt())
            } else {
                if (selectableBgResId == 0) {
                    val tv = android.util.TypedValue()
                    holder.itemView.context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
                    selectableBgResId = tv.resourceId
                }
                holder.itemView.setBackgroundResource(selectableBgResId)
                holder.title.text = FuzzyMatcher.highlight(item.title, indices)
                holder.title.setTextColor(0xFFFAFAFA.toInt())
            }

            val chText = item.chapter.trim().replace(TRAILING_ZERO_REGEX, "$1")
            val formattedCh = if (
                chText.startsWith("ch", ignoreCase = true) ||
                chText.startsWith("ep", ignoreCase = true) ||
                chText.startsWith("vol", ignoreCase = true)
            ) chText else "Ch. $chText"
            val dateText = formatTimestamp(item.updatedAt)
            holder.meta.text = listOfNotNull(
                formattedCh,
                "p.${item.page + 1}",
                dateText.ifBlank { null }
            ).joinToString(" · ")

            val thumb = item.thumbnailUrl ?: lib?.thumbnailUrl
            holder.cover.tag = thumb
            val memBmp = if (!thumb.isNullOrBlank()) ImageCache.getMemoryCover(thumb) else null
            if (memBmp != null) {
                holder.cover.setImageBitmap(memBmp)
            } else {
                holder.cover.setImageBitmap(null)
                if (!thumb.isNullOrBlank()) {
                    val ctx = holder.itemView.context.applicationContext
                    val srcId = if (item.sourceId != -1L) item.sourceId else (lib?.sourceId ?: -1L)
                    val srcName = item.sourceName.ifBlank { lib?.sourceName.orEmpty() }
                    executor.execute {
                        if (holder.cover.tag != thumb) return@execute
                        val bmp = ImageCache.loadCoverBitmapLazy(ctx, thumb, 240) {
                            val httpSrc = ExtensionHost.getHttpSource(srcId, ctx, srcName)
                            val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                            val headers = runCatching { httpSrc?.headers }.getOrNull()
                            client to headers
                        }
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
                        }
                    }
                }
            }

            holder.playBtn.visibility = if (selecting) View.GONE else View.VISIBLE
            holder.playBtn.setOnClickListener { onPlayClick(item) }
            holder.itemView.setOnClickListener { onClick(item, position) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item, position)
                true
            }
        }

        private fun formatTimestamp(iso: String): String {
            val instant = runCatching { Instant.parse(iso) }.getOrNull() ?: return ""
            val zone = ZoneId.systemDefault()
            val zdt = instant.atZone(zone)
            val today = LocalDate.now(zone)
            return if (zdt.toLocalDate() == today) "Today ${zdt.format(timeFmt)}" else zdt.format(dateFmt)
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivHistCover)
            val title: TextView = view.findViewById(R.id.tvHistTitle)
            val meta: TextView = view.findViewById(R.id.tvHistMeta)
            val playBtn: ImageButton = view.findViewById(R.id.btnHistPlay)
        }
    }

    private sealed class BrowseRow {
        data class Header(
            val title: String,
            val actionLabel: String? = null,
            val onAction: (() -> Unit)? = null
        ) : BrowseRow()
        data class Installed(
            val ext: InstalledExtension,
            val indices: IntArray,
            val repoMatch: RepoExtensionItem? = null
        ) : BrowseRow()
        data class Available(val item: RepoExtensionItem, val indices: IntArray) : BrowseRow()
    }

    private class BrowseListAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val onExtClick: (InstalledExtension) -> Unit,
        private val onSettingsClick: (InstalledExtension) -> Unit,
        private val onInstallClick: (RepoExtensionItem) -> Unit,
        private val onInstalledMoreClick: (InstalledExtension, RepoExtensionItem?) -> Unit,
        private val onAvailableMoreClick: (RepoExtensionItem) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_EXT = 1
        }

        private var rows: List<BrowseRow> = emptyList()
        private val pkgIconCache = HashMap<String, android.graphics.drawable.Drawable?>()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = when (val row = rows[position]) {
            is BrowseRow.Header -> (1L shl 56) or (row.title.hashCode().toLong() and 0xFFFFFFFFL)
            is BrowseRow.Installed -> (2L shl 56) or (row.ext.pkgName.hashCode().toLong() and 0xFFFFFFFFL)
            is BrowseRow.Available -> (3L shl 56) or (row.item.pkg.hashCode().toLong() and 0xFFFFFFFFL)
        }

        fun submit(newRows: List<BrowseRow>) {
            rows = newRows
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int =
            if (rows[position] is BrowseRow.Header) TYPE_HEADER else TYPE_EXT

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                val ctx = parent.context
                val d = ctx.resources.displayMetrics.density
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding((4 * d).toInt(), (14 * d).toInt(), (4 * d).toInt(), (6 * d).toInt())
                }
                val tv = TextView(ctx).apply {
                    textSize = 10.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    letterSpacing = 0.14f
                    isAllCaps = true
                    setTextColor(0xFFA1A1AA.toInt())
                    isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val btn = Button(ctx).apply {
                    textSize = 10f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(0xFFFAFAFA.toInt())
                    setBackgroundResource(R.drawable.bg_btn)
                    minWidth = 0
                    setPadding((10 * d).toInt(), 0, (10 * d).toInt(), 0)
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        (32 * d).toInt()
                    )
                }
                row.addView(tv)
                row.addView(btn)
                HeaderVH(row, tv, btn)
            } else {
                ExtVH(inf.inflate(R.layout.item_extension, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is BrowseRow.Header -> {
                    val h = holder as HeaderVH
                    h.title.text = row.title
                    if (row.actionLabel != null && row.onAction != null) {
                        h.actionBtn.text = row.actionLabel
                        h.actionBtn.visibility = View.VISIBLE
                        h.actionBtn.setOnClickListener { row.onAction.invoke() }
                    } else {
                        h.actionBtn.visibility = View.GONE
                        h.actionBtn.setOnClickListener(null)
                    }
                }
                is BrowseRow.Installed -> {
                    val h = holder as ExtVH
                    val ext = row.ext
                    val repoTag = row.repoMatch?.repoShortName?.takeIf { it.isNotBlank() }?.let { " @$it" }.orEmpty()
                    h.name.text = FuzzyMatcher.highlight(ext.displayName, row.indices)
                    val hwTag = if (ProfileManager.isHomeworkMode && ProfileManager.isExtensionHidden(h.itemView.context, ext.pkgName)) "HW" else null
                    h.meta.text = listOfNotNull(
                        ExtensionRepoClient.languageLabel(ext.lang),
                        ext.versionName + repoTag,
                        if (ext.isNsfw) "18+" else null,
                        hwTag
                    ).joinToString(" · ")
                    val icon = pkgIconCache.getOrPut(ext.pkgName) {
                        runCatching {
                            h.itemView.context.packageManager.getApplicationIcon(ext.pkgName)
                        }.getOrNull()
                    }
                    h.icon.setImageDrawable(icon)
                    h.icon.tag = ext.pkgName
                    val repoMatch = row.repoMatch
                    val hasSettings = ext.sources.any { it is ConfigurableSource }
                    when {
                        repoMatch != null && repoMatch.versionCode > ext.versionCode -> {
                            h.btnPrimary.visibility = View.VISIBLE
                            h.btnPrimary.setImageResource(R.drawable.ic_download)
                            h.btnPrimary.contentDescription = "Update"
                            h.btnPrimary.setColorFilter(0xFFFAFAFA.toInt())
                            h.btnPrimary.setOnClickListener { onInstallClick(repoMatch) }
                        }
                        hasSettings -> {
                            h.btnPrimary.visibility = View.VISIBLE
                            h.btnPrimary.setImageResource(R.drawable.ic_settings)
                            h.btnPrimary.contentDescription = "Settings"
                            h.btnPrimary.setColorFilter(0xFFFAFAFA.toInt())
                            h.btnPrimary.setOnClickListener { onSettingsClick(ext) }
                        }
                        else -> h.btnPrimary.visibility = View.GONE
                    }
                    h.btnMore.visibility = View.VISIBLE
                    h.btnMore.setOnClickListener { onInstalledMoreClick(ext, repoMatch) }
                    h.itemView.setOnClickListener { onExtClick(ext) }
                    h.itemView.setOnLongClickListener {
                        onInstalledMoreClick(ext, repoMatch)
                        true
                    }
                }
                is BrowseRow.Available -> {
                    val h = holder as ExtVH
                    val item = row.item
                    val repoTag = item.repoShortName.takeIf { it.isNotBlank() }?.let { " @$it" }.orEmpty()
                    h.name.text = FuzzyMatcher.highlight(item.name, row.indices)
                    h.meta.text = listOfNotNull(
                        ExtensionRepoClient.languageLabel(item.lang),
                        item.version + repoTag,
                        if (item.nsfw) "18+" else null
                    ).joinToString(" · ")
                    h.btnPrimary.visibility = View.VISIBLE
                    h.btnPrimary.setImageResource(R.drawable.ic_download)
                    h.btnPrimary.contentDescription = "Install"
                    h.btnPrimary.setColorFilter(0xFFFAFAFA.toInt())
                    h.btnPrimary.setOnClickListener { onInstallClick(item) }
                    h.btnMore.visibility = if (item.baseUrl.isNotBlank()) View.VISIBLE else View.GONE
                    h.btnMore.setOnClickListener { onAvailableMoreClick(item) }
                    h.itemView.setOnClickListener { onInstallClick(item) }
                    h.itemView.setOnLongClickListener {
                        onAvailableMoreClick(item)
                        true
                    }

                    h.icon.tag = item.iconUrl
                    val mem = if (item.iconUrl.isNotBlank()) ImageCache.getMemoryCover(item.iconUrl) else null
                    if (mem != null) {
                        h.icon.setImageBitmap(mem)
                    } else {
                        h.icon.setImageDrawable(null)
                        if (item.iconUrl.isNotBlank()) {
                            val ctx = h.itemView.context.applicationContext
                            executor.execute {
                                if (h.icon.tag != item.iconUrl) return@execute
                                val bmp = ImageCache.loadCoverBitmap(ctx, item.iconUrl, 128)
                                h.icon.post {
                                    if (h.icon.tag == item.iconUrl && bmp != null) {
                                        h.icon.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        class HeaderVH(view: View, val title: TextView, val actionBtn: Button) : RecyclerView.ViewHolder(view)

        class ExtVH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.ivExtIcon)
            val name: TextView = view.findViewById(R.id.tvExtName)
            val meta: TextView = view.findViewById(R.id.tvExtMeta)
            val btnPrimary: ImageButton = view.findViewById(R.id.btnExtPrimary)
            val btnMore: ImageButton = view.findViewById(R.id.btnExtMore)
        }
    }

    private data class GlobalSearchHit(
        val sourceId: Long,
        val sourceName: String,
        val manga: SManga
    )

    private class GlobalSearchAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val onClick: (GlobalSearchHit) -> Unit
    ) : RecyclerView.Adapter<GlobalSearchAdapter.VH>() {
        private var items: List<GlobalSearchHit> = emptyList()
        private var query: String = ""

        fun submit(newItems: List<GlobalSearchHit>, searchQuery: String) {
            items = newItems
            query = searchQuery
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_library_card, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val hit = items[position]
            val indices = FuzzyMatcher.match(hit.manga.title, query)?.indices ?: IntArray(0)
            holder.title.text = FuzzyMatcher.highlight(hit.manga.title, indices)
            holder.unread.visibility = View.VISIBLE
            holder.unread.text = hit.sourceName.uppercase().take(12)
            holder.playBtn.visibility = View.GONE
            val thumb = hit.manga.thumbnail_url
            holder.cover.tag = thumb
            val mem = if (!thumb.isNullOrBlank()) ImageCache.getMemoryCover(thumb) else null
            if (mem != null) {
                holder.cover.setImageBitmap(mem)
            } else {
                holder.cover.setImageBitmap(null)
                if (!thumb.isNullOrBlank()) {
                    val ctx = holder.itemView.context.applicationContext
                    executor.execute {
                        if (holder.cover.tag != thumb) return@execute
                        val bmp = ImageCache.loadCoverBitmapLazy(ctx, thumb, 360) {
                            val httpSrc = ExtensionHost.getHttpSource(hit.sourceId, ctx, hit.sourceName)
                            val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                            val headers = runCatching { httpSrc?.headers }.getOrNull()
                            client to headers
                        }
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
                        }
                    }
                }
            }
            ChapterPrefetcher.attachTouchPrefetch(holder.itemView) {
                val ctx = holder.itemView.context.applicationContext
                ChapterPrefetcher.prefetchIfNeeded(
                    context = ctx,
                    sourceProvider = { ExtensionHost.getSource(hit.sourceId, ctx, hit.sourceName) },
                    sourceId = hit.sourceId,
                    manga = hit.manga
                )
            }
            holder.itemView.setOnClickListener { onClick(hit) }
        }

        override fun onViewRecycled(holder: VH) {
            ChapterPrefetcher.cancelPending(holder.itemView)
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
            val playBtn: ImageButton = view.findViewById(R.id.btnCardPlay)
            init {
                val d = view.resources.displayMetrics.density
                cover.layoutParams = cover.layoutParams.apply { height = (176 * d).toInt() }
                title.textSize = 11.5f
                view.findViewById<View>(R.id.viewCardSelected).visibility = View.GONE
                view.findViewById<View>(R.id.tvCardCheck).visibility = View.GONE
            }
        }
    }
}
