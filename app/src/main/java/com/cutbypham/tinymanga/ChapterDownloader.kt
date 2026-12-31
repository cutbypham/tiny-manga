package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.widget.Toast
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DownloadStatus(
    val mangaKey: String,
    val chapterName: String,
    val donePages: Int,
    val totalPages: Int,
    val remaining: Int,
    val completedChapter: Boolean = false,
    val batchFinished: Boolean = false,
    val deletedChapter: Boolean = false,
    val error: String? = null
)

data class DownloadStats(
    val chapterCount: Int,
    val totalBytes: Long,
    val hasStorageFolder: Boolean
)

data class DownloadCleanupResult(
    val deletedChapters: Int,
    val freedBytes: Long
)

/**
 * Downloads online chapter pages as STORED (uncompressed) CBZ archives into the
 * user-selected custom storage folder (`<StorageLocation>/downloads/<Manga>/<Chapter>.cbz`).
 *
 * Uses a process-wide background queue so downloads keep running after leaving
 * MangaDetailActivity or switching back to Main, plus a fast in-memory URI index.
 */
object ChapterDownloader {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_AUTO_DELETE_AFTER_READ = "auto_delete_downloaded_after_read"

    private val downloadedUriCache = ConcurrentHashMap<String, ConcurrentHashMap<String, Uri>>()
    private val downloadExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-dl-queue"))
    private val cleanupExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-dl-cleanup"))
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(DownloadStatus) -> Unit>()
    private val queuedKeys = ConcurrentHashMap.newKeySet<String>()
    private val pendingByManga = ConcurrentHashMap<String, AtomicInteger>()
    private val okByManga = ConcurrentHashMap<String, AtomicInteger>()
    private val totalByManga = ConcurrentHashMap<String, AtomicInteger>()
    private val activeStatus = ConcurrentHashMap<String, DownloadStatus>()
    private val cancelledMangas = ConcurrentHashMap.newKeySet<String>()

    fun isAutoDeleteAfterRead(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_DELETE_AFTER_READ, false)

