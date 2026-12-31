package com.cutbypham.tinymanga

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

class ExtensionsActivity : AppCompatActivity() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var rvExtensions: RecyclerView
    private lateinit var tvEmptyExtensions: TextView
    private lateinit var tvExtHint: TextView
    private lateinit var adapter: ExtAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_extensions)

        rvExtensions = findViewById(R.id.rvExtensions)
        tvEmptyExtensions = findViewById(R.id.tvEmptyExtensions)
        tvExtHint = findViewById(R.id.tvExtHint)

        adapter = ExtAdapter { ext ->
            if (ext.sources.isEmpty()) {
                Toast.makeText(this, ext.status, Toast.LENGTH_LONG).show()
                return@ExtAdapter
            }
            val enSources = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
            val candidates = if (enSources.isNotEmpty()) enSources else ext.sources
            if (candidates.size == 1) {
                val s = candidates.first()
                openSource(s.id, s.name)
            } else {
                val names = candidates.map { "${it.name} (${it.lang.uppercase()})" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(ext.name)
                    .setItems(names) { _, idx ->
                        val s = candidates[idx]
                        openSource(s.id, s.name)
                    }
                    .show()
            }
        }
        adapter.onSettingsClick = { ext ->
            val enSources = ext.sources.filter { it.lang.equals("en", ignoreCase = true) }
            val s = (if (enSources.isNotEmpty()) enSources else ext.sources).firstOrNull()
            if (s is eu.kanade.tachiyomi.source.ConfigurableSource) {
                startActivity(Intent(this, SourcePreferencesActivity::class.java).apply {
                    putExtra(SourcePreferencesActivity.EXTRA_SOURCE_ID, s.id)
                    putExtra(SourcePreferencesActivity.EXTRA_SOURCE_NAME, "${s.name} Settings")
                })
            } else {
                Toast.makeText(this, "No settings for ${ext.name}", Toast.LENGTH_SHORT).show()
            }
        }
        adapter.onLongClick = { ext -> adapter.onSettingsClick?.invoke(ext) }
        rvExtensions.layoutManager = LinearLayoutManager(this)
        rvExtensions.adapter = adapter

        findViewById<Button>(R.id.btnExtBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnOpenWebView).setOnClickListener {
            startActivity(Intent(this, WebViewActivity::class.java))
        }
        findViewById<Button>(R.id.btnAddRepo).setOnClickListener { showRepoDialog() }
    }

    override fun onResume() {
        super.onResume()
        val list = ExtensionHost.listInstalled(this, forceRefresh = true)
        adapter.submit(list)
        tvEmptyExtensions.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        val repos = ExtensionRepoClient.getRepos(this)
        tvExtHint.text = if (repos.isEmpty()) {
            getString(R.string.extensions_hint)
        } else {
            "${list.size} installed · ${repos.size} user repo(s) added"
        }
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun showRepoDialog() {
        val repos = ExtensionRepoClient.getRepos(this)
        val options = mutableListOf("Add repo URL (index.pb)")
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
            hint = "https://.../index.pb"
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
                    val err = res.exceptionOrNull()
                    Toast.makeText(this, "Repo failed: ${err?.message.orEmpty()}", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val labels = items.map { "${it.name} (${it.lang}) v${it.version}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("Available (${items.size})")
                    .setItems(labels) { _, idx -> downloadAndInstall(items[idx]) }
                    .setNeutralButton("Remove Repo") { _, _ ->
                        ExtensionRepoClient.removeRepo(this, repoUrl)
                        onResume()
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

    private fun openSource(sourceId: Long, sourceName: String) {
        startActivity(Intent(this, BrowseActivity::class.java).apply {
            putExtra(BrowseActivity.EXTRA_SOURCE_ID, sourceId)
            putExtra(BrowseActivity.EXTRA_SOURCE_NAME, sourceName)
        })
    }

    private class ExtAdapter(
        private val onClick: (InstalledExtension) -> Unit
    ) : RecyclerView.Adapter<ExtAdapter.VH>() {
        var onLongClick: ((InstalledExtension) -> Unit)? = null
        var onSettingsClick: ((InstalledExtension) -> Unit)? = null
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
            val hasSettings = item.sources.any { it is eu.kanade.tachiyomi.source.ConfigurableSource }
            holder.meta.text = "${item.pkgName}\n${item.status}"
            holder.btnSettings.visibility = if (hasSettings) View.VISIBLE else View.GONE
            holder.btnSettings.setOnClickListener { onSettingsClick?.invoke(item) }
            holder.btnMore.visibility = View.GONE
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                onLongClick?.invoke(item)
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.tvExtName)
            val meta: TextView = view.findViewById(R.id.tvExtMeta)
            val btnSettings: ImageButton = view.findViewById(R.id.btnExtPrimary)
            val btnMore: ImageButton = view.findViewById(R.id.btnExtMore)
        }
    }
}
