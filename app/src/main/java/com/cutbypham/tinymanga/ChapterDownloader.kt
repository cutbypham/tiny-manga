package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Downloads online chapter pages as CBZ archives into the unified Mihon-style
 * storage folder (`<StorageLocation>/downloads/<Manga>/<Chapter>.cbz`).
 *
 * Uses a fast in-memory index so `isDownloaded()` stays O(1) on the UI thread.
 */
object ChapterDownloader {
    private val downloadedNamesCache = ConcurrentHashMap<String, MutableSet<String>>()

    fun clearCache() {
        downloadedNamesCache.clear()
    }

    private fun mangaKey(mangaTitle: String): String = ProgressStore.normalizeId(mangaTitle)

    private fun chapterKey(chapterName: String): String = ProgressStore.normalizeId(chapterName)

    private fun safeFileName(chapterName: String): String =
        "${StorageManager.sanitizeSegment(chapterName)}.cbz"

    private fun localFile(context: Context, mangaTitle: String, chapterName: String): File {
        val dir = File(StorageManager.defaultDownloadsDir(context), StorageManager.sanitizeSegment(mangaTitle))
        return File(dir, safeFileName(chapterName))
    }

    private fun legacyFile(context: Context, mangaTitle: String, chapterName: String): File {
        val dir = File(StorageManager.legacyDownloadsDir(context), mangaKey(mangaTitle))
        return File(dir, "${chapterKey(chapterName)}.cbz")
    }

    fun refreshDownloadedSet(context: Context, mangaTitle: String) {
        val found = mutableSetOf<String>()
        val safeManga = StorageManager.sanitizeSegment(mangaTitle)
        val normManga = mangaKey(mangaTitle)

        // 1. Custom SAF folder: <StorageFolder>/downloads/<SafeManga>/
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
                            found.add(ProgressStore.normalizeId(entry.name.removeSuffix(".cbz")))
                        }
                    }
                }
            }
        }

        // 2. Default external app downloads folder
        File(StorageManager.defaultDownloadsDir(context), safeManga).listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".cbz", ignoreCase = true) && f.length() > 0L) {
                found.add(ProgressStore.normalizeId(f.name.removeSuffix(".cbz")))
            }
        }

        // 3. Legacy internal downloads folder
        File(StorageManager.legacyDownloadsDir(context), normManga).listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".cbz", ignoreCase = true) && f.length() > 0L) {
                found.add(ProgressStore.normalizeId(f.name.removeSuffix(".cbz")))
            }
        }

        downloadedNamesCache[normManga] = found
    }

    fun isDownloaded(context: Context, mangaTitle: String, chapterName: String): Boolean {
        val normCh = chapterKey(chapterName)
        val cached = downloadedNamesCache[mangaKey(mangaTitle)]
        if (cached != null && normCh in cached) return true
        val local = localFile(context, mangaTitle, chapterName)
        if (local.exists() && local.length() > 0L) return true
        val legacy = legacyFile(context, mangaTitle, chapterName)
        return legacy.exists() && legacy.length() > 0L
    }

    fun getChapterUri(context: Context, mangaTitle: String, chapterName: String): Uri? {
        val treeUri = StorageManager.getStorageTreeUri(context)
        if (treeUri != null) {
            val safeManga = StorageManager.sanitizeSegment(mangaTitle)
            val fileName = safeFileName(chapterName)
            val docId = runCatching {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                    ?: return@runCatching null
                val mangaDocId = StorageManager.findSubdir(context, treeUri, dlDocId, safeManga)
                    ?: return@runCatching null
                StorageManager.findChildDocId(context, treeUri, mangaDocId, fileName)
            }.getOrNull()
            if (docId != null) {
                return DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            }
        }
        val local = localFile(context, mangaTitle, chapterName)
        if (local.exists() && local.length() > 0L) return Uri.fromFile(local)
        val legacy = legacyFile(context, mangaTitle, chapterName)
        if (legacy.exists() && legacy.length() > 0L) return Uri.fromFile(legacy)
        return null
    }

    fun download(
        context: Context,
        source: HttpSource,
        mangaTitle: String,
        chapter: SChapter,
        onProgress: (done: Int, total: Int) -> Unit
    ): Result<Uri> = runCatching {
        val pages = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(30_000L) {
                source.getPageList(chapter)
            }
        }
        if (pages.isEmpty()) error("No pages returned")

        val tmpDir = File(context.cacheDir, "dl_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "${System.currentTimeMillis()}_${chapterKey(chapter.name)}.cbz.tmp")

        try {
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

            val normManga = mangaKey(mangaTitle)
            val normCh = chapterKey(chapter.name)
            val safeManga = StorageManager.sanitizeSegment(mangaTitle)
            val fileName = safeFileName(chapter.name)

            val treeUri = StorageManager.getStorageTreeUri(context)
            if (treeUri != null) {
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
                downloadedNamesCache.getOrPut(normManga) { mutableSetOf() }.add(normCh)
                return@runCatching docUri
            }

            val target = localFile(context, mangaTitle, chapter.name)
            target.parentFile?.mkdirs()
            if (target.exists()) target.delete()
            if (!tmpFile.renameTo(target)) {
                tmpFile.copyTo(target, overwrite = true)
            }
            downloadedNamesCache.getOrPut(normManga) { mutableSetOf() }.add(normCh)
            Uri.fromFile(target)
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
                    ) || deleted
                }
            }
        }
        val local = localFile(context, mangaTitle, chapterName)
        if (local.exists()) deleted = local.delete() || deleted
        val legacy = legacyFile(context, mangaTitle, chapterName)
        if (legacy.exists()) deleted = legacy.delete() || deleted
        downloadedNamesCache[mangaKey(mangaTitle)]?.remove(chapterKey(chapterName))
        return deleted
    }
}
