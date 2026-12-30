package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPOutputStream

data class ExportSummary(
    val libraryCount: Int,
    val historyCount: Int,
    val repoCount: Int,
    val bytesWritten: Int
)

/**
 * Pure-Kotlin `.tachibk` (GZIP-compressed Protobuf) backup exporter & 24h auto-backup manager.
 * Zero external dependencies. Output is readable by KomikkuBackupImporter, Mihon, and Komikku.
 */
object BackupManager {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_AUTO_BACKUP_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_BACKUP_MS = "last_auto_backup_ms"
    private const val KEY_BACKUP_TREE_URI = "auto_backup_tree_uri"
    private const val AUTO_PREFIX = "tiny-manga_auto_"
    private const val MAX_AUTO_BACKUPS = 5
    const val AUTO_BACKUP_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private val fileFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm", Locale.ENGLISH)
        .withZone(ZoneId.systemDefault())

    fun suggestedFileName(): String = "tiny-manga_${fileFmt.format(Instant.now())}.tachibk"

    private fun autoFileName(): String = "$AUTO_PREFIX${fileFmt.format(Instant.now())}.tachibk"

    fun isAutoBackupEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_BACKUP_ENABLED, true)

    fun setAutoBackupEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_BACKUP_ENABLED, enabled)
            .apply()
        if (enabled) AutoBackupJobService.schedule(context) else AutoBackupJobService.cancel(context)
    }

    fun getLastBackupMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_BACKUP_MS, 0L)

    private fun setLastBackupMs(context: Context, ms: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_BACKUP_MS, ms)
            .apply()
    }

    fun getBackupTreeUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BACKUP_TREE_URI, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setBackupTreeUri(context: Context, uri: Uri?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (uri == null) remove(KEY_BACKUP_TREE_URI)
                else putString(KEY_BACKUP_TREE_URI, uri.toString())
            }
            .apply()
    }

    fun getBackupLocationLabel(context: Context): String {
        val tree = getBackupTreeUri(context)
        if (tree != null) {
            val seg = tree.lastPathSegment?.substringAfter(':')?.ifBlank { null }
            return seg ?: "Custom folder"
        }
        return "App backups folder"
    }

    fun defaultBackupDir(context: Context): File =
        File(context.getExternalFilesDir("backups") ?: File(context.filesDir, "backups"), "")
            .apply { mkdirs() }

    fun exportToUri(context: Context, uri: Uri): Result<ExportSummary> = runCatching {
        val (gzBytes, summary) = buildBackup(context)
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(gzBytes)
            out.flush()
        } ?: error("Cannot open destination file")
        setLastBackupMs(context, System.currentTimeMillis())
        summary
    }

    fun runAutoBackupBlocking(context: Context, force: Boolean = false): Result<String> = runCatching {
        val lib = LibraryStore.loadAll(context)
        val hist = ProgressStore.loadAll(context)
        if (!force && lib.isEmpty() && hist.isEmpty()) {
            return@runCatching "Skipped (empty)"
        }

        val (gzBytes, _) = buildBackup(context)
        val fileName = autoFileName()
        val treeUri = getBackupTreeUri(context)
        if (treeUri != null) {
            val safRes = runCatching { writeToTree(context, treeUri, fileName, gzBytes) }
            if (safRes.isSuccess) {
                setLastBackupMs(context, System.currentTimeMillis())
                Log.i("TinyMangaBackup", "Auto-backup saved to SAF: $fileName (${gzBytes.size} bytes)")
                return@runCatching fileName
            }
            Log.w("TinyMangaBackup", "SAF backup failed, falling back to app dir", safRes.exceptionOrNull())
        }

        val dir = defaultBackupDir(context)
        val tmp = File(dir, "$fileName.tmp")
        val target = File(dir, fileName)
        tmp.outputStream().use {
            it.write(gzBytes)
            it.flush()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        rotateLocalBackups(dir)
        setLastBackupMs(context, System.currentTimeMillis())
        Log.i("TinyMangaBackup", "Auto-backup saved: ${target.absolutePath} (${gzBytes.size} bytes)")
        fileName
    }

    fun maybeAutoBackupAsync(context: Context) {
        if (!isAutoBackupEnabled(context)) return
        val elapsed = System.currentTimeMillis() - getLastBackupMs(context)
        if (elapsed < AUTO_BACKUP_INTERVAL_MS) return
        val appCtx = context.applicationContext
        Thread {
            runAutoBackupBlocking(appCtx, force = false)
        }.apply {
            isDaemon = true
            name = "tiny-manga-auto-backup"
            start()
        }
    }

    private fun writeToTree(context: Context, treeUri: Uri, fileName: String, gzBytes: ByteArray) {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val docUri = DocumentsContract.createDocument(
            resolver,
            parentDocUri,
            "application/octet-stream",
            fileName
        ) ?: error("Failed to create backup document")
        resolver.openOutputStream(docUri)?.use { out ->
            out.write(gzBytes)
            out.flush()
        } ?: error("Cannot write backup document")

        // Rotate old auto-backups in SAF folder
        runCatching {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val found = mutableListOf<Triple<String, String, Long>>()
            resolver.query(childrenUri, cols, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mod = if (cursor.isNull(2)) 0L else cursor.getLong(2)
                    if (name.startsWith(AUTO_PREFIX) && name.endsWith(".tachibk")) {
                        found.add(Triple(docId, name, mod))
                    }
                }
            }
            if (found.size > MAX_AUTO_BACKUPS) {
                found.sortedByDescending { it.third }
                    .drop(MAX_AUTO_BACKUPS)
                    .forEach { (docId, _, _) ->
                        runCatching {
                            DocumentsContract.deleteDocument(
                                resolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                            )
                        }
                    }
            }
        }
    }

    private fun rotateLocalBackups(dir: File) {
        val files = dir.listFiles { f ->
            f.isFile && f.name.startsWith(AUTO_PREFIX) && f.name.endsWith(".tachibk")
        }?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > MAX_AUTO_BACKUPS) {
            files.drop(MAX_AUTO_BACKUPS).forEach { runCatching { it.delete() } }
        }
    }

    private fun buildBackup(context: Context): Pair<ByteArray, ExportSummary> {
        val library = LibraryStore.loadAll(context)
        val history = ProgressStore.loadAll(context)
        val repos = ExtensionRepoClient.getRepos(context)

        val allIds = (library.keys + history.keys).toSortedSet()
        val sources = linkedMapOf<Long, String>()

        val rootOut = ByteArrayOutputStream()
        var libCount = 0
        var histCount = 0

        for (id in allIds) {
            val lib = library[id]
            val prog = history[id]
            val sourceId = lib?.sourceId ?: prog?.sourceId ?: -1L
            val sourceName = lib?.sourceName?.ifBlank { null } ?: prog?.sourceName.orEmpty()
            val mangaUrl = lib?.mangaUrl?.ifBlank { null } ?: prog?.mangaUrl.orEmpty()
            val title = lib?.title?.ifBlank { null } ?: prog?.title.orEmpty()
            val thumb = lib?.thumbnailUrl?.ifBlank { null } ?: prog?.thumbnailUrl.orEmpty()
            if (title.isBlank()) continue

            if (sourceId != -1L && sourceName.isNotBlank()) {
                sources.putIfAbsent(sourceId, sourceName)
            }

            val mangaOut = ByteArrayOutputStream()
            writeVarintField(mangaOut, 1, sourceId)
            if (mangaUrl.isNotBlank()) writeStringField(mangaOut, 2, mangaUrl)
            writeStringField(mangaOut, 3, title)
            if (thumb.isNotBlank()) writeStringField(mangaOut, 13, thumb)

            val readUrls = lib?.readChapterUrls ?: emptySet()
            val readKeys = lib?.readChapterKeys ?: emptySet()
            val emittedUrls = mutableSetOf<String>()
            val cached = if (sourceId != -1L && mangaUrl.isNotBlank()) {
                ChapterCache.load(context, sourceId, mangaUrl)?.chapters.orEmpty()
            } else emptyList()

            for (ch in cached) {
                val isRead = SourceChapterFetcher.isChapterRead(ch, readUrls, readKeys)
                val chOut = ByteArrayOutputStream()
                writeStringField(chOut, 1, ch.url)
                writeStringField(chOut, 2, ch.name)
                if (!ch.scanlator.isNullOrBlank()) writeStringField(chOut, 3, ch.scanlator.orEmpty())
                if (isRead) writeVarintField(chOut, 4, 1L)
                if (prog != null && (prog.chapterUrl == ch.url || prog.chapter == ch.name) && prog.page > 0) {
                    writeVarintField(chOut, 6, prog.page.toLong())
                }
                if (ch.date_upload > 0L) writeVarintField(chOut, 7, ch.date_upload)
                if (ch.chapter_number >= 0f) writeFloatField(chOut, 9, ch.chapter_number)
                writeBytesField(mangaOut, 16, chOut.toByteArray())
                emittedUrls.add(ch.url)
            }

            // Preserve any read chapter URLs even if ChapterCache was cleared
            for (rUrl in readUrls) {
                if (rUrl.isBlank() || rUrl in emittedUrls) continue
                val chOut = ByteArrayOutputStream()
                writeStringField(chOut, 1, rUrl)
                writeVarintField(chOut, 4, 1L)
                writeBytesField(mangaOut, 16, chOut.toByteArray())
            }

            val isFav = lib != null
            if (isFav) libCount++
            writeVarintField(mangaOut, 100, if (isFav) 1L else 0L)

            if (prog != null) {
                val lastReadMs = runCatching { Instant.parse(prog.updatedAt).toEpochMilli() }.getOrDefault(0L)
                val chRef = prog.chapterUrl.ifBlank { prog.chapter }
                if (chRef.isNotBlank() && lastReadMs > 0L) {
                    val hOut = ByteArrayOutputStream()
                    writeStringField(hOut, 1, chRef)
                    writeVarintField(hOut, 2, lastReadMs)
                    writeBytesField(mangaOut, 104, hOut.toByteArray())
                    histCount++
                }
            }

            writeBytesField(rootOut, 1, mangaOut.toByteArray())
        }

        for ((sId, sName) in sources) {
            val sOut = ByteArrayOutputStream()
            writeStringField(sOut, 1, sName)
            writeVarintField(sOut, 2, sId)
            writeBytesField(rootOut, 101, sOut.toByteArray())
        }

        for (repoUrl in repos) {
            val rOut = ByteArrayOutputStream()
            writeStringField(rOut, 1, repoUrl)
            writeBytesField(rootOut, 106, rOut.toByteArray())
        }

        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(rootOut.toByteArray()) }
        val gzBytes = gzOut.toByteArray()
        return gzBytes to ExportSummary(libCount, histCount, repos.size, gzBytes.size)
    }

    private fun writeVarint(out: OutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            } else {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }
    }

    private fun writeVarintField(out: OutputStream, fieldNum: Int, value: Long) {
        writeVarint(out, ((fieldNum shl 3) or 0).toLong())
        writeVarint(out, value)
    }

    private fun writeBytesField(out: OutputStream, fieldNum: Int, bytes: ByteArray) {
        writeVarint(out, ((fieldNum shl 3) or 2).toLong())
        writeVarint(out, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeStringField(out: OutputStream, fieldNum: Int, value: String) {
        writeBytesField(out, fieldNum, value.toByteArray(Charsets.UTF_8))
    }

    private fun writeFloatField(out: OutputStream, fieldNum: Int, value: Float) {
        writeVarint(out, ((fieldNum shl 3) or 5).toLong())
        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value)
        out.write(buf.array())
    }
}
