package com.cutbypham.tinymanga

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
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
    private var rawUriString: String? = null
    private var currentMode: String = ProgressStore.MODE_VERTICAL
    private var currentPage: Int = 0
    private var snapHelper: PagerSnapHelper? = null
    private var pageAdapter: PageAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reader)

        rvPages = findViewById(R.id.rvPages)
        hudOverlay = findViewById(R.id.hudOverlay)
        tvReaderTitle = findViewById(R.id.tvReaderTitle)
        tvPageIndicator = findViewById(R.id.tvPageIndicator)
        btnModeToggle = findViewById(R.id.btnModeToggle)
        tvReaderMessage = findViewById(R.id.tvReaderMessage)

        val uriRaw = intent.getStringExtra(EXTRA_URI)
        if (uriRaw.isNullOrBlank()) {
            showMessage("Missing file URI.")
            return
        }
        rawUriString = uriRaw
        val isTree = intent.getBooleanExtra(EXTRA_IS_TREE, false)
        val uri = Uri.parse(uriRaw)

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
            val loaded = runCatching { ComicSourceLoader.open(this, uri, isTree) }
            runOnUiThread {
                val comic = loaded.getOrNull()
                if (comic == null || comic.pageCount == 0) {
                    loaded.getOrNull()?.close()
                    showMessage("No readable images found.")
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
                    onTap = { toggleHud() }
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
                chapter = "1",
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
        private val onTap: () -> Unit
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
                setOnClickListener { onTap() }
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
