package com.cutbypham.tinymanga

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class BrowseActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
        const val EXTRA_INITIAL_GENRE = "extra_initial_genre"

        private const val BROWSE_SILENT_REFRESH_MS = 90_000L
        private const val KEY_HIDE_SAVED = "browse_hide_saved"

        private val filterDefaultsCache = ConcurrentHashMap<Long, JSONObject>()
        private val filterDefaultStatesCache = ConcurrentHashMap<Long, Array<Any?>>()
    }

    private enum class SortMode(val label: String) {
        DEFAULT("DEFAULT"),
        TITLE_ASC("A-Z"),
        TITLE_DESC("Z-A"),
        REVERSED("REVERSE")
    }

    private val pageExecutor = Executors.newFixedThreadPool(2, AppThreads.factory("tm-browse-page"))
    private val coverExecutor = Executors.newFixedThreadPool(6, AppThreads.factory("tm-browse-cover"))
    private val loadGeneration = AtomicInteger(0)

    private var source: CatalogueSource? = null
    private var sourceId: Long = -1L
    private var sourceName: String = "Browse"
    private var currentQuery: String = ""
    private var useLatest: Boolean = false
    private var useFilters: Boolean = false
    private var sortMode: SortMode = SortMode.DEFAULT
    private var defaultSnapshot: JSONObject = JSONObject()
    private var defaultState: Array<Any?> = emptyArray()
    private var cachedFilters: FilterList = FilterList()
    private var currentPage: Int = 1
    private var hasNextPage: Boolean = false
    @Volatile private var isLoadingPage: Boolean = false
    private var activeRequestGen: Int = 0
    private val rawMangas = mutableListOf<SManga>()
    private val mangas = mutableListOf<SManga>()

    private lateinit var tvStatus: TextView
    private lateinit var swipeRefreshBrowse: SwipeRefreshLayout
    private lateinit var etSearch: EditText
    private lateinit var btnLoadMore: Button
    private lateinit var btnRetry: Button
    private lateinit var btnChipFeed: Button
    private lateinit var btnChipSort: Button
    private lateinit var btnChipFilter: Button
    private lateinit var btnChipSaved: Button
    private lateinit var adapter: MangaGridAdapter
    private var hideSaved: Boolean = false
    private var libraryIds: Set<String> = emptySet()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)

        sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: "Browse"
        source = ExtensionHost.getCatalogueSource(sourceId, this, sourceName)

        findViewById<TextView>(R.id.tvBrowseTitle).text = sourceName
        tvStatus = findViewById(R.id.tvBrowseStatus)
        swipeRefreshBrowse = findViewById(R.id.swipeRefreshBrowse)
        swipeRefreshBrowse.setProgressBackgroundColorSchemeColor(0xFF141417.toInt())
        swipeRefreshBrowse.setColorSchemeColors(0xFFFAFAFA.toInt())
        swipeRefreshBrowse.setOnRefreshListener {
            loadPage(1, append = false, skipCache = true)
        }
        etSearch = findViewById(R.id.etBrowseSearch)
        btnLoadMore = findViewById(R.id.btnBrowseMore)
        btnRetry = findViewById(R.id.btnBrowseRetry)
        btnChipFeed = findViewById(R.id.btnBrowseChipFeed)
        btnChipSort = findViewById(R.id.btnBrowseChipSort)
        btnChipFilter = findViewById(R.id.btnBrowseChipFilter)
        btnChipSaved = findViewById(R.id.btnBrowseChipSaved)
        hideSaved = getSharedPreferences("tiny_manga_prefs", MODE_PRIVATE).getBoolean(KEY_HIDE_SAVED, false)
        libraryIds = LibraryStore.loadAll(this).keys

        val httpSrc = source as? HttpSource
        val sourceClient = runCatching { httpSrc?.client }.getOrNull() ?: NetworkHelper.client
        val sourceHeaders = runCatching { httpSrc?.headers }.getOrNull()
        val rv = findViewById<RecyclerView>(R.id.rvBrowse)
        adapter = MangaGridAdapter(
            executor = coverExecutor,
            client = sourceClient,
            headers = sourceHeaders,
            sourceId = sourceId,
            sourceProvider = { source }
        ) { manga ->
            ExtensionHost.pendingManga = manga
            startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, sourceId)
                putExtra(MangaDetailActivity.EXTRA_SOURCE_NAME, sourceName)
                putExtra(MangaDetailActivity.EXTRA_MANGA_URL, manga.url)
                putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, manga.title)
                putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, manga.description ?: "")
                putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, manga.thumbnail_url ?: "")
                putExtra(MangaDetailActivity.EXTRA_MANGA_MEMO, manga.memo?.toString() ?: "")
            })
        }
        adapter.setLibraryIds(LibraryStore.loadAll(this).keys)
        val glm = GridLayoutManager(this, 3)
        rv.setHasFixedSize(true)
        rv.setItemViewCacheSize(18)
        rv.itemAnimator = null
        rv.layoutManager = glm
        rv.adapter = adapter

        // Edge-to-edge system-bar insets (API 35+)
        val browseRoot = window.decorView.findViewById<View>(android.R.id.content)
        WindowInsetsHelper.applySystemBarInsets(
            root = browseRoot,
            topViews = listOf(findViewById(R.id.tvBrowseTitle)),
            bottomViews = listOf(rv, btnLoadMore)
        )
        browseRoot.requestApplyInsets()

        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || isLoadingPage || !hasNextPage) return
                val lastVisible = glm.findLastVisibleItemPosition()
                if (lastVisible >= mangas.size - 12) {
                    loadPage(currentPage + 1, append = true)
                }
            }
        })

        btnChipFeed.setOnClickListener {
            useFilters = false
            currentQuery = ""
            etSearch.setText("")
            useLatest = if (source?.supportsLatest == true) !useLatest else false
            FilterStore.saveActive(this, sourceId, false, useLatest, sortMode.name, cachedFilters, defaultState)
            updateBrowseChips()
            loadPage(1, append = false)
        }
        btnChipSort.setOnClickListener { showSortDialog() }
        btnChipFilter.setOnClickListener { showFilterDialog() }
        btnChipSaved.setOnClickListener {
            hideSaved = !hideSaved
            getSharedPreferences("tiny_manga_prefs", MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_HIDE_SAVED, hideSaved)
                .apply()
            applySortAndSubmit()
        }
        updateBrowseChips()

        findViewById<ImageButton>(R.id.btnBrowseMenu).setOnClickListener {
            val actions = mutableListOf<SheetAction>()
            if (source is eu.kanade.tachiyomi.source.ConfigurableSource) {
                actions.add(SheetAction("Source Settings") {
                    startActivity(Intent(this, SourcePreferencesActivity::class.java).apply {
                        putExtra(SourcePreferencesActivity.EXTRA_SOURCE_ID, sourceId)
                        putExtra(SourcePreferencesActivity.EXTRA_SOURCE_NAME, "$sourceName Settings")
                    })
                })
            }
            actions.add(SheetAction("Open in WebView") {
                val baseUrl = httpSrc?.baseUrl
                startActivity(Intent(this, WebViewActivity::class.java).apply {
                    if (!baseUrl.isNullOrBlank()) putExtra(WebViewActivity.EXTRA_URL, baseUrl)
                })
            })
            actions.add(SheetAction("Refresh") {
                swipeRefreshBrowse.isRefreshing = true
                loadPage(1, append = false, skipCache = true)
            })
            UiSheet.showActionSheet(this, sourceName, actions)
        }
        btnRetry.setOnClickListener {
            loadPage(currentPage.coerceAtLeast(1), append = false, skipCache = true)
        }
        fun submitSearch() {
            currentQuery = etSearch.text?.toString()?.trim().orEmpty()
            useFilters = currentQuery.isNotBlank() || FilterStore.countActiveFilters(cachedFilters, defaultSnapshot) > 0
            etSearch.clearFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(etSearch.windowToken, 0)
            updateBrowseChips()
            loadPage(1, append = false)
        }
        findViewById<Button>(R.id.btnBrowseSearch).setOnClickListener { submitSearch() }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_GO) {
                submitSearch()
                true
            } else {
                false
            }
        }
        btnLoadMore.setOnClickListener {
            if (hasNextPage) loadPage(currentPage + 1, append = true)
        }

        val src = source
        if (src == null) {
            tvStatus.text = "Source not available. Re-open from Extensions."
            return
        }

        val initialGenre = intent.getStringExtra(EXTRA_INITIAL_GENRE)?.trim().orEmpty()
        val saved = if (initialGenre.isBlank()) FilterStore.load(this, sourceId) else null

        if (initialGenre.isBlank() && saved != null && !saved.useFilters) {
            // Fast path: start loading popular/latest immediately without waiting for getFilterList()
            useLatest = saved.useLatest
            sortMode = SortMode.values().firstOrNull { it.name == saved.localSort } ?: SortMode.DEFAULT
            useFilters = false
            updateBrowseChips()
            loadPage(1, append = false)

            pageExecutor.execute {
                val working = runCatching { src.getFilterList() }.getOrElse { FilterList() }
                val defJson = filterDefaultsCache.getOrPut(sourceId) { FilterStore.serializeFilters(working) }
                val defState = filterDefaultStatesCache.getOrPut(sourceId) { FilterStore.captureState(working) }
                FilterStore.applySerialized(working, saved.values)
                runOnUiThread {
                    defaultSnapshot = defJson
                    defaultState = defState
                    cachedFilters = working
                    updateBrowseChips()
                }
            }
        } else {
            // Filtered / genre-jump path: load filters once, apply, then fetch
            pageExecutor.execute {
                val working = runCatching { src.getFilterList() }.getOrElse { FilterList() }
                val defJson = filterDefaultsCache.getOrPut(sourceId) { FilterStore.serializeFilters(working) }
                val defState = filterDefaultStatesCache.getOrPut(sourceId) { FilterStore.captureState(working) }
                runOnUiThread {
                    defaultSnapshot = defJson
                    defaultState = defState
                    cachedFilters = working
                    if (initialGenre.isNotBlank()) {
                        val matched = FilterStore.selectTagInFilters(cachedFilters, initialGenre)
                        if (matched) {
                            useFilters = true
                            currentQuery = ""
                        } else {
                            currentQuery = initialGenre
                            etSearch.setText(initialGenre)
                            useFilters = true
                        }
                    } else if (saved != null) {
                        useLatest = saved.useLatest
                        sortMode = SortMode.values().firstOrNull { it.name == saved.localSort } ?: SortMode.DEFAULT
                        FilterStore.applySerialized(cachedFilters, saved.values)
                        val activeCount = FilterStore.countActiveFast(cachedFilters, defaultState)
                        useFilters = saved.useFilters && activeCount > 0
                    }
                    updateBrowseChips()
                    loadPage(1, append = false)
                }
            }
        }
    }

    private fun updateBrowseChips() {
        val activeCount = if (cachedFilters.isNotEmpty()) {
            FilterStore.countActiveFast(cachedFilters, defaultState)
        } else 0
        btnChipFeed.text = when {
            useFilters -> "FILTERED"
            useLatest -> "LATEST"
            else -> "POPULAR"
        }
        if (activeCount > 0) {
            btnChipFilter.text = "FILTER ($activeCount)"
            btnChipFilter.setBackgroundResource(R.drawable.bg_btn_primary)
            btnChipFilter.setTextColor(0xFF000000.toInt())
            btnChipFilter.setTypeface(null, Typeface.BOLD)
        } else {
            btnChipFilter.text = "FILTER"
            btnChipFilter.setBackgroundResource(R.drawable.bg_btn)
            btnChipFilter.setTextColor(0xFFFAFAFA.toInt())
            btnChipFilter.setTypeface(null, Typeface.NORMAL)
        }

        val extSort = cachedFilters.filterIsInstance<Filter.Sort>().firstOrNull()
        val extSel = extSort?.state
        btnChipSort.text = if (useFilters && extSort != null && extSel != null && extSel.index in extSort.values.indices) {
            val arrow = if (extSel.ascending) "↑" else "↓"
            "SORT: ${extSort.values[extSel.index]} $arrow"
        } else {
            "SORT: ${sortMode.label}"
        }
        if (hideSaved) {
            btnChipSaved.text = "SAVED: HIDE"
            btnChipSaved.setBackgroundResource(R.drawable.bg_btn_primary)
            btnChipSaved.setTextColor(0xFF000000.toInt())
            btnChipSaved.setTypeface(null, Typeface.BOLD)
        } else {
            btnChipSaved.text = "SAVED: DIM"
            btnChipSaved.setBackgroundResource(R.drawable.bg_btn)
            btnChipSaved.setTextColor(0xFFFAFAFA.toInt())
            btnChipSaved.setTypeface(null, Typeface.NORMAL)
        }
    }

    private fun applySortAndSubmit() {
        mangas.clear()
        val base = if (hideSaved) {
            rawMangas.filter { ProgressStore.normalizeId(it.title) !in libraryIds }
        } else {
            rawMangas
        }
        val sorted = when (sortMode) {
            SortMode.DEFAULT -> base
            SortMode.TITLE_ASC -> base.sortedBy { it.title.lowercase() }
            SortMode.TITLE_DESC -> base.sortedByDescending { it.title.lowercase() }
            SortMode.REVERSED -> base.asReversed()
        }
        mangas.addAll(sorted)
        adapter.submit(mangas.toList())
        updateBrowseChips()
        val hiddenCount = (rawMangas.size - base.size).coerceAtLeast(0)
        tvStatus.text = if (hideSaved && hiddenCount > 0) {
            "${mangas.size} title(s) ($hiddenCount saved hidden)"
        } else {
            "${mangas.size} title(s)"
        }
    }

    private fun createOledDialog(contentView: View): Dialog =
        UiSheet.createBottomSheet(this, contentView)

    private fun makeDialogHeader(titleText: String, onClose: () -> Unit): View {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(LinearLayout(this@BrowseActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * d).toInt(), (10 * d).toInt(), (8 * d).toInt(), (8 * d).toInt())
                addView(TextView(this@BrowseActivity).apply {
                    text = titleText
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    letterSpacing = 0.12f
                    setTextColor(0xFFFAFAFA.toInt())
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(this@BrowseActivity).apply {
                    text = "✕"
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(0xFF71717A.toInt())
                    setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
                    setOnClickListener { onClose() }
                })
            })
            addView(View(this@BrowseActivity).apply {
                setBackgroundColor(0xFF1C1C1F.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (1 * d).toInt().coerceAtLeast(1)
                )
            })
        }
    }

    private fun makeOledChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding((11 * d).toInt(), (9 * d).toInt(), (11 * d).toInt(), (9 * d).toInt())
            if (active) {
                setTextColor(0xFF000000.toInt())
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_chip_active)
            } else {
                setTextColor(0xFFD4D4D8.toInt())
                setBackgroundResource(R.drawable.bg_chip_idle)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun showSortDialog() {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        lateinit var dialog: Dialog
        root.addView(makeDialogHeader("SORT") { dialog.dismiss() })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, pad)
        }

        body.addView(TextView(this).apply {
            text = "LOCAL ORDER"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.1f
            setTextColor(0xFF71717A.toInt())
            setPadding(0, 0, 0, (6 * d).toInt())
        })

        val localModes = listOf(
            SortMode.DEFAULT to "Default",
            SortMode.TITLE_ASC to "Title A → Z",
            SortMode.TITLE_DESC to "Title Z → A",
            SortMode.REVERSED to "Reverse"
        )
        var localRow: LinearLayout? = null
        localModes.forEachIndexed { idx, (mode, label) ->
            if (idx % 2 == 0) {
                localRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (6 * d).toInt() }
                }
                body.addView(localRow)
            }
            val chip = makeOledChip(label, !useFilters && sortMode == mode) {
                sortMode = mode
                FilterStore.saveActive(this, sourceId, useFilters, useLatest, sortMode.name, cachedFilters, defaultState)
                applySortAndSubmit()
                dialog.dismiss()
            }
            chip.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx % 2 == 0) marginEnd = (6 * d).toInt()
            }
            localRow?.addView(chip)
        }

        val sortFilter = cachedFilters.filterIsInstance<Filter.Sort>().firstOrNull()
        if (sortFilter != null && sortFilter.values.isNotEmpty()) {
            body.addView(TextView(this).apply {
                text = "SOURCE SORT"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.1f
                setTextColor(0xFF71717A.toInt())
                setPadding(0, (8 * d).toInt(), 0, (6 * d).toInt())
            })
            var sRow: LinearLayout? = null
            val curSel = sortFilter.state
            sortFilter.values.forEachIndexed { idx, label ->
                if (idx % 2 == 0) {
                    sRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = (6 * d).toInt() }
                    }
                    body.addView(sRow)
                }
                val isSelected = useFilters && curSel?.index == idx
                val arrow = if (isSelected) (if (curSel?.ascending == true) " ↑" else " ↓") else ""
                val chip = makeOledChip("$label$arrow", isSelected) {
                    val asc = if (curSel != null && curSel.index == idx) !curSel.ascending else false
                    runCatching {
                        sortFilter.state = Filter.Sort.Selection(idx, asc)
                        useFilters = true
                        FilterStore.saveActive(this, sourceId, true, useLatest, sortMode.name, cachedFilters, defaultState)
                        updateBrowseChips()
                        loadPage(1, append = false)
                    }.onFailure { err ->
                        Toast.makeText(this, "Source sort unavailable: ${err.message.orEmpty()}", Toast.LENGTH_SHORT).show()
                    }
                    dialog.dismiss()
                }
                chip.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx % 2 == 0) marginEnd = (6 * d).toInt()
                }
                sRow?.addView(chip)
            }
            if (sortFilter.values.size % 2 == 1) {
                sRow?.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            }
        }

        root.addView(body)
        dialog = createOledDialog(root)
        dialog.show()
    }

    private fun showOledSelectPicker(title: String, values: Array<String>, selectedIdx: Int, onPicked: (Int) -> Unit) {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }
        lateinit var dialog: Dialog
        root.addView(makeDialogHeader(title.uppercase()) { dialog.dismiss() })

        val scroll = ScrollView(this).apply {
            val maxH = (resources.displayMetrics.heightPixels * 0.55f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                if (values.size > 8) maxH else LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, pad)
        }
        values.forEachIndexed { idx, value ->
            val isSel = idx == selectedIdx
            val chip = makeOledChip(if (isSel) "✓ $value" else value, isSel) {
                onPicked(idx)
                dialog.dismiss()
            }
            chip.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (5 * d).toInt() }
            list.addView(chip)
        }
        scroll.addView(list)
        root.addView(scroll)
        dialog = createOledDialog(root)
        dialog.show()
    }

    private fun showSavePresetDialog(onSaved: () -> Unit) {
        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_dialog)
        }
        lateinit var dialog: Dialog
        root.addView(makeDialogHeader("SAVE PRESET") { dialog.dismiss() })

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * d).toInt(), pad, pad)
        }
        val input = EditText(this).apply {
            hint = "Preset name (e.g. Action)"
            setTextColor(0xFFFAFAFA.toInt())
            setHintTextColor(0xFF52525B.toInt())
            setBackgroundResource(R.drawable.bg_input)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
            isSingleLine = true
        }
        body.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = (12 * d).toInt() })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(Button(this@BrowseActivity).apply {
                text = "CANCEL"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFA1A1AA.toInt())
                setBackgroundResource(R.drawable.bg_btn)
                minWidth = 0
                setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * d).toInt()).apply {
                    marginEnd = (8 * d).toInt()
                }
                setOnClickListener { dialog.dismiss() }
            })
            addView(Button(this@BrowseActivity).apply {
                text = "SAVE"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFF000000.toInt())
                setBackgroundResource(R.drawable.bg_btn_primary)
                minWidth = 0
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (40 * d).toInt())
                setOnClickListener {
                    val name = input.text?.toString()?.trim().orEmpty()
                    if (name.isNotEmpty()) {
                        FilterStore.savePreset(this@BrowseActivity, sourceId, name, sortMode.name, cachedFilters, defaultState)
                        Toast.makeText(this@BrowseActivity, "Saved preset: $name", Toast.LENGTH_SHORT).show()
                        onSaved()
                    }
                    dialog.dismiss()
                }
            })
        }
        body.addView(btnRow)
        root.addView(body)
        dialog = createOledDialog(root)
        dialog.show()
    }

    private fun styleCheckChip(tv: TextView, name: String, checked: Boolean) {
        if (checked) {
            tv.text = "✓ $name"
            tv.setTextColor(0xFF000000.toInt())
            tv.setBackgroundResource(R.drawable.bg_chip_active)
        } else {
            tv.text = name
            tv.setTextColor(0xFFA1A1AA.toInt())
            tv.setBackgroundResource(R.drawable.bg_chip_idle)
        }
    }

    private fun styleTriStateChip(tv: TextView, name: String, state: Int) {
        when (state) {
            Filter.TriState.STATE_INCLUDE -> {
                tv.text = "+ $name"
                tv.setTextColor(0xFF4ADE80.toInt())
                tv.setBackgroundResource(R.drawable.bg_chip_include)
            }
            Filter.TriState.STATE_EXCLUDE -> {
                tv.text = "− $name"
                tv.setTextColor(0xFFF87171.toInt())
                tv.setBackgroundResource(R.drawable.bg_chip_exclude)
            }
            else -> {
                tv.text = name
                tv.setTextColor(0xFFA1A1AA.toInt())
                tv.setBackgroundResource(R.drawable.bg_chip_idle)
            }
        }
    }

    private fun showFilterDialog() {
        val t0 = SystemClock.elapsedRealtime()
        val src = source ?: return
        if (cachedFilters.isEmpty()) {
            Toast.makeText(this, "Loading filters...", Toast.LENGTH_SHORT).show()
            pageExecutor.execute {
                val working = runCatching { src.getFilterList() }.getOrElse { FilterList() }
                val defJson = filterDefaultsCache.getOrPut(sourceId) { FilterStore.serializeFilters(working) }
                val defState = filterDefaultStatesCache.getOrPut(sourceId) { FilterStore.captureState(working) }
                runOnUiThread {
                    defaultSnapshot = defJson
                    defaultState = defState
                    cachedFilters = working
                    if (cachedFilters.isEmpty()) {
                        Toast.makeText(this, "No filters provided by $sourceName", Toast.LENGTH_SHORT).show()
                    } else {
                        showFilterDialog()
                    }
                }
            }
            return
        }

        val d = resources.displayMetrics.density
        val pad = (14 * d).toInt()
        val preDialogState = FilterStore.captureState(cachedFilters)
        val preDialogSort = sortMode
        var appliedOrReset = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        lateinit var dialog: Dialog
        root.addView(makeDialogHeader("${sourceName.uppercase()} · FILTERS") { dialog.dismiss() })

        val contentPad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (6 * d).toInt())
        }

        val presetScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * d).toInt() }
        }
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        contentPad.addView(presetScroll)

        val maxScrollH = (resources.displayMetrics.heightPixels * 0.54f).toInt()
        val filterScroll = UiSheet.MaxHeightScrollView(this, maxScrollH).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val filterContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        filterScroll.addView(filterContainer)
        contentPad.addView(filterScroll)
        root.addView(contentPad)

        // Bottom hairline + OLED action buttons
        root.addView(View(this).apply {
            setBackgroundColor(0xFF1C1C1F.toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * d).toInt().coerceAtLeast(1)
            )
        })
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (12 * d).toInt())
            addView(Button(this@BrowseActivity).apply {
                text = "RESET"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFA1A1AA.toInt())
                setBackgroundResource(R.drawable.bg_btn)
                minWidth = 0
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (42 * d).toInt())
                setOnClickListener {
                    appliedOrReset = true
                    FilterStore.applySerialized(cachedFilters, defaultSnapshot)
                    FilterStore.clearActive(this@BrowseActivity, sourceId)
                    useFilters = false
                    sortMode = SortMode.DEFAULT
                    updateBrowseChips()
                    dialog.dismiss()
                    loadPage(1, append = false)
                }
            })
            addView(View(this@BrowseActivity).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })
            addView(Button(this@BrowseActivity).apply {
                text = "CANCEL"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTextColor(0xFFFAFAFA.toInt())
                setBackgroundResource(R.drawable.bg_btn)
                minWidth = 0
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (42 * d).toInt()).apply {
                    marginEnd = (8 * d).toInt()
                }
                setOnClickListener { dialog.dismiss() }
            })
            addView(Button(this@BrowseActivity).apply {
                text = "APPLY"
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFF000000.toInt())
                setBackgroundResource(R.drawable.bg_btn_primary)
                minWidth = 0
                setPadding((16 * d).toInt(), 0, (16 * d).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (42 * d).toInt())
                setOnClickListener {
                    appliedOrReset = true
                    val activeCount = FilterStore.countActiveFast(cachedFilters, defaultState)
                    useFilters = activeCount > 0 || currentQuery.isNotBlank()
                    FilterStore.saveActive(this@BrowseActivity, sourceId, activeCount > 0, useLatest, sortMode.name, cachedFilters, defaultState)
                    updateBrowseChips()
                    dialog.dismiss()
                    loadPage(1, append = false)
                }
            })
        }
        root.addView(footer)

        lateinit var rebuildFilterViews: () -> Unit
        lateinit var rebuildPresets: () -> Unit

        rebuildPresets = {
            presetRow.removeAllViews()
            val saveBtn = TextView(this).apply {
                text = "+ SAVE"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(0xFF000000.toInt())
                setBackgroundResource(R.drawable.bg_btn_primary)
                setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * d).toInt() }
                setOnClickListener { showSavePresetDialog { rebuildPresets() } }
            }
            presetRow.addView(saveBtn)

            val presets = FilterStore.load(this, sourceId).presets
            for (preset in presets) {
                val pChip = TextView(this).apply {
                    text = preset.name
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(0xFFE4E4E7.toInt())
                    setBackgroundResource(R.drawable.bg_chip_idle)
                    setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (6 * d).toInt() }
                    setOnClickListener {
                        FilterStore.applySerialized(cachedFilters, defaultSnapshot)
                        FilterStore.applySerialized(cachedFilters, preset.values)
                        sortMode = SortMode.values().firstOrNull { it.name == preset.localSort } ?: SortMode.DEFAULT
                        rebuildFilterViews()
                        Toast.makeText(this@BrowseActivity, "Loaded preset: ${preset.name}", Toast.LENGTH_SHORT).show()
                    }
                    setOnLongClickListener {
                        FilterStore.deletePreset(this@BrowseActivity, sourceId, preset.name)
                        Toast.makeText(this@BrowseActivity, "Deleted preset: ${preset.name}", Toast.LENGTH_SHORT).show()
                        rebuildPresets()
                        true
                    }
                }
                presetRow.addView(pChip)
            }
        }

        fun addFilterListTo(parent: LinearLayout, list: List<Filter<*>>, defState: Array<Any?>) {
            list.forEachIndexed { idx, filter ->
                val childDefState = if (idx < defState.size) defState[idx] else null
                when (filter) {
                    is Filter.Header -> {
                        parent.addView(TextView(this).apply {
                            text = filter.name
                            textSize = 10.5f
                            typeface = Typeface.MONOSPACE
                            setTextColor(0xFF71717A.toInt())
                            setPadding(0, (10 * d).toInt(), 0, (4 * d).toInt())
                        })
                    }
                    is Filter.Separator -> {
                        parent.addView(View(this).apply {
                            setBackgroundColor(0xFF1C1C1F.toInt())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                (1 * d).toInt().coerceAtLeast(1)
                            ).apply {
                                topMargin = (8 * d).toInt()
                                bottomMargin = (8 * d).toInt()
                            }
                        })
                    }
                    is Filter.Text -> {
                        parent.addView(TextView(this).apply {
                            text = filter.name
                            textSize = 10.5f
                            typeface = Typeface.MONOSPACE
                            setTextColor(0xFFA1A1AA.toInt())
                            setPadding(0, (6 * d).toInt(), 0, (3 * d).toInt())
                        })
                        parent.addView(EditText(this).apply {
                            setText(filter.state)
                            setTextColor(0xFFFAFAFA.toInt())
                            setHintTextColor(0xFF52525B.toInt())
                            setBackgroundResource(R.drawable.bg_input)
                            textSize = 12f
                            setPadding((10 * d).toInt(), (7 * d).toInt(), (10 * d).toInt(), (7 * d).toInt())
                            setSingleLine(true)
                            addTextChangedListener(object : TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                                override fun afterTextChanged(s: Editable?) {
                                    filter.state = s?.toString().orEmpty()
                                }
                            })
                        })
                    }
                    is Filter.Select<*> -> {
                        val values = filter.values.map { it?.toString().orEmpty() }.toTypedArray()
                        val btn = TextView(this).apply {
                            val curIdx = filter.state.coerceIn(0, (values.size - 1).coerceAtLeast(0))
                            text = "${filter.name}: ${values.getOrNull(curIdx).orEmpty()} ▾"
                            textSize = 11.5f
                            typeface = Typeface.MONOSPACE
                            setTextColor(0xFFFAFAFA.toInt())
                            setBackgroundResource(R.drawable.bg_chip_idle)
                            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                topMargin = (5 * d).toInt()
                                bottomMargin = (4 * d).toInt()
                            }
                            setOnClickListener {
                                showOledSelectPicker(filter.name, values, filter.state) { i ->
                                    filter.state = i
                                    text = "${filter.name}: ${values.getOrNull(i).orEmpty()} ▾"
                                }
                            }
                        }
                        parent.addView(btn)
                    }
                    is Filter.Sort -> {
                        parent.addView(TextView(this).apply {
                            text = filter.name.uppercase()
                            textSize = 10f
                            typeface = Typeface.MONOSPACE
                            letterSpacing = 0.1f
                            setTextColor(0xFF71717A.toInt())
                            setPadding(0, (8 * d).toInt(), 0, (5 * d).toInt())
                        })
                        val sortItems = mutableListOf<TextView>()
                        fun refreshSortStyles() {
                            val sel = filter.state
                            sortItems.forEachIndexed { sIdx, tv ->
                                val label = filter.values[sIdx]
                                if (sel != null && sel.index == sIdx) {
                                    val arrow = if (sel.ascending) "↑" else "↓"
                                    tv.text = "$label $arrow"
                                    tv.setTextColor(0xFF000000.toInt())
                                    tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                                    tv.setBackgroundResource(R.drawable.bg_chip_active)
                                } else {
                                    tv.text = label
                                    tv.setTextColor(0xFFD4D4D8.toInt())
                                    tv.setTypeface(Typeface.MONOSPACE, Typeface.NORMAL)
                                    tv.setBackgroundResource(R.drawable.bg_chip_idle)
                                }
                            }
                        }
                        var row: LinearLayout? = null
                        filter.values.forEachIndexed { sIdx, _ ->
                            if (sIdx % 2 == 0) {
                                row = LinearLayout(this).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    ).apply { bottomMargin = (5 * d).toInt() }
                                }
                                parent.addView(row)
                            }
                            val chip = TextView(this).apply {
                                textSize = 11f
                                isSingleLine = true
                                ellipsize = TextUtils.TruncateAt.END
                                setPadding((10 * d).toInt(), (7 * d).toInt(), (10 * d).toInt(), (7 * d).toInt())
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    if (sIdx % 2 == 0) marginEnd = (5 * d).toInt()
                                }
                                setOnClickListener {
                                    val cur = filter.state
                                    val asc = if (cur != null && cur.index == sIdx) !cur.ascending else false
                                    filter.state = Filter.Sort.Selection(sIdx, asc)
                                    refreshSortStyles()
                                }
                            }
                            sortItems.add(chip)
                            row?.addView(chip)
                        }
                        if (filter.values.size % 2 == 1) {
                            row?.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                        }
                        refreshSortStyles()
                    }
                    is Filter.CheckBox -> {
                        val chip = TextView(this).apply {
                            textSize = 11.5f
                            typeface = Typeface.MONOSPACE
                            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = (5 * d).toInt() }
                        }
                        styleCheckChip(chip, filter.name, filter.state)
                        chip.setOnClickListener {
                            filter.state = !filter.state
                            styleCheckChip(chip, filter.name, filter.state)
                        }
                        parent.addView(chip)
                    }
                    is Filter.TriState -> {
                        val chip = TextView(this).apply {
                            textSize = 11.5f
                            typeface = Typeface.MONOSPACE
                            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = (5 * d).toInt() }
                        }
                        styleTriStateChip(chip, filter.name, filter.state)
                        chip.setOnClickListener {
                            filter.state = (filter.state + 1) % 3
                            styleTriStateChip(chip, filter.name, filter.state)
                        }
                        parent.addView(chip)
                    }
                    is Filter.Group<*> -> {
                        val children = filter.state.filterIsInstance<Filter<*>>()
                        if (children.isEmpty()) return@forEachIndexed
                        @Suppress("UNCHECKED_CAST")
                        val groupDefState = childDefState as? Array<Any?>
                        var expanded = children.size <= 8
                        var bodyPopulated = false

                        val header = TextView(this).apply {
                            textSize = 11f
                            typeface = Typeface.MONOSPACE
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(0xFFFAFAFA.toInt())
                            setBackgroundResource(R.drawable.bg_chip_idle)
                            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                topMargin = (7 * d).toInt()
                                bottomMargin = (5 * d).toInt()
                            }
                        }

                        fun updateGroupHeader() {
                            val act = FilterStore.countGroupActiveFast(filter, groupDefState)
                            val arrow = if (expanded) "▾" else "▸"
                            header.text = if (act > 0) {
                                "$arrow ${filter.name.uppercase()} ($act/${children.size})"
                            } else {
                                "$arrow ${filter.name.uppercase()} (${children.size})"
                            }
                            header.setBackgroundResource(
                                if (act > 0 && !expanded) R.drawable.bg_chip_group_active
                                else R.drawable.bg_chip_idle
                            )
                        }

                        val body = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            visibility = if (expanded) View.VISIBLE else View.GONE
                        }

                        fun ensureBodyPopulated() {
                            if (bodyPopulated) return
                            bodyPopulated = true
                            val chipChildren = children.filter { it is Filter.CheckBox || it is Filter.TriState }
                            val otherChildren = children.filterNot { it is Filter.CheckBox || it is Filter.TriState }

                            if (chipChildren.size > 20) {
                                // Recycled 2-column grid for huge tag/genre groups (100-300+ tags in <3ms)
                                val chipAdapter = FilterChipAdapter(chipChildren) { updateGroupHeader() }
                                body.addView(EditText(this).apply {
                                    hint = "Search ${filter.name}..."
                                    setTextColor(0xFFFAFAFA.toInt())
                                    setHintTextColor(0xFF52525B.toInt())
                                    setBackgroundResource(R.drawable.bg_input)
                                    textSize = 11.5f
                                    typeface = Typeface.MONOSPACE
                                    setPadding((10 * d).toInt(), (6 * d).toInt(), (10 * d).toInt(), (6 * d).toInt())
                                    setSingleLine(true)
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    ).apply { bottomMargin = (6 * d).toInt() }
                                    addTextChangedListener(object : TextWatcher {
                                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                                        override fun afterTextChanged(s: Editable?) {
                                            chipAdapter.filter(s?.toString()?.trim().orEmpty())
                                        }
                                    })
                                })
                                body.addView(RecyclerView(this).apply {
                                    layoutManager = GridLayoutManager(this@BrowseActivity, 2)
                                    itemAnimator = null
                                    this.adapter = chipAdapter
                                    layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        (240 * d).toInt()
                                    )
                                    setOnTouchListener { v, _ ->
                                        v.parent?.requestDisallowInterceptTouchEvent(true)
                                        false
                                    }
                                })
                            } else if (chipChildren.isNotEmpty()) {
                                var row: LinearLayout? = null
                                chipChildren.forEachIndexed { cIdx, child ->
                                    if (cIdx % 2 == 0) {
                                        row = LinearLayout(this).apply {
                                            orientation = LinearLayout.HORIZONTAL
                                            layoutParams = LinearLayout.LayoutParams(
                                                LinearLayout.LayoutParams.MATCH_PARENT,
                                                LinearLayout.LayoutParams.WRAP_CONTENT
                                            ).apply { bottomMargin = (5 * d).toInt() }
                                        }
                                        body.addView(row)
                                    }
                                    val chip = TextView(this).apply {
                                        textSize = 11f
                                        typeface = Typeface.MONOSPACE
                                        isSingleLine = true
                                        ellipsize = TextUtils.TruncateAt.END
                                        setPadding((9 * d).toInt(), (7 * d).toInt(), (9 * d).toInt(), (7 * d).toInt())
                                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                            if (cIdx % 2 == 0) marginEnd = (5 * d).toInt()
                                        }
                                    }
                                    if (child is Filter.CheckBox) {
                                        styleCheckChip(chip, child.name, child.state)
                                        chip.setOnClickListener {
                                            child.state = !child.state
                                            styleCheckChip(chip, child.name, child.state)
                                            updateGroupHeader()
                                        }
                                    } else if (child is Filter.TriState) {
                                        styleTriStateChip(chip, child.name, child.state)
                                        chip.setOnClickListener {
                                            child.state = (child.state + 1) % 3
                                            styleTriStateChip(chip, child.name, child.state)
                                            updateGroupHeader()
                                        }
                                    }
                                    row?.addView(chip)
                                }
                                if (chipChildren.size % 2 == 1) {
                                    row?.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
                                }
                            }

                            if (otherChildren.isNotEmpty()) {
                                addFilterListTo(body, otherChildren, groupDefState ?: emptyArray())
                            }
                        }

                        if (expanded) ensureBodyPopulated()
                        updateGroupHeader()
                        header.setOnClickListener {
                            expanded = !expanded
                            if (expanded) ensureBodyPopulated()
                            body.visibility = if (expanded) View.VISIBLE else View.GONE
                            updateGroupHeader()
                        }
                        parent.addView(header)
                        parent.addView(body)
                    }
                }
            }
        }

        rebuildFilterViews = {
            filterContainer.removeAllViews()
            addFilterListTo(filterContainer, cachedFilters, defaultState)
        }

        rebuildPresets()
        rebuildFilterViews()

        dialog = createOledDialog(root)
        dialog.setOnDismissListener {
            if (!appliedOrReset) {
                FilterStore.restoreState(cachedFilters, preDialogState)
                sortMode = preDialogSort
                updateBrowseChips()
            }
        }
        dialog.show()
        Log.i("TinyMangaPerf", "FilterDialogOpen: ${SystemClock.elapsedRealtime() - t0}ms")
    }

    private fun buildCacheKey(): String {
        val mode = when {
            currentQuery.isNotBlank() || useFilters -> "F"
            useLatest -> "L"
            else -> "P"
        }
        val filterSig = if (mode == "F") FilterStore.serializeDiff(cachedFilters, defaultState).toString() else ""
        return "$sourceId|$mode|$currentQuery|$filterSig"
    }

    private fun loadPage(page: Int, append: Boolean, skipCache: Boolean = false) {
        val src = source ?: return
        if (append && isLoadingPage) return

        val gen = if (append) loadGeneration.get() else loadGeneration.incrementAndGet()
        activeRequestGen = gen
        val cacheKey = if (page == 1 && !append) buildCacheKey() else ""

        var silentRefreshOnly = false
        if (page == 1 && !append && !skipCache) {
            val cached = BrowseCache.get(applicationContext, cacheKey)
            if (cached != null) {
                rawMangas.clear()
                rawMangas.addAll(cached.mangas)
                currentPage = 1
                hasNextPage = cached.hasNextPage
                applySortAndSubmit()
                btnLoadMore.visibility = View.GONE
                Log.i("TinyMangaPerf", "BrowsePage($sourceName p.1): 0ms (${cached.mangas.size} items, cacheHit=true)")
                isLoadingPage = false
                if (System.currentTimeMillis() - cached.fetchedAtMs < BROWSE_SILENT_REFRESH_MS) {
                    swipeRefreshBrowse.isRefreshing = false
                    activeRequestGen = 0
                    return
                }
                silentRefreshOnly = true
            }
        }

        isLoadingPage = true
        if (page == 1 && !append && rawMangas.isEmpty()) {
            tvStatus.text = when {
                currentQuery.isNotBlank() -> "Searching \"$currentQuery\"..."
                useFilters -> "Loading filtered..."
                useLatest -> "Loading latest..."
                else -> "Loading popular..."
            }
        }
        btnLoadMore.visibility = View.GONE
        btnRetry.visibility = View.GONE

        val tStart = SystemClock.elapsedRealtime()
        val querySnap = currentQuery
        val useFiltersSnap = useFilters
        val useLatestSnap = useLatest
        val filtersSnap = cachedFilters

        pageExecutor.execute {
            val result = runCatching {
                kotlinx.coroutines.runBlocking {
                    when {
                        querySnap.isNotBlank() || useFiltersSnap -> {
                            val activeFilters = if (filtersSnap.isNotEmpty()) {
                                filtersSnap
                            } else {
                                runCatching { src.getFilterList() }.getOrElse { FilterList() }
                            }
                            src.getSearchManga(page, querySnap, activeFilters)
                        }
                        useLatestSnap -> src.getLatestUpdates(page)
                        else -> src.getPopularManga(page)
                    }
                }
            }
            runOnUiThread {
                // Stale request: a newer request has already taken over.
                if (gen != activeRequestGen) return@runOnUiThread
                isLoadingPage = false
                if (page == 1 && !append) swipeRefreshBrowse.isRefreshing = false
                val mp = result.getOrNull()
                if (mp == null) {
                    val err = result.exceptionOrNull()
                    Log.e("TinyMangaBrowse", "Browse failed for ${src.name}", err)
                    isLoadingPage = false
                    if (rawMangas.isEmpty()) {
                        tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                        btnRetry.visibility = View.VISIBLE
                    } else {
                        // Stale results still on screen — show error + Retry instead of silent failure.
                        tvStatus.text = "Failed: ${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                        btnRetry.visibility = View.VISIBLE
                    }
                    if (append && hasNextPage) btnLoadMore.visibility = View.VISIBLE
                    return@runOnUiThread
                }
                Log.i("TinyMangaPerf", "BrowsePage($sourceName p.$page): ${SystemClock.elapsedRealtime() - tStart}ms (${mp.mangas.size} items, cacheHit=false)")
                if (page == 1 && !append) {
                    BrowseCache.put(applicationContext, cacheKey, mp.mangas, mp.hasNextPage)
                    val changed = !silentRefreshOnly ||
                        mp.mangas.size != rawMangas.size ||
                        mp.mangas.indices.any { mp.mangas[it].url != rawMangas[it].url }
                    if (changed) {
                        // Deduplicate by url to avoid stable-ID collisions.
                        val deduped = LinkedHashMap<String, SManga>()
                        for (m in mp.mangas) deduped[m.url] = m
                        rawMangas.clear()
                        rawMangas.addAll(deduped.values)
                        currentPage = 1
                        hasNextPage = mp.hasNextPage
                        applySortAndSubmit()
                    }
                } else {
                    // Deduplicate appended items by url.
                    val existingUrls = rawMangas.map { it.url }.toSet()
                    val toAdd = mp.mangas.filter { it.url !in existingUrls }
                    rawMangas.addAll(toAdd)
                    currentPage = page
                    hasNextPage = mp.hasNextPage
                    if (sortMode == SortMode.DEFAULT) {
                        val filtered = if (hideSaved) {
                            toAdd.filter { ProgressStore.normalizeId(it.title) !in libraryIds }
                        } else {
                            toAdd
                        }
                        mangas.addAll(filtered)
                        adapter.appendItems(filtered)
                        val hiddenCount = (rawMangas.size - mangas.size).coerceAtLeast(0)
                        tvStatus.text = if (hideSaved && hiddenCount > 0) {
                            "${mangas.size} title(s) ($hiddenCount saved hidden)"
                        } else {
                            "${mangas.size} title(s)"
                        }
                    } else {
                        applySortAndSubmit()
                    }
                }
                isLoadingPage = false

                // hideSaved scroll lock: if all visible items are hidden and we can still fetch more, show btnLoadMore.
                val rv = findViewById<RecyclerView>(R.id.rvBrowse)
                if (hasNextPage && !rv.canScrollVertically(1)) {
                    btnLoadMore.visibility = View.VISIBLE
                } else if (hasNextPage) {
                    btnLoadMore.visibility = View.VISIBLE
                }

                if (!append && intent.getBooleanExtra("auto_open_first", false) && mp.mangas.isNotEmpty()) {
                    intent.removeExtra("auto_open_first")
                    val first = mp.mangas.first()
                    ExtensionHost.pendingManga = first
                    startActivity(Intent(this, MangaDetailActivity::class.java).apply {
                        putExtra(MangaDetailActivity.EXTRA_SOURCE_ID, sourceId)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_URL, first.url)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_TITLE, first.title)
                        putExtra(MangaDetailActivity.EXTRA_MANGA_DESC, first.description ?: "")
                        putExtra(MangaDetailActivity.EXTRA_MANGA_THUMB, first.thumbnail_url ?: "")
                        putExtra(MangaDetailActivity.EXTRA_MANGA_MEMO, first.memo?.toString() ?: "")
                        putExtra("auto_open_first", true)
                    })
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val nextIds = LibraryStore.loadAll(this).keys
        if (nextIds != libraryIds) {
            libraryIds = nextIds
            if (::adapter.isInitialized) {
                adapter.setLibraryIds(nextIds)
                if (hideSaved) applySortAndSubmit()
            }
        }
    }

    override fun onDestroy() {
        loadGeneration.incrementAndGet()
        pageExecutor.shutdownNow()
        coverExecutor.shutdownNow()
        super.onDestroy()
    }

    private inner class FilterChipAdapter(
        private val allItems: List<Filter<*>>,
        private val onChanged: () -> Unit
    ) : RecyclerView.Adapter<FilterChipAdapter.ChipVH>() {
        private var shown: List<Filter<*>> = allItems

        fun filter(query: String) {
            shown = if (query.isBlank()) allItems else allItems.filter { it.name.contains(query, ignoreCase = true) }
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = shown.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChipVH {
            val d = parent.resources.displayMetrics.density
            val tv = TextView(parent.context).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                setPadding((9 * d).toInt(), (7 * d).toInt(), (9 * d).toInt(), (7 * d).toInt())
                layoutParams = ViewGroup.MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = (5 * d).toInt()
                    bottomMargin = (5 * d).toInt()
                }
            }
            return ChipVH(tv)
        }

        override fun onBindViewHolder(holder: ChipVH, position: Int) {
            val item = shown[position]
            if (item is Filter.CheckBox) {
                styleCheckChip(holder.tv, item.name, item.state)
                holder.tv.setOnClickListener {
                    item.state = !item.state
                    styleCheckChip(holder.tv, item.name, item.state)
                    onChanged()
                }
            } else if (item is Filter.TriState) {
                styleTriStateChip(holder.tv, item.name, item.state)
                holder.tv.setOnClickListener {
                    item.state = (item.state + 1) % 3
                    styleTriStateChip(holder.tv, item.name, item.state)
                    onChanged()
                }
            }
        }

        inner class ChipVH(val tv: TextView) : RecyclerView.ViewHolder(tv)
    }

    private class MangaGridAdapter(
        private val executor: java.util.concurrent.ExecutorService,
        private val client: okhttp3.OkHttpClient,
        private val headers: okhttp3.Headers?,
        private val sourceId: Long,
        private val sourceProvider: () -> eu.kanade.tachiyomi.source.Source?,
        private val onClick: (SManga) -> Unit
    ) : RecyclerView.Adapter<MangaGridAdapter.VH>() {
        private val items = mutableListOf<SManga>()
        private var libraryIds: Set<String> = emptySet()
        private val inLibCache = HashMap<String, Boolean>()
        private val inFlightCovers = ConcurrentHashMap.newKeySet<String>()

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].url.hashCode().toLong()

        fun submit(newItems: List<SManga>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun appendItems(added: List<SManga>) {
            if (added.isEmpty()) return
            val start = items.size
            items.addAll(added)
            notifyItemRangeInserted(start, added.size)
        }

        fun setLibraryIds(ids: Set<String>) {
            if (ids != libraryIds) {
                libraryIds = ids
                inLibCache.clear()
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
            val h = (176 * density).toInt()
            if (holder.cover.layoutParams.height != h) {
                holder.cover.layoutParams = holder.cover.layoutParams.apply { height = h }
            }
            val inLib = inLibCache.getOrPut(item.title) {
                ProgressStore.normalizeId(item.title) in libraryIds
            }
            holder.title.text = item.title
            holder.unread.visibility = if (inLib) View.VISIBLE else View.GONE
            holder.unread.text = "SAVED"
            holder.playBtn.visibility = View.GONE
            holder.cover.alpha = if (inLib) 0.35f else 1.0f
            holder.title.alpha = if (inLib) 0.55f else 1.0f
            val thumb = item.thumbnail_url
            val memBmp = if (!thumb.isNullOrBlank()) ImageCache.getMemoryCover(thumb) else null
            if (memBmp != null) {
                holder.cover.tag = thumb
                holder.cover.setImageBitmap(memBmp)
            } else {
                if (holder.cover.tag != thumb) {
                    holder.cover.setImageBitmap(null)
                }
                holder.cover.tag = thumb
                if (!thumb.isNullOrBlank()) {
                    val ctx = holder.itemView.context.applicationContext
                    executor.execute {
                        if (holder.cover.tag != thumb) return@execute
                        val bmp = ImageCache.loadCoverBitmap(
                            context = ctx,
                            url = thumb,
                            targetWidth = 360,
                            client = client,
                            headers = headers
                        )
                        holder.cover.post {
                            if (holder.cover.tag == thumb && bmp != null) {
                                holder.cover.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
            // Lookahead cover prefetch (next 6 items, deduplicated)
            val ctx = holder.itemView.context.applicationContext
            val lookEnd = (position + 8).coerceAtMost(items.lastIndex)
            for (p in (position + 3)..lookEnd) {
                val url = items[p].thumbnail_url
                if (!url.isNullOrBlank() && ImageCache.getMemoryCover(url) == null && inFlightCovers.add(url)) {
                    executor.execute {
                        try {
                            ImageCache.loadCoverBitmap(ctx, url, 360, client, headers)
                        } finally {
                            inFlightCovers.remove(url)
                        }
                    }
                }
            }
            ChapterPrefetcher.attachTouchPrefetch(holder.itemView) {
                ChapterPrefetcher.prefetchIfNeeded(ctx, sourceProvider, sourceId, item)
            }
            holder.itemView.setOnClickListener { onClick(item) }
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
        }
    }
}
