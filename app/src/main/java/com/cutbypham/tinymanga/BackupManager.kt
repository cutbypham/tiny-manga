package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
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
    internal const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_AUTO_BACKUP_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_BACKUP_MS = "last_auto_backup_ms"
    private const val KEY_BACKUP_TREE_URI = "auto_backup_tree_uri"
    private const val AUTO_PREFIX = "tiny-manga_auto_"
    private const val MAX_AUTO_BACKUPS = 5
    const val AUTO_BACKUP_INTERVAL_MS = 24L * 60L * 60L * 1000L
    const val HOMEWORK_CATEGORY_NAME = "__tiny_homework__"
    const val HOMEWORK_CATEGORY_ORDER = 9999L
    const val FIELD_HIDDEN_EXT_PKGS = 199
    const val FIELD_SETTINGS = 200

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

    fun getBackupTreeUri(context: Context): Uri? = StorageManager.getStorageTreeUri(context)

    fun setBackupTreeUri(context: Context, uri: Uri?) = StorageManager.setStorageTreeUri(context, uri)

    fun getBackupLocationLabel(context: Context): String = StorageManager.getStorageLabel(context)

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
        val treeUri = StorageManager.getStorageTreeUri(context)
        if (treeUri == null) {
            if (force) error("Set Storage Location in More first")
            return@runCatching "Skipped (no storage folder)"
        }
        if (!force) {
            if (!isAutoBackupEnabled(context)) return@runCatching "Skipped (disabled)"
            val elapsed = System.currentTimeMillis() - getLastBackupMs(context)
            if (elapsed < AUTO_BACKUP_INTERVAL_MS) return@runCatching "Skipped (recent)"
        }
        val lib = LibraryStore.loadAll(context)
        val hist = ProgressStore.loadAll(context)
        if (!force && lib.isEmpty() && hist.isEmpty()) {
            return@runCatching "Skipped (empty)"
        }

        val (gzBytes, _) = buildBackup(context)
        val fileName = autoFileName()
        writeToTree(context, treeUri, fileName, gzBytes)
        setLastBackupMs(context, System.currentTimeMillis())
        Log.i("TinyMangaBackup", "Auto-backup saved: $fileName (${gzBytes.size} bytes)")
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
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val backupDocId = StorageManager.findOrCreateSubdir(context, treeUri, rootDocId, StorageManager.DIR_AUTOBACKUP)
            ?: error("Cannot create autobackup/ folder")
        StorageManager.createOrReplaceFile(
            context = context,
            treeUri = treeUri,
            parentDocId = backupDocId,
            fileName = fileName,
            mimeType = "application/octet-stream"
        ) { out ->
            out.write(gzBytes)
        } ?: error("Failed to create backup document")

        // Rotate old auto-backups in autobackup/ folder
        runCatching {
            val found = StorageManager.listChildren(context, treeUri, backupDocId)
                .filter { it.name.startsWith(AUTO_PREFIX) && it.name.endsWith(".tachibk") }
            if (found.size > MAX_AUTO_BACKUPS) {
                found.sortedByDescending { it.lastModified }
                    .drop(MAX_AUTO_BACKUPS)
                    .forEach { entry ->
                        runCatching {
                            DocumentsContract.deleteDocument(
                                resolver,
                                DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.docId)
                            )
                        }
                    }
            }
        }
    }

    private fun buildBackup(context: Context): Pair<ByteArray, ExportSummary> {
        val library = LibraryStore.loadAllRaw(context)
        val history = ProgressStore.loadAllRaw(context)
        val repos = ExtensionRepoClient.getRepos(context)
        val hiddenExtPkgs = ProfileManager.getHiddenExtensionPkgs(context)
        val settingsJson = exportSettings(context)

        val allIds = (library.keys + history.keys).toSortedSet()
        val sources = linkedMapOf<Long, String>()

        val rootOut = ByteArrayOutputStream()
        var libCount = 0
        var histCount = 0
        var hasHomework = false

        for (rawKey in allIds) {
            val lib = library[rawKey]
            val prog = history[rawKey]
            val isHidden = lib?.hidden == true || prog?.hidden == true || rawKey.startsWith("hw:")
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
            if (isHidden) {
                hasHomework = true
                writeVarintField(mangaOut, 17, HOMEWORK_CATEGORY_ORDER)
            }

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

        if (hasHomework) {
            val catOut = ByteArrayOutputStream()
            writeStringField(catOut, 1, HOMEWORK_CATEGORY_NAME)
            writeVarintField(catOut, 2, HOMEWORK_CATEGORY_ORDER)
            writeBytesField(rootOut, 2, catOut.toByteArray())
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

        for (pkg in hiddenExtPkgs.sorted()) {
            writeStringField(rootOut, FIELD_HIDDEN_EXT_PKGS, pkg)
        }

        // Export app settings so backup/restore preserves user preferences
        if (settingsJson.isNotBlank()) {
            writeStringField(rootOut, FIELD_SETTINGS, settingsJson)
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

    /**
     * Exports non-internal SharedPreferences as a JSON object for backup/restore.
     * Skips runtime-only keys (backup timestamps, tree URI) that should not be restored.
     */
    private fun exportSettings(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val allKeys = prefs.all
        val settings = JSONObject()
        val skipKeys = setOf(
            KEY_LAST_BACKUP_MS,
            KEY_BACKUP_TREE_URI,
            "auto_backup_tree_uri"
        )
        for ((key, value) in allKeys) {
            if (key in skipKeys) continue
            when (value) {
                is Boolean -> settings.put(key, value)
                is Int -> settings.put(key, value)
                is Long -> settings.put(key, value)
                is Float -> settings.put(key, value)
                is Double -> settings.put(key, value)
                is String -> settings.put(key, value)
                is Set<*> -> settings.put(key, JSONArray(value.mapNotNull { it as? String }.sorted()))
                else -> settings.put(key, value.toString())
            }
        }
        return settings.toString()
    }
}
