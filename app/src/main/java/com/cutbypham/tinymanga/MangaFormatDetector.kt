package com.cutbypham.tinymanga

import android.graphics.Color
import java.util.Locale

/**
 * Pure-Kotlin detector that decides whether a newly-opened title should start in
 * Paged RTL (Japanese manga) or Vertical (webtoon/manhwa) mode.
 *
 * Tier 1: Genre/tag metadata from ChapterCache.
 * Tier 2: Page aspect ratio + fast 16x16 color-saturation sampling on first 2-3 pages.
 */
object MangaFormatDetector {

    data class PageSignal(
        val aspectRatio: Float,
        val isWideSpread: Boolean,
        val isTallStrip: Boolean,
        val colorfulRatio: Float
    )

    private val WEBTOON_KEYWORDS = listOf(
        "webtoon",
        "manhwa",
        "manhua",
        "long strip",
        "longstrip",
        "web comic",
        "webcomic",
        "full color",
        "vertical"
    )

    private val MANGA_KEYWORDS = listOf(
        "manga",
        "doujinshi",
        "oneshot",
        "one-shot",
        "one shot",
        "4-koma",
        "yonkoma"
    )

    fun detectFromGenres(genres: List<String>): String? {
        if (genres.isEmpty()) return null
        val normalized = genres.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        if (normalized.isEmpty()) return null

        if (normalized.any { tag -> WEBTOON_KEYWORDS.any { kw -> tag.contains(kw) } }) {
            return ProgressStore.MODE_VERTICAL
        }
        if (normalized.any { tag -> MANGA_KEYWORDS.any { kw -> tag.contains(kw) } }) {
            return ProgressStore.MODE_RTL
        }
        return null
    }

    fun analyzePage(page: DecodedPage): PageSignal {
        val w = page.srcWidth.coerceAtLeast(1)
        val h = page.srcHeight.coerceAtLeast(1)
        val aspectRatio = h.toFloat() / w.toFloat()
        val isWideSpread = w > h * 1.15f
        val isTallStrip = aspectRatio > 2.1f || page.tiles.size > 1

        var colorfulRatio = 0f
        val bmp = page.tiles.firstOrNull()?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
        if (bmp != null) {
            val grid = 16
            var colorful = 0
            var sampled = 0
            val bw = bmp.width
            val bh = bmp.height
            for (gy in 0 until grid) {
                val y = ((gy + 0.5f) * bh / grid).toInt().coerceIn(0, bh - 1)
                for (gx in 0 until grid) {
                    val x = ((gx + 0.5f) * bw / grid).toInt().coerceIn(0, bw - 1)
                    val px = bmp.getPixel(x, y)
                    val r = Color.red(px)
                    val g = Color.green(px)
                    val b = Color.blue(px)
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    if (maxC - minC > 28) colorful++
                    sampled++
                }
            }
            if (sampled > 0) {
                colorfulRatio = colorful.toFloat() / sampled.toFloat()
            }
        }

        return PageSignal(
            aspectRatio = aspectRatio,
            isWideSpread = isWideSpread,
            isTallStrip = isTallStrip,
            colorfulRatio = colorfulRatio
        )
    }

    fun decideFromPages(signals: List<PageSignal>, totalPageCount: Int): String? {
        val minSamples = minOf(2, totalPageCount.coerceAtLeast(1))
        if (signals.size < minSamples) return null

        if (signals.any { it.isTallStrip }) {
            return ProgressStore.MODE_VERTICAL
        }
        if (signals.all { it.aspectRatio <= 1.75f }) {
            val hasWideSpread = signals.any { it.isWideSpread }
            val hasBwMangaPage = totalPageCount <= 75 && signals.any { it.colorfulRatio < 0.15f }
            if (hasWideSpread || hasBwMangaPage) {
                return ProgressStore.MODE_RTL
            }
        }
        return ProgressStore.MODE_VERTICAL
    }
}
