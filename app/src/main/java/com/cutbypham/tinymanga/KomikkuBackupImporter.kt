package com.cutbypham.tinymanga

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONObject
import java.io.InputStream
import java.time.Instant
import java.util.zip.GZIPInputStream

data class ImportSummary(
    val libraryCount: Int,
    val historyCount: Int,
    val sourcesFound: Set<String>
)

/**
 * Pure-Kotlin gzipped protobuf importer for Komikku / Mihon / Tachiyomi `.tachibk` backups.
 * Zero external dependencies. Extracts saved library manga, unread counts, and reading history.
 */
object KomikkuBackupImporter {

    fun importFromUri(context: Context, uri: Uri): Result<ImportSummary> = runCatching {
        context.contentResolver.openInputStream(uri)?.use { raw ->
            importFromStream(context, raw)
        } ?: error("Cannot open backup file")
    }

    fun importFromStream(context: Context, raw: InputStream): ImportSummary {
        val bytes = GZIPInputStream(raw.buffered()).use { it.readBytes() }
        val sources = mutableMapOf<Long, String>()

        // Pass 1: collect BackupCategory (field 2), BackupSource (field 101), BackupExtensionRepos (field 106), and hidden extension pkgs (field 199)
        val homeworkCatOrders = mutableSetOf(BackupManager.HOMEWORK_CATEGORY_ORDER)
        val hiddenExtPkgs = mutableSetOf<String>()
        var settingsFromBackup: String? = null
        parseMessage(bytes, 0, bytes.size) { fn, wt, _, s, e ->
            if (fn == 2 && wt == 2) {
                var catName = ""
                var catOrder = -1L
                parseMessage(bytes, s, e) { f2, w2, v2, s2, e2 ->
                    if (f2 == 1 && w2 == 2) catName = bytes.decodeToString(s2, e2)
                    if (f2 == 2 && w2 == 0) catOrder = v2
                }
                if (catName == BackupManager.HOMEWORK_CATEGORY_NAME && catOrder >= 0L) {
                    homeworkCatOrders.add(catOrder)
                }
            } else if (fn == 101 && wt == 2) {
                var name = ""
                var id = -1L
                parseMessage(bytes, s, e) { f2, w2, v2, s2, e2 ->
                    if (f2 == 1 && w2 == 2) name = bytes.decodeToString(s2, e2)
                    if (f2 == 2 && w2 == 0) id = v2
                }
                if (id != -1L && name.isNotBlank()) sources[id] = name
            } else if (fn == 106 && wt == 2) {
                parseMessage(bytes, s, e) { f2, w2, _, s2, e2 ->
                    if (f2 == 1 && w2 == 2) {
                        val repoUrl = bytes.decodeToString(s2, e2).trim()
                        if (repoUrl.startsWith("http")) ExtensionRepoClient.addRepo(context, repoUrl)
                    }
                }
            } else if (fn == BackupManager.FIELD_HIDDEN_EXT_PKGS && wt == 2) {
                val pkg = bytes.decodeToString(s, e).trim()
                if (pkg.isNotBlank()) hiddenExtPkgs.add(pkg)
            } else if (fn == BackupManager.FIELD_SETTINGS && wt == 2) {
                settingsFromBackup = bytes.decodeToString(s, e).trim()
            }
        }
        if (hiddenExtPkgs.isNotEmpty()) {
            ProfileManager.addHiddenExtensionPkgs(context, hiddenExtPkgs)
        }

        val nowIso = ProgressStore.nowIso()
        val importedLibrary = mutableMapOf<String, LibraryEntry>()
        var histCount = 0
        val foundSources = mutableSetOf<String>()

        // Pass 2: collect BackupManga (field 1)
        parseMessage(bytes, 0, bytes.size) { fn, wt, _, s, e ->
            if (fn == 1 && wt == 2) {
                var sourceId = -1L
                var url = ""
                var title = ""
                var thumb: String? = null
                var isFavorite = true // proto3 default in Tachiyomi/Komikku BackupManga
                var isHidden = false
                val uniqueChapterKeys = mutableSetOf<String>()
                val readUniqueKeys = mutableSetOf<String>()
                val readUrls = mutableSetOf<String>()
                val readKeys = mutableSetOf<String>()
                val rawBackupChapters = mutableListOf<eu.kanade.tachiyomi.source.model.SChapter>()
                val chapterNames = mutableMapOf<String, String>()
                val chapterPages = mutableMapOf<String, Int>()
                var latestReadMs = 0L
                var latestChUrl = ""
                var lastReadPage = 0

                parseMessage(bytes, s, e) { f2, w2, v2, s2, e2 ->
                    when {
                        f2 == 1 && w2 == 0 -> sourceId = v2
                        f2 == 2 && w2 == 2 -> url = bytes.decodeToString(s2, e2)
                        f2 == 3 && w2 == 2 -> title = bytes.decodeToString(s2, e2)
                        f2 == 100 && w2 == 0 -> isFavorite = v2 != 0L
                        f2 == 17 && w2 == 0 -> {
                            if (v2 in homeworkCatOrders) isHidden = true
                        }
                        f2 == 17 && w2 == 2 -> {
                            var cp = s2
                            while (cp < e2) {
                                val (catVal, nextP) = readVarint(bytes, cp)
                                if (catVal in homeworkCatOrders) isHidden = true
                                cp = nextP
                            }
                        }
                        (f2 == 9 || f2 == 13) && w2 == 2 -> {
                            val candidate = bytes.decodeToString(s2, e2)
                            if (candidate.startsWith("http")) thumb = candidate
                        }
                        f2 == 16 && w2 == 2 -> {
                            var cu = ""
                            var cn = ""
                            var scan = ""
                            var rd = false
                            var lp = 0
                            var dateUpload = 0L
                            var chNum = -1f
                            parseMessage(bytes, s2, e2) { f3, w3, v3, s3, e3 ->
                                if (f3 == 1 && w3 == 2) cu = bytes.decodeToString(s3, e3)
                                if (f3 == 2 && w3 == 2) cn = bytes.decodeToString(s3, e3)
                                if (f3 == 3 && w3 == 2) scan = bytes.decodeToString(s3, e3)
                                if (f3 == 4 && w3 == 0) rd = v3 != 0L
                                if (f3 == 6 && w3 == 0) lp = v3.toInt().coerceAtLeast(0)
                                if (f3 == 7 && w3 == 0) dateUpload = v3
                                if (f3 == 9 && w3 == 5 && e3 - s3 == 4) {
                                    chNum = java.nio.ByteBuffer.wrap(bytes, s3, 4)
                                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                                        .float
                                }
                            }
                            if (cu.isNotBlank()) {
                                rawBackupChapters.add(
                                    eu.kanade.tachiyomi.source.model.SChapter.create().apply {
                                        this.url = cu
                                        this.name = cn
                                        this.scanlator = scan.ifBlank { null }
                                        this.date_upload = dateUpload
                                        this.chapter_number = chNum
                                    }
                                )
                            }
                            val canon = SourceChapterFetcher.canonicalChapterKey(cn, chNum)
                            uniqueChapterKeys.add(canon)
                            if (rd) {
                                readUniqueKeys.add(canon)
                                if (cu.isNotBlank()) readUrls.add(cu)
                                readKeys.add(canon)
                                if (cn.isNotBlank()) readKeys.add(ProgressStore.normalizeId(cn))
                            }
                            if (cu.isNotBlank()) {
                                chapterNames[cu] = cn
                                chapterPages[cu] = lp
                            }
                        }
                        f2 == 104 && w2 == 2 -> {
                            var hu = ""
                            var lr = 0L
                            parseMessage(bytes, s2, e2) { f3, w3, v3, s3, e3 ->
                                if (f3 == 1 && w3 == 2) hu = bytes.decodeToString(s3, e3)
                                if (f3 == 2 && w3 == 0) lr = v3
                            }
                            if (lr > latestReadMs) {
                                latestReadMs = lr
                                latestChUrl = hu
                                // lastReadPage resolved below after chapterPages is fully populated.
                            }
                        }
                    }
                }

                if (title.isNotBlank()) {
                    val id = ProgressStore.normalizeId(title)
                    val srcName = sources[sourceId].orEmpty()
                    if (srcName.isNotBlank()) foundSources.add(srcName)
                    val totalUnique = uniqueChapterKeys.size
                    val unread = (totalUnique - readUniqueKeys.size).coerceAtLeast(0)
                    val updatedIso = if (latestReadMs > 0L) {
                        runCatching { Instant.ofEpochMilli(latestReadMs).toString() }.getOrDefault(nowIso)
                    } else nowIso

                    if (isFavorite) {
                        if (rawBackupChapters.isNotEmpty() && url.isNotBlank()) {
                            val (deduped, _) = SourceChapterFetcher.deduplicateChapters(rawBackupChapters, readUrls, readKeys)
                            ChapterCache.save(
                                context = context,
                                sourceId = sourceId,
                                mangaUrl = url,
                                data = CachedMangaChapters(
                                    fetchedAtMs = 0L, // Instant first open; refreshes silently in background
                                    rawCount = rawBackupChapters.size,
                                    description = null,
                                    thumbnailUrl = thumb,
                                    chapters = deduped
                                )
                            )
                        }
                        val rawLibKey = if (isHidden) "hw:$id" else id
                        importedLibrary[rawLibKey] = LibraryEntry(
                            id = id,
                            title = title,
                            sourceId = sourceId,
                            sourceName = srcName,
                            mangaUrl = url,
                            thumbnailUrl = thumb,
                            knownChapters = totalUnique,
                            unreadCount = unread,
                            readChapterUrls = readUrls,
                            readChapterKeys = readKeys,
                            lastCheckedAt = nowIso,
                            updatedAt = updatedIso,
                            hidden = isHidden
                        )
                    }

                    if (latestReadMs > 0L && latestChUrl.isNotBlank()) {
                        // Resolve lastReadPage after chapterPages is fully populated (field 16 runs
                        // inside the same parseMessage, so the map is complete by this point).
                        lastReadPage = chapterPages[latestChUrl] ?: 0
                        val chName = chapterNames[latestChUrl] ?: latestChUrl
                        ProgressStore.saveRaw(
                            context,
                            ReadingProgress(
                                id = id,
                                title = title,
                                chapter = chName,
                                page = lastReadPage,
                                mode = ProgressStore.MODE_VERTICAL,
                                updatedAt = updatedIso,
                                localUri = null,
                                sourceId = sourceId,
                                sourceName = srcName,
                                mangaUrl = url,
                                thumbnailUrl = thumb,
                                chapterUrl = latestChUrl,
                                hidden = isHidden
                            )
                        )
                        histCount++
                    }
                }
            }
        }

        // Restore app settings from backup
        if (settingsFromBackup?.isNotBlank() == true) {
            try {
                val settings = JSONObject(settingsFromBackup)
                val prefs = context.getSharedPreferences(BackupManager.PREFS_NAME, Context.MODE_PRIVATE)
                val editor = prefs.edit()
                val keys = settings.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = settings.get(key)
                    when (value) {
                        is Boolean -> editor.putBoolean(key, value)
                        is Int -> editor.putInt(key, value)
                        is Long -> editor.putLong(key, value)
                        is org.json.JSONArray -> {
                            val set = mutableSetOf<String>()
                            for (i in 0 until value.length()) {
                                val item = value.optString(i)
                                if (item.isNotBlank()) set.add(item)
                            }
                            editor.putStringSet(key, set)
                        }
                        is String -> {
                            if (key == ProfileManager.KEY_HIDDEN_EXT_PKGS || key == ExtensionRepoClient.KEY_REPOS) {
                                // Legacy backups serialized StringSet prefs as "[a, b]" strings.
                                editor.putStringSet(key, StringSetPrefs.parseLegacyString(value))
                            } else {
                                editor.putString(key, value)
                            }
                        }
                        else -> editor.putString(key, value.toString())
                    }
                }
                editor.apply()
            } catch (_: Exception) {
                // Ignore malformed settings; core data still restores
            }
        }

