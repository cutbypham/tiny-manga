package com.cutbypham.tinymanga

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight memory + disk cache for manga cover thumbnails & streamed pages.
 * Automatically trims oldest files asynchronously when exceeding maxBytes.
 */
object ImageCache {
    private const val MAX_COVERS_BYTES = 64L * 1024L * 1024L // 64 MB dedicated covers
    private const val MAX_PAGES_BYTES = 512L * 1024L * 1024L // 512 MB reader pages
    private const val TRIM_WRITE_INTERVAL = 40
    const val TOTAL_CAP_MB = 576
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val writesSinceTrim = ConcurrentHashMap<String, AtomicInteger>()
    private val trimRunning = AtomicBoolean(false)
    private val trimExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-cache-trim"))
    private val coverLocks = Array(64) { Any() }
    private val fetchLocks = Array(128) { Any() }
    private val dirCache = ConcurrentHashMap<String, File>()

    /** Shared per-URL lock so prefetchers, detail prewarm, and the reader never download the same page twice. */
    internal fun fetchLock(url: String): Any =
        fetchLocks[(url.hashCode() and 0x7fffffff) % fetchLocks.size]
    private val sha256Local = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }

    private val coverMemCache = object : LruCache<String, Bitmap>(
        minOf((Runtime.getRuntime().maxMemory() / 1024 / 10).toInt(), 16 * 1024).coerceAtLeast(2048)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private fun dir(context: Context, bucket: String): File {
        return dirCache.getOrPut(bucket) {
            File(context.cacheDir, "img_cache/$bucket").apply { mkdirs() }
        }
    }

    private fun keyFile(context: Context, bucket: String, url: String): File {
        val md = sha256Local.get()!!
        md.reset()
        val digest = md.digest(url.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return File(dir(context, bucket), String(chars))
    }

    fun hasBytes(context: Context, bucket: String, url: String): Boolean {
        val file = keyFile(context, bucket, url)
        return file.exists() && file.length() > 0L
    }

    fun delete(context: Context, bucket: String, url: String) {
        if (url.isBlank()) return
        runCatching {
            val file = keyFile(context, bucket, url)
            PageDecoder.invalidateValidatedFile(file)
            file.delete()
        }
    }

    fun getFile(context: Context, bucket: String, url: String): File? {
        val file = keyFile(context, bucket, url)
        if (!file.exists() || file.length() == 0L) return null
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > 3_600_000L) {
            file.setLastModified(now)
        }
        return file
    }

    fun getBytes(context: Context, bucket: String, url: String): ByteArray? {
        val file = getFile(context, bucket, url) ?: return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    fun putBytes(context: Context, bucket: String, url: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        runCatching {
            val file = keyFile(context, bucket, url)
            // Unique temp name to avoid races when two threads write the same key concurrently.
            val tmp = File(file.parentFile, "${file.name}.${Thread.currentThread().id}.${System.nanoTime()}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
            PageDecoder.invalidateValidatedFile(file)
            val counter = writesSinceTrim.getOrPut(bucket) { AtomicInteger(0) }
            if (counter.incrementAndGet() >= TRIM_WRITE_INTERVAL && trimRunning.compareAndSet(false, true)) {
                counter.set(0)
                val appCtx = context.applicationContext
                val targetBucket = bucket
                trimExecutor.execute {
                    try {
                        trimBucket(appCtx, targetBucket)
                    } finally {
                        trimRunning.set(false)
                    }
                }
            }
        }
    }

    fun getMemoryCover(url: String): Bitmap? {
        if (url.isBlank()) return null
        return coverMemCache.get(url)?.takeIf { !it.isRecycled }
    }

    /**
     * Disk-only pre-decode of a cover thumbnail into RAM (zero network I/O).
     * Used during app startup so first-frame Library covers hit memory immediately.
     */
    fun prewarmDiskCover(context: Context, url: String, targetWidth: Int = 480) {
        if (url.isBlank()) return
        if (coverMemCache.get(url)?.takeIf { !it.isRecycled } != null) return
        val bytes = getBytes(context, "covers", url) ?: return
        val bmp = decodeCoverBytes(bytes, targetWidth) ?: return
        bmp.prepareToDraw()
        val lock = coverLocks[url.hashCode() and 63]
        synchronized(lock) {
            if (coverMemCache.get(url)?.takeIf { !it.isRecycled } == null) {
                coverMemCache.put(url, bmp)
            }
        }
    }

    private fun decodeCoverBytes(bytes: ByteArray, targetWidth: Int): Bitmap? {
        val decodeTarget = targetWidth.coerceAtLeast(96)
        val isAvif = PageDecoder.isAvifBytes(bytes)
        var decoded: Bitmap? = null
        if (isAvif) {
            decoded = PageDecoder.decodeAvifBitmap(bytes, decodeTarget, Bitmap.Config.RGB_565)
        } else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth > 0) {
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= decodeTarget) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
            }
        }
        if (decoded == null && isAvif) {
            decoded = PageDecoder.decodeAvifBitmap(bytes, decodeTarget, Bitmap.Config.RGB_565)
        }
        if (decoded == null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            decoded = runCatching {
                val src = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
                android.graphics.ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    var s = 1
                    while (info.size.width / (s * 2) >= decodeTarget) s *= 2
                    if (s > 1) decoder.setTargetSampleSize(s)
                }
            }.getOrNull()
        }
        return decoded
    }

    fun loadCoverBitmap(
        context: Context,
        url: String,
        targetWidth: Int = 480,
        client: okhttp3.OkHttpClient = NetworkHelper.client,
        headers: okhttp3.Headers? = null
    ): Bitmap? = loadCoverBitmapLazy(context, url, targetWidth) { client to headers }

    fun loadCoverBitmapLazy(
        context: Context,
        url: String,
        targetWidth: Int = 480,
        networkProvider: () -> Pair<okhttp3.OkHttpClient, okhttp3.Headers?>
    ): Bitmap? {
        coverMemCache.get(url)?.takeIf { !it.isRecycled }?.let { return it }

        val lock = coverLocks[url.hashCode() and 63]
        synchronized(lock) {
            coverMemCache.get(url)?.takeIf { !it.isRecycled }?.let { return it }
            return loadCoverBitmapLocked(context, url, targetWidth, networkProvider)
        }
    }

    private fun loadCoverBitmapLocked(
        context: Context,
        url: String,
        targetWidth: Int,
        networkProvider: () -> Pair<okhttp3.OkHttpClient, okhttp3.Headers?>
    ): Bitmap? {

        val cached = getBytes(context, "covers", url)
        val bytes = cached ?: run {
            val (client, headers) = networkProvider()
            runCatching {
                val builder = Request.Builder().url(url)
                if (headers != null) {
                    builder.headers(headers)
                } else {
                    builder.header("User-Agent", NetworkHelper.default.defaultUserAgent)
                }
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        android.util.Log.w("TinyMangaCover", "Cover HTTP ${resp.code} for $url")
                        return@use null
                    }
                    resp.body?.bytes()
                }
            }.onFailure { err ->
                android.util.Log.w("TinyMangaCover", "Cover fetch failed for $url: ${err.javaClass.simpleName}: ${err.message}")
            }.getOrNull() ?: runCatching {
                val fallback = Request.Builder()
                    .url(url)
                    .header("User-Agent", NetworkHelper.default.defaultUserAgent)
                    .build()
                NetworkHelper.client.newCall(fallback).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        android.util.Log.w("TinyMangaCover", "Cover fallback HTTP ${resp.code} for $url")
                        return@use null
                    }
                    resp.body?.bytes()
                }
            }.getOrNull()
        }
        if (bytes == null) return null

        val decoded = decodeCoverBytes(bytes, targetWidth)
        if (decoded == null) {
            // Decode failed — delete unconditionally so no corrupt/HTML payload persists on disk.
            if (cached == null) {
                runCatching { keyFile(context, "covers", url).delete() }
            }
            android.util.Log.w("TinyMangaCover", "Cover decode failed (${bytes.size}B) for $url")
            return null
        }
        // Only persist to disk after decode succeeds (prevents poisoned cache).
        if (cached == null) putBytes(context, "covers", url, bytes)
        decoded.prepareToDraw()
        coverMemCache.put(url, decoded)
        return decoded
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> coverMemCache.evictAll()
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> coverMemCache.trimToSize(coverMemCache.maxSize() / 2)
        }
    }

    fun cacheSizeBytes(context: Context): Long {
        val dirs = listOf("img_cache", "chapter_cache", "pagelist_cache", "browse_cache", "ext_apks", "dl_tmp")
        var total = 0L
        for (name in dirs) {
            val root = File(context.cacheDir, name)
            if (root.exists()) {
                total += root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }
        }
        return total
    }

    fun cleanupTempApks(context: Context, maxAgeMs: Long = 10L * 60L * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        for (name in listOf("ext_apks", "dl_tmp")) {
            val dir = File(context.cacheDir, name)
            if (!dir.exists()) continue
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    runCatching { f.delete() }
                }
            }
        }
    }

    fun clearAll(context: Context) {
        coverMemCache.evictAll()
        dirCache.clear()
        ReaderMemoryCache.clear()
        PageListCache.clearAll(context)
        BrowseCache.clearAll(context)
        ChapterCache.clearAll(context)
        PageDecoder.clearValidatedCache()
        // Delete directories first, then clear caches.
        runCatching { File(context.cacheDir, "img_cache").deleteRecursively() }
        runCatching { File(context.cacheDir, "ext_apks").deleteRecursively() }
        runCatching { File(context.cacheDir, "dl_tmp").deleteRecursively() }
        runCatching { File(context.cacheDir, "cbz_tmp").deleteRecursively() }
        // Sweep orphan comic_*.cbz temp files at cacheDir root.
        context.cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("comic_") && f.name.endsWith(".cbz")) {
                runCatching { f.delete() }
            }
        }
    }

    private fun trimBucket(context: Context, bucket: String) {
        val maxBytes = when (bucket) {
            "pages" -> MAX_PAGES_BYTES
            "covers" -> MAX_COVERS_BYTES
            else -> MAX_COVERS_BYTES
        }
        val folder = dir(context, bucket)
        val files = folder.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val targetBytes = (maxBytes * 9L) / 10L
        for (f in files.sortedBy { it.lastModified() }) {
            if (total <= targetBytes) break
            total -= f.length()
            runCatching { f.delete() }
        }
    }
}
