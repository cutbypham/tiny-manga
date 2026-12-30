package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Streams chapter pages from a user-installed HttpSource extension
 * into the ComicSource interface, backed by PageListCache, ImageCache,
 * in-flight request deduplication, and zero-copy byte decoding.
 */
class OnlineComicSource(
    private val appContext: Context,
    private val source: HttpSource,
    override val title: String,
    chapterUrl: String,
    val chapterName: String,
    chapterMemoJson: String? = null
) : ComicSource {

    private val pages: List<Page>
    private val pageLocks = ConcurrentHashMap<Int, Any>()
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

    private fun resolveBytes(index: Int): ByteArray? {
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
            }
            val imageUrl = page.imageUrl?.takeIf { it.isNotBlank() } ?: return null
            ImageCache.getBytes(appContext, "pages", imageUrl)?.let { return it }
            return runCatching {
                runBlocking {
                    withTimeout(25_000L) {
                        source.getImage(page).use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.bytes()
                        }
                    }
                }
            }.getOrNull()?.also { bytes ->
                ImageCache.putBytes(appContext, "pages", imageUrl, bytes)
            }
        }
    }

    fun prefetch(index: Int) {
        if (index !in pages.indices) return
        resolveBytes(index)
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
