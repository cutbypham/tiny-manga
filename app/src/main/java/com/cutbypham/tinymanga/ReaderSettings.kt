package com.cutbypham.tinymanga

import android.content.Context

/**
 * SharedPreferences-backed settings for manga reading UX.
 * - Global: controls & room/OLED comfort (tap zones, volume keys, backdrop, warm paper, invert).
 * - Per-Manga (keyed by seriesId, falling back to global default): scan/format options
 *   (border auto-crop, spread split, overlap stepping, crisp ink, CAS sharpen).
 */
object ReaderSettings {
    private const val PREFS_NAME = "tiny_manga_prefs"

    const val TAP_DEFAULT = "default"
    const val TAP_L_SHAPED = "l_shaped"
    const val TAP_EDGE = "edge"
    const val TAP_RIGHT_LEFT = "right_left"
    const val TAP_DISABLED = "disabled"

    const val BACKDROP_BLACK = "black"
    const val BACKDROP_DARK_GRAY = "dark_gray"

    const val STEP_OFF = "off"
    const val STEP_TWO_HALF = "two_half"
    const val STEP_QUAD_RTL = "quad_rtl"

    const val SPREAD_FIT_HEIGHT_PAN = "fit_height_pan"
    const val SPREAD_WHOLE_SPLIT = "whole_split"
    const val SPREAD_SPLIT_RTL = "split_rtl"
    const val SPREAD_OFF = "off"

    // Global keys
    private const val KEY_TAP_ZONE = "reader_tap_zone_layout"
    private const val KEY_INVERT_TAP_H = "reader_invert_tap_horizontal"
    private const val KEY_DOUBLE_TAP_ZOOM = "reader_double_tap_zoom"
    private const val KEY_VOLUME_PAGING = "reader_volume_paging"
    private const val KEY_INVERT_VOLUME = "reader_invert_volume_keys"
    private const val KEY_WARM_PAPER = "reader_warm_paper"
    private const val KEY_INVERT_COLORS = "reader_invert_colors"
    private const val KEY_BACKDROP = "reader_backdrop_mode"
    private const val KEY_AUTO_DETECT_MANGA = "reader_auto_detect_manga"

    // Per-manga keys (stored as "<key>__<seriesId>", with global fallback "<key>")
    private const val KEY_AUTO_CROP = "reader_auto_crop_borders"
    private const val KEY_SPREAD_MODE = "reader_spread_mode"
    private const val KEY_STEPPING_MODE = "reader_stepping_mode"
    private const val KEY_CRISP_INK = "reader_crisp_ink"
    private const val KEY_CAS_SHARPEN = "reader_cas_sharpen_percent"

