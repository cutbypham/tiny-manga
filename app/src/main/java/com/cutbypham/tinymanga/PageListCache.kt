package com.cutbypham.tinymanga

import android.content.Context
import android.util.LruCache
import eu.kanade.tachiyomi.source.model.Page
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * RAM + disk cache for resolved chapter page lists (24h TTL) so reopening
 * or quick-resuming a chapter skips the remote getPageList call completely.
 */
object PageListCache {
    private const val TTL_MS = 24L * 60L * 60L * 1000L
    private const val RAM_MAX_ENTRIES = 64
    private val memCache = LruCache<String, CachedPageList>(RAM_MAX_ENTRIES)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var cachedDir: File? = null

    private data class CachedPageList(val pages: List<Page>, val savedAtMs: Long)

    private fun cacheKey(sourceId: Long, chapterUrl: String): String {
        val raw = "$sourceId|$chapterUrl"
        val md = sha256Local.get()!!
        md.reset()
        val digest = md.digest(raw.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    private fun dir(context: Context): File =
        cachedDir ?: File(context.cacheDir, "pagelist_cache").apply { mkdirs() }.also { cachedDir = it }

    private fun fileFor(context: Context, key: String): File = File(dir(context), "$key.json")

    fun load(context: Context, sourceId: Long, chapterUrl: String): List<Page>? {
        if (chapterUrl.isBlank()) return null
        val key = cacheKey(sourceId, chapterUrl)
        memCache.get(key)?.let { cached ->
            if (System.currentTimeMillis() - cached.savedAtMs <= TTL_MS) return cached.pages
            memCache.remove(key)
        }

        val file = fileFor(context, key)
        if (!file.exists() || file.length() == 0L) return null
        val parsed = runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val savedAt = root.optLong("savedAtMs", 0L)
            if (savedAt <= 0L || (System.currentTimeMillis() - savedAt) > TTL_MS) return@runCatching null
            val arr = root.optJSONArray("pages") ?: return@runCatching null
            val pages = ArrayList<Page>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                pages.add(
                    Page(
                        index = o.optInt("idx", i),
                        url = o.optString("url", ""),
                        imageUrl = o.optString("img", "").ifBlank { null }
                    )
                )
            }
            pages.takeIf { it.isNotEmpty() }
        }.getOrNull() ?: return null
        memCache.put(key, CachedPageList(parsed, System.currentTimeMillis()))
        return parsed
    }

    fun save(context: Context, sourceId: Long, chapterUrl: String, pages: List<Page>) {
        if (chapterUrl.isBlank() || pages.isEmpty()) return
        val key = cacheKey(sourceId, chapterUrl)
        memCache.put(key, CachedPageList(pages, System.currentTimeMillis()))
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                val arr = JSONArray()
                for (p in pages) {
                    arr.put(
                        JSONObject()
                            .put("idx", p.index)
                            .put("url", p.url)
                            .put("img", p.imageUrl ?: "")
                    )
                }
                val payload = JSONObject()
                    .put("savedAtMs", System.currentTimeMillis())
                    .put("pages", arr)
                    .toString()
                val file = fileFor(appCtx, key)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    fun remove(context: Context, sourceId: Long, chapterUrl: String) {
        if (chapterUrl.isBlank()) return
        val key = cacheKey(sourceId, chapterUrl)
        memCache.remove(key)
        runCatching { fileFor(context, key).delete() }
    }

    fun clearAll(context: Context) {
        memCache.evictAll()
        cachedDir = null
        // Dispatch disk deletion on ioExecutor so it doesn't race with concurrent writes.
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching { File(appCtx.cacheDir, "pagelist_cache").deleteRecursively() }
        }
    }
}
