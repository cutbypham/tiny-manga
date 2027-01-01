package com.cutbypham.tinymanga

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Manages the hidden "HOMEWORK" profile:
 * - Zero disk flag for unlocked state (always starts locked in Main).
 * - Strict auto-lock when leaving the app or turning the screen off.
 * - FLAG_SECURE while unlocked so Recents previews & screenshots never leak.
 * - Temporary grace window solely for installing/uninstalling extensions in Homework mode.
 */
object ProfileManager {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_HIDDEN_EXT_PKGS = "homework_ext_pkgs"
    private const val INSTALL_GRACE_MS = 90_000L

    @Volatile
    var isHomeworkMode: Boolean = false
        private set

    @Volatile
    private var installGraceUntilMs: Long = 0L

    @Volatile
    private var preInstallPkgs: Set<String> = emptySet()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val activeActivities = CopyOnWriteArrayList<WeakReference<Activity>>()

    fun addListener(listener: (Boolean) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun registerActivity(activity: Activity) {
        activeActivities.removeAll { it.get() == null || it.get() === activity }
        activeActivities.add(WeakReference(activity))
    }

    fun unregisterActivity(activity: Activity) {
        activeActivities.removeAll { it.get() == null || it.get() === activity }
    }

    private val isEmulatorDevice: Boolean by lazy {
        val fp = android.os.Build.FINGERPRINT.lowercase()
        val model = android.os.Build.MODEL.lowercase()
        val hw = android.os.Build.HARDWARE.lowercase()
        val prod = android.os.Build.PRODUCT.lowercase()
        val mfg = android.os.Build.MANUFACTURER.lowercase()
        val brand = android.os.Build.BRAND.lowercase()
        val dev = android.os.Build.DEVICE.lowercase()
        fp.startsWith("generic") ||
            fp.startsWith("unknown") ||
            fp.contains("emulator") ||
            model.contains("emulator") ||
            model.contains("android sdk built for") ||
            model.contains("cuttlefish") ||
            hw.contains("goldfish") ||
            hw.contains("ranchu") ||
            hw.contains("cutf") ||
            prod.contains("sdk") ||
            prod.contains("emulator") ||
            prod.contains("cuttlefish") ||
            prod.contains("cf_") ||
            mfg.contains("genymotion") ||
            (brand.startsWith("generic") && dev.startsWith("generic"))
    }

    fun applyWindowSecurity(activity: Activity) {
        val apply = Runnable {
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            if (isHomeworkMode) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    activity.setRecentsScreenshotEnabled(false)
                }
                // Release builds and real physical devices always set FLAG_SECURE to block screenshots
                // and Recents previews. Debug builds on streamed cloud emulators skip FLAG_SECURE so
                // virtual-display video streaming doesn't black out the web preview, while Recents
                // previews remain blocked via setRecentsScreenshotEnabled(false) above.
                if (!BuildConfig.DEBUG || !isEmulatorDevice) {
                    activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    activity.setRecentsScreenshotEnabled(true)
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run()
        else mainHandler.post(apply)
    }

    fun getHiddenExtensionPkgs(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_HIDDEN_EXT_PKGS, emptySet())?.toSet() ?: emptySet()
    }

    fun isExtensionHidden(context: Context, pkgName: String): Boolean =
        pkgName.isNotBlank() && pkgName in getHiddenExtensionPkgs(context)

    fun setExtensionHidden(context: Context, pkgName: String, hidden: Boolean) {
        if (pkgName.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = (prefs.getStringSet(KEY_HIDDEN_EXT_PKGS, emptySet()) ?: emptySet()).toMutableSet()
        if (hidden) next.add(pkgName) else next.remove(pkgName)
        prefs.edit().putStringSet(KEY_HIDDEN_EXT_PKGS, next).apply()
    }

    fun addHiddenExtensionPkgs(context: Context, pkgs: Collection<String>) {
        if (pkgs.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = (prefs.getStringSet(KEY_HIDDEN_EXT_PKGS, emptySet()) ?: emptySet()).toMutableSet()
        var changed = false
        for (pkg in pkgs) {
            if (pkg.isNotBlank() && next.add(pkg)) changed = true
        }
        if (changed) {
            prefs.edit().putStringSet(KEY_HIDDEN_EXT_PKGS, next).apply()
        }
    }

    fun getVisibleExtensions(context: Context, all: List<InstalledExtension>): List<InstalledExtension> {
        if (isHomeworkMode) return all
        val hidden = getHiddenExtensionPkgs(context)
        if (hidden.isEmpty()) return all
        return all.filter { it.pkgName !in hidden }
    }

    fun pauseAutoLockForInstall(context: Context, expectedPkg: String?) {
        if (!isHomeworkMode) return
        preInstallPkgs = ExtensionHost.getLastInstalled().map { it.pkgName }.toSet()
        installGraceUntilMs = SystemClock.elapsedRealtime() + INSTALL_GRACE_MS
        if (!expectedPkg.isNullOrBlank()) {
            setExtensionHidden(context, expectedPkg, true)
        }
    }

    fun isAutoLockPausedForInstall(): Boolean =
        installGraceUntilMs > 0L && SystemClock.elapsedRealtime() < installGraceUntilMs

    fun onMainResumedAfterInstall(context: Context, currentInstalled: List<InstalledExtension>) {
        if (installGraceUntilMs <= 0L) return
        if (isHomeworkMode) {
            val newlyInstalled = currentInstalled
                .map { it.pkgName }
                .filter { it !in preInstallPkgs }
            if (newlyInstalled.isNotEmpty()) {
                addHiddenExtensionPkgs(context, newlyInstalled)
            }
        }
        installGraceUntilMs = 0L
        preInstallPkgs = emptySet()
    }

    fun enterHomeworkMode() {
        isHomeworkMode = true
        installGraceUntilMs = 0L
        preInstallPkgs = emptySet()
        mainHandler.post {
            for (ref in activeActivities) {
                ref.get()?.let { applyWindowSecurity(it) }
            }
            for (listener in listeners) {
                listener(true)
            }
        }
    }

    fun lockToMain(force: Boolean = false) {
        if (!isHomeworkMode) return
        if (!force && isAutoLockPausedForInstall()) return
        isHomeworkMode = false
        installGraceUntilMs = 0L
        preInstallPkgs = emptySet()

        ExtensionHost.pendingManga = null
        ExtensionHost.pendingChapter = null
        ExtensionHost.pendingChapters = emptyList()
        ReaderMemoryCache.clear()

        mainHandler.post {
            for (ref in activeActivities) {
                val act = ref.get() ?: continue
                if (act !is MainActivity) {
                    if (!act.isFinishing && !act.isDestroyed) {
                        act.finish()
                    }
                } else {
                    applyWindowSecurity(act)
                }
            }
            for (listener in listeners) {
                listener(false)
            }
        }
    }
}
