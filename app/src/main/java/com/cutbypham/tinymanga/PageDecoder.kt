package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log

data class DecodedPage(
    val tiles: List<Bitmap>,
    val totalWidth: Int,
    val totalHeight: Int,
    val srcWidth: Int,
    val srcHeight: Int,
    val sampleSize: Int
) {
    val byteCount: Int
        get() = tiles.sumOf { if (it.isRecycled) 0 else it.allocationByteCount }

    val isValid: Boolean
        get() = tiles.isNotEmpty() && tiles.all { !it.isRecycled }
}

/**
 * Full-resolution ARGB_8888 page decoder that slices tall webtoon strips
 * vertically into GPU-safe tiles (<=2048px).
 *
 * Uses a fast single-pass `BitmapFactory.decodeByteArray` + in-RAM slicing for
 * strips up to 32M decoded pixels to avoid WebP's slow O(N^2) repeated scans
 * inside `BitmapRegionDecoder`.
 */
object PageDecoder {
    private const val TILE_HEIGHT = 2048
    private const val MAX_SINGLE_HEIGHT = 3072
    private const val FALLBACK_MAX_HEIGHT = 4096
    private const val MAX_SINGLE_PASS_PIXELS = 32_000_000L

    fun decode(source: ComicSource, index: Int, targetWidth: Int): DecodedPage? {
        val t0 = SystemClock.elapsedRealtime()
        val bytes = runCatching {
            source.readPageBytes(index)
        }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null

        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcWidth = bounds.outWidth
        val srcHeight = bounds.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) return null

        // Downsample only by width so tall webtoon strips keep full native horizontal resolution.
        val maxDecodedWidth = (targetWidth * 2).coerceAtLeast(1440)
        var sample = 1
        while (srcWidth / (sample * 2) >= maxDecodedWidth) {
            sample *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decodedW = (srcWidth / sample).coerceAtLeast(1)
        val decodedH = (srcHeight / sample).coerceAtLeast(1)

        if (decodedH <= MAX_SINGLE_HEIGHT) {
            val bmp = runCatching {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }.getOrNull() ?: return null
            Log.i(
                "TinyMangaDecode",
                "Page $index: ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
            )
            return DecodedPage(
                tiles = listOf(bmp),
                totalWidth = bmp.width,
                totalHeight = bmp.height,
                srcWidth = srcWidth,
                srcHeight = srcHeight,
                sampleSize = sample
            )
        }

        // Fast single-pass decode + in-RAM vertical slice (25x faster on tall WebP strips)
        if (decodedW.toLong() * decodedH.toLong() <= MAX_SINGLE_PASS_PIXELS) {
            val sliced = try {
                val full = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                if (full != null) {
                    val outTiles = mutableListOf<Bitmap>()
                    try {
                        var y = 0
                        while (y < full.height) {
                            val sliceH = (TILE_HEIGHT).coerceAtMost(full.height - y)
                            outTiles.add(Bitmap.createBitmap(full, 0, y, full.width, sliceH))
                            y += sliceH
                        }
                        if (outTiles.isNotEmpty()) {
                            DecodedPage(
                                tiles = outTiles,
                                totalWidth = full.width,
                                totalHeight = full.height,
                                srcWidth = srcWidth,
                                srcHeight = srcHeight,
                                sampleSize = sample
                            )
                        } else null
                    } finally {
                        if (!full.isRecycled) full.recycle()
                    }
                } else null
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Throwable) {
                null
            }
            if (sliced != null) {
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${srcWidth}x${srcHeight} -> ${sliced.totalWidth}x${sliced.totalHeight} (${sliced.tiles.size} tiles, fast-slice, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                return sliced
            }
        }

        // Fallback for extreme >32M pixel strips: BitmapRegionDecoder
        val tiles = mutableListOf<Bitmap>()
        val tiledRes = runCatching {
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
                ?: error("BitmapRegionDecoder returned null")
            try {
                val step = TILE_HEIGHT * sample
                var y = 0
                var maxW = 0
                var totalH = 0
                while (y < srcHeight) {
                    val bottom = (y + step).coerceAtMost(srcHeight)
                    val tile = decoder.decodeRegion(Rect(0, y, srcWidth, bottom), opts)
                    if (tile != null) {
                        tiles.add(tile)
                        if (tile.width > maxW) maxW = tile.width
                        totalH += tile.height
                    }
                    y = bottom
                }
                if (tiles.isEmpty()) error("No tiles decoded")
                DecodedPage(
                    tiles = tiles,
                    totalWidth = maxW,
                    totalHeight = totalH,
                    srcWidth = srcWidth,
                    srcHeight = srcHeight,
                    sampleSize = sample
                )
            } finally {
                runCatching { decoder.recycle() }
            }
        }

        val page = tiledRes.getOrNull()
        if (page != null) {
            Log.i(
                "TinyMangaDecode",
                "Page $index: ${srcWidth}x${srcHeight} -> ${page.totalWidth}x${page.totalHeight} (${page.tiles.size} tiles, region, sample=${page.sampleSize}, ${SystemClock.elapsedRealtime() - t0}ms)"
            )
            return page
        }

        tiles.forEach { if (!it.isRecycled) it.recycle() }
        Log.w("TinyMangaDecode", "Page $index: tiled decode failed, using fallback", tiledRes.exceptionOrNull())

        var fallbackSample = sample
        while (srcHeight / fallbackSample > FALLBACK_MAX_HEIGHT) {
            fallbackSample *= 2
        }
        val fbOpts = BitmapFactory.Options().apply {
            inSampleSize = fallbackSample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, fbOpts)
        }.getOrNull() ?: return null
        Log.i(
            "TinyMangaDecode",
            "Page $index: fallback ${srcWidth}x${srcHeight} -> ${bmp.width}x${bmp.height} (1 tile, sample=$fallbackSample, ${SystemClock.elapsedRealtime() - t0}ms)"
        )
        return DecodedPage(
            tiles = listOf(bmp),
            totalWidth = bmp.width,
            totalHeight = bmp.height,
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            sampleSize = fallbackSample
        )
    }
}