    data class Snapshot(
        val autoCropBorders: Boolean,
        val tapZoneLayout: String,
        val invertTapHorizontal: Boolean,
        val doubleTapZoom: Boolean,
        val volumePaging: Boolean,
        val invertVolumeKeys: Boolean,
        val crispInk: Boolean,
        val warmPaper: Boolean,
        val invertColors: Boolean,
        val backdropMode: String,
        val spreadMode: String,
        val steppingMode: String,
        val casSharpenPercent: Int,
        val autoDetectManga: Boolean
    ) {
        val backdropColor: Int
            get() = if (backdropMode == BACKDROP_DARK_GRAY) 0xFF121212.toInt() else 0xFF000000.toInt()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun scopedKey(base: String, seriesId: String?): String =
        if (seriesId.isNullOrBlank()) base else "${base}__${seriesId}"

    fun load(context: Context, seriesId: String? = null): Snapshot {
        val p = prefs(context)
        fun getBool(base: String, default: Boolean): Boolean {
            val k = scopedKey(base, seriesId)
            return if (p.contains(k)) p.getBoolean(k, default) else p.getBoolean(base, default)
        }
        fun getStr(base: String, default: String): String {
            val k = scopedKey(base, seriesId)
            return (if (p.contains(k)) p.getString(k, default) else p.getString(base, default)) ?: default
        }
        fun getInt(base: String, default: Int): Int {
            val k = scopedKey(base, seriesId)
            return if (p.contains(k)) p.getInt(k, default) else p.getInt(base, default)
        }

        return Snapshot(
            // Per-manga (with global fallback)
            autoCropBorders = getBool(KEY_AUTO_CROP, true),
            spreadMode = getStr(KEY_SPREAD_MODE, SPREAD_FIT_HEIGHT_PAN),
            steppingMode = getStr(KEY_STEPPING_MODE, STEP_OFF),
            crispInk = getBool(KEY_CRISP_INK, false),
            casSharpenPercent = getInt(KEY_CAS_SHARPEN, 0).coerceIn(0, 100),
            // Global
            tapZoneLayout = p.getString(KEY_TAP_ZONE, TAP_L_SHAPED) ?: TAP_L_SHAPED,
            invertTapHorizontal = p.getBoolean(KEY_INVERT_TAP_H, false),
            doubleTapZoom = p.getBoolean(KEY_DOUBLE_TAP_ZOOM, true),
            volumePaging = p.getBoolean(KEY_VOLUME_PAGING, true),
            invertVolumeKeys = p.getBoolean(KEY_INVERT_VOLUME, false),
            warmPaper = p.getBoolean(KEY_WARM_PAPER, false),
            invertColors = p.getBoolean(KEY_INVERT_COLORS, false),
            backdropMode = p.getString(KEY_BACKDROP, BACKDROP_BLACK) ?: BACKDROP_BLACK,
            autoDetectManga = p.getBoolean(KEY_AUTO_DETECT_MANGA, true)
        )
    }

    fun save(context: Context, s: Snapshot, seriesId: String? = null) {
        prefs(context).edit()
            // Per-manga overrides
            .putBoolean(scopedKey(KEY_AUTO_CROP, seriesId), s.autoCropBorders)
            .putString(scopedKey(KEY_SPREAD_MODE, seriesId), s.spreadMode)
            .putString(scopedKey(KEY_STEPPING_MODE, seriesId), s.steppingMode)
            .putBoolean(scopedKey(KEY_CRISP_INK, seriesId), s.crispInk)
            .putInt(scopedKey(KEY_CAS_SHARPEN, seriesId), s.casSharpenPercent.coerceIn(0, 100))
            // Global controls & OLED comfort
            .putString(KEY_TAP_ZONE, s.tapZoneLayout)
            .putBoolean(KEY_INVERT_TAP_H, s.invertTapHorizontal)
            .putBoolean(KEY_DOUBLE_TAP_ZOOM, s.doubleTapZoom)
            .putBoolean(KEY_VOLUME_PAGING, s.volumePaging)
            .putBoolean(KEY_INVERT_VOLUME, s.invertVolumeKeys)
            .putBoolean(KEY_WARM_PAPER, s.warmPaper)
            .putBoolean(KEY_INVERT_COLORS, s.invertColors)
            .putString(KEY_BACKDROP, s.backdropMode)
            .putBoolean(KEY_AUTO_DETECT_MANGA, s.autoDetectManga)
            .apply()
    }

    fun tapZoneLabel(layout: String): String = when (layout) {
        TAP_L_SHAPED -> "L-Shaped"
        TAP_DEFAULT -> "Default"
        TAP_EDGE -> "Edge"
        TAP_RIGHT_LEFT -> "R & L"
        TAP_DISABLED -> "Disabled"
        else -> "L-Shaped"
    }

    fun nextTapZone(layout: String): String = when (layout) {
        TAP_L_SHAPED -> TAP_DEFAULT
        TAP_DEFAULT -> TAP_EDGE
        TAP_EDGE -> TAP_RIGHT_LEFT
        TAP_RIGHT_LEFT -> TAP_DISABLED
        else -> TAP_L_SHAPED
    }

    fun steppingLabel(mode: String): String = when (mode) {
        STEP_TWO_HALF -> "2-Half"
        STEP_QUAD_RTL -> "2x2 RTL"
        else -> "Off"
    }

    fun nextStepping(mode: String): String = when (mode) {
        STEP_OFF -> STEP_TWO_HALF
        STEP_TWO_HALF -> STEP_QUAD_RTL
        else -> STEP_OFF
    }

    fun spreadLabel(mode: String): String = when (mode) {
        SPREAD_FIT_HEIGHT_PAN -> "Fit-Height Pan"
        SPREAD_WHOLE_SPLIT -> "Whole + Split"
        SPREAD_SPLIT_RTL -> "Split RTL"
        else -> "Off"
    }

    fun nextSpreadMode(mode: String): String = when (mode) {
        SPREAD_FIT_HEIGHT_PAN -> SPREAD_WHOLE_SPLIT
        SPREAD_WHOLE_SPLIT -> SPREAD_SPLIT_RTL
        SPREAD_SPLIT_RTL -> SPREAD_OFF
        else -> SPREAD_FIT_HEIGHT_PAN
    }
}
