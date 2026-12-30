package com.cutbypham.tinymanga

import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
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
        const val EXTRA_MANGA_TITLE = "extra_manga_title"
    }

    private lateinit var rvPages: RecyclerView
    private lateinit var hudOverlay: LinearLayout
    private lateinit var tvReaderTitle: TextView
    private lateinit var tvPageIndicator: TextView
    private lateinit var btnModeToggle: Button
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_reader)

        rvPages = findViewById(R.id.rvPages)
        hudOverlay = findViewById(R.id.hudOverlay)
        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvPageIndicator = findViewById(R.id.tvPageIndicator)
        btnModeToggle = findViewById(R.id.btnModeToggle)
        tvReaderMessage = findViewById(R.id.tvReaderMessage)

        findViewById<Button>(R.id.btnReaderBack).setOnClickListener { finish() }

        val sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        val chapterUrl = intent.getStringExtra(EXTRA_CHAPTER_URL)
        val isOnline = sourceId != -1L && !chapterUrl.isNullOrBlank()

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

        showMessage("Opening...")
        decodeExecutor.execute {
            val loaded = runCatching {
                if (isOnline) {
                    val httpSource = ExtensionHost.getHttpSource(sourceId)
                        ?: error("Extension source unavailable")
                    OnlineComicSource(httpSource, mangaTitle, chapterUrl!!, chapterName)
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
                seriesTitle = comic.title
                seriesId = ProgressStore.normalizeId(comic.title)

                val saved = ProgressStore.loadAll(this)[seriesId]
                currentPage = (intent.getIntExtra(EXTRA_INITIAL_PAGE, saved?.page ?: 0))
                    .coerceIn(0, (comic.pageCount - 1).coerceAtLeast(0))
                currentMode = intent.getStringExtra(EXTRA_MODE)
                    ?: saved?.mode
                    ?: ProgressStore.MODE_VERTICAL

                tvReaderMessage.visibility = View.GONE
                tvReaderTitle.text = seriesTitle
                val screenWidth = resources.displayMetrics.widthPixels

                pageAdapter = PageAdapter(
                    source = comic,
                    targetWidth = screenWidth,
                    onTapZone = { zone -> handleTapZone(zone) }
                )
                rvPages.adapter = pageAdapter
                applyLayoutMode()
                updateHud()
            }
        }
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
        val target = (currentPage + delta).coerceIn(0, total - 1)
        if (target != currentPage) {
            currentPage = target
            rvPages.scrollToPosition(target)
            updateHud()
            persistProgress()
        } else if (delta != 0) {
            toggleHud()
        }
    }

    private fun toggleHud() {
        hudOverlay.visibility = if (hudOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun updateHud() {
        val total = source?.pageCount ?: 0
        tvPageIndicator.text = if (total > 0) "${currentPage + 1} / $total" else "0 / 0"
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
            val iv = ImageView(parent.context).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setBackgroundColor(0xFF000000.toInt())
                isClickable = true
                var downX = 0f
                var downY = 0f
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.x
                            downY = event.y
                        }
                        MotionEvent.ACTION_UP -> {
                            val dx = kotlin.math.abs(event.x - downX)
                            val dy = kotlin.math.abs(event.y - downY)
                            if (dx < 24f && dy < 24f && v.width > 0) {
                                val ratio = event.x / v.width.toFloat()
                                val zone = when {
                                    ratio < 0.3f -> -1
                                    ratio > 0.7f -> 1
                                    else -> 0
                                }
                                onTapZone(zone)
                            }
                        }
                    }
                    false
                }
            }
            return PageVH(iv)
        }

        override fun onBindViewHolder(holder: PageVH, position: Int) {
            val lp = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (isVertical) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT
            )
            holder.imageView.layoutParams = lp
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

        inner class PageVH(val imageView: ImageView) : RecyclerView.ViewHolder(imageView) {
            var pending: Future<*>? = null
        }
    }
}
