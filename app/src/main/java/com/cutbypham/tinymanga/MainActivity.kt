package com.cutbypham.tinymanga

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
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

    private val executor = Executors.newFixedThreadPool(4)
    private var currentTab = Tab.LIBRARY
    private var searchQuery: String = ""
    private var searchOpen: Boolean = false
    private var globalSearchActive: Boolean = false
    @Volatile private var isUpdatingLibrary = false

    private var libColumns: Int = 2
    private var libSort: String = "unread_asc"
    private var libUnreadOnly: Boolean = false

    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderSearch: ImageButton
    private lateinit var btnHeaderFilter: ImageButton
    private lateinit var btnHeaderAdd: ImageButton
    private lateinit var btnHeaderWeb: ImageButton
    private lateinit var btnHeaderAction: ImageButton
    private lateinit var btnHeaderMore: ImageButton
    private lateinit var etMainSearch: EditText
    private lateinit var tvUpdateBanner: TextView
    private lateinit var tvSyncStatus: TextView
    private lateinit var tvCacheStatus: TextView
    private lateinit var rvLibrary: RecyclerView
    private lateinit var rvRecent: RecyclerView
    private lateinit var rvBrowseTab: RecyclerView
    private lateinit var panelMore: ScrollView
    private lateinit var tvEmptyState: TextView

    private lateinit var pillLibrary: FrameLayout
    private lateinit var pillHistory: FrameLayout
    private lateinit var pillBrowse: FrameLayout
    private lateinit var pillMore: FrameLayout
    private lateinit var ivTabLibrary: ImageView
    private lateinit var ivTabHistory: ImageView
    private lateinit var ivTabBrowse: ImageView
    private lateinit var ivTabMore: ImageView
    private lateinit var tvTabLibrary: TextView
    private lateinit var tvTabHistory: TextView
    private lateinit var tvTabBrowse: TextView
    private lateinit var tvTabMore: TextView

    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var recentAdapter: RecentAdapter
    private lateinit var browseExtAdapter: BrowseExtAdapter
    private lateinit var globalSearchAdapter: GlobalSearchAdapter

    private val openCbzLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistReadPermission(uri)
            openReader(uri, isTree = false)
        }
    }

    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistReadPermission(uri)
            openReader(uri, isTree = true)
        }
    }

    private val pickProgressSyncLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            ProgressStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

    private val createProgressSyncLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            ProgressStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

    private val pickLibrarySyncLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            LibraryStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

    private val createLibrarySyncLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            LibraryStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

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

        val prefs = getSharedPreferences("tiny_manga_prefs", Context.MODE_PRIVATE)
        libColumns = prefs.getInt("lib_columns", 2).coerceIn(2, 3)
        libSort = prefs.getString("lib_sort", "unread_asc") ?: "unread_asc"
        libUnreadOnly = prefs.getBoolean("lib_unread_only", false)

        tvHeaderTitle = findViewById(R.id.tvHeaderTitle)
        btnHeaderSearch = findViewById(R.id.btnHeaderSearch)
        btnHeaderFilter = findViewById(R.id.btnHeaderFilter)
        btnHeaderAdd = findViewById(R.id.btnHeaderAdd)
        btnHeaderWeb = findViewById(R.id.btnHeaderWeb)
        btnHeaderAction = findViewById(R.id.btnHeaderAction)
        btnHeaderMore = findViewById(R.id.btnHeaderMore)
        etMainSearch = findViewById(R.id.etMainSearch)
        tvUpdateBanner = findViewById(R.id.tvUpdateBanner)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        tvCacheStatus = findViewById(R.id.tvCacheStatus)
        rvLibrary = findViewById(R.id.rvLibrary)
        rvRecent = findViewById(R.id.rvRecent)
        rvBrowseTab = findViewById(R.id.rvBrowseTab)
        panelMore = findViewById(R.id.panelMore)
        tvEmptyState = findViewById(R.id.tvEmptyState)

        pillLibrary = findViewById(R.id.pillLibrary)
        pillHistory = findViewById(R.id.pillHistory)
        pillBrowse = findViewById(R.id.pillBrowse)
        pillMore = findViewById(R.id.pillMore)
        ivTabLibrary = findViewById(R.id.ivTabLibrary)
        ivTabHistory = findViewById(R.id.ivTabHistory)
        ivTabBrowse = findViewById(R.id.ivTabBrowse)
        ivTabMore = findViewById(R.id.ivTabMore)
        tvTabLibrary = findViewById(R.id.tvTabLibrary)
        tvTabHistory = findViewById(R.id.tvTabHistory)
        tvTabBrowse = findViewById(R.id.tvTabBrowse)
        tvTabMore = findViewById(R.id.tvTabMore)

        libraryAdapter = LibraryAdapter(
            executor = executor,
            columns = libColumns,
            onClick = { entry -> openLibraryEntry(entry) },
            onPlayClick = { entry -> quickPlayLibraryEntry(entry, autoShowHud = false) },
            onLongClick = { entry -> showLibraryMenu(entry) }
        )
        rvLibrary.layoutManager = GridLayoutManager(this, libColumns)
        rvLibrary.adapter = libraryAdapter

        recentAdapter = RecentAdapter(
            executor = executor,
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

        browseExtAdapter = BrowseExtAdapter(
            onClick = { ext -> openExtension(ext) },
            onSettingsClick = { ext -> openExtensionSettings(ext) }
        )
        globalSearchAdapter = GlobalSearchAdapter(
            executor = executor,
            onClick = { hit ->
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
        )
        rvBrowseTab.layoutManager = LinearLayoutManager(this)
        rvBrowseTab.adapter = browseExtAdapter

        btnHeaderSearch.setOnClickListener {
            searchOpen = !searchOpen
            if (!searchOpen) {
                searchQuery = ""
                etMainSearch.setText("")
                globalSearchActive = false
                if (currentTab == Tab.BROWSE) rvBrowseTab.adapter = browseExtAdapter
            }
            etMainSearch.visibility = if (searchOpen) View.VISIBLE else View.GONE
            btnHeaderSearch.setImageResource(if (searchOpen) R.drawable.ic_close else R.drawable.ic_search)
            refreshUi()
        }

        btnHeaderFilter.setOnClickListener { showLibraryFilterDialog() }
        btnHeaderAdd.setOnClickListener { showRepoDialog() }
        btnHeaderWeb.setOnClickListener { startActivity(Intent(this, WebViewActivity::class.java)) }
        btnHeaderAction.setOnClickListener { checkLibraryUpdates() }
        btnHeaderMore.setOnClickListener { showOverflowMenu() }

        etMainSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                if (currentTab == Tab.LIBRARY || currentTab == Tab.HISTORY) {
                    refreshUi()
                } else if (currentTab == Tab.BROWSE && searchQuery.isEmpty() && globalSearchActive) {
                    globalSearchActive = false
                    rvBrowseTab.adapter = browseExtAdapter
                    refreshUi()
                }
            }
        })
        etMainSearch.setOnEditorActionListener { _, actionId, _ ->
            if (currentTab == Tab.BROWSE &&
                (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO)
            ) {
                val q = etMainSearch.text?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) runGlobalSearch(q)
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.btnOpenCbz).setOnClickListener {
            openCbzLauncher.launch(arrayOf("application/vnd.comicbook+zip", "application/zip", "*/*"))
        }
        findViewById<Button>(R.id.btnOpenFolder).setOnClickListener {
            openFolderLauncher.launch(null)
        }
        findViewById<Button>(R.id.btnPickSync).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Syncthing progress.json")
                .setItems(arrayOf("Pick existing progress.json", "Create new progress.json")) { _, which ->
                    if (which == 0) pickProgressSyncLauncher.launch(arrayOf("application/json", "*/*"))
                    else createProgressSyncLauncher.launch("progress.json")
                }
                .show()
        }
        findViewById<Button>(R.id.btnPickLibrarySync).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Syncthing library.json")
                .setItems(arrayOf("Pick existing library.json", "Create new library.json")) { _, which ->
                    if (which == 0) pickLibrarySyncLauncher.launch(arrayOf("application/json", "*/*"))
                    else createLibrarySyncLauncher.launch("library.json")
                }
                .show()
        }
        findViewById<Button>(R.id.btnImportBackup).setOnClickListener {
            importBackupLauncher.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnClearCache).setOnClickListener {
            executor.execute {
                ImageCache.clearAll(this)
                runOnUiThread {
                    Toast.makeText(this, "Image cache cleared", Toast.LENGTH_SHORT).show()
                    refreshCacheStatus()
                }
            }
        }

        findViewById<LinearLayout>(R.id.tabLibrary).setOnClickListener { switchTab(Tab.LIBRARY) }
        findViewById<LinearLayout>(R.id.tabHistory).setOnClickListener { switchTab(Tab.HISTORY) }
        findViewById<LinearLayout>(R.id.tabBrowse).setOnClickListener { switchTab(Tab.BROWSE) }
        findViewById<LinearLayout>(R.id.tabMore).setOnClickListener { switchTab(Tab.MORE) }

        handleAutoOpen(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutoOpen(intent)
    }

    private fun handleAutoOpen(intent: Intent?) {
        if (intent == null) return

        intent.getStringExtra("auto_tab")?.trim()?.lowercase(Locale.ROOT)?.let { tab ->
            when (tab) {
                "library" -> switchTab(Tab.LIBRARY)
                "history" -> switchTab(Tab.HISTORY)
                "browse", "extensions" -> switchTab(Tab.BROWSE)
                "more", "local" -> switchTab(Tab.MORE)
            }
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

    private fun showLibraryFilterDialog() {
        val options = arrayOf(
            "${if (libSort == "unread_asc") "● " else "   "}Sort: Unread (smallest first)",
            "${if (libSort == "unread_desc") "● " else "   "}Sort: Unread (largest first)",
            "${if (libSort == "alpha") "● " else "   "}Sort: Alphabetical",
            "${if (libSort == "recent") "● " else "   "}Sort: Recently updated",
            "${if (libUnreadOnly) "☑ " else "☐ "}Filter: Unread only",
            "Grid: Switch to ${if (libColumns == 2) "3" else "2"} columns"
        )
        AlertDialog.Builder(this)
            .setTitle("Display & Sort")
            .setItems(options) { _, which ->
                val prefs = getSharedPreferences("tiny_manga_prefs", Context.MODE_PRIVATE).edit()
                when (which) {
                    0 -> { libSort = "unread_asc"; prefs.putString("lib_sort", libSort) }
                    1 -> { libSort = "unread_desc"; prefs.putString("lib_sort", libSort) }
                    2 -> { libSort = "alpha"; prefs.putString("lib_sort", libSort) }
                    3 -> { libSort = "recent"; prefs.putString("lib_sort", libSort) }
                    4 -> { libUnreadOnly = !libUnreadOnly; prefs.putBoolean("lib_unread_only", libUnreadOnly) }
                    5 -> {
                        libColumns = if (libColumns == 2) 3 else 2
                        prefs.putInt("lib_columns", libColumns)
                        rvLibrary.layoutManager = GridLayoutManager(this, libColumns)
                        libraryAdapter.setColumns(libColumns)
                    }
                }
                prefs.apply()
                refreshUi()
            }
            .show()
    }

    private fun showOverflowMenu() {
        when (currentTab) {
            Tab.LIBRARY -> {
                AlertDialog.Builder(this)
                    .setItems(arrayOf("Update library", "Switch to ${if (libColumns == 2) "3" else "2"}-column grid", "Import .tachibk backup")) { _, which ->
                        when (which) {
                            0 -> checkLibraryUpdates()
                            1 -> {
                                libColumns = if (libColumns == 2) 3 else 2
                                getSharedPreferences("tiny_manga_prefs", Context.MODE_PRIVATE)
                                    .edit().putInt("lib_columns", libColumns).apply()
                                rvLibrary.layoutManager = GridLayoutManager(this, libColumns)
                                libraryAdapter.setColumns(libColumns)
                                refreshUi()
                            }
                            2 -> importBackupLauncher.launch(arrayOf("*/*"))
                        }
                    }
                    .show()
            }
            Tab.HISTORY -> {
                AlertDialog.Builder(this)
                    .setItems(arrayOf("Clear all history")) { _, _ ->
                        ProgressStore.loadAll(this).keys.forEach { ProgressStore.remove(this, it) }
                        refreshUi()
                    }
                    .show()
            }
            else -> Unit
        }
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

    private fun runGlobalSearch(query: String) {
        val exts = ExtensionHost.listInstalled(this)
        val sources = exts.flatMap { ext ->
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
        globalSearchAdapter.submit(emptyList())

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
                globalSearchAdapter.submit(hits.toList())
                tvEmptyState.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
                tvEmptyState.text = "No results for \"$query\"."
            }
        }
    }

    private fun showRepoDialog() {
        val repos = ExtensionRepoClient.getRepos(this)
        val options = mutableListOf("Add repo index.min.json URL")
        options.addAll(repos.map { "Browse: $it" })
        AlertDialog.Builder(this)
            .setTitle("Extension Repos (user-supplied)")
            .setItems(options.toTypedArray()) { _, which ->
                if (which == 0) promptAddRepoUrl()
                else browseRepo(repos[which - 1])
            }
            .show()
    }

    private fun promptAddRepoUrl() {
        val input = EditText(this).apply {
            hint = "https://.../index.min.json"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Add Repo URL")
            .setView(input)
            .setPositiveButton("Add & Browse") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                if (url.startsWith("http")) {
                    ExtensionRepoClient.addRepo(this, url)
                    browseRepo(url)
                } else {
                    Toast.makeText(this, "Enter a valid http(s) URL", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun browseRepo(repoUrl: String) {
        Toast.makeText(this, "Loading repo index...", Toast.LENGTH_SHORT).show()
        executor.execute {
            val res = ExtensionRepoClient.fetchIndex(repoUrl)
            runOnUiThread {
                val items = res.getOrNull()
                if (items == null) {
                    Toast.makeText(this, "Repo failed: ${res.exceptionOrNull()?.message.orEmpty()}", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val labels = items.map { "${it.name} (${it.lang}) v${it.version}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Available (${items.size})")
                    .setItems(labels) { _, idx -> downloadAndInstall(items[idx]) }
                    .setNeutralButton("Remove Repo") { _, _ ->
                        ExtensionRepoClient.removeRepo(this, repoUrl)
                        refreshUi()
                    }
                    .show()
            }
        }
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
                startActivity(Intent(this, ReaderActivity::class.java).apply {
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
                    if (autoShowHud) putExtra("auto_show_hud", true)
                })
                return
            }
        }
        Toast.makeText(this, "Resuming ${entry.title}...", Toast.LENGTH_SHORT).show()
        openLibraryEntry(entry, autoResume = true, autoShowHud = autoShowHud)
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
        })
    }

    private fun openHistoryItem(item: ReadingProgress, autoResume: Boolean) {
        val rawUri = item.localUri
        if (!rawUri.isNullOrBlank()) {
            val uri = runCatching { Uri.parse(rawUri) }.getOrNull()
            if (uri != null) {
                val isTree = uri.path?.contains("/tree/") == true
                openReader(uri, isTree = isTree, initialPage = item.page, mode = item.mode)
                return
            }
        }
        val libEntry = LibraryStore.loadAll(this)[item.id]
        if (libEntry != null) {
            openLibraryEntry(libEntry, autoResume = autoResume)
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
                    1 -> openLibraryEntry(entry, autoResume = true)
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
        val entries = LibraryStore.loadAll(this).values.toList()
        if (entries.isEmpty()) {
            Toast.makeText(this, "Library is empty", Toast.LENGTH_SHORT).show()
            return
        }
        isUpdatingLibrary = true
        tvUpdateBanner.visibility = View.VISIBLE
        tvUpdateBanner.text = "Updating library: 0/${entries.size}..."

        executor.execute {
            ExtensionHost.listInstalled(this)
            val done = AtomicInteger(0)
            val foundNew = AtomicInteger(0)
            val missingSources = AtomicInteger(0)
            val latch = CountDownLatch(entries.size)
            val pool = Executors.newFixedThreadPool(minOf(3, entries.size))

            for (entry in entries) {
                pool.execute {
                    try {
                        val src = ExtensionHost.getSource(entry.sourceId, this, entry.sourceName)
                        if (src == null) {
                            missingSources.incrementAndGet()
                        } else {
                            val manga = SManga.create().apply {
                                url = entry.mangaUrl
                                title = entry.title
                            }
                            val res = runCatching {
                                SourceChapterFetcher.fetch(src, manga, entry.readChapterUrls, entry.readChapterKeys)
                            }.getOrNull()
                            if (res != null) {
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
                                if (diff > 0) foundNew.addAndGet(diff)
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
                            }
                        }
                    } finally {
                        val d = done.incrementAndGet()
                        runOnUiThread {
                            tvUpdateBanner.text = "Updating library: $d/${entries.size}..."
                        }
                        latch.countDown()
                    }
                }
            }
            latch.await()
            pool.shutdownNow()
            isUpdatingLibrary = false
            runOnUiThread {
                tvUpdateBanner.visibility = View.GONE
                refreshUi()
                val msg = buildString {
                    val fn = foundNew.get()
                    val ms = missingSources.get()
                    append(if (fn > 0) "Found $fn new chapter(s)" else "All caught up")
                    if (ms > 0) append(" ($ms missing source)")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        LibraryStore.refreshFromSyncAsync(this) { runOnUiThread { refreshUi() } }
        ProgressStore.refreshFromSyncAsync(this) { runOnUiThread { refreshUi() } }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun switchTab(tab: Tab) {
        if (currentTab != tab) {
            currentTab = tab
            if (tab != Tab.BROWSE && globalSearchActive) {
                globalSearchActive = false
                rvBrowseTab.adapter = browseExtAdapter
            }
        }
        refreshUi()
    }

    private fun refreshCacheStatus() {
        val bytes = ImageCache.cacheSizeBytes(this)
        val mb = bytes / (1024.0 * 1024.0)
        tvCacheStatus.text = "Image & page cache: %.1f MB".format(Locale.ENGLISH, mb)
    }

    private fun refreshUi() {
        val activeLabel = 0xFFADC6FF.toInt()
        val dimColor = 0xFFA1A1AA.toInt()
        val activeIcon = 0xFFFFFFFF.toInt()

        fun styleTab(tab: Tab, pill: FrameLayout, iv: ImageView, tv: TextView) {
            val active = currentTab == tab
            pill.setBackgroundResource(if (active) R.drawable.bg_nav_pill else android.R.color.transparent)
            iv.setColorFilter(if (active) activeIcon else dimColor)
            tv.setTextColor(if (active) activeLabel else dimColor)
            tv.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }

        styleTab(Tab.LIBRARY, pillLibrary, ivTabLibrary, tvTabLibrary)
        styleTab(Tab.HISTORY, pillHistory, ivTabHistory, tvTabHistory)
        styleTab(Tab.BROWSE, pillBrowse, ivTabBrowse, tvTabBrowse)
        styleTab(Tab.MORE, pillMore, ivTabMore, tvTabMore)

        val pUri = ProgressStore.getSyncUri(this)
        val lUri = LibraryStore.getSyncUri(this)
        tvSyncStatus.text = when {
            pUri != null || lUri != null -> "Sync: ${if (pUri != null) "progress.json" else ""}${if (pUri != null && lUri != null) " + " else ""}${if (lUri != null) "library.json" else ""}"
            else -> getString(R.string.sync_status_local)
        }

        rvLibrary.visibility = View.GONE
        rvRecent.visibility = View.GONE
        rvBrowseTab.visibility = View.GONE
        panelMore.visibility = View.GONE
        tvEmptyState.visibility = View.GONE

        btnHeaderSearch.visibility = if (currentTab == Tab.MORE) View.GONE else View.VISIBLE
        btnHeaderFilter.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderAction.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderAdd.visibility = if (currentTab == Tab.BROWSE) View.VISIBLE else View.GONE
        btnHeaderWeb.visibility = if (currentTab == Tab.BROWSE) View.VISIBLE else View.GONE
        btnHeaderMore.visibility = if (currentTab == Tab.LIBRARY || currentTab == Tab.HISTORY) View.VISIBLE else View.GONE
        etMainSearch.visibility = if (currentTab != Tab.MORE && searchOpen) View.VISIBLE else View.GONE
        etMainSearch.hint = when (currentTab) {
            Tab.HISTORY -> "Filter history..."
            Tab.BROWSE -> "Global search across sources (Enter)"
            else -> "Search library..."
        }

        when (currentTab) {
            Tab.LIBRARY -> {
                tvHeaderTitle.text = "Library"
                val allMap = LibraryStore.loadAll(this)
                var filtered = allMap.values.asSequence()
                if (libUnreadOnly) filtered = filtered.filter { it.unreadCount > 0 }
                if (searchQuery.isNotBlank()) {
                    filtered = filtered.filter {
                        it.title.contains(searchQuery, ignoreCase = true) ||
                            it.sourceName.contains(searchQuery, ignoreCase = true)
                    }
                }
                val list = filtered.toList()
                val sorted = when (libSort) {
                    "unread_desc" -> list.sortedWith(
                        compareByDescending<LibraryEntry> { it.unreadCount }.thenBy { it.title.lowercase() }
                    )
                    "alpha" -> list.sortedBy { it.title.lowercase() }
                    "recent" -> list.sortedByDescending { it.updatedAt }
                    else -> list.sortedWith(
                        compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                            .thenBy { it.unreadCount }
                            .thenBy { it.title.lowercase() }
                    )
                }
                libraryAdapter.submit(sorted)
                rvLibrary.visibility = View.VISIBLE
                if (sorted.isEmpty()) {
                    tvEmptyState.text = when {
                        searchQuery.isNotBlank() -> "No matches for \"$searchQuery\"."
                        libUnreadOnly -> "All caught up — no unread titles."
                        else -> "Library is empty.\nOpen Browse to add favorites, or import a .tachibk backup from More."
                    }
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.HISTORY -> {
                tvHeaderTitle.text = "History"
                val libMap = LibraryStore.loadAll(this)
                var items = ProgressStore.loadAll(this).values.sortedByDescending { it.updatedAt }
                if (searchQuery.isNotBlank()) {
                    items = items.filter { it.title.contains(searchQuery, ignoreCase = true) }
                }
                recentAdapter.submit(items, libMap)
                rvRecent.visibility = View.VISIBLE
                if (items.isEmpty()) {
                    tvEmptyState.text = getString(R.string.empty_recent)
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.BROWSE -> {
                tvHeaderTitle.text = "Browse"
                rvBrowseTab.visibility = View.VISIBLE
                if (!globalSearchActive) {
                    val exts = ExtensionHost.listInstalled(this, forceRefresh = false)
                    rvBrowseTab.adapter = browseExtAdapter
                    browseExtAdapter.submit(exts)
                    if (exts.isEmpty()) {
                        tvEmptyState.text = getString(R.string.empty_extensions)
                        tvEmptyState.visibility = View.VISIBLE
                    }
                }
            }
            Tab.MORE -> {
                tvHeaderTitle.text = "More"
                panelMore.visibility = View.VISIBLE
                refreshCacheStatus()
            }
        }
    }

    private fun openReader(
        uri: Uri,
        isTree: Boolean,
        initialPage: Int? = null,
        mode: String? = null
    ) {
        startActivity(Intent(this, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, uri.toString())
            putExtra(ReaderActivity.EXTRA_IS_TREE, isTree)
            if (initialPage != null) putExtra(ReaderActivity.EXTRA_INITIAL_PAGE, initialPage)
            if (mode != null) putExtra(ReaderActivity.EXTRA_MODE, mode)
        })
    }

    private fun persistReadPermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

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
        private var columns: Int,
        private val onClick: (LibraryEntry) -> Unit,
        private val onPlayClick: (LibraryEntry) -> Unit,
        private val onLongClick: (LibraryEntry) -> Unit
    ) : RecyclerView.Adapter<LibraryAdapter.VH>() {

        private var items: List<LibraryEntry> = emptyList()

        fun submit(newItems: List<LibraryEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        fun setColumns(cols: Int) {
            if (columns != cols) {
                columns = cols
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
            val coverHeightPx = ((if (columns == 2) 268 else 176) * density).toInt()
            if (holder.cover.layoutParams.height != coverHeightPx) {
                holder.cover.layoutParams = holder.cover.layoutParams.apply { height = coverHeightPx }
            }
            holder.title.text = item.title
            holder.unread.visibility = if (item.unreadCount > 0) View.VISIBLE else View.GONE
            holder.unread.text = "${item.unreadCount}"
            holder.playBtn.visibility = View.VISIBLE
            holder.playBtn.setOnClickListener { onPlayClick(item) }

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
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
            val playBtn: ImageButton = view.findViewById(R.id.btnCardPlay)
        }
    }

    private class RecentAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val onClick: (ReadingProgress) -> Unit,
        private val onPlayClick: (ReadingProgress) -> Unit,
        private val onLongClick: (ReadingProgress) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {

        private var items: List<ReadingProgress> = emptyList()
        private var libMap: Map<String, LibraryEntry> = emptyMap()

        private val dateFmt = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
        private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

        fun submit(newItems: List<ReadingProgress>, library: Map<String, LibraryEntry>) {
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
            val item = items[position]
            val lib = libMap[item.id]
            holder.title.text = item.title

            val chText = item.chapter.trim()
            val formattedCh = if (
                chText.startsWith("ch", ignoreCase = true) ||
                chText.startsWith("ep", ignoreCase = true) ||
                chText.startsWith("vol", ignoreCase = true)
            ) {
                chText
            } else {
                "Ch. $chText"
            }
            val dateText = formatTimestamp(item.updatedAt)
            holder.meta.text = listOfNotNull(
                formattedCh,
                "p.${item.page + 1}",
                dateText.ifBlank { null }
            ).joinToString(" · ")

            val thumb = item.thumbnailUrl ?: lib?.thumbnailUrl
            holder.cover.setImageBitmap(null)
            holder.cover.tag = thumb
            if (!thumb.isNullOrBlank()) {
                val ctx = holder.itemView.context.applicationContext
                val srcId = if (item.sourceId != -1L) item.sourceId else (lib?.sourceId ?: -1L)
                val srcName = item.sourceName.ifBlank { lib?.sourceName.orEmpty() }
                executor.execute {
                    val httpSrc = ExtensionHost.getHttpSource(srcId, ctx, srcName)
                    val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                    val headers = runCatching { httpSrc?.headers }.getOrNull()
                    val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 180, client, headers)
                    holder.cover.post {
                        if (holder.cover.tag == thumb && bmp != null) {
                            holder.cover.setImageBitmap(bmp)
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

    private class BrowseExtAdapter(
        private val onClick: (InstalledExtension) -> Unit,
        private val onSettingsClick: (InstalledExtension) -> Unit
    ) : RecyclerView.Adapter<BrowseExtAdapter.VH>() {
        private var items: List<InstalledExtension> = emptyList()

        fun submit(newItems: List<InstalledExtension>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_extension, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val nsfwTag = if (item.isNsfw) " · 18+" else ""
            holder.name.text = "${item.name} v${item.versionName}$nsfwTag"
            holder.meta.text = "${item.pkgName}\n${item.status}"
            val hasSettings = item.sources.any { it is ConfigurableSource }
            holder.btnSettings.visibility = if (hasSettings) View.VISIBLE else View.GONE
            holder.btnSettings.setOnClickListener { onSettingsClick(item) }
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onSettingsClick(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.tvExtName)
            val meta: TextView = view.findViewById(R.id.tvExtMeta)
            val btnSettings: ImageButton = view.findViewById(R.id.btnExtSettings)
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

        fun submit(newItems: List<GlobalSearchHit>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_history, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val hit = items[position]
            holder.title.text = hit.manga.title
            holder.meta.text = hit.sourceName
            holder.playBtn.visibility = View.GONE
            val thumb = hit.manga.thumbnail_url
            holder.cover.setImageBitmap(null)
            holder.cover.tag = thumb
            if (!thumb.isNullOrBlank()) {
                val ctx = holder.itemView.context.applicationContext
                executor.execute {
                    val httpSrc = ExtensionHost.getHttpSource(hit.sourceId, ctx, hit.sourceName)
                    val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                    val headers = runCatching { httpSrc?.headers }.getOrNull()
                    val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 180, client, headers)
                    holder.cover.post {
                        if (holder.cover.tag == thumb && bmp != null) holder.cover.setImageBitmap(bmp)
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