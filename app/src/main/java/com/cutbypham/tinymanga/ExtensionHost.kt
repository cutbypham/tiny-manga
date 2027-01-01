package com.cutbypham.tinymanga

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import dalvik.system.PathClassLoader
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.online.HttpSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class InstalledExtension(
    val name: String,
    val pkgName: String,
    val versionName: String,
    val versionCode: Long = 0L,
    val lang: String = "en",
    val sourceClasses: List<String>,
    val isNsfw: Boolean,
    val status: String,
    val sources: List<Source> = emptyList(),
    val errorDetail: String? = null
) {
    val displayName: String
        get() = name.removePrefix("Tachiyomi: ").removePrefix("Mihon: ").trim()
}

/**
 * Minimal host loader for user-installed Tachiyomi/Mihon-compatible extension APKs.
 *
 * - Zero built-in sources and zero default extension repo URLs.
 * - Uses PathClassLoader directly against the read-only installed APK (Android 14+ safe).
 * - Incrementally caches loaded extensions by package signature to avoid redundant classloading.
 */
object ExtensionHost {
    private const val EXTENSION_FEATURE = "tachiyomi.extension"
    private const val METADATA_SOURCE_CLASS = "tachiyomi.extension.class"
    private const val METADATA_NSFW = "tachiyomi.extension.nsfw"

