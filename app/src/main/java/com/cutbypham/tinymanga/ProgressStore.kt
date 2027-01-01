package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ReadingProgress(
    val id: String,
    val title: String,
    val chapter: String,
    val page: Int,
    val mode: String,
    val updatedAt: String,
    val localUri: String? = null,
    val sourceId: Long = -1L,
    val sourceName: String = "",
    val mangaUrl: String = "",
    val thumbnailUrl: String? = null,
    val chapterUrl: String = "",
    val scrollOffset: Int = 0,
    val totalPages: Int = 0,
    val hidden: Boolean = false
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

    @Volatile private var memCache: Map<String, ReadingProgress>? = null
    @Volatile private var mainProfileCache: Map<String, ReadingProgress> = emptyMap()
    @Volatile private var homeworkProfileCache: Map<String, ReadingProgress> = emptyMap()
    private val cacheVersion = AtomicLong(0L)
    private val ioExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-store-io"))
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Debounced write coalescing: multiple rapid saves batch into a single disk write. */
    private val dirty = AtomicBoolean(false)
    private val writeScheduled = AtomicBoolean(false)
    private const val WRITE_DEBOUNCE_MS = 300L

    val version: Long get() = cacheVersion.get()

    private fun updateCaches(snapshot: Map<String, ReadingProgress>) {
        val mainMap = HashMap<String, ReadingProgress>(snapshot.size)
        val hwMap = HashMap<String, ReadingProgress>()
        for (entry in snapshot.values) {
            if (entry.hidden) hwMap[entry.id] = entry else mainMap[entry.id] = entry
        }
        mainProfileCache = mainMap
        homeworkProfileCache = hwMap
        memCache = snapshot
        cacheVersion.incrementAndGet()
    }

    private fun rawKey(id: String, hidden: Boolean): String = if (hidden) "hw:$id" else id

    fun preloadAsync(context: Context) {
        if (memCache != null) return
        val appCtx = context.applicationContext
        ioExecutor.execute { runCatching { loadAllRaw(appCtx) } }
    }

    const val MODE_VERTICAL = "vertical"
    const val MODE_RTL = "rtl"
    const val MODE_LTR = "ltr"

    private val EXT_REGEX = Regex("\\.(cbz|zip)$", RegexOption.IGNORE_CASE)
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    fun normalizeId(title: String): String {
        val stripped = title
            .replace(EXT_REGEX, "")
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, "-")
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

    @Synchronized
    fun loadAllRaw(context: Context): Map<String, ReadingProgress> {
        memCache?.let { return it }
        val merged = mutableMapOf<String, ReadingProgress>()
        mergeInto(merged, readFromFile(localFile(context)))
        val snapshot = merged.toMap()
        updateCaches(snapshot)
        return snapshot
    }

    fun loadAll(context: Context): Map<String, ReadingProgress> {
        if (memCache == null) loadAllRaw(context)
        return if (ProfileManager.isHomeworkMode) homeworkProfileCache else mainProfileCache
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
                    updateCaches(base.toMap())
                    writeAtomic(localFile(appCtx), serialize(base))
                    changed = true
                }
            }
            if (changed) onUpdated()
        }
    }

    @Synchronized
    fun save(context: Context, entry: ReadingProgress, hiddenOverride: Boolean? = null) {
        val isHw = hiddenOverride ?: ProfileManager.isHomeworkMode
        saveRaw(context, entry.copy(hidden = isHw))
    }

    @Synchronized
    fun saveRaw(context: Context, entry: ReadingProgress) {
        val current = loadAllRaw(context).toMutableMap()
        val key = rawKey(entry.id, entry.hidden)
        val existing = current[key]
        val mergedEntry = if (existing != null) {
            entry.copy(
                localUri = entry.localUri ?: existing.localUri,
                sourceId = if (entry.sourceId != -1L) entry.sourceId else existing.sourceId,
                sourceName = entry.sourceName.ifBlank { existing.sourceName },
                mangaUrl = entry.mangaUrl.ifBlank { existing.mangaUrl },
                thumbnailUrl = entry.thumbnailUrl ?: existing.thumbnailUrl,
                chapterUrl = entry.chapterUrl.ifBlank { existing.chapterUrl },
                totalPages = if (entry.totalPages > 0) entry.totalPages
                else if (normalizeId(entry.chapter) == normalizeId(existing.chapter)) existing.totalPages
                else 0,
                hidden = entry.hidden
            )
        } else {
            entry
        }
        current[key] = mergedEntry

        writeAll(context, current)
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        val current = loadAllRaw(context).toMutableMap()
        if (current.remove(rawKey(id, ProfileManager.isHomeworkMode)) != null) {
            writeAll(context, current)
        }
    }

    @Synchronized
    fun removeAll(context: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val isHw = ProfileManager.isHomeworkMode
        val current = loadAllRaw(context).toMutableMap()
        var changed = false
        for (id in ids) {
            if (current.remove(rawKey(id, isHw)) != null) changed = true
        }
        if (changed) {
            writeAll(context, current)
        }
    }

    @Synchronized
    fun restoreAll(context: Context, entries: Collection<ReadingProgress>) {
        if (entries.isEmpty()) return
        val isHw = ProfileManager.isHomeworkMode
        val current = loadAllRaw(context).toMutableMap()
        for (entry in entries) {
            current[rawKey(entry.id, isHw)] = entry.copy(hidden = isHw)
        }
        writeAll(context, current)
    }

    private fun writeAll(context: Context, current: Map<String, ReadingProgress>) {
        val snapshot = current.toMap()
        updateCaches(snapshot)
        dirty.set(true)
        scheduleWrite(context)
    }

    /** Force an immediate disk write of the current memCache (call on app backgrounding). */
    fun flushNow(context: Context) {
        if (!dirty.getAndSet(false)) return
        val snapshot = memCache ?: loadAllRaw(context)
        val appCtx = context.applicationContext
        ioExecutor.execute {
            performWrite(appCtx, snapshot)
        }
    }

    private fun scheduleWrite(context: Context) {
        if (writeScheduled.getAndSet(true)) return
        mainHandler.postDelayed({
            writeScheduled.set(false)
            if (!dirty.getAndSet(false)) return@postDelayed
            val snapshot = memCache ?: loadAllRaw(context)
            val appCtx = context.applicationContext
            ioExecutor.execute {
                performWrite(appCtx, snapshot)
            }
        }, WRITE_DEBOUNCE_MS)
    }

    private fun performWrite(appCtx: Context, snapshot: Map<String, ReadingProgress>) {
        val localJson = serialize(snapshot)
        writeAtomic(localFile(appCtx), localJson)
        val syncUri = getSyncUri(appCtx)
        if (syncUri != null) {
            val externalSnapshot = snapshot.filterValues { !it.hidden }
            val externalJson = serialize(externalSnapshot)
            runCatching {
                appCtx.contentResolver.openOutputStream(syncUri, "wt")?.use { out ->
                    out.write(externalJson.toByteArray(Charsets.UTF_8))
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
                target[id] = item.copy(
                    localUri = item.localUri ?: prev?.localUri,
                    sourceId = if (item.sourceId != -1L) item.sourceId else (prev?.sourceId ?: -1L),
                    sourceName = item.sourceName.ifBlank { prev?.sourceName.orEmpty() },
                    mangaUrl = item.mangaUrl.ifBlank { prev?.mangaUrl.orEmpty() },
                    thumbnailUrl = item.thumbnailUrl ?: prev?.thumbnailUrl,
                    chapterUrl = item.chapterUrl.ifBlank { prev?.chapterUrl.orEmpty() }
                )
            } else {
                target[id] = prev.copy(
                    localUri = prev.localUri ?: item.localUri,
                    sourceId = if (prev.sourceId != -1L) prev.sourceId else item.sourceId,
                    sourceName = prev.sourceName.ifBlank { item.sourceName },
                    mangaUrl = prev.mangaUrl.ifBlank { item.mangaUrl },
                    thumbnailUrl = prev.thumbnailUrl ?: item.thumbnailUrl,
                    chapterUrl = prev.chapterUrl.ifBlank { item.chapterUrl }
                )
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
            val rawId = keys.next()
            val obj = itemsObj.optJSONObject(rawId) ?: continue
            val hidden = obj.optBoolean("hidden", false) || rawId.startsWith("hw:")
            val cleanId = rawId.removePrefix("hw:")
            result[rawKey(cleanId, hidden)] = ReadingProgress(
                id = cleanId,
                title = obj.optString("title", cleanId),
                chapter = obj.optString("chapter", "1"),
                page = obj.optInt("page", 0).coerceAtLeast(0),
                mode = obj.optString("mode", MODE_VERTICAL),
                updatedAt = obj.optString("updatedAt", ""),
                localUri = obj.optString("localUri", "").ifBlank { null },
                sourceId = obj.optLong("sourceId", -1L),
                sourceName = obj.optString("sourceName", ""),
                mangaUrl = obj.optString("mangaUrl", ""),
                thumbnailUrl = obj.optString("thumbnailUrl", "").ifBlank { null },
                chapterUrl = obj.optString("chapterUrl", ""),
                scrollOffset = obj.optInt("scrollOffset", 0),
                totalPages = obj.optInt("totalPages", 0).coerceAtLeast(0),
                hidden = hidden
            )
        }
        return result
    }

    private fun serialize(items: Map<String, ReadingProgress>): String {
        val itemsObj = JSONObject()
        for ((key, item) in items.toSortedMap()) {
            val obj = JSONObject()
                .put("title", item.title)
                .put("chapter", item.chapter)
                .put("page", item.page)
                .put("mode", item.mode)
                .put("updatedAt", item.updatedAt)
            if (!item.localUri.isNullOrBlank()) obj.put("localUri", item.localUri)
            if (item.sourceId != -1L) obj.put("sourceId", item.sourceId)
            if (item.sourceName.isNotBlank()) obj.put("sourceName", item.sourceName)
            if (item.mangaUrl.isNotBlank()) obj.put("mangaUrl", item.mangaUrl)
            if (!item.thumbnailUrl.isNullOrBlank()) obj.put("thumbnailUrl", item.thumbnailUrl)
            if (item.chapterUrl.isNotBlank()) obj.put("chapterUrl", item.chapterUrl)
            if (item.scrollOffset != 0) obj.put("scrollOffset", item.scrollOffset)
            if (item.totalPages > 0) obj.put("totalPages", item.totalPages)
            if (item.hidden) obj.put("hidden", true)
            itemsObj.put(key, obj)
        }
        val root = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("items", itemsObj)
        return root.toString()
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
