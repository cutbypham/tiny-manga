package com.cutbypham.tinymanga

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private enum class Tab { LIBRARY, HISTORY, LOCAL }

    private val executor = Executors.newFixedThreadPool(4)
    private var currentTab = Tab.LIBRARY
    private var sortByUnread = true

    private lateinit var tvHeaderTitle: TextView
    private lateinit var btnHeaderSort: Button
    private lateinit var btnHeaderAction: Button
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
        btnHeaderSort = findViewById(R.id.btnHeaderSort)
        btnHeaderAction = findViewById(R.id.btnHeaderAction)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        rvLibrary = findViewById(R.id.rvLibrary)
        rvRecent = findViewById(R.id.rvRecent)
        panelLocal = findViewById(R.id.panelLocal)
        tvEmptyState = findViewById(R.id.tvEmptyState)
        tabLibrary = findViewById(R.id.tabLibrary)
        tabHistory = findViewById(R.id.tabHistory)
        tabLocal = findViewById(R.id.tabLocal)
        tabExtensions = findViewById(R.id.tabExtensions)

        libraryAdapter = LibraryAdapter(executor) { entry ->
            ExtensionHost.listInstalled(this)
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, entry.sourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, entry.sourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, entry.mangaUrl)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, entry.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, entry.thumbnailUrl ?: "")
            })
        }
        rvLibrary.layoutManager = GridLayoutManager(this, 3)
        rvLibrary.adapter = libraryAdapter

        recentAdapter = RecentAdapter { item ->
            val rawUri = item.localUri ?: return@RecentAdapter
            val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return@RecentAdapter
            val isTree = uri.path?.contains("/tree/") == true
            openReader(uri, isTree = isTree, initialPage = item.page, mode = item.mode)
        }
        rvRecent.layoutManager = LinearLayoutManager(this)
        rvRecent.adapter = recentAdapter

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
        val target = intent?.getStringExtra("auto_open")?.trim() ?: return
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

        rvLibrary.visibility = View.GONE
        rvRecent.visibility = View.GONE
        panelLocal.visibility = View.GONE
        tvEmptyState.visibility = View.GONE
        btnHeaderSort.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE
        btnHeaderAction.visibility = if (currentTab == Tab.LIBRARY) View.VISIBLE else View.GONE

        when (currentTab) {
            Tab.LIBRARY -> {
                val all = LibraryStore.loadAll(this).values
                val lib = if (sortByUnread) {
                    // Smallest non-zero unread count on top (1, 2, 3...), 0-unread at bottom
                    all.sortedWith(
                        compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                            .thenBy { it.unreadCount }
                            .thenBy { it.title.lowercase() }
                    )
                } else {
                    all.sortedBy { it.title.lowercase() }
                }
                tvHeaderTitle.text = if (lib.isEmpty()) "Library" else "Library (${lib.size})"
                libraryAdapter.submit(lib)
                rvLibrary.visibility = View.VISIBLE
                if (lib.isEmpty()) {
                    tvEmptyState.text = "Library is empty.\nOpen Browse to add favorites, or import a .tachibk backup from Local."
                    tvEmptyState.visibility = View.VISIBLE
                }
            }
            Tab.HISTORY -> {
                tvHeaderTitle.text = "History"
                val items = ProgressStore.loadAll(this).values.sortedByDescending { it.updatedAt }
                recentAdapter.submit(items)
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
        val entries = LibraryStore.loadAll(this).values.toList()
        if (entries.isEmpty()) {
            Toast.makeText(this, "Library is empty", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Checking ${entries.size} title(s)...", Toast.LENGTH_SHORT).show()
        executor.execute {
            ExtensionHost.listInstalled(this)
            var foundNew = 0
            for (entry in entries) {
                val src = ExtensionHost.getSource(entry.sourceId) ?: continue
                val manga = eu.kanade.tachiyomi.source.model.SManga.create().apply {
                    url = entry.mangaUrl
                    title = entry.title
                }
                val count = runCatching {
                    src.fetchChapterList(manga).toBlocking().first().size
                }.getOrNull() ?: continue
                val diff = (count - entry.knownChapters).coerceAtLeast(0)
                if (diff > 0) foundNew += diff
                LibraryStore.upsert(
                    this,
                    entry.copy(
                        knownChapters = count,
                        unreadCount = (entry.unreadCount + diff).coerceAtLeast(0),
                        lastCheckedAt = ProgressStore.nowIso(),
                        updatedAt = ProgressStore.nowIso()
                    )
                )
            }
            runOnUiThread {
                refreshUi()
                Toast.makeText(
                    this,
                    if (foundNew > 0) "Found $foundNew new chapter(s)" else "All caught up",
                    Toast.LENGTH_SHORT
                ).show()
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
        private val onClick: (LibraryEntry) -> Unit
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
                    val client = runCatching { httpSrc?.client }.getOrNull() ?: eu.kanade.tachiyomi.network.NetworkHelper.client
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
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val cover: ImageView = view.findViewById(R.id.ivCardCover)
            val unread: TextView = view.findViewById(R.id.tvCardUnread)
            val title: TextView = view.findViewById(R.id.tvCardTitle)
        }
    }

    private class RecentAdapter(
        private val onClick: (ReadingProgress) -> Unit
    ) : RecyclerView.Adapter<RecentAdapter.VH>() {

        private var items: List<ReadingProgress> = emptyList()

        fun submit(newItems: List<ReadingProgress>) {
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
            holder.title.text = item.title
            holder.meta.text = "Ch. ${item.chapter} · Page ${item.page + 1} · ${item.mode}"
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.tvItemTitle)
            val meta: TextView = view.findViewById(R.id.tvItemMeta)
        }
    }
}
