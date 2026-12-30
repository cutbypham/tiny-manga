package com.cutbypham.tinymanga

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private lateinit var tvSyncStatus: TextView
    private lateinit var rvRecent: RecyclerView
    private lateinit var tvEmptyRecent: TextView
    private lateinit var adapter: RecentAdapter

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

    private val pickSyncLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            ProgressStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

    private val createSyncLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            persistReadWritePermission(uri)
            ProgressStore.setSyncUri(this, uri)
            refreshUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        rvRecent = findViewById(R.id.rvRecent)
        tvEmptyRecent = findViewById(R.id.tvEmptyRecent)

        adapter = RecentAdapter { item ->
            val rawUri = item.localUri ?: return@RecentAdapter
            val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return@RecentAdapter
            val isTree = uri.path?.contains("/tree/") == true
            openReader(uri, isTree = isTree, initialPage = item.page, mode = item.mode)
        }

        rvRecent.layoutManager = LinearLayoutManager(this)
        rvRecent.adapter = adapter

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
                    if (which == 0) {
                        pickSyncLauncher.launch(arrayOf("application/json", "*/*"))
                    } else {
                        createSyncLauncher.launch("progress.json")
                    }
                }
                .show()
        }
        findViewById<Button>(R.id.btnExtensions).setOnClickListener {
            startActivity(Intent(this, ExtensionsActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun refreshUi() {
        val syncUri = ProgressStore.getSyncUri(this)
        tvSyncStatus.text = if (syncUri != null) {
            "Sync: ${ComicSourceLoader.getDisplayName(this, syncUri)}"
        } else {
            getString(R.string.sync_status_local)
        }

        val items = ProgressStore.loadAll(this).values
            .sortedByDescending { it.updatedAt }
        adapter.submit(items)
        tvEmptyRecent.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openReader(
        uri: Uri,
        isTree: Boolean,
        initialPage: Int? = null,
        mode: String? = null
    ) {
        val intent = Intent(this, ReaderActivity::class.java).apply {
            putExtra(ReaderActivity.EXTRA_URI, uri.toString())
            putExtra(ReaderActivity.EXTRA_IS_TREE, isTree)
            if (initialPage != null) putExtra(ReaderActivity.EXTRA_INITIAL_PAGE, initialPage)
            if (mode != null) putExtra(ReaderActivity.EXTRA_MODE, mode)
        }
        startActivity(intent)
    }

    private fun persistReadPermission(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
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
