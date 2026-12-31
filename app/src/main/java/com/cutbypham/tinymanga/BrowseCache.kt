package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.Executors

data class CachedBrowsePage(
    val fetchedAtMs: Long,
    val mangas: List<SManga>,
    val hasNextPage: Boolean
)

/**
 * RAM + disk cache for Browse page 1 results (5m RAM TTL, 30m disk TTL) so
 * reopening an extension renders titles instantaneously even after a cold restart.
 */
object BrowseCache {
    private const val RAM_MAX = 24
    private const val RAM_TTL_MS = 5L * 60L * 1000L
    private const val DISK_TTL_MS = 30L * 60L * 1000L
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var cachedDir: File? = null

    private val ramCache = object : LinkedHashMap<String, CachedBrowsePage>(RAM_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedBrowsePage>?): Boolean =
            size > RAM_MAX
    }

    private fun hashKey(key: String): String {
        val md = sha256Local.get()!!
        md.reset()
        val digest = md.digest(key.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    private fun dir(context: Context): File =
        cachedDir ?: File(context.cacheDir, "browse_cache").apply { mkdirs() }.also { cachedDir = it }

    private fun fileFor(context: Context, key: String): File = File(dir(context), "${hashKey(key)}.json")

    fun get(context: Context, key: String): CachedBrowsePage? {
        if (key.isBlank()) return null
        val now = System.currentTimeMillis()
        synchronized(ramCache) {
            val entry = ramCache[key]
            if (entry != null) {
                if (now - entry.fetchedAtMs <= RAM_TTL_MS) return entry
                ramCache.remove(key)
            }
        }
        val file = fileFor(context, key)
        if (!file.exists() || file.length() == 0L) return null
        val parsed = runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        if (now - parsed.fetchedAtMs > DISK_TTL_MS) {
            runCatching { file.delete() }
            return null
        }
        synchronized(ramCache) {
            ramCache[key] = parsed
        }
        return parsed
    }

    fun put(context: Context, key: String, mangas: List<SManga>, hasNextPage: Boolean) {
        if (key.isBlank() || mangas.isEmpty()) return
        val entry = CachedBrowsePage(System.currentTimeMillis(), mangas.toList(), hasNextPage)
        synchronized(ramCache) {
            ramCache[key] = entry
        }
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                val file = fileFor(appCtx, key)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(serialize(entry), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(serialize(entry), Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun clearAll(context: Context) {
        synchronized(ramCache) {
            ramCache.clear()
        }
        cachedDir = null
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching { File(appCtx.cacheDir, "browse_cache").deleteRecursively() }
        }
    }

    private fun serialize(entry: CachedBrowsePage): String {
        val arr = JSONArray()
        for (m in entry.mangas) {
            val o = JSONObject()
                .put("url", m.url)
                .put("title", m.title)
                .put("thumb", m.thumbnail_url ?: "")
                .put("desc", m.description ?: "")
            val memoStr = m.memo?.toString()
            if (!memoStr.isNullOrBlank()) o.put("memo", memoStr)
            arr.put(o)
        }
        return JSONObject()
            .put("fetchedAtMs", entry.fetchedAtMs)
            .put("hasNextPage", entry.hasNextPage)
            .put("items", arr)
            .toString()
    }

    private fun parse(raw: String): CachedBrowsePage {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("items") ?: JSONArray()
        val list = ArrayList<SManga>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val m = SManga.create().apply {
                url = o.optString("url", "")
                title = o.optString("title", "")
                thumbnail_url = o.optString("thumb", "").ifBlank { null }
                description = o.optString("desc", "").ifBlank { null }
                val memoRaw = o.optString("memo", "")
                if (memoRaw.isNotBlank()) {
                    memo = runCatching {
                        Json.parseToJsonElement(memoRaw) as? JsonObject
                    }.getOrNull() ?: JsonObject(emptyMap())
                }
            }
            if (m.url.isNotBlank() && m.title.isNotBlank()) list.add(m)
        }
        return CachedBrowsePage(
            fetchedAtMs = root.optLong("fetchedAtMs", 0L),
            mangas = list,
            hasNextPage = root.optBoolean("hasNextPage", false)
        )
    }
}
