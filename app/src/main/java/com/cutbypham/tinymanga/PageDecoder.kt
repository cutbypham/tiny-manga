package com.cutbypham.tinymanga

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream

/**
 * Safe bitmap decoder that bounds-checks and downsamples tall webtoon strips
 * using RGB_565 to avoid OOM crashes and keep scrolling smooth.
 */
object PageDecoder {
    private const val MAX_TEXTURE_HEIGHT = 4096

    fun decode(source: ComicSource, index: Int, targetWidth: Int): Bitmap? {
        val bytes = runCatching {
            source.openPageStream(index)?.use { it.readBytes() }
        }.getOrNull() ?: return null

        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeStream(ByteArrayInputStream(bytes), null, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sampleSize = calculateInSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            reqWidth = targetWidth.coerceAtLeast(480),
            maxHeight = MAX_TEXTURE_HEIGHT
        )

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching {
            BitmapFactory.decodeStream(ByteArrayInputStream(bytes), null, opts)
        }.getOrNull()
    }

    private fun calculateInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int,
        maxHeight: Int
    ): Int {
        var sample = 1
        while (srcWidth / (sample * 2) >= reqWidth) {
            sample *= 2
        }
        while (srcHeight / sample > maxHeight) {
            sample *= 2
        }
        return sample
    }
}
