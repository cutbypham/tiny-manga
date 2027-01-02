package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Pure-Kotlin white/black scanner margin auto-cropper for paged Japanese manga.
 * - Samples corners to detect white vs. near-black margin polarity.
 * - Uses luminance fuzz tolerance (15) + filled-pixel ratio threshold (1.5%)
 *   so JPEG dust specks and isolated page numbers do not halt cropping.
 * - Caps trim at 25% per side so sparse minimalist pages stay intact.
 * - Caches normalized RectF (0..1) per chapterKey|pageIndex.
 */
object BorderCropper {
    private const val MAX_CACHE_ENTRIES = 512
    private const val FUZZ = 18
    private const val MIN_FILLED_RATIO = 0.015f
    private const val MAX_TRIM_PER_SIDE = 0.25f
    private const val MIN_MEANINGFUL_TRIM = 0.012f
    private const val SCAN_TARGET_DIM = 220

    val FULL_RECT = RectF(0f, 0f, 1f, 1f)

    private val cache = ConcurrentHashMap<String, RectF>()

    fun cacheKey(chapterKey: String, pageIndex: Int): String = "$chapterKey|$pageIndex"

    fun getCached(chapterKey: String, pageIndex: Int): RectF? = cache[cacheKey(chapterKey, pageIndex)]

    fun clear() {
        cache.clear()
    }

    fun detectAndCache(chapterKey: String, pageIndex: Int, page: DecodedPage): RectF {
        val key = cacheKey(chapterKey, pageIndex)
        cache[key]?.let { return it }
        val rect = detect(page)
        if (cache.size >= MAX_CACHE_ENTRIES) cache.clear()
        cache[key] = rect
        return rect
    }

    private fun detect(page: DecodedPage): RectF {
        val bmp = page.tiles.firstOrNull()?.takeIf { !it.isRecycled } ?: return FULL_RECT
        if (page.tiles.size > 1) return FULL_RECT
        val srcW = bmp.width
        val srcH = bmp.height
        if (srcW < 64 || srcH < 64) return FULL_RECT

        val scale = (SCAN_TARGET_DIM.toFloat() / maxOf(srcW, srcH).toFloat()).coerceAtMost(1f)
        val w = (srcW * scale).toInt().coerceAtLeast(32)
        val h = (srcH * scale).toInt().coerceAtLeast(32)

        val small = if (scale < 0.99f) {
            runCatching { Bitmap.createScaledBitmap(bmp, w, h, true) }.getOrNull() ?: return FULL_RECT
        } else {
            bmp
        }

        try {
            val pixels = IntArray(w * h)
            small.getPixels(pixels, 0, w, 0, 0, w, h)

            fun luma(px: Int): Int {
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                return (r * 77 + g * 150 + b * 29) shr 8
            }

            // Sample 4 corners (small 3x3 patches) to detect margin polarity (white vs dark/black)
            val cornerSamples = ArrayList<Int>(36)
            val patch = 3.coerceAtMost(minOf(w, h))
            val origins = arrayOf(0 to 0, w - patch to 0, 0 to h - patch, w - patch to h - patch)
            for ((ox, oy) in origins) {
                for (dy in 0 until patch) {
                    val row = (oy + dy) * w
                    for (dx in 0 until patch) {
                        cornerSamples.add(luma(pixels[row + ox + dx]))
                    }
                }
            }
            val bgLuma = cornerSamples.average().toInt()
            // Only auto-crop clear white/paper (>= 215) or dark/black (<= 45) margins
            if (bgLuma in 46..214) return FULL_RECT

            val minRowInk = (w * MIN_FILLED_RATIO).toInt().coerceAtLeast(2)
            val minColInk = (h * MIN_FILLED_RATIO).toInt().coerceAtLeast(2)

            fun isInk(px: Int): Boolean = abs(luma(px) - bgLuma) > FUZZ

            val maxTop = (h * MAX_TRIM_PER_SIDE).toInt()
            val maxBottom = h - 1 - maxTop
            val maxLeft = (w * MAX_TRIM_PER_SIDE).toInt()
            val maxRight = w - 1 - maxLeft

            var top = 0
            while (top < maxTop) {
                var ink = 0
                val rowOff = top * w
                for (x in 0 until w) {
                    if (isInk(pixels[rowOff + x])) ink++
                }
                if (ink >= minRowInk) break
                top++
            }

            var bottom = h - 1
            while (bottom > maxBottom) {
                var ink = 0
                val rowOff = bottom * w
                for (x in 0 until w) {
                    if (isInk(pixels[rowOff + x])) ink++
                }
                if (ink >= minRowInk) break
                bottom--
            }

            var left = 0
            while (left < maxLeft) {
                var ink = 0
                for (y in top..bottom) {
                    if (isInk(pixels[y * w + left])) ink++
                }
                if (ink >= minColInk) break
                left++
            }

            var right = w - 1
            while (right > maxRight) {
                var ink = 0
                for (y in top..bottom) {
                    if (isInk(pixels[y * w + right])) ink++
                }
                if (ink >= minColInk) break
                right--
            }

            val l = (left.toFloat() / w).coerceIn(0f, MAX_TRIM_PER_SIDE)
            val t = (top.toFloat() / h).coerceIn(0f, MAX_TRIM_PER_SIDE)
            val r = ((right + 1).toFloat() / w).coerceIn(1f - MAX_TRIM_PER_SIDE, 1f)
            val b = ((bottom + 1).toFloat() / h).coerceIn(1f - MAX_TRIM_PER_SIDE, 1f)

            if (r - l < 0.5f || b - t < 0.5f) return FULL_RECT
            val trimmedAnything = l >= MIN_MEANINGFUL_TRIM ||
                (1f - r) >= MIN_MEANINGFUL_TRIM ||
                t >= MIN_MEANINGFUL_TRIM ||
                (1f - b) >= MIN_MEANINGFUL_TRIM
            return if (trimmedAnything) RectF(l, t, r, b) else FULL_RECT
        } finally {
            if (small !== bmp && !small.isRecycled) small.recycle()
        }
    }
}
