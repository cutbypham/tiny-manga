package com.cutbypham.tinymanga

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide RAM cache for decoded reader pages and measured page dimensions.
 * Keeps adjacent chapters and recently read pages instantly available across
 * chapter transitions and Activity restarts.
 */
object ReaderMemoryCache {
    private const val MAX_DIM_ENTRIES = 4000
    private val initialized = AtomicBoolean(false)

    @Volatile
    private var bitmapCache: LruCache<String, DecodedPage> = createCache(
        minOf((Runtime.getRuntime().maxMemory() / 1024 / 4).toInt(), 96 * 1024).coerceAtLeast(32 * 1024)
    )

    private fun createCache(maxSizeKb: Int): LruCache<String, DecodedPage> =
        object : LruCache<String, DecodedPage>(maxSizeKb) {
            override fun sizeOf(key: String, value: DecodedPage): Int =
                (value.byteCount / 1024).coerceAtLeast(1)
        }

    fun init(context: Context) {
        if (!initialized.compareAndSet(false, true)) return
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val totalMem = if (am != null) {
            am.getMemoryInfo(memInfo)
            memInfo.totalMem
        } else {
            0L
        }
        val gb = 1024L * 1024L * 1024L
        val targetKb = when {
            totalMem >= 8L * gb -> 256 * 1024
            totalMem >= 6L * gb -> 192 * 1024
            totalMem >= 4L * gb -> 144 * 1024
            totalMem >= 3L * gb -> 128 * 1024
            totalMem >= 2L * gb -> 96 * 1024
            else -> minOf((Runtime.getRuntime().maxMemory() / 1024 / 3).toInt(), 64 * 1024)
                .coerceAtLeast(32 * 1024)
        }
        bitmapCache = createCache(targetKb)
    }

    private val dimCache = ConcurrentHashMap<String, Long>()
    val hits = AtomicLong(0L)
    val misses = AtomicLong(0L)

    fun pageKey(chapterKey: String, pageIndex: Int, targetWidth: Int): String =
        "$chapterKey#$pageIndex#$targetWidth"

    fun dimKey(chapterKey: String, pageIndex: Int): String =
        "$chapterKey#$pageIndex"

    fun getPage(chapterKey: String, pageIndex: Int, targetWidth: Int): DecodedPage? {
        val key = pageKey(chapterKey, pageIndex, targetWidth)
        val cached = bitmapCache.get(key)
        if (cached != null) {
            if (cached.isValid) {
                hits.incrementAndGet()
                return cached
            }
            bitmapCache.remove(key)
        }
        misses.incrementAndGet()
        return null
    }

    fun putPage(chapterKey: String, pageIndex: Int, targetWidth: Int, page: DecodedPage) {
        if (!page.isValid) return
        bitmapCache.put(pageKey(chapterKey, pageIndex, targetWidth), page)
        putDimensions(chapterKey, pageIndex, page.srcWidth, page.srcHeight)
    }

    fun putDimensions(chapterKey: String, pageIndex: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (dimCache.size > MAX_DIM_ENTRIES) {
            dimCache.clear()
        }
        val packed = (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
        dimCache[dimKey(chapterKey, pageIndex)] = packed
    }

    fun hasDimensions(chapterKey: String, pageIndex: Int): Boolean =
        dimCache.containsKey(dimKey(chapterKey, pageIndex))

    fun getEstimatedHeight(chapterKey: String, pageIndex: Int, targetWidth: Int): Int? {
        if (targetWidth <= 0) return null
        val packed = dimCache[dimKey(chapterKey, pageIndex)] ?: return null
        val w = (packed ushr 32).toInt()
        val h = (packed and 0xFFFFFFFFL).toInt()
        if (w <= 0 || h <= 0) return null
        return ((h.toLong() * targetWidth) / w).toInt().coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                bitmapCache.evictAll()
            }
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
            }
        }
    }

    fun clear() {
        bitmapCache.evictAll()
        dimCache.clear()
        hits.set(0L)
        misses.set(0L)
    }
}
