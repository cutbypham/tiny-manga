package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors

data class LibraryEntry(
    val id: String,
    val title: String,
    val sourceId: Long,
    val sourceName: String,
    val mangaUrl: String,
    val thumbnailUrl: String? = null,
    val knownChapters: Int = 0,
    val unreadCount: Int = 0,
    val readChapterUrls: Set<String> = emptySet(),
    val readChapterKeys: Set<String> = emptySet(),
    val lastCheckedAt: String = "",
    val updatedAt: String = ""
)

/**
 * Syncthing-friendly library.json store (zero server, atomic writes, last-write-wins merge).
 */
object LibraryStore {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_LIBRARY_SYNC_URI = "library_sync_json_uri"
    private const val LOCAL_FILE = "library.json"
    private const val FORMAT_VERSION = 1

    @Volatile private var memCache: Map<String, LibraryEntry>? = null
    private val ioExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-store-io"))

    fun preloadAsync(context: Context) {
        if (memCache != null) return
        val appCtx = context.applicationContext
        ioExecutor.execute { runCatching { loadAll(appCtx) } }
    }

    fun getSyncUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LIBRARY_SYNC_URI, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setSyncUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIBRARY_SYNC_URI, uri.toString())
            .apply()
    }

    private fun localFile(context: Context): File = File(context.filesDir, LOCAL_FILE)

    @Synchronized
    fun loadAll(context: Context): Map<String, LibraryEntry> {
        memCache?.let { return it }
        val merged = mutableMapOf<String, LibraryEntry>()
        mergeInto(merged, readFromFile(localFile(context)))
        val snapshot = merged.toMap()
        memCache = snapshot
        return snapshot
    }

    fun refreshFromSyncAsync(context: Context, onUpdated: () -> Unit) {
        val syncUri = getSyncUri(context) ?: return
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val remote = readFromUri(appCtx, syncUri)
            if (remote.isEmpty()) return@execute
            var changed = false
            synchronized(this) {
                val base = (memCache ?: readFromFile(localFile(appCtx))).toMutableMap()
                val before = base.toMap()
                mergeInto(base, remote)
                if (base != before) {
                    memCache = base.toMap()
                    writeAtomic(localFile(appCtx), serialize(base))
                    changed = true
                }
            }
            if (changed) onUpdated()
        }
    }

    fun isFavorite(context: Context, id: String): Boolean = loadAll(context).containsKey(id)

    @Synchronized
    fun upsert(context: Context, entry: LibraryEntry) {
        val map = loadAll(context).toMutableMap()
        map[entry.id] = entry
        writeAll(context, map)
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        val map = loadAll(context).toMutableMap()
        map.remove(id)
        writeAll(context, map)
    }

    @Synchronized
    fun replaceAll(context: Context, map: Map<String, LibraryEntry>) {
        writeAll(context, map)
    }

    fun markChapterRead(
        context: Context,
        seriesId: String,
        chapterUrl: String,
        read: Boolean = true,
        chapterName: String? = null,
        chapterNumber: Float = -1f,
        exactKnownChapters: Int? = null,
        exactUnreadCount: Int? = null
    ) {
        val chapters = listOf(chapterUrl to chapterName.orEmpty())
        val nums = if (chapterNumber >= 0f) listOf(chapterNumber) else emptyList()
        markChaptersRead(
            context = context,
            seriesId = seriesId,
            chapters = chapters,
            read = read,
            chapterNumbers = nums,
            exactKnownChapters = exactKnownChapters,
            exactUnreadCount = exactUnreadCount
        )
    }

    @Synchronized
    fun markChaptersRead(
        context: Context,
        seriesId: String,
        chapters: List<Pair<String, String>>,
        read: Boolean = true,
        chapterNumbers: List<Float> = emptyList(),
        exactKnownChapters: Int? = null,
        exactUnreadCount: Int? = null
    ) {
        val map = loadAll(context).toMutableMap()
        val entry = map[seriesId] ?: return
        val nextUrls = entry.readChapterUrls.toMutableSet()
        val nextKeys = entry.readChapterKeys.toMutableSet()
        var changed = false
        chapters.forEachIndexed { idx, (url, name) ->
            if (url.isNotBlank()) {
                if (if (read) nextUrls.add(url) else nextUrls.remove(url)) changed = true
            }
            if (name.isNotBlank()) {
                val num = chapterNumbers.getOrNull(idx) ?: -1f
                val canon = SourceChapterFetcher.canonicalChapterKey(name, num)
                val norm = ProgressStore.normalizeId(name)
                if (if (read) nextKeys.add(canon) else nextKeys.remove(canon)) changed = true
                if (norm.isNotBlank() && (if (read) nextKeys.add(norm) else nextKeys.remove(norm))) changed = true
            }
        }
        val nextKnown = exactKnownChapters ?: entry.knownChapters
        val nextUnread = exactUnreadCount ?: run {
            val readEst = maxOf(nextUrls.size, nextKeys.size)
            (nextKnown - readEst).coerceAtLeast(0)
        }
        if (!changed && nextKnown == entry.knownChapters && nextUnread == entry.unreadCount) return
        map[seriesId] = entry.copy(
            readChapterUrls = nextUrls,
            readChapterKeys = nextKeys,
            knownChapters = nextKnown,
            unreadCount = nextUnread,
            updatedAt = ProgressStore.nowIso()
        )
        writeAll(context, map)
    }

    @Synchronized
    fun syncChapterStats(
        context: Context,
        seriesId: String,
        knownChapters: Int,
        unreadCount: Int,
        extraReadKeys: Set<String> = emptySet(),
        thumbnailUrl: String? = null
    ) {
        val map = loadAll(context).toMutableMap()
        val entry = map[seriesId] ?: return
        val nextKeys = entry.readChapterKeys.toMutableSet()
        val keysChanged = nextKeys.addAll(extraReadKeys)
        val nextThumb = thumbnailUrl?.takeIf { it.isNotBlank() } ?: entry.thumbnailUrl
        if (
            !keysChanged &&
            entry.knownChapters == knownChapters &&
            entry.unreadCount == unreadCount &&
            entry.thumbnailUrl == nextThumb
        ) {
            return
        }
        map[seriesId] = entry.copy(
            knownChapters = knownChapters,
            unreadCount = unreadCount,
            readChapterKeys = nextKeys,
            thumbnailUrl = nextThumb,
            lastCheckedAt = ProgressStore.nowIso(),
            updatedAt = ProgressStore.nowIso()
        )
        writeAll(context, map)
    }

    private fun writeAll(context: Context, map: Map<String, LibraryEntry>) {
        val snapshot = map.toMap()
        memCache = snapshot
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val json = serialize(snapshot)
            writeAtomic(localFile(appCtx), json)
            val syncUri = getSyncUri(appCtx)
            if (syncUri != null) {
                runCatching {
                    appCtx.contentResolver.openOutputStream(syncUri, "wt")?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun mergeInto(
        target: MutableMap<String, LibraryEntry>,
        incoming: Map<String, LibraryEntry>
    ) {
        for ((id, item) in incoming) {
            val prev = target[id]
            if (prev == null || isNewer(item.updatedAt, prev.updatedAt)) {
                target[id] = item
            }
        }
    }

    private fun isNewer(a: String, b: String): Boolean {
        val ta = runCatching { Instant.parse(a) }.getOrNull()
        val tb = runCatching { Instant.parse(b) }.getOrNull()
        return when {
            ta != null && tb != null -> ta.isAfter(tb)
            else -> a > b
        }
    }

    private fun readFromFile(file: File): Map<String, LibraryEntry> {
        if (!file.exists()) return emptyMap()
        return runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyMap())
    }

    private fun readFromUri(context: Context, uri: Uri): Map<String, LibraryEntry> {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                parse(input.readBytes().toString(Charsets.UTF_8))
            } ?: emptyMap()
        }.getOrDefault(emptyMap())
    }

    private fun parse(raw: String): Map<String, LibraryEntry> {
        if (raw.isBlank()) return emptyMap()
        val root = JSONObject(raw)
        val arr = root.optJSONArray("items") ?: JSONArray()
        val result = mutableMapOf<String, LibraryEntry>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            if (id.isBlank()) continue
            val readArr = obj.optJSONArray("readChapterUrls")
            val readUrls = mutableSetOf<String>()
            if (readArr != null) {
                for (j in 0 until readArr.length()) {
                    val u = readArr.optString(j, "")
                    if (u.isNotBlank()) readUrls.add(u)
                }
            }
            val keyArr = obj.optJSONArray("readChapterKeys")
            val readKeys = mutableSetOf<String>()
            if (keyArr != null) {
                for (j in 0 until keyArr.length()) {
                    val k = keyArr.optString(j, "")
                    if (k.isNotBlank()) readKeys.add(k)
                }
            }
            result[id] = LibraryEntry(
                id = id,
                title = obj.optString("title", id),
                sourceId = obj.optLong("sourceId", -1L),
                sourceName = obj.optString("sourceName", ""),
                mangaUrl = obj.optString("mangaUrl", ""),
                thumbnailUrl = obj.optString("thumbnailUrl", "").ifBlank { null },
                knownChapters = obj.optInt("knownChapters", 0),
                unreadCount = obj.optInt("unreadCount", 0),
                readChapterUrls = readUrls,
                readChapterKeys = readKeys,
                lastCheckedAt = obj.optString("lastCheckedAt", ""),
                updatedAt = obj.optString("updatedAt", "")
            )
        }
        return result
    }

    private fun serialize(items: Map<String, LibraryEntry>): String {
        val arr = JSONArray()
        for (item in items.values.sortedBy { it.title.lowercase() }) {
            val readArr = JSONArray()
            for (u in item.readChapterUrls.sorted()) readArr.put(u)
            val keyArr = JSONArray()
            for (k in item.readChapterKeys.sorted()) keyArr.put(k)
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("sourceId", item.sourceId)
                    .put("sourceName", item.sourceName)
                    .put("mangaUrl", item.mangaUrl)
                    .put("thumbnailUrl", item.thumbnailUrl ?: "")
                    .put("knownChapters", item.knownChapters)
                    .put("unreadCount", item.unreadCount)
                    .put("readChapterUrls", readArr)
                    .put("readChapterKeys", keyArr)
                    .put("lastCheckedAt", item.lastCheckedAt)
                    .put("updatedAt", item.updatedAt)
            )
        }
        return JSONObject()
            .put("version", FORMAT_VERSION)
            .put("items", arr)
            .toString()
    }

    private fun writeAtomic(file: File, content: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
