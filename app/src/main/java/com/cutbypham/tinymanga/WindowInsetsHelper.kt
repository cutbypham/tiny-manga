package com.cutbypham.tinymanga

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.WeakHashMap

/**
 * Unified edge-to-edge + IME inset helper for Android 8–16 (API 26–36).
 *
 * Explicitly disables decor fitting so Android 13 (API 33) and Android 15+ (API 35+)
 * deliver consistent systemBars, displayCutout, and IME insets. Uses WeakHashMap so
 * destroyed Activity views are never retained.
 */
object WindowInsetsHelper {

    private val lock = Any()
    private val originalPaddings = WeakHashMap<View, IntArray>()
    private val originalMargins = WeakHashMap<View, IntArray>()

    @Suppress("DEPRECATION")
    fun enableEdgeToEdge(activity: Activity) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }

    private fun getOrSnapshotPadding(v: View): IntArray = synchronized(lock) {
        originalPaddings.getOrPut(v) {
            intArrayOf(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom)
        }
    }

    private fun getOrSnapshotMargin(v: View): IntArray = synchronized(lock) {
        originalMargins.getOrPut(v) {
            val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                intArrayOf(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin)
            } else {
                intArrayOf(0, 0, 0, 0)
            }
        }
    }

    private fun applyPadding(v: View, base: IntArray, topExtra: Int, bottomExtra: Int) {
        val newTop = base[1] + topExtra
        val newBottom = base[3] + bottomExtra
        if (v.paddingLeft != base[0] || v.paddingTop != newTop ||
            v.paddingRight != base[2] || v.paddingBottom != newBottom
        ) {
            v.setPadding(base[0], newTop, base[2], newBottom)
        }
    }

    private fun applyBottomMargin(v: View, base: IntArray, bottomExtra: Int) {
        val lp = v.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val newBottom = base[3] + bottomExtra
        if (lp.bottomMargin != newBottom) {
            lp.bottomMargin = newBottom
            v.layoutParams = lp
        }
    }

    /**
     * Attach an on-apply-insets listener to [root] that handles system bars, display cutouts,
     * and software keyboard (IME) consistently across Android 13 and Android 15+.
     */
    fun applySystemBarInsets(
        root: View,
        topViews: List<View> = emptyList(),
        bottomViews: List<View> = emptyList(),
        imeBottomViews: List<View> = emptyList(),
        bottomMarginViews: List<View> = emptyList(),
        onImeChanged: ((visible: Boolean, imeBottom: Int, navBottom: Int) -> Unit)? = null
    ) {
        for (v in (topViews + bottomViews + imeBottomViews).distinct()) {
            getOrSnapshotPadding(v)
        }
        for (v in bottomMarginViews) {
            getOrSnapshotMargin(v)
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime()) || ime.bottom > 0
            val topExtra = bars.top
            val navBottom = bars.bottom
            val imeBottom = maxOf(navBottom, ime.bottom)

            for (v in topViews) {
                applyPadding(v, getOrSnapshotPadding(v), topExtra, 0)
            }
            for (v in bottomViews) {
                applyPadding(v, getOrSnapshotPadding(v), 0, navBottom)
            }
            for (v in imeBottomViews) {
                applyPadding(v, getOrSnapshotPadding(v), 0, imeBottom)
            }
            for (v in bottomMarginViews) {
                applyBottomMargin(v, getOrSnapshotMargin(v), navBottom)
            }
            onImeChanged?.invoke(imeVisible, ime.bottom, navBottom)

            WindowInsetsCompat.CONSUMED
        }
    }

    /**
     * Ensures modal bottom-sheet dialogs push inputs cleanly above both the navigation bar
     * and the soft keyboard on Android 13 and Android 15+ without double-offsetting floating windows.
     */
    fun applyDialogImeInsets(@Suppress("UNUSED_PARAMETER") window: Window?, contentView: View) {
        getOrSnapshotPadding(contentView)
        ViewCompat.setOnApplyWindowInsetsListener(contentView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomExtra = maxOf(bars.bottom, ime.bottom)
            applyPadding(v, getOrSnapshotPadding(v), 0, bottomExtra)
            insets
        }
        ViewCompat.requestApplyInsets(contentView)
    }

    fun clearSnapshot(v: View) {
        synchronized(lock) {
            originalPaddings.remove(v)
            originalMargins.remove(v)
        }
    }
}
