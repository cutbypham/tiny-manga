package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Downloads online chapter pages into a local CBZ inside app storage
 * so saved chapters open instantly offline in the exact same reader.
 */
object ChapterDownloader {
    fun downloadsRoot(context: Context): File = File(context.filesDir, "downloads").apply { mkdirs() }

    fun chapterFile(context: Context, mangaTitle: String, chapterName: String): File {
        val safeManga = ProgressStore.normalizeId(mangaTitle)
        val safeCh = ProgressStore.normalizeId(chapterName)
        val dir = File(downloadsRoot(context), safeManga).apply { mkdirs() }
        return File(dir, "$safeCh.cbz")
    }

    fun isDownloaded(context: Context, mangaTitle: String, chapterName: String): Boolean {
        val f = chapterFile(context, mangaTitle, chapterName)
        return f.exists() && f.length() > 0L
    }

    fun download(
        context: Context,
        source: HttpSource,
        mangaTitle: String,
        chapter: SChapter,
        onProgress: (done: Int, total: Int) -> Unit
    ): Result<File> = runCatching {
        val pages = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(30_000L) {
                source.getPageList(chapter)
            }
        }
        if (pages.isEmpty()) error("No pages returned")

        val outFile = chapterFile(context, mangaTitle, chapter.name)
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")

        ZipOutputStream(tmpFile.outputStream().buffered()).use { zip ->
            pages.forEachIndexed { idx, page ->
                val bytes = kotlinx.coroutines.runBlocking {
                    kotlinx.coroutines.withTimeout(30_000L) {
                        if (page.imageUrl.isNullOrBlank()) {
                            page.imageUrl = source.getImageUrl(page)
                        }
                        source.getImage(page).use { resp ->
                            resp.body?.bytes() ?: error("Empty image body at page ${idx + 1}")
                        }
                    }
                }
                val ext = page.imageUrl?.substringBefore('?')?.substringAfterLast('.', "jpg")
                    ?.lowercase()?.takeIf { it in setOf("jpg", "jpeg", "png", "webp") } ?: "jpg"
                zip.putNextEntry(ZipEntry("%04d.%s".format(idx + 1, ext)))
                zip.write(bytes)
                zip.closeEntry()
                onProgress(idx + 1, pages.size)
            }
        }
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        outFile
    }
}
