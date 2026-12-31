package com.cutbypham.tinymanga

import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared edge-to-edge system-bar inset helper (targetSdk=35 / Android 15+).
 *
 * Consumes [WindowInsetsCompat.Type.systemBars] + [WindowInsetsCompat.Type.displayCutout]
 * and applies `bars.top` / `bars.bottom` padding to the provided views, while snapshotting
 * each view's original XML padding so repeated insets dispatches never compound.
 */
object WindowInsetsHelper {

    private val originalPaddings = ConcurrentHashMap<View, IntArray>()

    private fun snapshotPadding(v: View): IntArray {
        return intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom)
    }

    private fun applyPadding(v: View, base: IntArray, topExtra: Int, bottomExtra: Int) {
        v.setPadding(
            base[0],
            base[1] + topExtra,
            base[2],
            base[3] + bottomExtra
        )
    }

    /**
     * Attach an on-apply-insets listener to [root] that pushes [topViews] down by `bars.top`
     * and [bottomViews] down by `bars.bottom`. Call once per Activity in `onCreate`/`onResume`.
     */
    fun applySystemBarInsets(
        root: View,
        topViews: List<View> = emptyList(),
        bottomViews: List<View> = emptyList()
    ) {
        // Snapshot original padding once per view (idempotent across re-dispatches).
        val allViews = (topViews + bottomViews).distinct()
        for (v in allViews) {
            if (!originalPaddings.containsKey(v)) {
                originalPaddings[v] = snapshotPadding(v)
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val topExtra = bars.top
            val bottomExtra = bars.bottom

            for (v in topViews) {
                val base = originalPaddings.getOrDefault(v, snapshotPadding(v))
                applyPadding(v, base, topExtra, 0)
            }
            for (v in bottomViews) {
                val base = originalPaddings.getOrDefault(v, snapshotPadding(v))
                applyPadding(v, base, 0, bottomExtra)
            }

            // Consume insets so child views don't double-apply.
            WindowInsetsCompat.CONSUMED
        }
    }

    fun clearSnapshot(v: View) {
        originalPaddings.remove(v)
    }
}
