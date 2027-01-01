package com.cutbypham.tinymanga

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.jsonInstance
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.api.InjektScope
import java.util.concurrent.atomic.AtomicInteger

class TinyMangaApp : Application() {
    companion object {
        @Volatile var appCreateStartMs: Long = 0L
        private val busyActivityCount = AtomicInteger(0)
        private val startedActivityCount = AtomicInteger(0)

        fun isReaderOrBrowseActive(): Boolean = busyActivityCount.get() > 0
        fun isAppInForeground(): Boolean = startedActivityCount.get() > 0
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                ProfileManager.lockToMain(force = true)
            }
        }
    }

    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            ExtensionHost.markPackagesDirty()
        }
    }

    override fun onCreate() {
        val t0 = SystemClock.elapsedRealtime()
        appCreateStartMs = t0
        super.onCreate()
        InjektScope.registerSingleton(Application::class.java, this)
        NetworkHelper.init(this)
        InjektScope.registerSingleton(NetworkHelper::class.java, NetworkHelper.default)
        InjektScope.registerSingleton(Json::class.java, jsonInstance)
        ReaderMemoryCache.init(this)
        runCatching {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }
        runCatching {
            val pkgFilter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addDataScheme("package")
            }
            registerReceiver(packageChangeReceiver, pkgFilter)
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                ProfileManager.applyWindowSecurity(activity)
                if (activity is ReaderActivity || activity is BrowseActivity) {
                    busyActivityCount.incrementAndGet()
                }
            }
            override fun onActivityPaused(activity: Activity) {
                if (activity is ReaderActivity || activity is BrowseActivity) {
                    val v = busyActivityCount.decrementAndGet()
                    if (v < 0) busyActivityCount.set(0)
                }
            }
            override fun onActivityCreated(a: Activity, s: Bundle?) {
                ProfileManager.registerActivity(a)
                ProfileManager.applyWindowSecurity(a)
            }
            override fun onActivityStarted(a: Activity) {
                startedActivityCount.incrementAndGet()
                ProfileManager.applyWindowSecurity(a)
            }
            override fun onActivityStopped(a: Activity) {
                val remaining = startedActivityCount.decrementAndGet()
                if (remaining <= 0) {
                    startedActivityCount.set(0)
                    if (!a.isChangingConfigurations) {
                        LibraryStore.flushNow(applicationContext)
                        ProgressStore.flushNow(applicationContext)
                        ProfileManager.lockToMain(force = false)
                    }
                }
            }
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                ProfileManager.unregisterActivity(a)
            }
        })
        LibraryStore.preloadAsync(this)
        ProgressStore.preloadAsync(this)
        ExtensionHost.preloadAsync(this)
        Thread {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            runCatching { LibraryUpdateJobService.schedule(this) }
            runCatching { AutoBackupJobService.schedule(this) }
            runCatching { ImageCache.cleanupTempApks(this) }
        }.apply {
            isDaemon = true
            name = "tiny-manga-job-sched"
            start()
        }
        Log.i("TinyMangaPerf", "AppOnCreate: ${SystemClock.elapsedRealtime() - t0}ms")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ReaderMemoryCache.trimMemory(level)
        ImageCache.trimMemory(level)
    }
}
