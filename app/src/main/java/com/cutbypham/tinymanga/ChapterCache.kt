package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.SChapter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class CachedMangaChapters(
    val fetchedAtMs: Long,
    val rawCount: Int,
    val description: String?,
    val thumbnailUrl: String?,
    val chapters: List<SChapter>
)

/**
 * RAM + disk cache for deduplicated manga chapter lists so opening a saved
 * webtoon renders instantaneously with zero network wait.
 */
object ChapterCache {
    const val STALE_MS = 30L * 60L * 1000L // 30 minutes
    private val memCache = ConcurrentHashMap<String, CachedMangaChapters>()

    private fun cacheKey(sourceId: Long, mangaUrl: String): String {
        val raw = "$sourceId|$mangaUrl"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun dir(context: Context): File = File(context.cacheDir, "chapter_cache").apply { mkdirs() }

    private fun fileFor(context: Context, key: String): File = File(dir(context), "$key.json")

    fun isFresh(data: CachedMangaChapters): Boolean {
        return data.fetchedAtMs > 0L && (System.currentTimeMillis() - data.fetchedAtMs) < STALE_MS
    }

    fun load(context: Context, sourceId: Long, mangaUrl: String): CachedMangaChapters? {
        if (mangaUrl.isBlank()) return null
        val key = cacheKey(sourceId, mangaUrl)
        memCache[key]?.let { return it }

        val file = fileFor(context, key)
        if (!file.exists() || file.length() == 0L) return null
        val parsed = runCatching { parse(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        memCache[key] = parsed
        return parsed
    }

    fun save(context: Context, sourceId: Long, mangaUrl: String, data: CachedMangaChapters) {
        if (mangaUrl.isBlank()) return
        val key = cacheKey(sourceId, mangaUrl)
        memCache[key] = data
        runCatching {
            val file = fileFor(context, key)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(serialize(data), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(serialize(data), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun clearAll(context: Context) {
        memCache.clear()
        runCatching { File(context.cacheDir, "chapter_cache").deleteRecursively() }
    }

    private fun serialize(data: CachedMangaChapters): String {
        val arr = JSONArray()
        for (ch in data.chapters) {
            arr.put(
                JSONObject()
                    .put("url", ch.url)
                    .put("name", ch.name)
                    .put("date", ch.date_upload)
                    .put("num", ch.chapter_number.toDouble())
                    .put("scan", ch.scanlator ?: "")
                    .put("memo", ch.memo?.toString() ?: "")
            )
        }
        return JSONObject()
            .put("fetchedAtMs", data.fetchedAtMs)
            .put("rawCount", data.rawCount)
            .put("desc", data.description ?: "")
            .put("thumb", data.thumbnailUrl ?: "")
            .put("chapters", arr)
            .toString()
    }

    private fun parse(raw: String): CachedMangaChapters {
        val root = JSONObject(raw)
        val arr = root.optJSONArray("chapters") ?: JSONArray()
        val list = ArrayList<SChapter>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ch = SChapter.create().apply {
                url = o.optString("url", "")
                name = o.optString("name", "")
                date_upload = o.optLong("date", 0L)
                chapter_number = o.optDouble("num", -1.0).toFloat()
                scanlator = o.optString("scan", "").ifBlank { null }
                val memoRaw = o.optString("memo", "")
                if (memoRaw.isNotBlank()) {
                    memo = runCatching {
                        Json.parseToJsonElement(memoRaw) as? JsonObject
                    }.getOrNull() ?: JsonObject(emptyMap())
                }
            }
            if (ch.url.isNotBlank()) list.add(ch)
        }
        return CachedMangaChapters(
            fetchedAtMs = root.optLong("fetchedAtMs", 0L),
            rawCount = root.optInt("rawCount", list.size),
            description = root.optString("desc", "").ifBlank { null },
            thumbnailUrl = root.optString("thumb", "").ifBlank { null },
            chapters = list
        )
    }
}
