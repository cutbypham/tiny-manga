package com.cutbypham.tinymanga

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
    val updatedAt: String = "",
    val hidden: Boolean = false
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
    @Volatile private var mainProfileCache: Map<String, LibraryEntry> = emptyMap()
    @Volatile private var homeworkProfileCache: Map<String, LibraryEntry> = emptyMap()
    private val cacheVersion = AtomicLong(0L)
    private val ioExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-store-io"))
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dirty = AtomicBoolean(false)
    private val writeScheduled = AtomicBoolean(false)
    private const val WRITE_DEBOUNCE_MS = 300L

    val version: Long get() = cacheVersion.get()

    private fun updateCaches(snapshot: Map<String, LibraryEntry>) {
        val mainMap = HashMap<String, LibraryEntry>(snapshot.size)
        val hwMap = HashMap<String, LibraryEntry>()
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
        ioExecutor.execute {
            runCatching {
                loadAllRaw(appCtx)
                // Warm top 6 visible Main library covers from disk into RAM so first frame has zero flash.
                val topMain = mainProfileCache.values.sortedWith(
                    compareBy<LibraryEntry> { if (it.unreadCount > 0) 0 else 1 }
                        .thenBy { it.unreadCount }
                        .thenBy { it.title.lowercase() }
                ).take(6)
                for (entry in topMain) {
                    val thumb = entry.thumbnailUrl
                    if (!thumb.isNullOrBlank()) {
                        ImageCache.prewarmDiskCover(appCtx, thumb, 480)
                    }
                }
            }
        }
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
    fun loadAllRaw(context: Context): Map<String, LibraryEntry> {
        memCache?.let { return it }
        val merged = mutableMapOf<String, LibraryEntry>()
        mergeInto(merged, readFromFile(localFile(context)))
        val snapshot = merged.toMap()
        updateCaches(snapshot)
        return snapshot
    }

    fun loadAll(context: Context): Map<String, LibraryEntry> {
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

    fun isFavorite(context: Context, id: String): Boolean = loadAll(context).containsKey(id)

    @Synchronized
    fun upsert(
        context: Context,
        entry: LibraryEntry,
        hiddenOverride: Boolean = ProfileManager.isHomeworkMode
    ) {
        val map = loadAllRaw(context).toMutableMap()
        map[rawKey(entry.id, hiddenOverride)] = entry.copy(hidden = hiddenOverride)
        writeAll(context, map)
    }

    @Synchronized
    fun remove(
        context: Context,
        id: String,
        hiddenOverride: Boolean = ProfileManager.isHomeworkMode
    ) {
        val map = loadAllRaw(context).toMutableMap()
        map.remove(rawKey(id, hiddenOverride))
        writeAll(context, map)
    }

    @Synchronized
    fun replaceAll(
        context: Context,
        map: Map<String, LibraryEntry>,
        hiddenOverride: Boolean = ProfileManager.isHomeworkMode
    ) {
        val next = loadAllRaw(context).filterValues { it.hidden != hiddenOverride }.toMutableMap()
        for ((id, entry) in map) {
            next[rawKey(id, hiddenOverride)] = entry.copy(id = id, hidden = hiddenOverride)
        }
        writeAll(context, next)
    }

    @Synchronized
    fun replaceAllRaw(context: Context, rawMap: Map<String, LibraryEntry>) {
        writeAll(context, rawMap)
    }

    fun markChapterRead(
        context: Context,
        seriesId: String,
        chapterUrl: String,
        read: Boolean = true,
        chapterName: String? = null,
        chapterNumber: Float = -1f,
        exactKnownChapters: Int? = null,
        exactUnreadCount: Int? = null,
        hiddenOverride: Boolean? = null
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
            exactUnreadCount = exactUnreadCount,
            hiddenOverride = hiddenOverride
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
        exactUnreadCount: Int? = null,
        hiddenOverride: Boolean? = null
    ) {
        val isHw = hiddenOverride ?: ProfileManager.isHomeworkMode
        val map = loadAllRaw(context).toMutableMap()
        val key = rawKey(seriesId, isHw)
        val entry = map[key] ?: return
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
        val nextKnown = exactKnownChapters ?: run {
            val cached = ChapterCache.load(context, entry.sourceId, entry.mangaUrl)
            if (cached != null && cached.chapters.isNotEmpty()) cached.chapters.size else entry.knownChapters
        }
        val nextUnread = exactUnreadCount ?: run {
            val cached = ChapterCache.load(context, entry.sourceId, entry.mangaUrl)
            if (cached != null && cached.chapters.isNotEmpty()) {
                cached.chapters.count { !SourceChapterFetcher.isChapterRead(it, nextUrls, nextKeys) }
            } else {
                val canonCount = nextKeys.count { it.contains(':') }
                val readEst = maxOf(nextUrls.size, canonCount)
                (nextKnown - readEst).coerceAtLeast(0)
            }
        }
        if (!changed && nextKnown == entry.knownChapters && nextUnread == entry.unreadCount) return
        map[key] = entry.copy(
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
        thumbnailUrl: String? = null,
        hiddenOverride: Boolean = ProfileManager.isHomeworkMode
    ) {
        val map = loadAllRaw(context).toMutableMap()
        val key = rawKey(seriesId, hiddenOverride)
        val entry = map[key] ?: return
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
        map[key] = entry.copy(
            knownChapters = knownChapters,
            unreadCount = unreadCount,
            readChapterKeys = nextKeys,
            thumbnailUrl = nextThumb,
            lastCheckedAt = ProgressStore.nowIso(),
            updatedAt = ProgressStore.nowIso()
        )
        writeAll(context, map)
    }

    @Synchronized
    fun applyLibraryUpdate(
        context: Context,
        seriesId: String,
        chapters: List<eu.kanade.tachiyomi.source.model.SChapter>,
        discoveredReadKeys: Set<String>,
        thumbnailUrl: String? = null,
        hiddenOverride: Boolean = ProfileManager.isHomeworkMode
    ): Int {
        val map = loadAllRaw(context).toMutableMap()
        val key = rawKey(seriesId, hiddenOverride)
        val live = map[key] ?: return 0
        val mergedKeys = live.readChapterKeys + discoveredReadKeys
        val unreadNow = chapters.count {
            !SourceChapterFetcher.isChapterRead(it, live.readChapterUrls, mergedKeys)
        }
        val diff = (chapters.size - live.knownChapters).coerceAtLeast(0)
        val now = ProgressStore.nowIso()
        map[key] = live.copy(
            knownChapters = chapters.size,
            unreadCount = unreadNow,
            readChapterKeys = mergedKeys,
            thumbnailUrl = thumbnailUrl?.takeIf { it.isNotBlank() } ?: live.thumbnailUrl,
            lastCheckedAt = now,
            updatedAt = now
        )
        writeAll(context, map)
        return diff
    }

    private fun writeAll(context: Context, map: Map<String, LibraryEntry>) {
        val snapshot = map.toMap()
        updateCaches(snapshot)
        dirty.set(true)
        scheduleWrite(context)
    }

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

    private fun performWrite(appCtx: Context, snapshot: Map<String, LibraryEntry>) {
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
            val hidden = obj.optBoolean("hidden", false)
            result[rawKey(id, hidden)] = LibraryEntry(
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
                updatedAt = obj.optString("updatedAt", ""),
                hidden = hidden
            )
        }
        return result
    }

    private fun serialize(items: Map<String, LibraryEntry>): String {
        val arr = JSONArray()
        for (item in items.values.sortedWith(compareBy<LibraryEntry> { it.hidden }.thenBy { it.title.lowercase() })) {
            val readArr = JSONArray()
            for (u in item.readChapterUrls.sorted()) readArr.put(u)
            val keyArr = JSONArray()
            for (k in item.readChapterKeys.sorted()) keyArr.put(k)
            val obj = JSONObject()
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
            if (item.hidden) obj.put("hidden", true)
            arr.put(obj)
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
