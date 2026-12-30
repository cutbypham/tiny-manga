package com.cutbypham.tinymanga

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SManga
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class Tab { LIBRARY, HISTORY, LOCAL }

    private val executor = Executors.newFixedThreadPool(4)
    private var currentTab = Tab.LIBRARY
    private var sortByUnread = true
    private var searchQuery: String = ""
    private var searchOpen: Boolean = false
    @Volatile private var isUpdatingLibrary = false

    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderSearch: Button
    private lateinit var btnHeaderSort: Button
    private lateinit var btnHeaderAction: Button
    private lateinit var etLibrarySearch: EditText
    private lateinit var tvSyncStatus: TextView
    private lateinit var rvLibrary: RecyclerView
    private lateinit var rvRecent: RecyclerView
    private lateinit var panelLocal: LinearLayout
    private lateinit var tvEmptyState: TextView
    private lateinit var tabLibrary: Button
    private lateinit var tabHistory: Button
    private lateinit var tabLocal: Button
    private lateinit var tabExtensions: Button

    private lateinit var libraryAdapter: LibraryAdapter
    private lateinit var recentAdapter: RecentAdapter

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
                            "Imported ${summary.libraryCount} manga, ${summary.historyCount} history (${summary.sourcesFound.joinToString()})",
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
        btnHeaderSort = findViewById(R.id.btnHeaderSort)
        btnHeaderAction = findViewById(R.id.btnHeaderAction)
        etLibrarySearch = findViewById(R.id.etLibrarySearch)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        rvLibrary = findViewById(R.id.rvLibrary)
        rvRecent = findViewById(R.id.rvRecent)
        panelLocal = findViewById(R.id.panelLocal)
        tvEmptyState = findViewById(R.id.tvEmptyState)
        tabLibrary = findViewById(R.id.tabLibrary)
        tabHistory = findViewById(R.id.tabHistory)
        tabLocal = findViewById(R.id.tabLocal)
        tabExtensions = findViewById(R.id.tabExtensions)

        libraryAdapter = LibraryAdapter(
            executor = executor,
            onClick = { entry -> openLibraryEntry(entry) },
            onLongClick = { entry -> showLibraryMenu(entry) }
        )
        rvLibrary.layoutManager = GridLayoutManager(this, 3)
        rvLibrary.adapter = libraryAdapter

        recentAdapter = RecentAdapter(
            executor = executor,
            onClick = { item -> openHistoryItem(item) },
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

        btnHeaderSearch.setOnClickListener {
            searchOpen = !searchOpen
            if (!searchOpen) {
                searchQuery = ""
                etLibrarySearch.setText("")
            }
            etLibrarySearch.visibility = if (searchOpen) View.VISIBLE else View.GONE
            btnHeaderSearch.text = if (searchOpen) "×" else "Search"
            refreshUi()
        }

        etLibrarySearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                if (currentTab == Tab.LIBRARY) refreshUi()
            }
        })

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

        btnHeaderSort.setOnClickListener {
            sortByUnread = !sortByUnread
            btnHeaderSort.text = if (sortByUnread) "Unread ↑" else "A–Z"
            refreshUi()
        }
        btnHeaderAction.setOnClickListener { checkLibraryUpdates() }

        tabLibrary.setOnClickListener { switchTab(Tab.LIBRARY) }
        tabHistory.setOnClickListener { switchTab(Tab.HISTORY) }
        tabLocal.setOnClickListener { switchTab(Tab.LOCAL) }
        tabExtensions.setOnClickListener {
            startActivity(Intent(this, ExtensionsActivity::class.java))
        }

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
                "local" -> switchTab(Tab.LOCAL)
                "extensions", "browse" -> {
                    startActivity(Intent(this, ExtensionsActivity::class.java))
                    return
                }
            }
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

    private fun openHistoryItem(item: ReadingProgress) {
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
            openLibraryEntry(libEntry)
            return
        }
        if (item.sourceId != -1L && item.mangaUrl.isNotBlank()) {
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, item.sourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, item.sourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, item.mangaUrl)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, item.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, item.thumbnailUrl ?: "")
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
            .setItems(arrayOf("Open", "Check for updates", "Mark all read", "Remove from Library")) { _, which ->
                when (which) {
                    0 -> openLibraryEntry(entry)
                    1 -> checkSingleUpdate(entry)
                    2 -> {
                        LibraryStore.upsert(
                            this,
                            entry.copy(unreadCount = 0, updatedAt = ProgressStore.nowIso())
                        )
                        refreshUi()
                    }
                    3 -> {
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

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        refreshUi()
    }

    private fun refreshUi() {
        val activeColor = 0xFFF4F4F5.toInt()
        val dimColor = 0xFF71717A.toInt()
        tabLibrary.setTextColor(if (currentTab == Tab.LIBRARY) activeColor else dimColor)
        tabHistory.setTextColor(if (currentTab == Tab.HISTORY) activeColor else dimColor)
        tabLocal.setTextColor(if (currentTab == Tab.LOCAL) activeColor else dimColor)
        tabLibrary.setBackgroundResource(if (currentTab == Tab.LIBRARY) R.drawable.bg_tab_active else android.R.color.transparent)
        tabHistory.setBackgroundResource(if (currentTab == Tab.HISTORY) R.drawable.bg_tab_active else android.R.color.transparent)
        tabLocal.setBackgroundResource(if (currentTab == Tab.LOCAL) R.drawable.bg_tab_active else android.R.color.transparent)

        val pUri = ProgressStore.getSyncUri(this)
        val lUri = LibraryStore.getSyncUri(this)
        tvSyncStatus.text = when {
            pUri != null || lUri != null -> "Sync: ${if (pUri != null) "progress.json" else ""}${if (pUri != null && lUri != null) " + " else ""}${if (lUri != null) "library.json" else ""}"
            else -> getString(R.string.sync_status_local)
        }
        tvSyncStatus.visibility = if (currentTab == Tab.LOCAL) View.VISIBLE else View.GONE

        rvLibrary.visibility = View.GONE
        rvRecent.visibility = View.GONE
        panelLocal.visibility = View.GONE
        tvEmptyState.visibility = View.GONE
        btnHeaderSearch.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderSort.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderAction.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        etLibrarySearch.visibility = if (currentTab == Tab.LIBRARY && searchOpen) View.VISIBLE else View.GONE

        when (currentTab) {
            Tab.LIBRARY -> {
                val allMap = LibraryStore.loadAll(this)
                val filtered = if (searchQuery.isBlank()) {
                    allMap.values
                } else {
                    allMap.values.filter {
                        it.title.contains(searchQuery, ignoreCase = true) ||
                            it.sourceName.contains(searchQuery, ignoreCase = true)
                    }
                }
                val lib = if (sortByUnread) {
                    // Smallest non-zero unread count on top (1, 2, 3...), 0-unread at bottom
                    filtered.sortedWith(
                        compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                            .thenBy { it.unreadCount }
                            .thenBy { it.title.lowercase() }
                    )
                } else {
                    filtered.sortedBy { it.title.lowercase() }
                }
                tvHeaderTitle.text = if (lib.isEmpty()) "Library" else "Library (${lib.size})"
                libraryAdapter.submit(lib)
                rvLibrary.visibility = View.VISIBLE
                if (lib.isEmpty()) {
                    tvEmptyState.text = if (searchQuery.isNotBlank()) {
                        "No matches for \"$searchQuery\"."
                    } else {
                        "Library is empty.\nOpen Browse to add favorites, or import a .tachibk backup from Local."
                    }
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.HISTORY -> {
                tvHeaderTitle.text = "History"
                val libMap = LibraryStore.loadAll(this)
                val items = ProgressStore.loadAll(this).values.sortedByDescending { it.updatedAt }
                recentAdapter.submit(items, libMap)
                rvRecent.visibility = View.VISIBLE
                if (items.isEmpty()) {
                    tvEmptyState.text = getString(R.string.empty_recent)
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.LOCAL -> {
                tvHeaderTitle.text = "Local & Sync"
                panelLocal.visibility = View.VISIBLE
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
        btnHeaderAction.text = "Updating..."
        Toast.makeText(this, "Checking ${entries.size} title(s)...", Toast.LENGTH_SHORT).show()
        executor.execute {
            ExtensionHost.listInstalled(this)
            var foundNew = 0
            var missingSources = 0
            entries.forEachIndexed { idx, entry ->
                runOnUiThread {
                    btnHeaderAction.text = "${idx + 1}/${entries.size}"
                }
                val src = ExtensionHost.getSource(entry.sourceId, this, entry.sourceName)
                if (src == null) {
                    missingSources++
                    return@forEachIndexed
                }
                val manga = SManga.create().apply {
                    url = entry.mangaUrl
                    title = entry.title
                }
                val res = runCatching {
                    SourceChapterFetcher.fetch(src, manga, entry.readChapterUrls, entry.readChapterKeys)
                }.getOrNull() ?: return@forEachIndexed

                val allReadKeys = entry.readChapterKeys + res.discoveredReadKeys
                val unreadNow = res.chapters.count {
                    !SourceChapterFetcher.isChapterRead(it, entry.readChapterUrls, allReadKeys)
                }
                val diff = (res.chapters.size - entry.knownChapters).coerceAtLeast(0)
                if (diff > 0) foundNew += diff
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
            isUpdatingLibrary = false
            runOnUiThread {
                btnHeaderAction.text = "Update"
                refreshUi()
                val msg = buildString {
                    append(if (foundNew > 0) "Found $foundNew new chapter(s)" else "All caught up")
                    if (missingSources > 0) append(" ($missingSources missing source)")
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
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
        private val onClick: (LibraryEntry) -> Unit,
        private val onLongClick: (LibraryEntry) -> Unit
    ) : RecyclerView.Adapter<LibraryAdapter.VH>() {

        private var items: List<LibraryEntry> = emptyList()

        fun submit(newItems: List<LibraryEntry>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_library_card, parent, false)
            return VH(view)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.unread.visibility = if (item.unreadCount > 0) View.VISIBLE else View.GONE
            holder.unread.text = "${item.unreadCount}"
            holder.cover.setImageBitmap(null)
            holder.cover.tag = item.thumbnailUrl
            val thumb = item.thumbnailUrl
            if (!thumb.isNullOrBlank()) {
                val ctx = holder.itemView.context.applicationContext
                executor.execute {
                    val httpSrc = ExtensionHost.getHttpSource(item.sourceId, ctx, item.sourceName)
                    val client = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
                    val headers = runCatching { httpSrc?.headers }.getOrNull()
                    val bmp = ImageCache.loadCoverBitmap(ctx, thumb, 320, client, headers)
                    holder.cover.post {
                        if (holder.cover.tag == thumb && bmp != null) {
                            holder.cover.setImageBitmap(bmp)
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
        }
    }

    private class RecentAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val onClick: (ReadingProgress) -> Unit,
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
            val parts = listOfNotNull(
                formattedCh,
                "p.${item.page + 1}",
                dateText.ifBlank { null }
            )
            holder.meta.text = parts.joinToString(" · ")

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
            return if (zdt.toLocalDate() == today) {
                "Today ${zdt.format(timeFmt)}"
            } else {
                zdt.format(dateFmt)
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivHistCover)
            val title: TextView = view.findViewById(R.id.tvHistTitle)
            val meta: TextView = view.findViewById(R.id.tvHistMeta)
        }
    }
}