    fun setAutoDeleteAfterRead(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_DELETE_AFTER_READ, enabled)
            .apply()
    }

    fun cancelAll() {
        for ((mKey, counter) in pendingByManga) {
            if (counter.get() > 0) cancelledMangas.add(mKey)
        }
        activeStatus.clear()
    }

    fun addListener(listener: (DownloadStatus) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: (DownloadStatus) -> Unit) {
        listeners.remove(listener)
    }

    fun isDownloading(mangaTitle: String): Boolean =
        (pendingByManga[mangaKey(mangaTitle)]?.get() ?: 0) > 0

    fun activeStatusFor(mangaTitle: String): DownloadStatus? =
        activeStatus[mangaKey(mangaTitle)]

    fun cancelForManga(mangaTitle: String) {
        val mKey = mangaKey(mangaTitle)
        cancelledMangas.add(mKey)
        activeStatus.remove(mKey)
    }

    private fun emit(status: DownloadStatus) {
        mainHandler.post {
            for (l in listeners) l(status)
        }
    }

    fun enqueue(
        context: Context,
        source: HttpSource,
        mangaTitle: String,
        chapters: List<SChapter>
    ): Int {
        val appCtx = context.applicationContext
        val mKey = mangaKey(mangaTitle)
        cancelledMangas.remove(mKey)
        val pendingCounter = pendingByManga.getOrPut(mKey) { AtomicInteger(0) }
        val okCounter = okByManga.getOrPut(mKey) { AtomicInteger(0) }
        val totalCounter = totalByManga.getOrPut(mKey) { AtomicInteger(0) }

        var added = 0
        for (ch in chapters) {
            val cKey = chapterKey(ch.name)
            val qKey = "$mKey|$cKey"
            if (isDownloaded(appCtx, mangaTitle, ch.name) || !queuedKeys.add(qKey)) continue
            added++
            pendingCounter.incrementAndGet()
            totalCounter.incrementAndGet()
            downloadExecutor.execute {
                try {
                    if (mKey in cancelledMangas) return@execute
                    val res = download(
                        context = appCtx,
                        source = source,
                        mangaTitle = mangaTitle,
                        chapter = ch,
                        isCancelled = { mKey in cancelledMangas },
                        onProgress = { done, pages ->
                            val st = DownloadStatus(
                                mangaKey = mKey,
                                chapterName = ch.name,
                                donePages = done,
                                totalPages = pages,
                                remaining = pendingCounter.get()
                            )
                            activeStatus[mKey] = st
                            emit(st)
                        }
                    )
                    if (res.isSuccess) {
                        okCounter.incrementAndGet()
                        emit(
                            DownloadStatus(
                                mangaKey = mKey,
                                chapterName = ch.name,
                                donePages = 0,
                                totalPages = 0,
                                remaining = (pendingCounter.get() - 1).coerceAtLeast(0),
                                completedChapter = true
                            )
                        )
                    } else if (mKey !in cancelledMangas) {
                        emit(
                            DownloadStatus(
                                mangaKey = mKey,
                                chapterName = ch.name,
                                donePages = 0,
                                totalPages = 0,
                                remaining = (pendingCounter.get() - 1).coerceAtLeast(0),
                                error = res.exceptionOrNull()?.message ?: "Download failed"
                            )
                        )
                    }
                } finally {
                    queuedKeys.remove(qKey)
                    val left = pendingCounter.decrementAndGet().coerceAtLeast(0)
                    if (left == 0) {
                        val wasCancelled = cancelledMangas.remove(mKey)
                        val ok = okCounter.getAndSet(0)
                        val tot = totalCounter.getAndSet(0)
                        activeStatus.remove(mKey)
                        emit(
                            DownloadStatus(
                                mangaKey = mKey,
                                chapterName = ch.name,
                                donePages = 0,
                                totalPages = 0,
                                remaining = 0,
                                batchFinished = true
                            )
                        )
                        mainHandler.post {
                            val msg = if (wasCancelled) "Downloads cancelled" else "Downloaded $ok/$tot chapter(s)"
                            Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        return added
    }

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
                            val dot = entry.name.lastIndexOf('.')
                            val base = if (dot >= 0) entry.name.substring(0, dot) else entry.name
                            val chKey = ProgressStore.normalizeId(base)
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

    fun listDownloadedChapters(context: Context, mangaTitle: String): List<SChapter> {
        val normManga = mangaKey(mangaTitle)
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return emptyList()
        val safeManga = StorageManager.sanitizeSegment(mangaTitle)
        val names = mutableListOf<String>()
        val map = ConcurrentHashMap<String, Uri>()
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching
            val mangaDocId = StorageManager.findSubdir(context, treeUri, dlDocId, safeManga)
                ?: return@runCatching
            StorageManager.listChildren(context, treeUri, mangaDocId).forEach { entry ->
                if (entry.name.endsWith(".cbz", ignoreCase = true) && entry.size > 0L) {
                    val dot = entry.name.lastIndexOf('.')
                    val base = if (dot >= 0) entry.name.substring(0, dot) else entry.name
                    names.add(base)
                    map[ProgressStore.normalizeId(base)] = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId)
                }
            }
        }
        downloadedUriCache[normManga] = map
        return names
            .sortedWith(NaturalSort.reversed())
            .map { base ->
                SChapter.create().apply {
                    url = "offline://${ProgressStore.normalizeId(base)}"
                    name = base
                    scanlator = "Offline"
                }
            }
    }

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
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit,
        onFirstPageReady: (() -> Unit)? = null
    ): Result<Uri> = runCatching {
        val treeUri = StorageManager.getStorageTreeUri(context)
            ?: error("Set Storage Location in More first")

        val pages = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(55_000L) {
                source.getPageList(chapter)
            }
        }
        if (pages.isEmpty()) error("No pages returned")

        val tmpDir = File(context.cacheDir, "dl_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "${System.currentTimeMillis()}_${chapterKey(chapter.name)}.cbz.tmp")

        try {
            val crc = CRC32()
            val pageResults = arrayOfNulls<ByteArray>(pages.size)
            val extResults = arrayOfNulls<String>(pages.size)
            val firstPageLatch = CountDownLatch(1)
            var firstPageError: Throwable? = null

            // ---- PHASE 1: Download page 1 FIRST (priority) ----
            val page0 = pages[0]
            val firstBytes = kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(55_000L) {
                    if (page0.imageUrl.isNullOrBlank()) {
                        page0.imageUrl = source.getImageUrl(page0)
                    }
                    source.getImage(page0).use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code} at page 1")
                        val bytes = resp.body?.bytes() ?: error("Empty image body at page 1")
                        if (PageDecoder.readBounds(bytes) == null) {
                            error("Invalid image response at page 1")
                        }
                        bytes
                    }
                }
            }
            val firstExt = page0.imageUrl?.substringBefore('?')?.substringAfterLast('.', "jpg")
                ?.lowercase()?.takeIf { it in setOf("jpg", "jpeg", "png", "webp", "avif") } ?: "jpg"
            pageResults[0] = firstBytes
            extResults[0] = firstExt
            firstPageLatch.countDown()

            // Signal that page 1 is ready (caller can open reader now if desired)
            try {
                onFirstPageReady?.invoke()
            } catch (_: Exception) {
                // UI callback failure shouldn't abort download
            }

            // ---- PHASE 2: Download remaining pages in parallel ----
            val remainingIndices = (1 until pages.size)
            val semaphore = Semaphore(3)
            val downloadExecutor = Executors.newFixedThreadPool(minOf(3, remainingIndices.count()), AppThreads.factory("tm-dl-page"))
            val downloadLatch = CountDownLatch(remainingIndices.count())
            var downloadError: Throwable? = null

            for (idx in remainingIndices) {
                val page = pages[idx]
                downloadExecutor.execute {
                    try {
                        semaphore.acquire()
                        if (isCancelled()) { downloadLatch.countDown(); return@execute }
                        val bytes = kotlinx.coroutines.runBlocking {
                            kotlinx.coroutines.withTimeout(55_000L) {
                                if (page.imageUrl.isNullOrBlank()) {
                                    page.imageUrl = source.getImageUrl(page)
                                }
                                source.getImage(page).use { resp ->
                                    if (!resp.isSuccessful) error("HTTP ${resp.code} at page ${idx + 1}")
                                    val bytes = resp.body?.bytes() ?: error("Empty image body at page ${idx + 1}")
                                    if (PageDecoder.readBounds(bytes) == null) {
                                        error("Invalid image response at page ${idx + 1}")
                                    }
                                    bytes
                                }
                            }
                        }
                        val ext = page.imageUrl?.substringBefore('?')?.substringAfterLast('.', "jpg")
                            ?.lowercase()?.takeIf { it in setOf("jpg", "jpeg", "png", "webp", "avif") } ?: "jpg"
                        pageResults[idx] = bytes
                        extResults[idx] = ext
                    } catch (t: Throwable) {
                        downloadError = t
                    } finally {
                        semaphore.release()
                        downloadLatch.countDown()
                    }
                }
            }
            downloadLatch.await()
            downloadExecutor.shutdownNow()

            if (firstPageError != null) throw firstPageError
            if (downloadError != null) throw downloadError
            if (isCancelled()) error("Cancelled")

            ZipOutputStream(tmpFile.outputStream().buffered()).use { zip ->
                // Page 1 first
                val bytes0 = pageResults[0] ?: error("Missing page data at 1")
                val ext0 = extResults[0]
                crc.reset()
                crc.update(bytes0)
                val entry0 = ZipEntry("0001.$ext0").apply {
                    method = ZipEntry.STORED
                    size = bytes0.size.toLong()
                    compressedSize = bytes0.size.toLong()
                    this.crc = crc.value
                }
                zip.putNextEntry(entry0)
                zip.write(bytes0)
                zip.closeEntry()
                onProgress(1, pages.size)

                // Remaining pages in order
                for (idx in 1 until pages.size) {
                    val bytes = pageResults[idx] ?: error("Missing page data at ${idx + 1}")
                    val ext = extResults[idx]
                    crc.reset()
                    crc.update(bytes)
                    val entry = ZipEntry("%04d.$ext".format(idx + 1)).apply {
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

    /**
     * Download a chapter to a SAF folder as individual page images, page 1 first.
     * Returns the folder treeUri so the reader can open immediately while pages 2+
     * continue downloading in the background.
     */
    fun downloadToFolder(
        context: Context,
        source: HttpSource,
        mangaTitle: String,
        chapter: SChapter,
        folderDocId: String,
        treeUri: Uri,
        isCancelled: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit,
        onPageReady: (pageIndex: Int) -> Unit
    ): Result<Uri> = runCatching {
        val pages = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(55_000L) {
                source.getPageList(chapter)
            }
        }
        if (pages.isEmpty()) error("No pages returned")

        val pageResults = arrayOfNulls<ByteArray>(pages.size)
        val extResults = arrayOfNulls<String>(pages.size)

        // ---- PHASE 1: Page 1 FIRST ----
        val page0 = pages[0]
        val firstBytes = kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(55_000L) {
                if (page0.imageUrl.isNullOrBlank()) {
                    page0.imageUrl = source.getImageUrl(page0)
                }
                source.getImage(page0).use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code} at page 1")
                    val bytes = resp.body?.bytes() ?: error("Empty image body at page 1")
                    if (PageDecoder.readBounds(bytes) == null) {
                        error("Invalid image response at page 1")
                    }
                    bytes
                }
            }
        }
        val firstExt = page0.imageUrl?.substringBefore('?')?.substringAfterLast('.', "jpg")
            ?.lowercase()?.takeIf { it in setOf("jpg", "jpeg", "png", "webp", "avif") } ?: "jpg"
        pageResults[0] = firstBytes
        extResults[0] = firstExt

        // Save page 1 to folder IMMEDIATELY so reader can open it
        val page1FileName = "0001.$firstExt"
        StorageManager.saveImageToFolder(context, treeUri, folderDocId, page1FileName, firstBytes)
            ?: error("Cannot save page 1 to folder")
        onPageReady(0)
        onProgress(1, pages.size)

        // ---- PHASE 2: Remaining pages in parallel ----
        val remainingIndices = (1 until pages.size)
        if (remainingIndices.isEmpty()) return@runCatching treeUri

        val semaphore = Semaphore(3)
        val downloadExecutor = Executors.newFixedThreadPool(
            minOf(3, remainingIndices.count()),
            AppThreads.factory("tm-dl-page-folder")
        )
        val downloadLatch = CountDownLatch(remainingIndices.count())
        var downloadError: Throwable? = null

        for (idx in remainingIndices) {
            val page = pages[idx]
            downloadExecutor.execute {
                try {
                    semaphore.acquire()
                    if (isCancelled()) { downloadLatch.countDown(); return@execute }
                    val bytes = kotlinx.coroutines.runBlocking {
                        kotlinx.coroutines.withTimeout(55_000L) {
                            if (page.imageUrl.isNullOrBlank()) {
                                page.imageUrl = source.getImageUrl(page)
                            }
                            source.getImage(page).use { resp ->
                                if (!resp.isSuccessful) error("HTTP ${resp.code} at page ${idx + 1}")
                                val bytes = resp.body?.bytes() ?: error("Empty image body at page ${idx + 1}")
                                if (PageDecoder.readBounds(bytes) == null) {
                                    error("Invalid image response at page ${idx + 1}")
                                }
                                bytes
                            }
                        }
                    }
                    val ext = page.imageUrl?.substringBefore('?')?.substringAfterLast('.', "jpg")
                        ?.lowercase()?.takeIf { it in setOf("jpg", "jpeg", "png", "webp", "avif") } ?: "jpg"
                    pageResults[idx] = bytes
                    extResults[idx] = ext

                    // Save each page to folder as it completes
                    val pageFileName = "%04d.$ext".format(idx + 1)
                    StorageManager.saveImageToFolder(context, treeUri, folderDocId, pageFileName, bytes)
                        ?: error("Cannot save page ${idx + 1} to folder")
                    onPageReady(idx)
                    onProgress(idx + 1, pages.size)
                } catch (t: Throwable) {
                    downloadError = t
                } finally {
                    semaphore.release()
                    downloadLatch.countDown()
                }
            }
        }
        downloadLatch.await()
        downloadExecutor.shutdownNow()

        if (downloadError != null) throw downloadError
        if (isCancelled()) error("Cancelled")

        return@runCatching treeUri
    }

    fun delete(context: Context, mangaTitle: String, chapterName: String): Boolean {
        var deleted = false
        val mKey = mangaKey(mangaTitle)
        val cKey = chapterKey(chapterName)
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
                if (deleted && mangaDocId != null && !isDownloading(mangaTitle)) {
                    if (StorageManager.listChildren(context, treeUri, mangaDocId).isEmpty()) {
                        runCatching {
                            DocumentsContract.deleteDocument(
                                context.contentResolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, mangaDocId)
                            )
                        }
                    }
                }
            }
        }
        downloadedUriCache[mKey]?.let { map ->
            map.remove(cKey)
            if (map.isEmpty()) downloadedUriCache.remove(mKey)
        }
        if (deleted) {
            emit(
                DownloadStatus(
                    mangaKey = mKey,
                    chapterName = chapterName,
                    donePages = 0,
                    totalPages = 0,
                    remaining = pendingByManga[mKey]?.get() ?: 0,
                    deletedChapter = true
                )
            )
        }
        return deleted
    }

    fun deleteAsync(context: Context, mangaTitle: String, chapterName: String, knownOffline: Boolean = false) {
        val appCtx = context.applicationContext
        cleanupExecutor.execute {
            val mKey = mangaKey(mangaTitle)
            val cKey = chapterKey(chapterName)
            if (!knownOffline && downloadedUriCache.containsKey(mKey) && downloadedUriCache[mKey]?.containsKey(cKey) != true) {
                return@execute
            }
            delete(appCtx, mangaTitle, chapterName)
        }
    }

    fun getDownloadsStats(context: Context): DownloadStats {
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return DownloadStats(0, 0L, false)
        var count = 0
        var totalBytes = 0L
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching
            StorageManager.listChildren(context, treeUri, dlDocId).forEach { entry ->
                if (entry.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    StorageManager.listChildren(context, treeUri, entry.docId).forEach { child ->
                        if (child.name.endsWith(".cbz", ignoreCase = true) && child.size > 0L) {
                            count++
                            totalBytes += child.size
                        }
                    }
                } else if (entry.name.endsWith(".cbz", ignoreCase = true) && entry.size > 0L) {
                    count++
                    totalBytes += entry.size
                }
            }
        }
        return DownloadStats(count, totalBytes, true)
    }

    fun clearReadAndOrphanedDownloads(context: Context): DownloadCleanupResult {
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return DownloadCleanupResult(0, 0L)
        val allEntries = LibraryStore.loadAllRaw(context).values.toList()
        var deletedCount = 0
        var freedBytes = 0L
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching
            StorageManager.listChildren(context, treeUri, dlDocId).forEach { dir ->
                if (dir.name == ".nomedia") return@forEach
                if (dir.mime != DocumentsContract.Document.MIME_TYPE_DIR) return@forEach
                val dirNorm = ProgressStore.normalizeId(dir.name)
                val matching = allEntries.filter { entry ->
                    StorageManager.sanitizeSegment(entry.title).equals(dir.name, ignoreCase = true) ||
                        ProgressStore.normalizeId(entry.title) == dirNorm
                }
                if (isDownloading(dir.name) || matching.any { isDownloading(it.title) }) return@forEach

                val children = StorageManager.listChildren(context, treeUri, dir.docId)
                val cachedByEntry = if (matching.isNotEmpty()) {
                    matching.map { entry ->
                        entry to (ChapterCache.load(context, entry.sourceId, entry.mangaUrl)?.chapters.orEmpty())
                    }
                } else {
                    emptyList()
                }
                var remainingFiles = 0
                for (child in children) {
                    if (child.mime == DocumentsContract.Document.MIME_TYPE_DIR ||
                        !child.name.endsWith(".cbz", ignoreCase = true)
                    ) {
                        remainingFiles++
                        continue
                    }
                    val baseName = child.name.substring(0, child.name.length - 4)
                    val baseNorm = ProgressStore.normalizeId(baseName)
                    val shouldDelete = if (matching.isEmpty()) {
                        true
                    } else {
                        val synth = SChapter.create().apply {
                            url = ""
                            name = baseName
                            chapter_number = -1f
                        }
                        cachedByEntry.any { (entry, cachedChapters) ->
                            SourceChapterFetcher.isChapterRead(synth, entry.readChapterUrls, entry.readChapterKeys) ||
                                cachedChapters.any { ch ->
                                    (StorageManager.sanitizeSegment(ch.name).equals(baseName, ignoreCase = true) ||
                                        ProgressStore.normalizeId(ch.name) == baseNorm) &&
                                        SourceChapterFetcher.isChapterRead(ch, entry.readChapterUrls, entry.readChapterKeys)
                                }
                        }
                    }
                    if (shouldDelete) {
                        val ok = runCatching {
                            DocumentsContract.deleteDocument(
                                context.contentResolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                            )
                        }.getOrDefault(false)
                        if (ok) {
                            deletedCount++
                            freedBytes += child.size.coerceAtLeast(0L)
                            downloadedUriCache[dirNorm]?.remove(baseNorm)
                            matching.forEach { downloadedUriCache[mangaKey(it.title)]?.remove(baseNorm) }
                        } else {
                            remainingFiles++
                        }
                    } else {
                        remainingFiles++
                    }
                }
                if (remainingFiles == 0) {
                    runCatching {
                        DocumentsContract.deleteDocument(
                            context.contentResolver,
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, dir.docId)
                        )
                    }
                    downloadedUriCache.remove(dirNorm)
                    matching.forEach { entry ->
                        val mk = mangaKey(entry.title)
                        if (downloadedUriCache[mk]?.isEmpty() == true) downloadedUriCache.remove(mk)
                    }
                }
            }
        }
        return DownloadCleanupResult(deletedCount, freedBytes)
    }

    fun clearAllDownloads(context: Context): DownloadCleanupResult {
        cancelAll()
        val treeUri = StorageManager.getStorageTreeUri(context) ?: return DownloadCleanupResult(0, 0L)
        var deletedCount = 0
        var freedBytes = 0L
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val dlDocId = StorageManager.findSubdir(context, treeUri, rootDocId, StorageManager.DIR_DOWNLOADS)
                ?: return@runCatching
            StorageManager.listChildren(context, treeUri, dlDocId).forEach { entry ->
                if (entry.name == ".nomedia") return@forEach
                if (entry.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    var keptNomedia = false
                    StorageManager.listChildren(context, treeUri, entry.docId).forEach { child ->
                        if (child.name == ".nomedia") {
                            keptNomedia = true
                            return@forEach
                        }
                        val ok = runCatching {
                            DocumentsContract.deleteDocument(
                                context.contentResolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, child.docId)
                            )
                        }.getOrDefault(false)
                        if (ok && child.name.endsWith(".cbz", ignoreCase = true)) {
                            deletedCount++
                            freedBytes += child.size.coerceAtLeast(0L)
                        }
                    }
                    if (!keptNomedia) {
                        runCatching {
                            DocumentsContract.deleteDocument(
                                context.contentResolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId)
                            )
                        }
                    }
                } else if (entry.name.endsWith(".cbz", ignoreCase = true)) {
                    val ok = runCatching {
                        DocumentsContract.deleteDocument(
                            context.contentResolver,
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId)
                        )
                    }.getOrDefault(false)
                    if (ok) {
                        deletedCount++
                        freedBytes += entry.size.coerceAtLeast(0L)
                    }
                }
            }
        }
        downloadedUriCache.clear()
        runCatching {
            val tmpDir = File(context.cacheDir, "dl_tmp")
            if (tmpDir.exists()) tmpDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
        return DownloadCleanupResult(deletedCount, freedBytes)
    }
}
