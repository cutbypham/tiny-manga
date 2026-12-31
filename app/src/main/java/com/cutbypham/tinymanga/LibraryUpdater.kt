package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.SManga
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class UpdateSummary(
    val checked: Int,
    val foundNew: Int,
    val missingSources: Int,
    val cancelled: Boolean = false
)

/**
 * Shared parallel 3-worker library updater used by both manual Refresh
 * and the 24-hour background JobService.
 */
object LibraryUpdater {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_AUTO_UPDATE = "auto_update_enabled"
    private const val KEY_LAST_AUTO_MS = "last_auto_update_ms"
    const val AUTO_UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private val cancelRequested = AtomicBoolean(false)
    private val updateInFlight = AtomicBoolean(false)

    fun cancelUpdate() {
        cancelRequested.set(true)
    }

    fun isCancelled(): Boolean = cancelRequested.get()

    fun isAutoUpdateEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_UPDATE, true)
    }

    fun setAutoUpdateEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_UPDATE, enabled)
            .apply()
        if (enabled) LibraryUpdateJobService.schedule(context)
        else LibraryUpdateJobService.cancel(context)
    }

    fun getLastAutoUpdateMs(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_AUTO_MS, 0L)
    }

    fun recordAutoUpdateNow(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_AUTO_MS, System.currentTimeMillis())
            .apply()
    }

    fun updateAllBlocking(
        context: Context,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): UpdateSummary {
        val entries = LibraryStore.loadAll(context.applicationContext).values.toList()
        return updateEntriesBlocking(context, entries, recordTimestamp = true, onProgress = onProgress)
    }

    fun updateEntriesBlocking(
        context: Context,
        entries: List<LibraryEntry>,
        recordTimestamp: Boolean = false,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): UpdateSummary {
        val appCtx = context.applicationContext
        if (entries.isEmpty()) {
            if (recordTimestamp) recordAutoUpdateNow(appCtx)
            return UpdateSummary(0, 0, 0)
        }
        // Single-flight guard: if an update is already running, clobbering shared cancelRequested
        // would race; return immediately.
        if (!updateInFlight.compareAndSet(false, true)) {
            return UpdateSummary(0, 0, 0, cancelled = true)
        }
        var result: UpdateSummary? = null
        try {
            ExtensionHost.listInstalled(appCtx)
            cancelRequested.set(false)
            val done = AtomicInteger(0)
            val foundNew = AtomicInteger(0)
            val missingSources = AtomicInteger(0)
            val latch = CountDownLatch(entries.size)
            val pool = Executors.newFixedThreadPool(minOf(3, entries.size))

            for (entry in entries) {
                pool.execute {
                    try {
                        if (cancelRequested.get()) return@execute
                        val src = ExtensionHost.getSource(entry.sourceId, appCtx, entry.sourceName)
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
                                ChapterCache.save(
                                    context = appCtx,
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
                                val diff = LibraryStore.applyLibraryUpdate(
                                    context = appCtx,
                                    seriesId = entry.id,
                                    chapters = res.chapters,
                                    discoveredReadKeys = res.discoveredReadKeys,
                                    thumbnailUrl = res.mangaDetails?.thumbnail_url,
                                    hiddenOverride = entry.hidden
                                )
                                if (diff > 0) foundNew.addAndGet(diff)
                            }
                        }
                    } finally {
                        val d = done.incrementAndGet()
                        onProgress?.invoke(d, entries.size)
                        latch.countDown()
                    }
                }
            }
            latch.await()
            pool.shutdownNow()
            val wasCancelled = cancelRequested.get()
            if (recordTimestamp && !wasCancelled) recordAutoUpdateNow(appCtx)
            result = UpdateSummary(done.get(), foundNew.get(), missingSources.get(), cancelled = wasCancelled)
        } finally {
            updateInFlight.set(false)
        }
        return result ?: UpdateSummary(0, 0, 0, cancelled = true)
    }
}
