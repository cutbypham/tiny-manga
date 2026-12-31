package com.cutbypham.tinymanga

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Touch-down (ACTION_DOWN) chapter-list prefetcher with scroll cancellation and
 * shared in-flight request joining so opening a manga feels instant with zero
 * wasted scroll requests or rate-limit pressure.
 */
object ChapterPrefetcher {
    private const val PREFETCH_DELAY_MS = 55L
    private val executor = Executors.newFixedThreadPool(2, AppThreads.factory("tm-prefetch"))
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<Result<ChapterFetchResult>>>()
    private val pendingByView = WeakHashMap<View, Runnable>()
    private val pagePrewarmExecutor = Executors.newFixedThreadPool(
        2,
        AppThreads.factory("tm-page-prewarm", Process.THREAD_PRIORITY_BACKGROUND)
    )
    private val inFlightPagePrewarms = ConcurrentHashMap.newKeySet<String>()

    /**
     * Touch-down prewarm for opening a chapter: resolves the page list and pulls the
     * first pages into ImageCache so ReaderActivity only has to decode them.
     */
    fun prewarmChapterPages(
        context: Context,
        sourceProvider: () -> HttpSource?,
        sourceId: Long,
        mangaTitle: String,
        chapter: SChapter,
        pages: IntArray = intArrayOf(0, 1)
    ) {
        if (sourceId == -1L || chapter.url.isBlank()) return
        val key = "$sourceId|${chapter.url}"
        if (!inFlightPagePrewarms.add(key)) return
        val appCtx = context.applicationContext
        val t0 = SystemClock.elapsedRealtime()
        pagePrewarmExecutor.execute {
            try {
                val httpSrc = sourceProvider() ?: ExtensionHost.getHttpSource(sourceId, appCtx)
                if (httpSrc == null) return@execute
                val comic = OnlineComicSource(
                    appContext = appCtx,
                    source = httpSrc,
                    title = mangaTitle,
                    chapterUrl = chapter.url,
                    chapterName = chapter.name,
                    chapterMemoJson = chapter.memo?.toString()
                )
                try {
                    for (idx in pages) {
                        if (idx in 0 until comic.pageCount) comic.prefetch(idx)
                    }
                } finally {
                    comic.close()
                }
                Log.i(
                    "TinyMangaPerf",
                    "ChapterPagePrewarm: ${chapter.name} ${SystemClock.elapsedRealtime() - t0}ms (${pages.size} pages, pageListCached=${comic.pageListFromCache})"
                )
            } catch (_: Throwable) {
                // Prewarm is best-effort; the reader still loads normally.
            } finally {
                inFlightPagePrewarms.remove(key)
            }
        }
    }

    private fun keyOf(sourceId: Long, mangaUrl: String): String = "$sourceId|$mangaUrl"

    private fun parseGenres(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val seen = linkedSetOf<String>()
        val out = mutableListOf<String>()
        for (part in raw.split(',')) {
            val clean = part.trim()
            if (clean.isNotEmpty() && seen.add(clean.lowercase())) {
                out.add(clean)
            }
        }
        return out
    }

    fun prefetchIfNeeded(
        context: Context,
        sourceProvider: () -> Source?,
        sourceId: Long,
        manga: SManga,
        readUrls: Set<String> = emptySet(),
        readKeys: Set<String> = emptySet()
    ) {
        if (sourceId == -1L || manga.url.isBlank()) return
        val memCached = ChapterCache.getMemoryOnly(sourceId, manga.url)
        if (memCached != null && ChapterCache.isFresh(memCached)) return

        val key = keyOf(sourceId, manga.url)
        if (inFlight.containsKey(key)) return
        val future = CompletableFuture<Result<ChapterFetchResult>>()
        if (inFlight.putIfAbsent(key, future) != null) return

        val appCtx = context.applicationContext
        Log.i("TinyMangaPerf", "TouchPrefetch start: ${manga.title}")
        executor.execute {
            val res = try {
                val diskCached = ChapterCache.load(appCtx, sourceId, manga.url)
                if (diskCached != null && ChapterCache.isFresh(diskCached)) {
                    Result.success(
                        ChapterFetchResult(
                            mangaDetails = null,
                            rawCount = diskCached.rawCount,
                            chapters = diskCached.chapters,
                            discoveredReadKeys = emptySet()
                        )
                    )
                } else {
                    val src = sourceProvider() ?: ExtensionHost.getSource(sourceId, appCtx)
                    if (src == null) {
                        Result.failure(IllegalStateException("Source unavailable"))
                    } else {
                        runCatching {
                            SourceChapterFetcher.fetch(src, manga, readUrls, readKeys)
                        }.also { outcome ->
                            outcome.getOrNull()?.let { fetched ->
                                val details = fetched.mangaDetails
                                val genres = parseGenres(details?.genre ?: manga.genre)
                                ChapterCache.save(
                                    context = appCtx,
                                    sourceId = sourceId,
                                    mangaUrl = manga.url,
                                    data = CachedMangaChapters(
                                        fetchedAtMs = System.currentTimeMillis(),
                                        rawCount = fetched.rawCount,
                                        description = details?.description ?: manga.description,
                                        thumbnailUrl = details?.thumbnail_url ?: manga.thumbnail_url,
                                        chapters = fetched.chapters,
                                        genres = genres
                                    )
                                )
                            }
                        }
                    }
                }
            } finally {
                inFlight.remove(key, future)
            }
            future.complete(res)
        }
    }

    fun fetchOrJoin(
        source: Source,
        manga: SManga,
        readUrls: Set<String>,
        readKeys: Set<String>
    ): Pair<Result<ChapterFetchResult>, Boolean> {
        val existing = inFlight[keyOf(source.id, manga.url)]
        if (existing != null) {
            val joined = runCatching { existing.get() }.getOrElse { Result.failure(it) }
            return joined to true
        }
        return runCatching {
            SourceChapterFetcher.fetch(source, manga, readUrls, readKeys)
        } to false
    }

    fun cancelPending(view: View) {
        pendingByView.remove(view)?.let { view.removeCallbacks(it) }
    }

    fun attachTouchPrefetch(
        view: View,
        isEnabled: () -> Boolean = { true },
        onTrigger: () -> Unit
    ) {
        cancelPending(view)
        val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
        view.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var fired = false
            private var cancelled = false
            private var pendingRunnable: Runnable? = null

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        cancelPending(v)
                        fired = false
                        cancelled = false
                        if (isEnabled()) {
                            downX = event.x
                            downY = event.y
                            val r = Runnable {
                                pendingByView.remove(v)
                                if (!cancelled && !fired && isEnabled()) {
                                    fired = true
                                    onTrigger()
                                }
                            }
                            pendingRunnable = r
                            pendingByView[v] = r
                            v.postDelayed(r, PREFETCH_DELAY_MS)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!fired && !cancelled) {
                            if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                                cancelled = true
                                pendingRunnable?.let { v.removeCallbacks(it) }
                                pendingByView.remove(v)
                            }
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelled = true
                        pendingRunnable?.let { v.removeCallbacks(it) }
                        pendingByView.remove(v)
                    }
                    MotionEvent.ACTION_UP -> {
                        pendingRunnable?.let { v.removeCallbacks(it) }
                        pendingByView.remove(v)
                        if (!cancelled && !fired && isEnabled()) {
                            fired = true
                            onTrigger()
                        }
                    }
                }
                return false
            }
        })
    }
}
