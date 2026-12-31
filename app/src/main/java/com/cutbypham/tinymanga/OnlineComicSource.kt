package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streams chapter pages from a user-installed HttpSource extension
 * into the ComicSource interface, backed by PageListCache, ImageCache,
 * in-flight request deduplication, and zero-copy byte decoding.
 */
class OnlineComicSource(
    private val appContext: Context,
    private val source: HttpSource,
    override val title: String,
    private val chapterUrl: String,
    val chapterName: String,
    chapterMemoJson: String? = null
) : ComicSource {

    val chapterKey: String = chapterUrl
    private val pages: List<Page>
    private val pageLocks = ConcurrentHashMap<Int, Any>()
    private val pageListDirty = AtomicBoolean(false)
    val pageListFromCache: Boolean

    init {
        val cached = PageListCache.load(appContext, source.id, chapterUrl)
        if (cached != null && cached.isNotEmpty()) {
            pages = cached
            pageListFromCache = true
        } else {
            val chapter = SChapter.create().apply {
                url = chapterUrl
                name = chapterName
                if (!chapterMemoJson.isNullOrBlank()) {
                    memo = runCatching {
                        kotlinx.serialization.json.Json.parseToJsonElement(chapterMemoJson)
                            as? kotlinx.serialization.json.JsonObject
                    }.getOrNull()
                }
            }
            pages = runBlocking {
                withTimeout(25_000L) {
                    source.getPageList(chapter)
                }
            }
            pageListFromCache = false
            if (pages.isNotEmpty()) {
                PageListCache.save(appContext, source.id, chapterUrl, pages)
            }
        }
    }

    override val pageCount: Int
        get() = pages.size

    private fun ensureCachedFile(index: Int): File? {
        val page = pages.getOrNull(index) ?: return null
        val lock = pageLocks.computeIfAbsent(index) { Any() }
        synchronized(lock) {
            if (page.imageUrl.isNullOrBlank()) {
                page.imageUrl = runCatching {
                    runBlocking {
                        withTimeout(25_000L) {
                            source.getImageUrl(page)
                        }
                    }
                }.getOrNull()
                if (!page.imageUrl.isNullOrBlank() && pageListDirty.compareAndSet(false, true)) {
                    PageListCache.save(appContext, source.id, chapterUrl, pages)
                    pageListDirty.set(false)
                }
            }
            val imageUrl = page.imageUrl?.takeIf { it.isNotBlank() } ?: return null
            ImageCache.getFile(appContext, "pages", imageUrl)?.let { return it }
            val bytes = runCatching {
                runBlocking {
                    withTimeout(25_000L) {
                        source.getImage(page).use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.bytes()
                        }
                    }
                }
            }.getOrNull() ?: return null
            ImageCache.putBytes(appContext, "pages", imageUrl, bytes)
            return ImageCache.getFile(appContext, "pages", imageUrl)
        }
    }

    override fun getCachedPageFile(index: Int): File? = ensureCachedFile(index)

    private fun resolveBytes(index: Int): ByteArray? {
        val file = ensureCachedFile(index) ?: return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    fun prefetch(index: Int) {
        prefetchAndMeasure(index, chapterKey)
    }

    fun prefetchAndMeasure(index: Int, dimChapterKey: String) {
        val page = pages.getOrNull(index) ?: return
        val imgUrl = page.imageUrl
        if (!imgUrl.isNullOrBlank() &&
            ImageCache.hasBytes(appContext, "pages", imgUrl) &&
            ReaderMemoryCache.hasDimensions(dimChapterKey, index)
        ) {
            return
        }
        val file = ensureCachedFile(index)
        if (file != null) {
            if (!ReaderMemoryCache.hasDimensions(dimChapterKey, index)) {
                PageDecoder.readBounds(file)?.let { (w, h) ->
                    ReaderMemoryCache.putDimensions(dimChapterKey, index, w, h)
                }
            }
            return
        }
        val bytes = resolveBytes(index) ?: return
        if (!ReaderMemoryCache.hasDimensions(dimChapterKey, index)) {
            PageDecoder.readBounds(bytes)?.let { (w, h) ->
                ReaderMemoryCache.putDimensions(dimChapterKey, index, w, h)
            }
        }
    }

    override fun readPageBytes(index: Int): ByteArray? = resolveBytes(index)

    override fun openPageStream(index: Int): InputStream? {
        val bytes = resolveBytes(index) ?: return null
        return ByteArrayInputStream(bytes)
    }

    override fun close() {
        // Nothing to close for cached OkHttp streamed pages.
    }
}
