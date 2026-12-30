package com.cutbypham.tinymanga

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import dalvik.system.PathClassLoader
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory

data class InstalledExtension(
    val name: String,
    val pkgName: String,
    val versionName: String,
    val sourceClasses: List<String>,
    val isNsfw: Boolean,
    val status: String
)

/**
 * Minimal host loader for user-installed Tachiyomi/Mihon-compatible extension APKs.
 *
 * Design notes:
 * - Zero built-in sources and zero default extension repo URLs.
 * - Uses PathClassLoader directly against the read-only installed APK (Android 14+ safe).
 * - Safely inspects extension metadata and entry classes without crashing on API mismatches.
 */
object ExtensionHost {
    private const val EXTENSION_FEATURE = "tachiyomi.extension"
    private const val METADATA_SOURCE_CLASS = "tachiyomi.extension.class"
    private const val METADATA_NSFW = "tachiyomi.extension.nsfw"

    fun listInstalled(context: Context): List<InstalledExtension> {
        val pm = context.packageManager
        val flags = PackageManager.GET_CONFIGURATIONS or PackageManager.GET_META_DATA

        @Suppress("DEPRECATION")
        val packages: List<PackageInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getInstalledPackages(flags)
        }

        val results = mutableListOf<InstalledExtension>()
        for (pkg in packages) {
            val isExt = pkg.reqFeatures?.any { it.name == EXTENSION_FEATURE } == true
            if (!isExt) continue

            val appInfo = pkg.applicationInfo ?: continue
            val meta = appInfo.metaData
            val rawClasses = meta?.getString(METADATA_SOURCE_CLASS).orEmpty()
            val classes = rawClasses
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { if (it.startsWith(".")) "${pkg.packageName}$it" else it }

            val isNsfw = (meta?.getInt(METADATA_NSFW, 0) ?: 0) == 1
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(pkg.packageName)
            val version = pkg.versionName ?: "?"

            val status = probeExtension(appInfo.sourceDir, classes, context.classLoader)

            results.add(
                InstalledExtension(
                    name = label,
                    pkgName = pkg.packageName,
                    versionName = version,
                    sourceClasses = classes,
                    isNsfw = isNsfw,
                    status = status
                )
            )
        }
        return results.sortedBy { it.name.lowercase() }
    }

    private fun probeExtension(
        apkPath: String,
        classes: List<String>,
        parentLoader: ClassLoader
    ): String {
        if (classes.isEmpty()) return "No entry class in manifest"
        val loader = runCatching {
            PathClassLoader(apkPath, null, parentLoader)
        }.getOrElse { err ->
            return "Load failed: ${err.javaClass.simpleName}"
        }

        var found = 0
        for (className in classes) {
            val outcome = runCatching {
                val clazz = Class.forName(className, false, loader)
                val ctor = clazz.getDeclaredConstructor()
                val instance = ctor.newInstance()
                when (instance) {
                    is SourceFactory -> instance.createSources().size
                    is Source -> 1
                    else -> 1
                }
            }
            if (outcome.isSuccess) {
                found += outcome.getOrDefault(0)
            } else {
                val err = outcome.exceptionOrNull()
                return "API mismatch (${err?.javaClass?.simpleName ?: "unknown"})"
            }
        }
        return if (found > 0) "Detected ($found source${if (found == 1) "" else "s"})" else "Detected"
    }
}
