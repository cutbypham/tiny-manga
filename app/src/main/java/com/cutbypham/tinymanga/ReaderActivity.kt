package com.cutbypham.tinymanga

import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors
import java.util.concurrent.Future

class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_IS_TREE = "extra_is_tree"
        const val EXTRA_INITIAL_PAGE = "extra_initial_page"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_CHAPTER_URL = "extra_chapter_url"
        const val EXTRA_CHAPTER_NAME = "extra_chapter_name"
        const val EXTRA_CHAPTER_MEMO = "extra_chapter_memo"
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
        const val EXTRA_CHAPTER_URLS = "extra_chapter_urls"
        const val EXTRA_CHAPTER_NAMES = "extra_chapter_names"
        const val EXTRA_CHAPTER_MEMOS = "extra_chapter_memos"
        const val EXTRA_CHAPTER_INDEX = "extra_chapter_index"
    }

    private lateinit var rvPages: RecyclerView
    private lateinit var hudOverlay: LinearLayout
    private lateinit var tvReaderTitle: TextView
    private lateinit var tvPageIndicator: TextView
    private lateinit var btnModeToggle: Button
    private lateinit var btnPrevChapter: Button
    private lateinit var btnNextChapter: Button
    private lateinit var seekPage: SeekBar
    private lateinit var tvReaderMessage: TextView

    private val decodeExecutor = Executors.newFixedThreadPool(2)
    private var source: ComicSource? = null
    private var seriesId: String = "untitled"
    private var seriesTitle: String = "tiny-manga"
    private var chapterName: String = "1"
    private var rawUriString: String? = null
    private var currentMode: String = ProgressStore.MODE_VERTICAL
    private var currentPage: Int = 0
    private var snapHelper: PagerSnapHelper? = null
    private var pageAdapter: PageAdapter? = null

    private var onlineSourceId: Long = -1L
    private var chapterUrls: List<String> = emptyList()
    private var chapterNames: List<String> = emptyList()
    private var chapterMemos: List<String> = emptyList()
    private var chapterIndex: Int = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_reader)

        rvPages = findViewById(R.id.rvPages)
        hudOverlay = findViewById(R.id.hudOverlay)
        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvPageIndicator = findViewById(R.id.tvPageIndicator)
        btnModeToggle = findViewById(R.id.btnModeToggle)
        btnPrevChapter = findViewById(R.id.btnPrevChapter)
        btnNextChapter = findViewById(R.id.btnNextChapter)
        seekPage = findViewById(R.id.seekPage)
        tvReaderMessage = findViewById(R.id.tvReaderMessage)

        seekPage.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val total = source?.pageCount ?: return
                    if (total > 0) {
                        currentPage = progress.coerceIn(0, total - 1)
                        rvPages.scrollToPosition(currentPage)
                        tvPageIndicator.text = "${currentPage + 1} / $total"
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                persistProgress()
            }
        })

        findViewById<Button>(R.id.btnReaderBack).setOnClickListener { finish() }

        onlineSourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        chapterUrls = intent.getStringArrayListExtra(EXTRA_CHAPTER_URLS) ?: emptyList()
        chapterNames = intent.getStringArrayListExtra(EXTRA_CHAPTER_NAMES) ?: emptyList()
        chapterMemos = intent.getStringArrayListExtra(EXTRA_CHAPTER_MEMOS) ?: emptyList()
        chapterIndex = intent.getIntExtra(EXTRA_CHAPTER_INDEX, -1)

        val chapterUrl = intent.getStringExtra(EXTRA_CHAPTER_URL)
        val chapterMemo = intent.getStringExtra(EXTRA_CHAPTER_MEMO)
        val isOnline = onlineSourceId != -1L && !chapterUrl.isNullOrBlank()

        val uriRaw = intent.getStringExtra(EXTRA_URI)
        if (!isOnline && uriRaw.isNullOrBlank()) {
            showMessage("Missing file URI.")
            return
        }
        rawUriString = uriRaw
        val isTree = intent.getBooleanExtra(EXTRA_IS_TREE, false)
        val uri = if (!isOnline) Uri.parse(uriRaw!!) else null
        chapterName = intent.getStringExtra(EXTRA_CHAPTER_NAME) ?: "1"
        val mangaTitle = intent.getStringExtra(EXTRA_MANGA_TITLE) ?: "tiny-manga"

        btnPrevChapter.setOnClickListener { openAdjacentChapter(-1) }
        btnNextChapter.setOnClickListener { openAdjacentChapter(1) }
        updateChapterButtons()

        btnModeToggle.setOnClickListener {
            currentMode = when (currentMode) {
                ProgressStore.MODE_VERTICAL -> ProgressStore.MODE_RTL
                ProgressStore.MODE_RTL -> ProgressStore.MODE_LTR
                else -> ProgressStore.MODE_VERTICAL
            }
            applyLayoutMode()
            updateHud()
            persistProgress()
        }

        rvPages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val pos = lm.findFirstVisibleItemPosition()
                if (pos != RecyclerView.NO_POSITION && pos != currentPage) {
                    currentPage = pos
                    updateHud()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    persistProgress()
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
        showMessage("Opening...")
        source?.close()
        source = null
        chapterName = chapterLabel

        decodeExecutor.execute {
            val loaded = runCatching {
                if (isOnline) {
                    val httpSource = ExtensionHost.getHttpSource(onlineSourceId, this)
                        ?: error("Extension source unavailable")
                    OnlineComicSource(httpSource, mangaTitle, chapterUrl!!, chapterLabel, chapterMemo)
                } else {
                    ComicSourceLoader.open(this, uri!!, isTree)
                }
            }
            runOnUiThread {
                val comic = loaded.getOrNull()
                if (comic == null || comic.pageCount == 0) {
                    val err = loaded.exceptionOrNull()
                    loaded.getOrNull()?.close()
                    showMessage(
                        if (err != null) "Failed: ${err.javaClass.simpleName}: ${err.message.orEmpty()}"
                        else "No readable images found."
                    )
                    return@runOnUiThread
                }
                source = comic
                seriesTitle = mangaTitle.ifBlank { comic.title }
                seriesId = ProgressStore.normalizeId(seriesTitle)

                val saved = ProgressStore.loadAll(this)[seriesId]
                currentPage = if (intent.hasExtra(EXTRA_INITIAL_PAGE) && !isOnline) {
                    intent.getIntExtra(EXTRA_INITIAL_PAGE, 0)
                } else {
                    0
                }.coerceIn(0, (comic.pageCount - 1).coerceAtLeast(0))

                currentMode = intent.getStringExtra(EXTRA_MODE)
                    ?: saved?.mode
                    ?: ProgressStore.MODE_VERTICAL

                tvReaderMessage.visibility = View.GONE
                tvReaderTitle.text = "$seriesTitle · $chapterName"
                val screenWidth = resources.displayMetrics.widthPixels

                pageAdapter = PageAdapter(
                    source = comic,
                    targetWidth = screenWidth,
                    onTapZone = { zone -> handleTapZone(zone) }
                )
                rvPages.adapter = pageAdapter
                applyLayoutMode()
                updateChapterButtons()
                updateHud()
            }
        }
    }

    private fun openAdjacentChapter(delta: Int) {
        if (chapterUrls.isEmpty() || chapterIndex < 0) return
        val nextIdx = chapterIndex + delta
        if (nextIdx !in chapterUrls.indices) return
        chapterIndex = nextIdx
        LibraryStore.markChapterRead(this, seriesId, chapterUrls[nextIdx], read = true)
        openComic(
            isOnline = true,
            mangaTitle = seriesTitle,
            chapterUrl = chapterUrls[nextIdx],
            chapterLabel = chapterNames.getOrElse(nextIdx) { "Ch. ${nextIdx + 1}" },
            chapterMemo = chapterMemos.getOrNull(nextIdx),
            uri = null,
            isTree = false
        )
    }

    private fun updateChapterButtons() {
        val hasList = chapterUrls.size > 1 && chapterIndex in chapterUrls.indices
        btnPrevChapter.visibility = if (hasList && chapterIndex > 0) View.VISIBLE else View.GONE
        btnNextChapter.visibility = if (hasList && chapterIndex < chapterUrls.lastIndex) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        super.onPause()
        persistProgress()
    }

    override fun onDestroy() {
        super.onDestroy()
        decodeExecutor.shutdownNow()
        source?.close()
        source = null
    }

    private fun applyLayoutMode() {
        snapHelper?.attachToRecyclerView(null)
        snapHelper = null

        val lm = when (currentMode) {
            ProgressStore.MODE_RTL -> {
                btnModeToggle.setText(R.string.mode_rtl)
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, true).also {
                    snapHelper = PagerSnapHelper().also { s -> s.attachToRecyclerView(rvPages) }
                }
            }
            ProgressStore.MODE_LTR -> {
                btnModeToggle.setText(R.string.mode_ltr)
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false).also {
                    snapHelper = PagerSnapHelper().also { s -> s.attachToRecyclerView(rvPages) }
                }
            }
            else -> {
                btnModeToggle.setText(R.string.mode_vertical)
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
                stepPage(1)
                true
            }
            KeyEvent.KEYCODE_VOLUME_UP -> {
                stepPage(-1)
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun handleTapZone(zone: Int) {
        when (zone) {
            -1 -> stepPage(if (currentMode == ProgressStore.MODE_RTL) 1 else -1)
            1 -> stepPage(if (currentMode == ProgressStore.MODE_RTL) -1 else 1)
            else -> toggleHud()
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
        } else if (delta > 0 && chapterUrls.isNotEmpty() && chapterIndex in 0 until chapterUrls.lastIndex) {
            // Auto-advance to next chapter when stepping past last page
            openAdjacentChapter(1)
        } else {
            toggleHud()
        }
    }

    private fun toggleHud() {
        hudOverlay.visibility = if (hudOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun updateHud() {
        val total = source?.pageCount ?: 0
        tvPageIndicator.text = if (total > 0) "${currentPage + 1} / $total" else "0 / 0"
        seekPage.max = (total - 1).coerceAtLeast(0)
        seekPage.progress = currentPage.coerceIn(0, seekPage.max)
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
                localUri = rawUriString
            )
        )
    }

    private fun showMessage(text: String) {
        tvReaderMessage.text = text
        tvReaderMessage.visibility = View.VISIBLE
    }

    private inner class PageAdapter(
        private val source: ComicSource,
        private val targetWidth: Int,
        private val onTapZone: (Int) -> Unit
    ) : RecyclerView.Adapter<PageAdapter.PageVH>() {

        private var isVertical: Boolean = true

        fun setVertical(vertical: Boolean) {
            if (isVertical != vertical) {
                isVertical = vertical
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
            val iv = ZoomableImageView(parent.context).apply {
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF000000.toInt())
                this.onTapZone = onTapZone
            }
            return PageVH(iv)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            val lp = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (isVertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            )
            holder.imageView.layoutParams = lp
            holder.imageView.resetZoom()
            holder.imageView.setImageBitmap(null)
            holder.imageView.tag = position
            holder.pending?.cancel(true)

            holder.pending = decodeExecutor.submit {
                val bmp = PageDecoder.decode(source, position, targetWidth)
                holder.imageView.post {
                    if (holder.imageView.tag == position && bmp != null) {
                        holder.imageView.setImageBitmap(bmp)
                    } else {
                        bmp?.recycle()
                    }
                }
            }
        }

        override fun onViewRecycled(holder: PageVH) {
            holder.pending?.cancel(true)
            holder.pending = null
            holder.imageView.setImageBitmap(null)
        }

        override fun getItemCount(): Int = source.pageCount

        inner class PageVH(val imageView: ZoomableImageView) : RecyclerView.ViewHolder(imageView) {
            var pending: Future<*>? = null
        }
    }
}
