package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * RAM + disk cache for resolved chapter page lists (24h TTL) so reopening
 * or quick-resuming a chapter skips the remote getPageList call completely.
 */
object PageListCache {
    private const val TTL_MS = 24L * 60L * 60L * 1000L
    private val memCache = ConcurrentHashMap<String, List<Page>>()

    private fun cacheKey(sourceId: Long, chapterUrl: String): String {
        val raw = "$sourceId|$chapterUrl"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun dir(context: Context): File = File(context.cacheDir, "pagelist_cache").apply { mkdirs() }

    private fun fileFor(context: Context, key: String): File = File(dir(context), "$key.json")

    fun load(context: Context, sourceId: Long, chapterUrl: String): List<Page>? {
        if (chapterUrl.isBlank()) return null
        val key = cacheKey(sourceId, chapterUrl)
        memCache[key]?.let { return it }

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
        memCache[key] = parsed
        return parsed
    }

    fun save(context: Context, sourceId: Long, chapterUrl: String, pages: List<Page>) {
        if (chapterUrl.isBlank() || pages.isEmpty()) return
        val key = cacheKey(sourceId, chapterUrl)
        memCache[key] = pages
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
            val file = fileFor(context, key)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun clearAll(context: Context) {
        memCache.clear()
        runCatching { File(context.cacheDir, "pagelist_cache").deleteRecursively() }
    }
}
