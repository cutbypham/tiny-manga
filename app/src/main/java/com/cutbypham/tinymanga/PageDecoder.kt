package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import java.io.File

data class DecodedPage(
    val tiles: List<Bitmap>,
    val totalWidth: Int,
    val totalHeight: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val sampleSize: Int
) {
    val byteCount: Int
        get() = tiles.sumOf { bmp ->
            if (bmp.isRecycled) 0
            else runCatching { bmp.allocationByteCount }.getOrElse { bmp.width * bmp.height * 4 }
        }

    val isValid: Boolean
        get() = tiles.isNotEmpty() && tiles.all { !it.isRecycled }
}

/**
 * Full-resolution ARGB_8888 page decoder that slices tall webtoon strips
 * vertically into GPU-friendly 1280px tiles for tile-per-item RecyclerView rendering.
 *
 * - Decodes directly from File when cached on disk (zero ByteArray copy).
 * - Uses O(1) BitmapRegionDecoder for tall JPEG strips (~4 MB peak RAM).
 * - Uses fast single-pass decode + in-RAM slice for tall WebP/PNG strips.
 */
object PageDecoder {
    private const val TILE_HEIGHT = 1280
    private const val MAX_SINGLE_HEIGHT = 3072
    private const val FALLBACK_MAX_HEIGHT = 4096
    private const val MAX_SINGLE_PASS_PIXELS = 32_000_000L

    private fun isJpegMime(mime: String?): Boolean =
        mime.equals("image/jpeg", ignoreCase = true) || mime.equals("image/jpg", ignoreCase = true)

    fun readBounds(file: File): Pair<Int, Int>? {
        if (!file.exists() || file.length() == 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            bounds.outWidth to bounds.outHeight
        } else null
    }

