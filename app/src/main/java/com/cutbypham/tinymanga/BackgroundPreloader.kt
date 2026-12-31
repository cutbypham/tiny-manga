package com.cutbypham.tinymanga

import android.content.Context
import android.util.Log
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Silently preloads chapters for the top 6 library titles (sorted by unread asc)
 * and pre-warms PageList + first 2 pages for the top 2 Resume chapters.
 */
object BackgroundPreloader {
    private val started = AtomicBoolean(false)

    private fun waitWhileBusy() {
        var waited = 0
        while (TinyMangaApp.isReaderOrBrowseActive() && waited < 60) {
            runCatching { Thread.sleep(1000L) }
            waited++
        }
    }

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val pool = Executors.newFixedThreadPool(2, AppThreads.factory("tm-bg-preload"))
        pool.execute {
            runCatching {
                ExtensionHost.listInstalled(appCtx, forceRefresh = false)
                waitWhileBusy()
                ChapterDownloader.refreshAllDownloaded(appCtx)
                val sorted = LibraryStore.loadAll(appCtx).values.sortedWith(
                    compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                        .thenBy { it.unreadCount }
                        .thenBy { it.title.lowercase() }
                )
                val top6 = sorted.take(6)
                for (entry in top6) {
                    waitWhileBusy()
                    val existing = ChapterCache.load(appCtx, entry.sourceId, entry.mangaUrl)
                    if (existing != null && ChapterCache.isFresh(existing)) continue
                    val src = ExtensionHost.getSource(entry.sourceId, appCtx, entry.sourceName) ?: continue
                    val manga = SManga.create().apply {
                        url = entry.mangaUrl
                        title = entry.title
                    }
                    val res = runCatching {
                        SourceChapterFetcher.fetch(src, manga, entry.readChapterUrls, entry.readChapterKeys)
                    }.getOrNull() ?: continue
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
                    val allKeys = entry.readChapterKeys + res.discoveredReadKeys
                    val unread = res.chapters.count {
                        !SourceChapterFetcher.isChapterRead(it, entry.readChapterUrls, allKeys)
                    }
                    LibraryStore.syncChapterStats(appCtx, entry.id, res.chapters.size, unread, res.discoveredReadKeys, hiddenOverride = entry.hidden)
                }

                // Pre-warm PageList + first 2 pages for top 2 titles
                for (entry in sorted.take(2)) {
                    waitWhileBusy()
                    val cached = ChapterCache.load(appCtx, entry.sourceId, entry.mangaUrl) ?: continue
                    val resume = SourceChapterFetcher.pickResumeChapter(cached.chapters) {
                        SourceChapterFetcher.isChapterRead(it, entry.readChapterUrls, entry.readChapterKeys)
                    } ?: continue
                    if (ChapterDownloader.isDownloaded(appCtx, entry.title, resume.name)) continue
                    val httpSrc = ExtensionHost.getHttpSource(entry.sourceId, appCtx, entry.sourceName) as? HttpSource ?: continue
                    runCatching {
                        val comic = OnlineComicSource(
                            appContext = appCtx,
                            source = httpSrc,
                            title = entry.title,
                            chapterUrl = resume.url,
                            chapterName = resume.name,
                            chapterMemoJson = resume.memo?.toString()
                        )
                        comic.prefetch(0)
                        comic.prefetch(1)
                        comic.close()
                    }
                }
                Log.i("TinyMangaPerf", "BackgroundPreloader finished top ${top6.size} titles")
            }
            pool.shutdown()
        }
    }
}
