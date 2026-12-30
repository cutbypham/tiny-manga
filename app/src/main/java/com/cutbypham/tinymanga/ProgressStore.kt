package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.Locale

data class ReadingProgress(
    val id: String,
    val title: String,
    val chapter: String,
    val page: Int,
    val mode: String,
    val updatedAt: String,
    val localUri: String? = null
)

/**
 * Syncthing-friendly JSON progress store keyed by normalized series ID/title.
 * Uses last-write-wins merge by ISO-8601 UTC updatedAt timestamp.
 */
object ProgressStore {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_SYNC_URI = "sync_json_uri"
    private const val LOCAL_FILE = "progress.json"
    private const val FORMAT_VERSION = 1

    const val MODE_VERTICAL = "vertical"
    const val MODE_RTL = "rtl"
    const val MODE_LTR = "ltr"

    fun normalizeId(title: String): String {
        val stripped = title
            .replace(Regex("\\.(cbz|zip)$", RegexOption.IGNORE_CASE), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
        return stripped.ifEmpty { "untitled" }
    }

    fun getSyncUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SYNC_URI, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun setSyncUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SYNC_URI, uri.toString())
            .apply()
    }

    private fun localFile(context: Context): File = File(context.filesDir, LOCAL_FILE)

    fun loadAll(context: Context): Map<String, ReadingProgress> {
        val merged = mutableMapOf<String, ReadingProgress>()
        val local = readFromFile(localFile(context))
        mergeInto(merged, local)

        val syncUri = getSyncUri(context)
        if (syncUri != null) {
            val remote = readFromUri(context, syncUri)
            mergeInto(merged, remote)
        }
        return merged
    }

    fun save(context: Context, entry: ReadingProgress) {
        val current = loadAll(context).toMutableMap()
        val existing = current[entry.id]
        val mergedEntry = if (existing != null && entry.localUri == null) {
            entry.copy(localUri = existing.localUri)
        } else {
            entry
        }
        current[entry.id] = mergedEntry

        val json = serialize(current)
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

    fun nowIso(): String = Instant.now().toString()

    private fun mergeInto(
        target: MutableMap<String, ReadingProgress>,
        incoming: Map<String, ReadingProgress>
    ) {
        for ((id, item) in incoming) {
            val prev = target[id]
            if (prev == null || isNewer(item.updatedAt, prev.updatedAt)) {
                val keptUri = item.localUri ?: prev?.localUri
                target[id] = if (keptUri != item.localUri) item.copy(localUri = keptUri) else item
            } else if (prev.localUri == null && item.localUri != null) {
                target[id] = prev.copy(localUri = item.localUri)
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

    private fun readFromFile(file: File): Map<String, ReadingProgress> {
        if (!file.exists()) return emptyMap()
        return runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyMap())
    }

    private fun readFromUri(context: Context, uri: Uri): Map<String, ReadingProgress> {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                parse(input.readBytes().toString(Charsets.UTF_8))
            } ?: emptyMap()
        }.getOrDefault(emptyMap())
    }

    private fun parse(raw: String): Map<String, ReadingProgress> {
        if (raw.isBlank()) return emptyMap()
        val root = JSONObject(raw)
        val itemsObj = root.optJSONObject("items") ?: return emptyMap()
        val result = mutableMapOf<String, ReadingProgress>()
        val keys = itemsObj.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val obj = itemsObj.optJSONObject(id) ?: continue
            result[id] = ReadingProgress(
                id = id,
                title = obj.optString("title", id),
                chapter = obj.optString("chapter", "1"),
                page = obj.optInt("page", 0).coerceAtLeast(0),
                mode = obj.optString("mode", MODE_VERTICAL),
                updatedAt = obj.optString("updatedAt", ""),
                localUri = obj.optString("localUri", "").ifBlank { null }
            )
        }
        return result
    }

    private fun serialize(items: Map<String, ReadingProgress>): String {
        val itemsObj = JSONObject()
        for ((id, item) in items.toSortedMap()) {
            val obj = JSONObject()
                .put("title", item.title)
                .put("chapter", item.chapter)
                .put("page", item.page)
                .put("mode", item.mode)
                .put("updatedAt", item.updatedAt)
            itemsObj.put(id, obj)
        }
        val root = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("items", itemsObj)
        return root.toString(2) + "\n"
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