    fun readBounds(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            bounds.outWidth to bounds.outHeight
        } else null
    }

    fun readBounds(source: ComicSource, index: Int): Pair<Int, Int>? {
        source.getCachedPageFile(index)?.let { file ->
            readBounds(file)?.let { return it }
        }
        val bytes = runCatching { source.readPageBytes(index) }.getOrNull() ?: return null
        return readBounds(bytes)
    }

    fun decode(source: ComicSource, index: Int, targetWidth: Int): DecodedPage? {
        source.getCachedPageFile(index)?.let { file ->
            decodeFromFile(file, index, targetWidth)?.let { return it }
        }
        val bytes = runCatching { source.readPageBytes(index) }.getOrNull() ?: return null
        return decodeFromBytes(bytes, index, targetWidth)
    }

    private fun computeSample(srcWidth: Int, targetWidth: Int): Int {
        val maxDecodedWidth = (targetWidth * 2).coerceAtLeast(1440)
        var sample = 1
        while (srcWidth / (sample * 2) >= maxDecodedWidth || srcWidth / sample > 4096) {
            sample *= 2
        }
        return sample
    }

    fun decodeFromFile(file: File, index: Int, targetWidth: Int): DecodedPage? {
        val t0 = SystemClock.elapsedRealtime()
        if (!file.exists() || file.length() == 0L) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val srcWidth = bounds.outWidth
        val srcHeight = bounds.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) return null

        val sample = computeSample(srcWidth, targetWidth)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodedW = (srcWidth / sample).coerceAtLeast(1)
        val decodedH = (srcHeight / sample).coerceAtLeast(1)

        if (decodedH <= MAX_SINGLE_HEIGHT) {
            val bmp = runCatching { BitmapFactory.decodeFile(file.path, opts) }.getOrNull() ?: return null
            bmp.prepareToDraw()
            Log.i(
                "TinyMangaDecode",
                "Page $index: ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, file, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
            )
            return DecodedPage(listOf(bmp), bmp.width, bmp.height, srcWidth, srcHeight, sample)
        }

        // O(1) seekable JPEG region decode (low peak RAM)
        if (isJpegMime(bounds.outMimeType)) {
            decodeRegion(index, srcWidth, srcHeight, sample, opts, "region-jpeg", t0) {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(file.path, false)
            }?.let { return it }
        }

        // Fast single-pass decode + in-RAM vertical slice for WebP/PNG
        if (decodedW.toLong() * decodedH.toLong() <= MAX_SINGLE_PASS_PIXELS) {
            val sliced = sliceSinglePass(srcWidth, srcHeight, sample) {
                BitmapFactory.decodeFile(file.path, opts)
            }
            if (sliced != null) {
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${srcWidth}x${srcHeight} -> ${sliced.totalWidth}x${sliced.totalHeight} (${sliced.tiles.size} tiles, fast-slice-file, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                return sliced
            }
        }

        // Fallback region decoder for extreme strips
        decodeRegion(index, srcWidth, srcHeight, sample, opts, "region-file", t0) {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(file.path, false)
        }?.let { return it }

        var fallbackSample = sample
        while (srcHeight / fallbackSample > FALLBACK_MAX_HEIGHT) fallbackSample *= 2
        val fbOpts = BitmapFactory.Options().apply {
            inSampleSize = fallbackSample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = runCatching { BitmapFactory.decodeFile(file.path, fbOpts) }.getOrNull() ?: return null
        bmp.prepareToDraw()
        Log.i(
            "TinyMangaDecode",
            "Page $index: fallback-file ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, sample=$fallbackSample, ${SystemClock.elapsedRealtime() - t0}ms)"
        )
        return DecodedPage(listOf(bmp), bmp.width, bmp.height, srcWidth, srcHeight, fallbackSample)
    }

    fun decodeFromBytes(bytes: ByteArray, index: Int, targetWidth: Int): DecodedPage? {
        val t0 = SystemClock.elapsedRealtime()
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcWidth = bounds.outWidth
        val srcHeight = bounds.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) return null

        val sample = computeSample(srcWidth, targetWidth)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decodedW = (srcWidth / sample).coerceAtLeast(1)
        val decodedH = (srcHeight / sample).coerceAtLeast(1)

        if (decodedH <= MAX_SINGLE_HEIGHT) {
            val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull() ?: return null
            bmp.prepareToDraw()
            Log.i(
                "TinyMangaDecode",
                "Page $index: ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
            )
            return DecodedPage(listOf(bmp), bmp.width, bmp.height, srcWidth, srcHeight, sample)
        }

        if (isJpegMime(bounds.outMimeType)) {
            decodeRegion(index, srcWidth, srcHeight, sample, opts, "region-jpeg-bytes", t0) {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            }?.let { return it }
        }

        if (decodedW.toLong() * decodedH.toLong() <= MAX_SINGLE_PASS_PIXELS) {
            val sliced = sliceSinglePass(srcWidth, srcHeight, sample) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
            if (sliced != null) {
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${srcWidth}x${srcHeight} -> ${sliced.totalWidth}x${sliced.totalHeight} (${sliced.tiles.size} tiles, fast-slice, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                return sliced
            }
        }

        decodeRegion(index, srcWidth, srcHeight, sample, opts, "region", t0) {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        }?.let { return it }

        var fallbackSample = sample
        while (srcHeight / fallbackSample > FALLBACK_MAX_HEIGHT) fallbackSample *= 2
        val fbOpts = BitmapFactory.Options().apply {
            inSampleSize = fallbackSample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, fbOpts) }.getOrNull() ?: return null
        bmp.prepareToDraw()
        Log.i(
            "TinyMangaDecode",
            "Page $index: fallback ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, sample=$fallbackSample, ${SystemClock.elapsedRealtime() - t0}ms)"
        )
        return DecodedPage(listOf(bmp), bmp.width, bmp.height, srcWidth, srcHeight, fallbackSample)
    }

    private fun sliceSinglePass(
        srcWidth: Int,
        srcHeight: Int,
        sample: Int,
        decodeFull: () -> Bitmap?
    ): DecodedPage? = try {
        val full = decodeFull()
        if (full != null) {
            val outTiles = mutableListOf<Bitmap>()
            try {
                var y = 0
                while (y < full.height) {
                    val sliceH = TILE_HEIGHT.coerceAtMost(full.height - y)
                    val slice = Bitmap.createBitmap(full, 0, y, full.width, sliceH)
                    slice.prepareToDraw()
                    outTiles.add(slice)
                    y += sliceH
                }
                if (outTiles.isNotEmpty()) {
                    DecodedPage(outTiles, full.width, full.height, srcWidth, srcHeight, sample)
                } else null
            } finally {
                if (!full.isRecycled) full.recycle()
            }
        } else null
    } catch (_: Throwable) {
        null
    }

    private fun decodeRegion(
        index: Int,
        srcWidth: Int,
        srcHeight: Int,
        sample: Int,
        opts: BitmapFactory.Options,
        tag: String,
        t0: Long,
        createDecoder: () -> BitmapRegionDecoder?
    ): DecodedPage? {
        val tiles = mutableListOf<Bitmap>()
        val res = runCatching {
            val decoder = createDecoder() ?: error("BitmapRegionDecoder returned null")
            try {
                val step = TILE_HEIGHT * sample
                var y = 0
                var maxW = 0
                var totalH = 0
                while (y < srcHeight) {
                    val bottom = (y + step).coerceAtMost(srcHeight)
                    val tile = decoder.decodeRegion(Rect(0, y, srcWidth, bottom), opts)
                    if (tile != null) {
                        tile.prepareToDraw()
                        tiles.add(tile)
                        if (tile.width > maxW) maxW = tile.width
                        totalH += tile.height
                    }
                    y = bottom
                }
                if (tiles.isEmpty()) error("No tiles decoded")
                DecodedPage(tiles, maxW, totalH, srcWidth, srcHeight, sample)
            } finally {
                runCatching { decoder.recycle() }
            }
        }
        val page = res.getOrNull()
        if (page != null) {
            Log.i(
                "TinyMangaDecode",
                "Page $index: ${srcWidth}x${srcHeight} -> ${page.totalWidth}x${page.totalHeight} (${page.tiles.size} tiles, $tag, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
            )
            return page
        }
        tiles.forEach { if (!it.isRecycled) it.recycle() }
        return null
    }
}
