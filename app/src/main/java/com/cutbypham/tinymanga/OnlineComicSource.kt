package com.cutbypham.tinymanga

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.InputStream

/**
 * Streams chapter pages from a user-installed HttpSource extension
 * into the same ComicSource interface used by local CBZ/folder reading.
 */
class OnlineComicSource(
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
        pages = kotlinx.coroutines.runBlocking { source.getPageList(chapter) }
    }

    override val pageCount: Int
        get() = pages.size

    override fun openPageStream(index: Int): InputStream? {
        val page = pages.getOrNull(index) ?: return null
        if (page.imageUrl.isNullOrBlank()) {
            page.imageUrl = runCatching {
                kotlinx.coroutines.runBlocking { source.getImageUrl(page) }
            }.getOrNull()
        }
        if (page.imageUrl.isNullOrBlank()) return null
        return runCatching {
            kotlinx.coroutines.runBlocking { source.getImage(page) }.body?.byteStream()
        }.getOrNull()
    }

    override fun close() {
        // Nothing to close for OkHttp streamed pages.
    }
}
