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
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private enum class Tab { LIBRARY, HISTORY, BROWSE, MORE }

    private val executor = Executors.newFixedThreadPool(3)
    private val imageExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var libExtSearchRunnable: Runnable? = null
    private val libExtSearchToken = AtomicInteger(0)

    private var currentTab = Tab.LIBRARY
    private var searchQuery: String = ""
    private var searchOpen: Boolean = false
    private var globalSearchActive: Boolean = false
    private var cachedRepoExtensions: List<RepoExtensionItem> = emptyList()
    private var repoLoading = false
    @Volatile private var isUpdatingLibrary = false

    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderSearch: ImageButton
    private lateinit var btnHeaderAdd: ImageButton
    private lateinit var btnHeaderWeb: ImageButton
    private lateinit var btnHeaderAction: ImageButton
    private lateinit var btnHeaderMore: ImageButton
    private lateinit var etMainSearch: EditText
    private lateinit var tvUpdateBanner: TextView
    private lateinit var tvStorageStatus: TextView
    private lateinit var tvBackupStatus: TextView
    private lateinit var btnToggleAutoBackup: Button
    private lateinit var tvAppUpdateStatus: TextView
    private lateinit var tvAppVersion: TextView
    private lateinit var tvCacheStatus: TextView
    private lateinit var tvAutoUpdateStatus: TextView
    private lateinit var btnToggleAutoUpdate: Button
    private lateinit var panelLibrary: LinearLayout
    private lateinit var rvLibrary: RecyclerView
    private lateinit var tvLibExtHeader: TextView
    private lateinit var rvLibExtHits: RecyclerView
    private lateinit var rvRecent: RecyclerView
    private lateinit var rvBrowseTab: RecyclerView
    private lateinit var panelMore: ScrollView
    private lateinit var tvEmptyState: TextView

    private lateinit var ivTabLibrary: ImageView
    private lateinit var ivTabHistory: ImageView
    private lateinit var ivTabBrowse: ImageView
    private lateinit var ivTabMore: ImageView
    private lateinit var mainTopBar: LinearLayout
    private lateinit var libSelectionBar: LinearLayout
    private lateinit var tvLibSelCount: TextView
    private lateinit var mainBottomNav: LinearLayout
    private lateinit var libSelectionActions: LinearLayout
    private val selectedLibraryIds = linkedSetOf<String>()
    private var lastLibSelectedPos: Int = -1
    private var displayedLibraryEntries: List<LibraryEntry> = emptyList()

    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var libExtAdapter: GlobalSearchAdapter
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
            executor.execute {
                StorageManager.ensureSubfolders(this)
                val res = BackupManager.runAutoBackupBlocking(this, force = true)
                runOnUiThread {
                    refreshBackupStatus()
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
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        btnHeaderSearch = findViewById(R.id.btnHeaderSearch)
        btnHeaderAdd = findViewById(R.id.btnHeaderAdd)
        btnHeaderWeb = findViewById(R.id.btnHeaderWeb)
        btnHeaderAction = findViewById(R.id.btnHeaderAction)
        btnHeaderMore = findViewById(R.id.btnHeaderMore)
        etMainSearch = findViewById(R.id.etMainSearch)
        tvUpdateBanner = findViewById(R.id.tvUpdateBanner)
        tvStorageStatus = findViewById(R.id.tvStorageStatus)
        tvBackupStatus = findViewById(R.id.tvBackupStatus)
        btnToggleAutoBackup = findViewById(R.id.btnToggleAutoBackup)
        tvAppUpdateStatus = findViewById(R.id.tvAppUpdateStatus)
        tvAppVersion = findViewById(R.id.tvAppVersion)
        tvAppVersion.text = "TINY-MANGA V${BuildConfig.VERSION_NAME}"
        tvCacheStatus = findViewById(R.id.tvCacheStatus)
        tvAutoUpdateStatus = findViewById(R.id.tvAutoUpdateStatus)
        btnToggleAutoUpdate = findViewById(R.id.btnToggleAutoUpdate)
        panelLibrary = findViewById(R.id.panelLibrary)
        rvLibrary = findViewById(R.id.rvLibrary)
        tvLibExtHeader = findViewById(R.id.tvLibExtHeader)
        rvLibExtHits = findViewById(R.id.rvLibExtHits)
        rvRecent = findViewById(R.id.rvRecent)
        rvBrowseTab = findViewById(R.id.rvBrowseTab)
        panelMore = findViewById(R.id.panelMore)
        tvEmptyState = findViewById(R.id.tvEmptyState)

        ivTabLibrary = findViewById(R.id.ivTabLibrary)
        ivTabHistory = findViewById(R.id.ivTabHistory)
        ivTabBrowse = findViewById(R.id.ivTabBrowse)
        ivTabMore = findViewById(R.id.ivTabMore)
        mainTopBar = findViewById(R.id.mainTopBar)
        libSelectionBar = findViewById(R.id.libSelectionBar)
        tvLibSelCount = findViewById(R.id.tvLibSelCount)
        mainBottomNav = findViewById(R.id.mainBottomNav)
        libSelectionActions = findViewById(R.id.libSelectionActions)

        findViewById<ImageButton>(R.id.btnLibSelClose).setOnClickListener {
            selectedLibraryIds.clear()
            lastLibSelectedPos = -1
            refreshUi()
        }
        findViewById<Button>(R.id.btnLibSelAll).setOnClickListener {
            selectedLibraryIds.clear()
            displayedLibraryEntries.forEach { selectedLibraryIds.add(it.id) }
            refreshUi()
        }
        findViewById<Button>(R.id.btnLibSelInvert).setOnClickListener {
            val next = linkedSetOf<String>()
            displayedLibraryEntries.forEach { if (it.id !in selectedLibraryIds) next.add(it.id) }
            selectedLibraryIds.clear()
            selectedLibraryIds.addAll(next)
            refreshUi()
        }
        findViewById<Button>(R.id.btnLibBatchUpdate).setOnClickListener { batchUpdateSelectedLibrary() }
        findViewById<Button>(R.id.btnLibBatchRead).setOnClickListener { batchMarkSelectedLibraryRead() }
        findViewById<Button>(R.id.btnLibBatchRemove).setOnClickListener { batchRemoveSelectedLibrary() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    selectedLibraryIds.isNotEmpty() -> {
                        selectedLibraryIds.clear()
                        lastLibSelectedPos = -1
                        refreshUi()
                    }
                    searchOpen -> btnHeaderSearch.performClick()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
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
            }
        )
        rvLibrary.layoutManager = GridLayoutManager(this, 2)
        rvLibrary.adapter = libraryAdapter

        libExtAdapter = GlobalSearchAdapter(imageExecutor) { hit -> openSearchHit(hit) }
        rvLibExtHits.layoutManager = LinearLayoutManager(this)
        rvLibExtHits.adapter = libExtAdapter

        recentAdapter = RecentAdapter(
            executor = imageExecutor,
            onClick = { item -> openHistoryItem(item, autoResume = false) },
            onPlayClick = { item -> openHistoryItem(item, autoResume = true) },
            onLongClick = { item ->
                AlertDialog.Builder(this)
                    .setTitle(item.title)
                    .setItems(arrayOf("Remove from History")) { _, _ ->
                        ProgressStore.remove(this, item.id)
                        refreshUi()
                    }
                    .show()
            }
        )
        rvRecent.layoutManager = LinearLayoutManager(this)
        rvRecent.adapter = recentAdapter

        browseAdapter = BrowseListAdapter(
            executor = imageExecutor,
            onExtClick = { ext -> openExtension(ext) },
            onSettingsClick = { ext -> openExtensionSettings(ext) },
            onUninstallClick = { ext -> uninstallExtension(ext) },
            onInstallClick = { item -> downloadAndInstall(item) },
            onWebClick = { url ->
                startActivity(Intent(this, WebViewActivity::class.java).apply {
                    putExtra(WebViewActivity.EXTRA_URL, url)
                })
            }
        )
        globalSearchAdapter = GlobalSearchAdapter(imageExecutor) { hit -> openSearchHit(hit) }
        rvBrowseTab.layoutManager = LinearLayoutManager(this)
        rvBrowseTab.adapter = browseAdapter

        btnHeaderSearch.setOnClickListener {
            searchOpen = !searchOpen
            if (!searchOpen) {
                searchQuery = ""
                etMainSearch.setText("")
                globalSearchActive = false
                if (currentTab == Tab.BROWSE) rvBrowseTab.adapter = browseAdapter
                hideLibExtHits()
                etMainSearch.clearFocus()
                hideKeyboard(etMainSearch)
            }
            etMainSearch.visibility = if (searchOpen) View.VISIBLE else View.GONE
            btnHeaderSearch.setImageResource(if (searchOpen) R.drawable.ic_close else R.drawable.ic_search)
            refreshUi()
            if (searchOpen) {
                etMainSearch.post { showKeyboard(etMainSearch) }
            }
        }

        btnHeaderAdd.setOnClickListener { showRepoDialog() }
        btnHeaderWeb.setOnClickListener { startActivity(Intent(this, WebViewActivity::class.java)) }
        btnHeaderAction.setOnClickListener { checkLibraryUpdates() }
        btnHeaderMore.setOnClickListener {
            if (currentTab == Tab.HISTORY) {
                AlertDialog.Builder(this)
                    .setItems(arrayOf("Clear all history")) { _, _ ->
                        ProgressStore.loadAll(this).keys.forEach { ProgressStore.remove(this, it) }
                        refreshUi()
                    }
                    .show()
            }
        }

        etMainSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                when (currentTab) {
                    Tab.LIBRARY -> {
                        refreshUi()
                        scheduleLibraryExtensionSearch(searchQuery)
                    }
                    Tab.HISTORY -> refreshUi()
                    Tab.BROWSE -> {
                        if (searchQuery.isEmpty() && globalSearchActive) {
                            globalSearchActive = false
                            rvBrowseTab.adapter = browseAdapter
                        }
                        refreshUi()
                    }
                    Tab.MORE -> Unit
                }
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

        findViewById<Button>(R.id.btnExportBackup).setOnClickListener {
            exportBackupLauncher.launch(BackupManager.suggestedFileName())
        }
        findViewById<Button>(R.id.btnImportBackup).setOnClickListener {
            importBackupLauncher.launch(arrayOf("*/*"))
        }
        btnToggleAutoBackup.setOnClickListener {
            val next = !BackupManager.isAutoBackupEnabled(this)
            BackupManager.setAutoBackupEnabled(this, next)
            refreshBackupStatus()
        }
        findViewById<Button>(R.id.btnStorageLocation).setOnClickListener {
            pickBackupFolderLauncher.launch(null)
        }
        btnToggleAutoUpdate.setOnClickListener {
            val next = !LibraryUpdater.isAutoUpdateEnabled(this)
            LibraryUpdater.setAutoUpdateEnabled(this, next)
            refreshAutoUpdateStatus()
        }
        findViewById<Button>(R.id.btnCheckAppUpdate).setOnClickListener {
            checkAppUpdateInteractive()
        }
        findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            executor.execute {
                ImageCache.clearAll(this)
                ChapterCache.clearAll(this)
                runOnUiThread {
                    Toast.makeText(this, "Image & chapter caches cleared", Toast.LENGTH_SHORT).show()
                    refreshCacheStatus()
                }
            }
        }

        findViewById<LinearLayout>(R.id.tabLibrary).setOnClickListener { switchTab(Tab.LIBRARY) }
        findViewById<LinearLayout>(R.id.tabHistory).setOnClickListener { switchTab(Tab.HISTORY) }
        findViewById<LinearLayout>(R.id.tabBrowse).setOnClickListener { switchTab(Tab.BROWSE) }
        findViewById<LinearLayout>(R.id.tabMore).setOnClickListener { switchTab(Tab.MORE) }

        BackgroundPreloader.start(this)
        BackupManager.maybeAutoBackupAsync(this)
        maybeAutoUpdateLibrary()
        requestNotifPermissionOnce()
        checkAppUpdateSilently()
        handleAutoOpen(intent)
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
            if (!searchOpen) {
                btnHeaderSearch.performClick()
            } else {
                etMainSearch.post { showKeyboard(etMainSearch) }
            }
            return
        }

        intent.getStringExtra("auto_search")?.trim()?.takeIf { it.isNotEmpty() }?.let { q ->
            searchOpen = true
            searchQuery = q
            etMainSearch.visibility = View.VISIBLE
            etMainSearch.setText(q)
            btnHeaderSearch.setImageResource(R.drawable.ic_close)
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
        tvLibExtHeader.visibility = View.GONE
        rvLibExtHits.visibility = View.GONE
        libExtAdapter.submit(emptyList(), "")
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

    private fun runLibraryExtensionSearch(query: String) {
        val token = libExtSearchToken.incrementAndGet()
        val sources = ExtensionHost.listInstalled(this).flatMap { ext ->
            val en = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
            val pick = if (en.isNotEmpty()) en else ext.sources
            pick.filterIsInstance<CatalogueSource>().take(1)
        }
        if (sources.isEmpty()) return

        tvLibExtHeader.text = "Searching extensions for \"$query\"..."
        tvLibExtHeader.visibility = View.VISIBLE
        rvLibExtHits.visibility = View.VISIBLE

        executor.execute {
            val hits = java.util.Collections.synchronizedList(mutableListOf<GlobalSearchHit>())
            val latch = CountDownLatch(sources.size)
            val pool = Executors.newFixedThreadPool(minOf(3, sources.size))
            for (src in sources) {
                pool.execute {
                    runCatching {
                        val mp = runBlocking {
                            withTimeout(10_000L) {
                                src.getSearchManga(1, query, src.getFilterList())
                            }
                        }
                        for (m in mp.mangas.take(6)) {
                            hits.add(GlobalSearchHit(src.id, src.name, m))
                        }
                    }
                    latch.countDown()
                }
            }
            latch.await()
            pool.shutdownNow()
            runOnUiThread {
                if (token != libExtSearchToken.get() || currentTab != Tab.LIBRARY || searchQuery != query) {
                    return@runOnUiThread
                }
                val sorted = hits.sortedByDescending {
                    FuzzyMatcher.match(it.manga.title, query)?.score ?: 0
                }
                if (sorted.isEmpty()) {
                    tvLibExtHeader.text = "No extension results for \"$query\""
                    rvLibExtHits.visibility = View.GONE
                } else {
                    tvLibExtHeader.text = "From Extensions (${sorted.size})"
                    rvLibExtHits.visibility = View.VISIBLE
                    libExtAdapter.submit(sorted, query)
                }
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
            val names = candidates.map { "${it.name} (${it.lang.uppercase()})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(ext.name)
                .setItems(names) { _, idx ->
                    val s = candidates[idx]
                    startActivity(Intent(this, BrowseActivity::class.java).apply {
                        putExtra(BrowseActivity.EXTRA_SOURCE_ID, s.id)
                        putExtra(BrowseActivity.EXTRA_SOURCE_NAME, s.name)
                    })
                }
                .show()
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

    private fun runGlobalSearch(query: String) {
        val sources = ExtensionHost.listInstalled(this).flatMap { ext ->
            val en = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
            val pick = if (en.isNotEmpty()) en else ext.sources
            pick.filterIsInstance<CatalogueSource>().take(1)
        }
        if (sources.isEmpty()) {
            Toast.makeText(this, "No extensions installed", Toast.LENGTH_SHORT).show()
            return
        }
        globalSearchActive = true
        tvUpdateBanner.visibility = View.VISIBLE
        tvUpdateBanner.text = "Searching ${sources.size} source(s) for \"$query\"..."
        rvBrowseTab.adapter = globalSearchAdapter
        globalSearchAdapter.submit(emptyList(), query)

        executor.execute {
            val hits = java.util.Collections.synchronizedList(mutableListOf<GlobalSearchHit>())
            val latch = CountDownLatch(sources.size)
            val pool = Executors.newFixedThreadPool(minOf(3, sources.size))
            for (src in sources) {
                pool.execute {
                    runCatching {
                        val mp = runBlocking {
                            withTimeout(12_000L) {
                                src.getSearchManga(1, query, src.getFilterList())
                            }
                        }
                        for (m in mp.mangas.take(8)) {
                            hits.add(GlobalSearchHit(src.id, src.name, m))
                        }
                    }
                    latch.countDown()
                }
            }
            latch.await()
            pool.shutdownNow()
            runOnUiThread {
                tvUpdateBanner.visibility = View.GONE
                val sorted = hits.sortedByDescending {
                    FuzzyMatcher.match(it.manga.title, query)?.score ?: 0
                }
                globalSearchAdapter.submit(sorted, query)
                tvEmptyState.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
                tvEmptyState.text = "No results for \"$query\"."
            }
        }
    }

    private fun showRepoDialog() {
        val repos = ExtensionRepoClient.getRepos(this)
        val options = mutableListOf("Add repo URL (index.pb)")
        if (repos.isNotEmpty()) options.add("Refresh repo list")
        options.addAll(repos.map { "Remove: $it" })
        AlertDialog.Builder(this)
            .setTitle("Extension Repos (user-supplied)")
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which == 0 -> promptAddRepoUrl()
                    repos.isNotEmpty() && which == 1 -> loadRepoExtensionsIfNeeded(forceRefresh = true)
                    else -> {
                        val idx = if (repos.isNotEmpty()) which - 2 else which - 1
                        ExtensionRepoClient.removeRepo(this, repos[idx])
                        cachedRepoExtensions = emptyList()
                        refreshUi()
                    }
                }
            }
            .show()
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
        val input = EditText(this).apply {
            hint = "https://.../index.pb"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Add Repo URL")
            .setView(input)
            .setPositiveButton("Add") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.startsWith("http")) {
                    ExtensionRepoClient.addRepo(this, url)
                    cachedRepoExtensions = emptyList()
                    loadRepoExtensionsIfNeeded(forceRefresh = true)
                    Toast.makeText(this, "Repo added — loading extensions...", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Enter a valid http(s) URL", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
                val urls = ArrayList(cached.chapters.map { it.url })
                val names = ArrayList(cached.chapters.map { it.name })
                val memos = ArrayList(cached.chapters.map { it.memo?.toString() ?: "" })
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
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_URLS, urls)
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_NAMES, names)
                    putStringArrayListExtra(ReaderActivity.EXTRA_CHAPTER_MEMOS, memos)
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
        tvUpdateBanner.text = "Updating ${targets.size} selected: 0/${targets.size}..."
        executor.execute {
            val summary = LibraryUpdater.updateEntriesBlocking(applicationContext, targets) { done, count ->
                runOnUiThread { tvUpdateBanner.text = "Updating ${targets.size} selected: $done/$count..." }
            }
            isUpdatingLibrary = false
            runOnUiThread {
                tvUpdateBanner.visibility = View.GONE
                refreshUi()
                Toast.makeText(
                    this,
                    if (summary.foundNew > 0) "Found ${summary.foundNew} new chapter(s)" else "All caught up",
                    Toast.LENGTH_SHORT
                ).show()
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

    private fun showLibraryMenu(entry: LibraryEntry) {
        AlertDialog.Builder(this)
            .setTitle(entry.title)
            .setItems(arrayOf("Open", "Resume", "Check for updates", "Mark all read", "Remove from Library")) { _, which ->
                when (which) {
                    0 -> openLibraryEntry(entry)
                    1 -> quickPlayLibraryEntry(entry, autoShowHud = false)
                    2 -> checkSingleUpdate(entry)
                    3 -> {
                        LibraryStore.upsert(
                            this,
                            entry.copy(unreadCount = 0, updatedAt = ProgressStore.nowIso())
                        )
                        refreshUi()
                    }
                    4 -> {
                        LibraryStore.remove(this, entry.id)
                        refreshUi()
                        Toast.makeText(this, "Removed ${entry.title}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun checkSingleUpdate(entry: LibraryEntry) {
        Toast.makeText(this, "Checking ${entry.title}...", Toast.LENGTH_SHORT).show()
        executor.execute {
            val src = ExtensionHost.getSource(entry.sourceId, this, entry.sourceName)
            if (src == null) {
                runOnUiThread {
                    Toast.makeText(this, "Source not installed: ${entry.sourceName}", Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            val manga = SManga.create().apply {
                url = entry.mangaUrl
                title = entry.title
            }
            val res = runCatching {
                SourceChapterFetcher.fetch(src, manga, entry.readChapterUrls, entry.readChapterKeys)
            }.getOrNull()
            runOnUiThread {
                if (res == null) {
                    Toast.makeText(this, "Update failed for ${entry.title}", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val allReadKeys = entry.readChapterKeys + res.discoveredReadKeys
                ChapterCache.save(
                    context = applicationContext,
                    sourceId = entry.sourceId,
                    mangaUrl = entry.mangaUrl,
                    data = CachedMangaChapters(
                        fetchedAtMs = System.currentTimeMillis(),
                        rawCount = res.rawCount,
                        description = res.mangaDetails?.description,
                        thumbnailUrl = res.mangaDetails?.thumbnail_url ?: entry.thumbnailUrl,
                        chapters = res.chapters
                    )
                )
                val unreadNow = res.chapters.count {
                    !SourceChapterFetcher.isChapterRead(it, entry.readChapterUrls, allReadKeys)
                }
                val diff = (res.chapters.size - entry.knownChapters).coerceAtLeast(0)
                LibraryStore.upsert(
                    this,
                    entry.copy(
                        knownChapters = res.chapters.size,
                        unreadCount = unreadNow,
                        readChapterKeys = allReadKeys,
                        lastCheckedAt = ProgressStore.nowIso(),
                        updatedAt = ProgressStore.nowIso()
                    )
                )
                refreshUi()
                Toast.makeText(
                    this,
                    if (diff > 0) "Found $diff new chapter(s)" else "Up to date ($unreadNow unread)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun checkLibraryUpdates() {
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
        tvUpdateBanner.text = "Updating library: 0/$total..."
        executor.execute {
            val summary = LibraryUpdater.updateAllBlocking(applicationContext) { done, count ->
                runOnUiThread {
                    tvUpdateBanner.text = "Updating library: $done/$count..."
                }
            }
            isUpdatingLibrary = false
            runOnUiThread {
                tvUpdateBanner.visibility = View.GONE
                refreshUi()
                val msg = buildString {
                    append(if (summary.foundNew > 0) "Found ${summary.foundNew} new chapter(s)" else "All caught up")
                    if (summary.missingSources > 0) append(" (${summary.missingSources} missing source)")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ExtensionHost.listInstalled(this, forceRefresh = true)
        refreshUi()
        if (currentTab == Tab.BROWSE) loadRepoExtensionsIfNeeded(forceRefresh = false)
    }

    override fun onDestroy() {
        libExtSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        executor.shutdownNow()
        imageExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun switchTab(tab: Tab) {
        if (currentTab != tab) {
            currentTab = tab
            if (tab != Tab.BROWSE && globalSearchActive) {
                globalSearchActive = false
                rvBrowseTab.adapter = browseAdapter
            }
            if (tab != Tab.LIBRARY) {
                hideLibExtHits()
                selectedLibraryIds.clear()
                lastLibSelectedPos = -1
            }
            if (searchOpen && tab == Tab.MORE) {
                etMainSearch.clearFocus()
                hideKeyboard(etMainSearch)
            }
        }
        refreshUi()
        if (tab == Tab.BROWSE) loadRepoExtensionsIfNeeded(forceRefresh = false)
    }

    private fun refreshBackupStatus() {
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

    private fun refreshCacheStatus() {
        val appCtx = applicationContext
        executor.execute {
            val bytes = ImageCache.cacheSizeBytes(appCtx)
            val mb = bytes / (1024.0 * 1024.0)
            runOnUiThread {
                tvCacheStatus.text = "Image & page cache: %.1f MB".format(Locale.ENGLISH, mb)
            }
        }
    }

    private fun refreshAutoUpdateStatus() {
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
        mainTopBar.visibility = if (selectingLib) View.GONE else View.VISIBLE
        libSelectionBar.visibility = if (selectingLib) View.VISIBLE else View.GONE
        mainBottomNav.visibility = if (selectingLib) View.GONE else View.VISIBLE
        libSelectionActions.visibility = if (selectingLib) View.VISIBLE else View.GONE
        if (selectingLib) {
            tvLibSelCount.text = "${selectedLibraryIds.size} SELECTED"
        }

        panelLibrary.visibility = View.GONE
        rvRecent.visibility = View.GONE
        rvBrowseTab.visibility = View.GONE
        panelMore.visibility = View.GONE
        tvEmptyState.visibility = View.GONE

        btnHeaderSearch.visibility = if (currentTab == Tab.MORE) View.GONE else View.VISIBLE
        btnHeaderAction.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderAdd.visibility = if (currentTab == Tab.BROWSE) View.VISIBLE else View.GONE
        btnHeaderWeb.visibility = if (currentTab == Tab.BROWSE) View.VISIBLE else View.GONE
        btnHeaderMore.visibility = if (currentTab == Tab.HISTORY) View.VISIBLE else View.GONE
        etMainSearch.visibility = if (currentTab != Tab.MORE && searchOpen) View.VISIBLE else View.GONE
        etMainSearch.hint = when (currentTab) {
            Tab.HISTORY -> "Fuzzy filter history..."
            Tab.BROWSE -> "Search installed & available extensions..."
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
                    val installed = ExtensionHost.listInstalled(this, forceRefresh = false)
                    val installedPkgs = installed.map { it.pkgName }.toSet()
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
                    when {
                        repoLoading -> rows.add(BrowseRow.Header("LOADING REPO EXTENSIONS..."))
                        repos.isEmpty() -> rows.add(BrowseRow.Header("TAP + ABOVE TO ADD A REPO URL (INDEX.PB)"))
                        cachedRepoExtensions.isEmpty() -> {
                            val err = ExtensionRepoClient.lastError ?: "EMPTY"
                            rows.add(BrowseRow.Header("REPO LOAD FAILED: $err — TAP + TO RETRY"))
                        }
                        searchQuery.isBlank() -> {
                            val multi = availFiltered.filter { it.lang.equals("all", ignoreCase = true) }
                            val english = availFiltered.filter { it.lang.equals("en", ignoreCase = true) }
                            if (multi.isNotEmpty()) {
                                rows.add(BrowseRow.Header("MULTI (${multi.size})"))
                                for (item in multi) rows.add(BrowseRow.Available(item, IntArray(0)))
                            }
                            if (english.isNotEmpty()) {
                                rows.add(BrowseRow.Header("ENGLISH (${english.size})"))
                                for (item in english) rows.add(BrowseRow.Available(item, IntArray(0)))
                            }
                            if (multi.isEmpty() && english.isEmpty() && availFiltered.isNotEmpty()) {
                                rows.add(BrowseRow.Header("AVAILABLE (${availFiltered.size})"))
                                for (item in availFiltered) rows.add(BrowseRow.Available(item, IntArray(0)))
                            }
                        }
                        else -> {
                            val availMatches = availFiltered.mapNotNull { item ->
                                val hay = "${item.name} ${ExtensionRepoClient.languageLabel(item.lang)} ${item.lang}"
                                FuzzyMatcher.match(hay, searchQuery)?.let { m -> item to m }
                            }.sortedByDescending { it.second.score }
                                .map { it.first to FuzzyMatcher.match(it.first.name, searchQuery)?.indices.orEmptyArray() }
                            if (availMatches.isNotEmpty()) {
                                rows.add(BrowseRow.Header("AVAILABLE (${availMatches.size})"))
                                for ((item, idxs) in availMatches) {
                                    rows.add(BrowseRow.Available(item, idxs))
                                }
                            }
                        }
                    }

                    rvBrowseTab.adapter = browseAdapter
                    browseAdapter.submit(rows)
                    if (rows.isEmpty()) {
                        tvEmptyState.text = getString(R.string.empty_extensions)
                        tvEmptyState.visibility = View.VISIBLE
                    }
                }
            }
            Tab.MORE -> {
                tvHeaderTitle.text = "More"
                panelMore.visibility = View.VISIBLE
                refreshBackupStatus()
                refreshAutoUpdateStatus()
                refreshAppUpdateStatus()
                refreshCacheStatus()
            }
        }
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
        private val onLongClick: (LibraryEntry, Int) -> Unit
    ) : RecyclerView.Adapter<LibraryAdapter.VH>() {

        private var items: List<Pair<LibraryEntry, IntArray>> = emptyList()

        fun submit(newItems: List<Pair<LibraryEntry, IntArray>>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_library_card, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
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
                        val httpSrc = ExtensionHost.getHttpSource(item.sourceId, ctx, item.sourceName)
                        val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                        val headers = runCatching { httpSrc?.headers }.getOrNull()
                        val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 480, client, headers)
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) {
                                holder.cover.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
            holder.itemView.setOnClickListener { onClick(item, position) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item, position)
                true
            }
        }

        override fun getItemCount(): Int = items.size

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
        private val onClick: (ReadingProgress) -> Unit,
        private val onPlayClick: (ReadingProgress) -> Unit,
        private val onLongClick: (ReadingProgress) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {

        private var items: List<Pair<ReadingProgress, IntArray>> = emptyList()
        private var libMap: Map<String, LibraryEntry> = emptyMap()

        private val dateFmt = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
        private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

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
            holder.title.text = FuzzyMatcher.highlight(item.title, indices)

            val chText = item.chapter.trim().replace(Regex("(\\d+)\\.0\\b"), "$1")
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
                        val httpSrc = ExtensionHost.getHttpSource(srcId, ctx, srcName)
                        val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                        val headers = runCatching { httpSrc?.headers }.getOrNull()
                        val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 480, client, headers)
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
                        }
                    }
                }
            }

            holder.playBtn.setOnClickListener { onPlayClick(item) }
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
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
        data class Header(val title: String) : BrowseRow()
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
        private val onUninstallClick: (InstalledExtension) -> Unit,
        private val onInstallClick: (RepoExtensionItem) -> Unit,
        private val onWebClick: (String) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_EXT = 1
        }

        private var rows: List<BrowseRow> = emptyList()
        private val pkgIconCache = HashMap<String, android.graphics.drawable.Drawable?>()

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
                HeaderVH(inf.inflate(R.layout.item_section_header, parent, false))
            } else {
                ExtVH(inf.inflate(R.layout.item_extension, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is BrowseRow.Header -> (holder as HeaderVH).title.text = row.title
                is BrowseRow.Installed -> {
                    val h = holder as ExtVH
                    val ext = row.ext
                    val repoTag = row.repoMatch?.repoShortName?.takeIf { it.isNotBlank() }?.let { " @$it" }.orEmpty()
                    h.name.text = FuzzyMatcher.highlight(ext.displayName, row.indices)
                    h.meta.text = listOfNotNull(
                        ExtensionRepoClient.languageLabel(ext.lang),
                        ext.versionName + repoTag,
                        if (ext.isNsfw) "18+" else null
                    ).joinToString(" · ")
                    val icon = pkgIconCache.getOrPut(ext.pkgName) {
                        runCatching {
                            h.itemView.context.packageManager.getApplicationIcon(ext.pkgName)
                        }.getOrNull()
                    }
                    h.icon.setImageDrawable(icon)
                    h.icon.tag = ext.pkgName
                    h.btnWeb.visibility = View.GONE
                    val repoMatch = row.repoMatch
                    if (repoMatch != null && repoMatch.versionCode > ext.versionCode) {
                        h.btnInstall.visibility = View.VISIBLE
                        h.btnInstall.setOnClickListener { onInstallClick(repoMatch) }
                    } else {
                        h.btnInstall.visibility = View.GONE
                    }
                    val hasSettings = ext.sources.any { it is ConfigurableSource }
                    h.btnSettings.visibility = if (hasSettings) View.VISIBLE else View.GONE
                    h.btnSettings.setOnClickListener { onSettingsClick(ext) }
                    h.btnUninstall.visibility = View.VISIBLE
                    h.btnUninstall.setOnClickListener { onUninstallClick(ext) }
                    h.itemView.setOnClickListener { onExtClick(ext) }
                    h.itemView.setOnLongClickListener {
                        onSettingsClick(ext)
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
                    h.btnWeb.visibility = if (item.baseUrl.isNotBlank()) View.VISIBLE else View.GONE
                    h.btnWeb.setOnClickListener { onWebClick(item.baseUrl) }
                    h.btnSettings.visibility = View.GONE
                    h.btnUninstall.visibility = View.GONE
                    h.btnInstall.visibility = View.VISIBLE
                    h.btnInstall.setOnClickListener { onInstallClick(item) }
                    h.itemView.setOnClickListener { onInstallClick(item) }
                    h.itemView.setOnLongClickListener(null)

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

        class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvSectionHeader)
        }

        class ExtVH(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.ivExtIcon)
            val name: TextView = view.findViewById(R.id.tvExtName)
            val meta: TextView = view.findViewById(R.id.tvExtMeta)
            val btnWeb: ImageButton = view.findViewById(R.id.btnExtWeb)
            val btnSettings: ImageButton = view.findViewById(R.id.btnExtSettings)
            val btnUninstall: ImageButton = view.findViewById(R.id.btnExtUninstall)
            val btnInstall: ImageButton = view.findViewById(R.id.btnExtInstall)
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
                .inflate(R.layout.item_history, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val hit = items[position]
            val indices = FuzzyMatcher.match(hit.manga.title, query)?.indices ?: IntArray(0)
            holder.title.text = FuzzyMatcher.highlight(hit.manga.title, indices)
            holder.meta.text = hit.sourceName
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
                        val httpSrc = ExtensionHost.getHttpSource(hit.sourceId, ctx, hit.sourceName)
                        val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                        val headers = runCatching { httpSrc?.headers }.getOrNull()
                        val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 480, client, headers)
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
                        }
                    }
                }
            }
            holder.itemView.setOnClickListener { onClick(hit) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivHistCover)
            val title: TextView = view.findViewById(R.id.tvHistTitle)
            val meta: TextView = view.findViewById(R.id.tvHistMeta)
            val playBtn: ImageButton = view.findViewById(R.id.btnHistPlay)
        }
    }
}
