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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
    private val chapterMemoJson: String? = null
) : ComicSource {

    private data class PageListLoadResult(val pages: List<Page>, val fromCache: Boolean)

    companion object {
        private val inFlightPageLists = ConcurrentHashMap<String, CompletableFuture<PageListLoadResult>>()

        private fun loadOrFetchPageList(
            appContext: Context,
            source: HttpSource,
            chapterUrl: String,
            chapterName: String,
            chapterMemoJson: String?
        ): PageListLoadResult {
            val cached = PageListCache.load(appContext, source.id, chapterUrl)
            if (cached != null && cached.isNotEmpty()) {
                return PageListLoadResult(cached, true)
            }
            val key = "${source.id}|$chapterUrl"
            val created = CompletableFuture<PageListLoadResult>()
            val existing = inFlightPageLists.putIfAbsent(key, created)
            if (existing != null) {
                return try {
                    existing.get(56, TimeUnit.SECONDS)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
            try {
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
                val pages = runBlocking {
                    withTimeout(55_000L) {
                        source.getPageList(chapter)
                    }
                }
                if (pages.isNotEmpty()) {
                    PageListCache.save(appContext, source.id, chapterUrl, pages)
                }
                val result = PageListLoadResult(pages, false)
                created.complete(result)
                return result
            } catch (t: Throwable) {
                created.completeExceptionally(t)
                throw t
            } finally {
                inFlightPageLists.remove(key, created)
            }
        }
    }

    val chapterKey: String = chapterUrl
    @Volatile private var pages: List<Page>
    private val pageLocks = ConcurrentHashMap<Int, Any>()
    private val pageListDirty = AtomicInteger(0)
    private val savedPageListVersion = AtomicInteger(0)
    private val pageListRefreshLock = Any()
    val pageListFromCache: Boolean

    init {
        val loaded = loadOrFetchPageList(appContext, source, chapterUrl, chapterName, chapterMemoJson)
        pages = loaded.pages
        pageListFromCache = loaded.fromCache
    }

    override val pageCount: Int
        get() = pages.size

    override val hasFileCache: Boolean = true

    private fun refreshPageListOnce(): Boolean {
        if (!pageListFromCache) return false
        // Only one thread should refresh at a time; use a version counter instead of
        // a boolean so concurrent refreshes don't clobber each other's persistence.
        val myVersion = pageListDirty.incrementAndGet()
        synchronized(pageListRefreshLock) {
            // If a newer refresh already happened, skip.
            if (savedPageListVersion.get() >= myVersion) return false
            PageListCache.remove(appContext, source.id, chapterUrl)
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
            val fresh = runCatching {
                runBlocking {
                    withTimeout(55_000L) {
                        source.getPageList(chapter)
                    }
                }
            }.getOrNull() ?: return false
            if (fresh.isNotEmpty()) {
                pages = fresh
                PageListCache.save(appContext, source.id, chapterUrl, fresh)
                savedPageListVersion.set(myVersion)
                return true
            }
            return false
        }
    }

    fun prepareRetry(index: Int) {
        val page = pages.getOrNull(index)
        page?.imageUrl?.takeIf { it.isNotBlank() }?.let { url ->
            ImageCache.delete(appContext, "pages", url)
        }
        if (page != null && page.url.isNotBlank()) {
            page.imageUrl = null
        }
        refreshPageListOnce()
    }

    private fun ensureCachedFile(
        index: Int,
        forceNetwork: Boolean = false,
        allowPageListRefresh: Boolean = true
    ): File? {
        val page = pages.getOrNull(index) ?: return null
        val lock = pageLocks.computeIfAbsent(index) { Any() }
        synchronized(lock) {
            if (forceNetwork && !page.imageUrl.isNullOrBlank()) {
                ImageCache.delete(appContext, "pages", page.imageUrl!!)
                if (page.url.isNotBlank()) page.imageUrl = null
            }
            if (page.imageUrl.isNullOrBlank()) {
                page.imageUrl = runCatching {
                    runBlocking {
                        withTimeout(55_000L) {
                            source.getImageUrl(page)
                        }
                    }
                }.getOrNull()
                if (!page.imageUrl.isNullOrBlank()) {
                    pageListDirty.incrementAndGet()
                }
            }
            val imageUrl = page.imageUrl?.takeIf { it.isNotBlank() }
            if (imageUrl == null) {
                // No image URL yet; if allowed, refresh page list outside any lock and retry once.
                if (allowPageListRefresh && refreshPageListOnce()) {
                    return ensureCachedFile(index, forceNetwork = true, allowPageListRefresh = false)
                }
                return null
            }
            // Image URL resolved — now acquire the per-URL fetch lock for download.
        }
        synchronized(ImageCache.fetchLock(page.imageUrl!!)) {
            if (!forceNetwork) {
                ImageCache.getFile(appContext, "pages", page.imageUrl!!)?.let { cachedFile ->
                    if (PageDecoder.isValidImageFile(cachedFile)) return cachedFile
                    ImageCache.delete(appContext, "pages", page.imageUrl!!)
                }
            }
            var httpCode = 0
            val bytes = runCatching {
                runBlocking {
                    withTimeout(55_000L) {
                        source.getImage(page).use { resp ->
                            httpCode = resp.code
                            if (!resp.isSuccessful) null else resp.body?.bytes()
                        }
                    }
                }
            }.getOrNull()
            val validImage = bytes != null && PageDecoder.readBounds(bytes) != null
            if (!validImage) {
                if (allowPageListRefresh && (httpCode in listOf(0, 403, 404, 410) || bytes != null)) {
                    // Release fetch lock before refreshing page list (no nested locks).
                    if (refreshPageListOnce()) {
                        return ensureCachedFile(index, forceNetwork = true, allowPageListRefresh = false)
                    }
                }
                return null
            }
            ImageCache.putBytes(appContext, "pages", page.imageUrl!!, bytes!!)
            return ImageCache.getFile(appContext, "pages", page.imageUrl!!)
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
        // Don't double-fetch: if ensureCachedFile returned null, give up rather than
        // calling resolveBytes (which would call ensureCachedFile a second time).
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