    private val sourceCache = ConcurrentHashMap<Long, Source>()
    private val loadedByPkg = ConcurrentHashMap<String, Pair<String, InstalledExtension>>()
    @Volatile private var hasScanned = false
    @Volatile private var lastExtensions: List<InstalledExtension> = emptyList()
    @Volatile private var lastScanElapsedMs: Long = 0L
    private val packagesDirty = AtomicBoolean(false)
    private val extVersion = AtomicLong(0L)
    private val preloadStarted = AtomicBoolean(false)
    private val extExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "tiny-manga-ext-host").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    var pendingManga: eu.kanade.tachiyomi.source.model.SManga? = null
    var pendingChapter: eu.kanade.tachiyomi.source.model.SChapter? = null
    var pendingChapters: List<eu.kanade.tachiyomi.source.model.SChapter> = emptyList()

    val version: Long get() = extVersion.get()

    fun markPackagesDirty() {
        packagesDirty.set(true)
    }

    fun consumeDirtyOrStale(maxAgeMs: Long = Long.MAX_VALUE): Boolean {
        if (packagesDirty.getAndSet(false)) return true
        if (!hasScanned) return true
        return maxAgeMs != Long.MAX_VALUE &&
            (android.os.SystemClock.elapsedRealtime() - lastScanElapsedMs) > maxAgeMs
    }

    fun getLastInstalled(): List<InstalledExtension> = lastExtensions

    fun preloadAsync(context: Context) {
        if (!preloadStarted.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        extExecutor.execute {
            runCatching { listInstalled(appCtx, forceRefresh = false) }
        }
    }

    fun refreshAsync(
        context: Context,
        forceRefresh: Boolean,
        onUpdated: ((List<InstalledExtension>, Boolean) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        extExecutor.execute {
            val prev = lastExtensions
            val next = runCatching { listInstalled(appCtx, forceRefresh) }.getOrDefault(prev)
            val changed = next.size != prev.size ||
                next.map { it.pkgName to it.versionCode } != prev.map { it.pkgName to it.versionCode }
            onUpdated?.invoke(next, changed)
        }
    }

    fun getCachedSource(id: Long, fallbackName: String? = null): Source? {
        sourceCache[id]?.let { return it }
        if (!fallbackName.isNullOrBlank()) {
            return sourceCache.values.firstOrNull {
                it.name.equals(fallbackName, ignoreCase = true) && it.lang.equals("en", ignoreCase = true)
            } ?: sourceCache.values.firstOrNull {
                it.name.equals(fallbackName, ignoreCase = true)
            }
        }
        return null
    }

    fun getSource(id: Long, context: Context? = null, fallbackName: String? = null): Source? {
        sourceCache[id]?.let { return it }
        if (context != null) {
            if (!hasScanned) listInstalled(context, forceRefresh = false)
            sourceCache[id]?.let { return it }
            if (!fallbackName.isNullOrBlank()) {
                return sourceCache.values.firstOrNull {
                    it.name.equals(fallbackName, ignoreCase = true) && it.lang.equals("en", ignoreCase = true)
                } ?: sourceCache.values.firstOrNull {
                    it.name.equals(fallbackName, ignoreCase = true)
                }
            }
        }
        return null
    }

    fun getCatalogueSource(id: Long, context: Context? = null, fallbackName: String? = null): CatalogueSource? =
        getSource(id, context, fallbackName) as? CatalogueSource

    fun getHttpSource(id: Long, context: Context? = null, fallbackName: String? = null): HttpSource? =
        getSource(id, context, fallbackName) as? HttpSource

    @Synchronized
    fun listInstalled(context: Context, forceRefresh: Boolean = false): List<InstalledExtension> {
        if (!forceRefresh && hasScanned) return lastExtensions
        val pm = context.packageManager
        val flags = PackageManager.GET_CONFIGURATIONS or PackageManager.GET_META_DATA

        @Suppress("DEPRECATION")
        val packages: List<PackageInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            pm.getInstalledPackages(flags)
        }

        val seenPkgs = HashSet<String>()
        val results = mutableListOf<InstalledExtension>()
        for (pkg in packages) {
            val isExt = pkg.reqFeatures?.any { it.name == EXTENSION_FEATURE } == true
            if (!isExt) continue

            val appInfo = pkg.applicationInfo ?: continue
            val pkgName = pkg.packageName
            seenPkgs.add(pkgName)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkg.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkg.versionCode.toLong()
            }
            val sig = "${appInfo.sourceDir}|$versionCode|${pkg.lastUpdateTime}"
            val cachedEntry = loadedByPkg[pkgName]
            if (cachedEntry != null && cachedEntry.first == sig && cachedEntry.second.errorDetail == null) {
                results.add(cachedEntry.second)
                continue
            }

            val meta = appInfo.metaData
            val rawClasses = meta?.getString(METADATA_SOURCE_CLASS).orEmpty()
            val classes = rawClasses
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { if (it.startsWith(".")) "$pkgName$it" else it }

            val isNsfw = (meta?.getInt(METADATA_NSFW, 0) ?: 0) == 1
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(pkgName)
            val version = pkg.versionName ?: "?"

            val (loadedSources, status, errorDetail) = loadExtension(
                appInfo.sourceDir,
                classes,
                context.classLoader
            )

            for (s in loadedSources) {
                sourceCache[s.id] = s
            }

            val pkgLang = pkgName.substringAfter(".extension.", "").substringBefore('.').lowercase()
            val distinctLangs = loadedSources.map { it.lang.lowercase() }.distinct()
            val extLang = when {
                pkgLang == "all" || "all" in distinctLangs || distinctLangs.size > 1 -> "all"
                distinctLangs.isNotEmpty() -> distinctLangs.first()
                pkgLang.isNotBlank() -> pkgLang
                else -> "en"
            }

            val ext = InstalledExtension(
                name = label,
                pkgName = pkgName,
                versionName = version,
                versionCode = versionCode,
                lang = extLang,
                sourceClasses = classes,
                isNsfw = isNsfw,
                status = status,
                sources = loadedSources,
                errorDetail = errorDetail
            )
            loadedByPkg[pkgName] = sig to ext
            results.add(ext)
        }

        val removed = loadedByPkg.keys.filter { it !in seenPkgs }
        for (pkgName in removed) {
            val old = loadedByPkg.remove(pkgName)?.second
            old?.sources?.forEach { sourceCache.remove(it.id) }
        }

        val sorted = results.sortedBy { it.displayName.lowercase() }
        val changed = !hasScanned || sorted.size != lastExtensions.size ||
            sorted.map { it.pkgName to it.versionCode } != lastExtensions.map { it.pkgName to it.versionCode }
        lastExtensions = sorted
        lastScanElapsedMs = android.os.SystemClock.elapsedRealtime()
        packagesDirty.set(false)
        hasScanned = true
        if (changed) extVersion.incrementAndGet()
        return sorted
    }

    private fun loadExtension(
        apkPath: String,
        classes: List<String>,
        parentLoader: ClassLoader
    ): Triple<List<Source>, String, String?> {
        if (classes.isEmpty()) return Triple(emptyList(), "No entry class in manifest", null)
        val loader = runCatching {
            PathClassLoader(apkPath, null, parentLoader)
        }.getOrElse { err ->
            return Triple(emptyList(), "Load failed: ${err.javaClass.simpleName}", err.message)
        }

        val loaded = mutableListOf<Source>()
        for (className in classes) {
            val outcome = runCatching {
                val clazz = Class.forName(className, false, loader)
                val instance = clazz.getDeclaredConstructor().newInstance()
                when (instance) {
                    is SourceFactory -> instance.createSources()
                    is Source -> listOf(instance)
                    else -> emptyList()
                }
            }
            if (outcome.isSuccess) {
                loaded.addAll(outcome.getOrDefault(emptyList()))
            } else {
                var err: Throwable? = outcome.exceptionOrNull()
                if (err is java.lang.reflect.InvocationTargetException && err.targetException != null) {
                    err = err.targetException
                }
                android.util.Log.e("TinyMangaExt", "Failed loading $className from $apkPath", err)
                val detail = "${err?.javaClass?.simpleName}: ${err?.message.orEmpty()}"
                return Triple(loaded, "API mismatch ($detail)", detail)
            }
        }
        val status = if (loaded.isNotEmpty()) {
            "Ready (${loaded.size} source${if (loaded.size == 1) "" else "s"}) — tap to browse"
        } else {
            "No sources returned"
        }
        return Triple(loaded, status, null)
    }
}
