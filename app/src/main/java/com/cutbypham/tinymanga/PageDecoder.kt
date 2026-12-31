package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.aomedia.avif.android.AvifDecoder
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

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
    private const val MAX_VALIDATED_FILES = 4096

    private data class FileStamp(val length: Long, val modified: Long)
    private val validatedFiles = ConcurrentHashMap<String, FileStamp>()

    /** Memoizes header validation per cached page file so hot paths skip repeated 64KB scans. */
    fun isValidImageFile(file: File): Boolean {
        if (!file.exists()) return false
        val length = file.length()
        if (length <= 0L) return false
        val stamp = FileStamp(length, file.lastModified())
        val path = file.absolutePath
        if (validatedFiles[path] == stamp) return true
        val ok = readBounds(file) != null
        if (ok) {
            if (validatedFiles.size >= MAX_VALIDATED_FILES) validatedFiles.clear()
            validatedFiles[path] = stamp
        }
        return ok
    }

    fun invalidateValidatedFile(file: File) {
        validatedFiles.remove(file.absolutePath)
    }

    /** Clear the header-validation memoization cache. */
    fun clearValidatedCache() {
        validatedFiles.clear()
    }

    private fun isJpegMime(mime: String?): Boolean =
        mime.equals("image/jpeg", ignoreCase = true) || mime.equals("image/jpg", ignoreCase = true)

    private fun isIsoBmff(bytes: ByteArray, len: Int): Boolean =
        len >= 12 &&
            bytes[4] == 'f'.code.toByte() &&
            bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() &&
            bytes[7] == 'p'.code.toByte()

    private fun matchesTag(b: ByteArray, limit: Int, off: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        off + 4 <= limit &&
            b[off] == c0.code.toByte() &&
            b[off + 1] == c1.code.toByte() &&
            b[off + 2] == c2.code.toByte() &&
            b[off + 3] == c3.code.toByte()

    fun isAvifBytes(bytes: ByteArray, len: Int = bytes.size): Boolean {
        if (!isIsoBmff(bytes, len)) return false
        val limit = minOf(len, bytes.size)
        val boxEnd = readBeInt(bytes, 0).coerceIn(12, minOf(limit, 128))
        if (matchesTag(bytes, limit, 8, 'a', 'v', 'i', 'f') || matchesTag(bytes, limit, 8, 'a', 'v', 'i', 's')) return true
        var off = 16
        while (off + 4 <= boxEnd) {
            if (matchesTag(bytes, limit, off, 'a', 'v', 'i', 'f') || matchesTag(bytes, limit, off, 'a', 'v', 'i', 's')) return true
            off += 4
        }
        return false
    }

    fun isAvifFile(file: File): Boolean = runCatching {
        FileInputStream(file).use { input ->
            val hdr = ByteArray(64)
            val n = input.read(hdr)
            n >= 12 && isAvifBytes(hdr, n)
        }
    }.getOrDefault(false)

    private fun readBeInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun readIspeBounds(bytes: ByteArray, len: Int = bytes.size): Pair<Int, Int>? {
        if (!isIsoBmff(bytes, len)) return null
        val limit = minOf(len - 16, 65536)
        var bestW = 0
        var bestH = 0
        var i = 4
        while (i <= limit) {
            if (bytes[i] == 'i'.code.toByte() &&
                bytes[i + 1] == 's'.code.toByte() &&
                bytes[i + 2] == 'p'.code.toByte() &&
                bytes[i + 3] == 'e'.code.toByte()
            ) {
                val boxSize = readBeInt(bytes, i - 4)
                if (boxSize in 20..64 && i + 16 <= len) {
                    val w = readBeInt(bytes, i + 8)
                    val h = readBeInt(bytes, i + 12)
                    if (w in 1..65535 && h in 1..200000) {
                        if (w.toLong() * h.toLong() > bestW.toLong() * bestH.toLong()) {
                            bestW = w
                            bestH = h
                        }
                    }
                }
            }
            i++
        }
        return if (bestW > 0 && bestH > 0) bestW to bestH else null
    }

    private fun readIspeBounds(file: File): Pair<Int, Int>? {
        return runCatching {
            FileInputStream(file).use { input ->
                val buf = ByteArray(65536)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                readIspeBounds(buf, total)
            }
        }.getOrNull()
    }

    private fun readFileToDirectBuffer(file: File): ByteBuffer? {
        val lenLong = file.length()
        if (lenLong <= 0L || lenLong > 64L * 1024L * 1024L) return null
        val len = lenLong.toInt()
        return runCatching {
            val buf = ByteBuffer.allocateDirect(len)
            FileInputStream(file).channel.use { ch ->
                while (buf.hasRemaining()) {
                    val n = ch.read(buf)
                    if (n <= 0) break
                }
            }
            buf.flip()
            if (buf.remaining() < 12) null else buf
        }.getOrNull()
    }

    private fun bytesToDirectBuffer(bytes: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(bytes.size).apply {
            put(bytes)
            flip()
        }

    private fun decodeAvifDirect(
        buf: ByteBuffer,
        index: Int,
        targetWidth: Int,
        tag: String,
        t0: Long
    ): DecodedPage? {
        return runCatching {
            val len = buf.remaining()
            if (len < 12) return@runCatching null
            buf.position(0)
            if (!AvifDecoder.isAvifImage(buf)) return@runCatching null
            buf.position(0)
            val info = AvifDecoder.Info()
            if (!AvifDecoder.getInfo(buf, len, info) || info.width <= 0 || info.height <= 0) {
                return@runCatching null
            }
            var sample = computeSample(info.width, targetWidth)
            while ((info.width.toLong() / sample) * (info.height.toLong() / sample) > MAX_SINGLE_PASS_PIXELS) {
                sample *= 2
            }
            val outW = (info.width / sample).coerceAtLeast(1)
            val outH = (info.height / sample).coerceAtLeast(1)
            val full = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            buf.position(0)
            var ok = AvifDecoder.decode(buf, len, full)
            if (!ok) {
                buf.position(0)
                ok = AvifDecoder.decode(buf, len, full, 2)
            }
            if (!ok) {
                if (!full.isRecycled) full.recycle()
                return@runCatching null
            }
            if (full.height <= MAX_SINGLE_HEIGHT) {
                full.prepareToDraw()
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${info.width}x${info.height} -> ${full.width}x${full.height} (1 tile, $tag, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                return@runCatching DecodedPage(listOf(full), full.width, full.height, info.width, info.height, sample)
            }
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
                if (outTiles.isEmpty()) return@runCatching null
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${info.width}x${info.height} -> ${full.width}x${full.height} (${outTiles.size} tiles, $tag, sample=$sample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                DecodedPage(outTiles, full.width, full.height, info.width, info.height, sample)
            } finally {
                if (!full.isRecycled) full.recycle()
            }
        }.onFailure { err ->
            Log.w("TinyMangaDecode", "libavif($tag) failed page $index: ${err.javaClass.simpleName}: ${err.message}")
        }.getOrNull()
    }

    fun decodeAvifBitmap(
        bytes: ByteArray,
        targetWidth: Int,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        if (!isIsoBmff(bytes, bytes.size)) return null
        return runCatching {
            val buf = bytesToDirectBuffer(bytes)
            val len = buf.remaining()
            if (len < 12) return@runCatching null
            buf.position(0)
            if (!AvifDecoder.isAvifImage(buf)) return@runCatching null
            buf.position(0)
            val info = AvifDecoder.Info()
            if (!AvifDecoder.getInfo(buf, len, info) || info.width <= 0 || info.height <= 0) {
                return@runCatching null
            }
            val decodeTarget = targetWidth.coerceAtLeast(96)
            var sample = 1
            while (info.width / (sample * 2) >= decodeTarget) sample *= 2
            val outW = (info.width / sample).coerceAtLeast(1)
            val outH = (info.height / sample).coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(outW, outH, config)
            buf.position(0)
            var ok = AvifDecoder.decode(buf, len, bmp)
            if (!ok) {
                buf.position(0)
                ok = AvifDecoder.decode(buf, len, bmp, 2)
            }
            if (!ok) {
                if (!bmp.isRecycled) bmp.recycle()
                return@runCatching null
            }
            bmp
        }.onFailure { err ->
            Log.w("TinyMangaDecode", "libavif bitmap failed: ${err.javaClass.simpleName}: ${err.message}")
        }.getOrNull()
    }

    private fun decodeWithImageDecoder(
        source: ImageDecoder.Source,
        index: Int,
        targetWidth: Int,
        tag: String,
        t0: Long
    ): DecodedPage? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return runCatching {
            var srcW = 0
            var srcH = 0
            var appliedSample = 1
            val full = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                srcW = info.size.width
                srcH = info.size.height
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
                var sample = computeSample(srcW, targetWidth)
                while ((srcW.toLong() / sample) * (srcH.toLong() / sample) > MAX_SINGLE_PASS_PIXELS) {
                    sample *= 2
                }
                appliedSample = sample
                if (sample > 1) decoder.setTargetSampleSize(sample)
            }
            val realSrcW = srcW.coerceAtLeast(full.width)
            val realSrcH = srcH.coerceAtLeast(full.height)
            if (full.height <= MAX_SINGLE_HEIGHT) {
                full.prepareToDraw()
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${realSrcW}x${realSrcH} -> ${full.width}x${full.height} (1 tile, $tag, sample=$appliedSample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                return@runCatching DecodedPage(listOf(full), full.width, full.height, realSrcW, realSrcH, appliedSample)
            }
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
                if (outTiles.isEmpty()) return@runCatching null
                Log.i(
                    "TinyMangaDecode",
                    "Page $index: ${realSrcW}x${realSrcH} -> ${full.width}x${full.height} (${outTiles.size} tiles, $tag, sample=$appliedSample, ${SystemClock.elapsedRealtime() - t0}ms)"
                )
                DecodedPage(outTiles, full.width, full.height, realSrcW, realSrcH, appliedSample)
            } finally {
                if (!full.isRecycled) full.recycle()
            }
        }.onFailure { err ->
            Log.w("TinyMangaDecode", "ImageDecoder($tag) failed page $index: ${err.javaClass.simpleName}: ${err.message}")
        }.getOrNull()
    }

    fun readBounds(file: File): Pair<Int, Int>? {
        if (!file.exists() || file.length() == 0L) return null
        if (isAvifFile(file)) readIspeBounds(file)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            return bounds.outWidth to bounds.outHeight
        }
        return readIspeBounds(file)
    }

    fun readBounds(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.isEmpty()) return null
        if (isIsoBmff(bytes, bytes.size)) readIspeBounds(bytes)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            return bounds.outWidth to bounds.outHeight
        }
        return readIspeBounds(bytes)
    }

    fun readBounds(source: ComicSource, index: Int): Pair<Int, Int>? {
        source.getCachedPageFile(index)?.let { file ->
            readBounds(file)?.let { return it }
        }
        if (source.hasFileCache) return null
        val bytes = runCatching { source.readPageBytes(index) }.getOrNull() ?: return null
        return readBounds(bytes)
    }

    fun decode(source: ComicSource, index: Int, targetWidth: Int): DecodedPage? {
        if (source.hasFileCache) {
            val file = source.getCachedPageFile(index) ?: return null
            return decodeFromFile(file, index, targetWidth)
        }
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

        // Ensure libavif is attempted at most once per decode call (avoids double-decoding corrupt AVIF).
        var avifTried = false
        fun tryAvif(buf: ByteBuffer?, tag: String): DecodedPage? {
            if (avifTried || buf == null) return null
            avifTried = true
            return decodeAvifDirect(buf, index, targetWidth, tag, t0)
        }

        if (isAvifFile(file)) {
            readFileToDirectBuffer(file)?.let { buf ->
                tryAvif(buf, "libavif-file")?.let { return it }
            }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val srcWidth = bounds.outWidth
        val srcHeight = bounds.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) {
            readFileToDirectBuffer(file)?.let { buf ->
                tryAvif(buf, "libavif-file")?.let { return it }
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(ImageDecoder.createSource(file), index, targetWidth, "imagedecoder-file", t0)
            } else null
        }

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
        val bmp = runCatching { BitmapFactory.decodeFile(file.path, fbOpts) }.getOrNull()
        if (bmp == null) {
            readFileToDirectBuffer(file)?.let { buf ->
                tryAvif(buf, "libavif-file-fb")?.let { return it }
            }
            if (!isAvifFile(file) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(ImageDecoder.createSource(file), index, targetWidth, "imagedecoder-file-fb", t0)?.let { return it }
            }
            return null
        }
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

        // Ensure libavif is attempted at most once per decode call.
        var avifTried = false
        fun tryAvifBytes(tag: String): DecodedPage? {
            if (avifTried) return null
            avifTried = true
            return decodeAvifDirect(bytesToDirectBuffer(bytes), index, targetWidth, tag, t0)
        }

        if (isAvifBytes(bytes)) {
            tryAvifBytes("libavif-bytes")?.let { return it }
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val srcWidth = bounds.outWidth
        val srcHeight = bounds.outHeight
        if (srcWidth <= 0 || srcHeight <= 0) {
            if (isIsoBmff(bytes, bytes.size)) {
                tryAvifBytes("libavif-bytes")?.let { return it }
            }
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), index, targetWidth, "imagedecoder-bytes", t0)
            } else null
        }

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
        val bmp = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, fbOpts) }.getOrNull()
        if (bmp == null) {
            tryAvifBytes("libavif-bytes-fb")?.let { return it }
            if (!isAvifBytes(bytes) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                decodeWithImageDecoder(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), index, targetWidth, "imagedecoder-bytes-fb", t0)?.let { return it }
            }
            return null
        }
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
            } catch (t: Throwable) {
                // Recycle any partially-allocated tiles on OOM / failure mid-slice.
                outTiles.forEach { if (!it.isRecycled) it.recycle() }
                if (!full.isRecycled) full.recycle()
                throw t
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
