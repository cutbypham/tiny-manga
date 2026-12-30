package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Streams chapter pages from a user-installed HttpSource extension
 * into the same ComicSource interface used by local CBZ/folder reading,
 * backed by ImageCache disk caching and optional prefetching.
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

    init {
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
    }

    override val pageCount: Int
        get() = pages.size

    private fun resolveBytes(index: Int): ByteArray? {
        val page = pages.getOrNull(index) ?: return null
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

    fun prefetch(index: Int) {
        if (index !in pages.indices) return
        resolveBytes(index)
    }

    override fun openPageStream(index: Int): InputStream? {
        val bytes = resolveBytes(index) ?: return null
        return ByteArrayInputStream(bytes)
    }

    override fun close() {
        // Nothing to close for cached OkHttp streamed pages.
    }
}
