package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Downloads online chapter pages as STORED (uncompressed) CBZ archives into the
 * user-selected custom storage folder (`<StorageLocation>/downloads/<Manga>/<Chapter>.cbz`).
 *
 * Uses a fast in-memory URI index so both `isDownloaded()` and chapter opening
 * hit zero SAF IPC calls on the UI thread.
 */
object ChapterDownloader {
    private val downloadedUriCache = ConcurrentHashMap<String, ConcurrentHashMap<String, Uri>>()

    fun clearCache() {
        downloadedUriCache.clear()
    }

    private fun mangaKey(mangaTitle: String): String = ProgressStore.normalizeId(mangaTitle)

    private fun chapterKey(chapterName: String): String = ProgressStore.normalizeId(chapterName)

    private fun safeFileName(chapterName: String): String =
        "${StorageManager.sanitizeSegment(chapterName)}.cbz"

    fun getCachedChapterUri(mangaTitle: String, chapterName: String): Uri? =
        downloadedUriCache[mangaKey(mangaTitle)]?.get(chapterKey(chapterName))

    fun refreshAllDownloaded(context: Context) {
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching
            StorageManager.listChildren(context, treeUri, dlDocId).forEach { dir ->
                if (dir.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val map = ConcurrentHashMap<String, Uri>()
                    StorageManager.listChildren(context, treeUri, dir.docId).forEach { file ->
                        if (file.name.endsWith(".cbz", ignoreCase = true) && file.size > 0L) {
                            val chKey = ProgressStore.normalizeId(file.name.removeSuffix(".cbz"))
                            map[chKey] = DocumentsContract.buildDocumentUriUsingTree(treeUri, file.docId)
                        }
                    }
                    downloadedUriCache[ProgressStore.normalizeId(dir.name)] = map
                }
            }
        }
    }

    fun refreshDownloadedSet(context: Context, mangaTitle: String): Boolean {
        val map = ConcurrentHashMap<String, Uri>()
        val safeManga = StorageManager.sanitizeSegment(mangaTitle)
        val normManga = mangaKey(mangaTitle)
        val prevKeys = downloadedUriCache[normManga]?.keys?.toSet()

        val treeUri = StorageManager.getStorageTreeUri(context)
        if (treeUri != null) {
            runCatching {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                val mangaDocId = if (dlDocId != null) {
                    StorageManager.findSubdir(context, treeUri, dlDocId, safeManga)
                } else null
                if (mangaDocId != null) {
                    StorageManager.listChildren(context, treeUri, mangaDocId).forEach { entry ->
                        if (entry.name.endsWith(".cbz", ignoreCase = true) && entry.size > 0L) {
                            val chKey = ProgressStore.normalizeId(entry.name.removeSuffix(".cbz"))
                            map[chKey] = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId)
                        }
                    }
                }
            }
        }

        val changed = if (prevKeys == null) map.isNotEmpty() else prevKeys != map.keys
        downloadedUriCache[normManga] = map
        return changed
    }

    fun isDownloaded(context: Context, mangaTitle: String, chapterName: String): Boolean =
        getCachedChapterUri(mangaTitle, chapterName) != null

    fun getChapterUri(context: Context, mangaTitle: String, chapterName: String): Uri? {
        getCachedChapterUri(mangaTitle, chapterName)?.let { return it }
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return null
        val safeManga = StorageManager.sanitizeSegment(mangaTitle)
        val fileName = safeFileName(chapterName)
        val docId = runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching null
            val mangaDocId = StorageManager.findSubdir(context, treeUri, dlDocId, safeManga)
                ?: return@runCatching null
            StorageManager.findChildDocId(context, treeUri, mangaDocId, fileName)
        }.getOrNull() ?: return null
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        downloadedUriCache.getOrPut(mangaKey(mangaTitle)) { ConcurrentHashMap() }[chapterKey(chapterName)] = uri
        return uri
    }

    fun download(
        context: Context,
        source: HttpSource,
        mangaTitle: String,
        chapter: SChapter,
        onProgress: (done: Int, total: Int) -> Unit
    ): Result<Uri> = runCatching {
        val treeUri = StorageManager.getStorageTreeUri(context)
            ?: error("Set Storage Location in More first")

        val pages = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(30_000L) {
                source.getPageList(chapter)
            }
        }
        if (pages.isEmpty()) error("No pages returned")

        val tmpDir = File(context.cacheDir, "dl_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "${System.currentTimeMillis()}_${chapterKey(chapter.name)}.cbz.tmp")

        try {
            val crc = CRC32()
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
                    crc.reset()
                    crc.update(bytes)
                    val entry = ZipEntry("%04d.%s".format(idx + 1, ext)).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = bytes.size.toLong()
                        this.crc = crc.value
                    }
                    zip.putNextEntry(entry)
                    zip.write(bytes)
                    zip.closeEntry()
                    onProgress(idx + 1, pages.size)
                }
            }

            val normManga = mangaKey(mangaTitle)
            val normCh = chapterKey(chapter.name)
            val safeManga = StorageManager.sanitizeSegment(mangaTitle)
            val fileName = safeFileName(chapter.name)

            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findOrCreateSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: error("Cannot create downloads/ folder")
            val mangaDocId = StorageManager.findOrCreateSubdir(context, treeUri, dlDocId, safeManga)
                ?: error("Cannot create folder for $mangaTitle")
            val docUri = StorageManager.createOrReplaceFile(
                context = context,
                treeUri = treeUri,
                parentDocId = mangaDocId,
                fileName = fileName,
                mimeType = "application/vnd.comicbook+zip"
            ) { out ->
                tmpFile.inputStream().use { input -> input.copyTo(out, bufferSize = 64 * 1024) }
            } ?: error("Cannot save $fileName")
            downloadedUriCache.getOrPut(normManga) { ConcurrentHashMap() }[normCh] = docUri
            docUri
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    fun delete(context: Context, mangaTitle: String, chapterName: String): Boolean {
        var deleted = false
        val treeUri = StorageManager.getStorageTreeUri(context)
        if (treeUri != null) {
            val safeManga = StorageManager.sanitizeSegment(mangaTitle)
            val fileName = safeFileName(chapterName)
            runCatching {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                val mangaDocId = if (dlDocId != null) {
                    StorageManager.findSubdir(context, treeUri, dlDocId, safeManga)
                } else null
                val docId = if (mangaDocId != null) {
                    StorageManager.findChildDocId(context, treeUri, mangaDocId, fileName)
                } else null
                if (docId != null) {
                    deleted = DocumentsContract.deleteDocument(
                        context.contentResolver,
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    )
                }
            }
        }
        downloadedUriCache[mangaKey(mangaTitle)]?.remove(chapterKey(chapterName))
        return deleted
    }
}
