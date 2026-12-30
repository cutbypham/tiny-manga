package com.cutbypham.tinymanga

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight memory + disk cache for manga cover thumbnails & streamed pages.
 * Automatically trims oldest files when exceeding maxBytes.
 */
object ImageCache {
    private const val MAX_CACHE_BYTES = 128L * 1024L * 1024L // 128 MB
    private val writesSinceTrim = AtomicInteger(0)

    private val coverMemCache = object : LruCache<String, Bitmap>(
        minOf((Runtime.getRuntime().maxMemory() / 1024 / 10).toInt(), 16 * 1024).coerceAtLeast(2048)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun dir(context: Context, bucket: String): File {
        return File(context.cacheDir, "img_cache/$bucket").apply { mkdirs() }
    }

    private fun keyFile(context: Context, bucket: String, url: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir(context, bucket), hash)
    }

    fun getBytes(context: Context, bucket: String, url: String): ByteArray? {
        val file = keyFile(context, bucket, url)
        if (!file.exists() || file.length() == 0L) return null
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > 3_600_000L) {
            file.setLastModified(now)
        }
        return runCatching { file.readBytes() }.getOrNull()
    }

    fun putBytes(context: Context, bucket: String, url: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        runCatching {
            val file = keyFile(context, bucket, url)
            file.writeBytes(bytes)
            if (writesSinceTrim.incrementAndGet() >= 25) {
                writesSinceTrim.set(0)
                trimIfNeeded(context)
            }
        }
    }

    fun getMemoryCover(url: String): Bitmap? {
        if (url.isBlank()) return null
        return coverMemCache.get(url)?.takeIf { !it.isRecycled }
    }

    fun loadCoverBitmap(
        context: Context,
        url: String,
        targetWidth: Int = 480,
        client: okhttp3.OkHttpClient = NetworkHelper.client,
        headers: okhttp3.Headers? = null
    ): Bitmap? {
        coverMemCache.get(url)?.takeIf { !it.isRecycled }?.let { return it }

        val cached = getBytes(context, "covers", url)
        val bytes = cached ?: runCatching {
            val builder = Request.Builder().url(url)
            if (headers != null) {
                builder.headers(headers)
            } else {
                builder.header("User-Agent", NetworkHelper.default.defaultUserAgent)
            }
            client.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            }
        }.getOrNull()?.also { putBytes(context, "covers", url, it) } ?: return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null

        val decodeTarget = targetWidth.coerceAtLeast(96)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= decodeTarget) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }
            .getOrNull()
            ?.also { coverMemCache.put(url, it) }
    }

    fun cacheSizeBytes(context: Context): Long {
        val dirs = listOf("img_cache", "chapter_cache", "pagelist_cache")
        var total = 0L
        for (name in dirs) {
            val root = File(context.cacheDir, name)
            if (root.exists()) {
                total += root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
        }
        return total
    }

    fun clearAll(context: Context) {
        coverMemCache.evictAll()
        PageListCache.clearAll(context)
        runCatching {
            File(context.cacheDir, "img_cache").deleteRecursively()
        }
    }

    private fun trimIfNeeded(context: Context) {
        val root = File(context.cacheDir, "img_cache")
        if (!root.exists()) return
        val files = root.walkTopDown().filter { it.isFile }.sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_CACHE_BYTES) break
            total -= f.length()
            runCatching { f.delete() }
        }
    }
}
