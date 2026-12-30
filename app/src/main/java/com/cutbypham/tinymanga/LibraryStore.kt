package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant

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

    fun loadAll(context: Context): Map<String, LibraryEntry> {
        val merged = mutableMapOf<String, LibraryEntry>()
        mergeInto(merged, readFromFile(localFile(context)))
        val syncUri = getSyncUri(context)
        if (syncUri != null) {
            mergeInto(merged, readFromUri(context, syncUri))
        }
        return merged
    }

    fun isFavorite(context: Context, id: String): Boolean = loadAll(context).containsKey(id)

    fun upsert(context: Context, entry: LibraryEntry) {
        val map = loadAll(context).toMutableMap()
        map[entry.id] = entry
        writeAll(context, map)
    }

    fun remove(context: Context, id: String) {
        val map = loadAll(context).toMutableMap()
        map.remove(id)
        writeAll(context, map)
    }

    fun replaceAll(context: Context, map: Map<String, LibraryEntry>) {
        writeAll(context, map)
    }

    fun markChapterRead(
        context: Context,
        seriesId: String,
        chapterUrl: String,
        read: Boolean = true,
        chapterName: String? = null
    ) {
        val map = loadAll(context).toMutableMap()
        val entry = map[seriesId] ?: return
        val nextUrls = entry.readChapterUrls.toMutableSet()
        val nextKeys = entry.readChapterKeys.toMutableSet()
        val key = chapterName?.let { ProgressStore.normalizeId(it) }?.takeIf { it.isNotBlank() }
        val c1 = if (read) nextUrls.add(chapterUrl) else nextUrls.remove(chapterUrl)
        val c2 = if (key != null) {
            if (read) nextKeys.add(key) else nextKeys.remove(key)
        } else false
        if (!c1 && !c2) return
        val readEst = maxOf(nextUrls.size, nextKeys.size)
        val newUnread = (entry.knownChapters - readEst).coerceAtLeast(0)
        map[seriesId] = entry.copy(
            readChapterUrls = nextUrls,
            readChapterKeys = nextKeys,
            unreadCount = newUnread,
            updatedAt = ProgressStore.nowIso()
        )
        writeAll(context, map)
    }

    private fun writeAll(context: Context, map: Map<String, LibraryEntry>) {
        val json = serialize(map)
        writeAtomic(localFile(context), json)
        val syncUri = getSyncUri(context)
        if (syncUri != null) {
            runCatching {
                context.contentResolver.openOutputStream(syncUri, "wt")?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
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
            .toString(2) + "\n"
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