        LibraryStore.replaceAllRaw(context, importedLibrary)
        return ImportSummary(importedLibrary.size, histCount, foundSources)
    }

    private fun readVarint(b: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var p = start
        while (p < b.size && shift < 64) {
            val byte = b[p++].toInt() and 0xFF
            result = result or ((byte.toLong() and 0x7FL) shl shift)
            if ((byte and 0x80) == 0) return result to p
            shift += 7
        }
        return result to p
    }

    private inline fun parseMessage(
        b: ByteArray,
        start: Int,
        end: Int,
        onField: (fieldNum: Int, wireType: Int, varint: Long, sliceStart: Int, sliceEnd: Int) -> Unit
    ) {
        var p = start
        while (p < end) {
            val (tag, p1) = readVarint(b, p)
            p = p1
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when (wireType) {
                0 -> {
                    val (v, p2) = readVarint(b, p)
                    p = p2
                    onField(fieldNum, wireType, v, 0, 0)
                }
                2 -> {
                    val (lenLong, p2) = readVarint(b, p)
                    // Guard against negative/huge lengths that would move p backward (infinite loop / ANR).
                    if (lenLong < 0L || lenLong > (end - p2).toLong()) return
                    val len = lenLong.toInt()
                    val s = p2
                    val e = (s + len).coerceAtMost(end)
                    onField(fieldNum, wireType, 0L, s, e)
                    p = e
                }
                5 -> {
                    val e = (p + 4).coerceAtMost(end)
                    onField(fieldNum, wireType, 0L, p, e)
                    p = e
                }
                1 -> p = (p + 8).coerceAtMost(end)
                else -> return
            }
        }
    }
}
