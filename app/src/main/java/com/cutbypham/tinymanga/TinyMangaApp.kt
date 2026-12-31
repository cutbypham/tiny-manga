package com.cutbypham.tinymanga

import android.app.Activity
import android.app.Application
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

        fun isReaderOrBrowseActive(): Boolean = busyActivityCount.get() > 0
    }

    override fun onCreate() {
        val t0 = SystemClock.elapsedRealtime()
        appCreateStartMs = t0
        super.onCreate()
        InjektScope.registerSingleton(Application::class.java, this)
        InjektScope.registerSingleton(NetworkHelper::class.java, NetworkHelper(this))
        InjektScope.registerSingleton(Json::class.java, jsonInstance)
        ReaderMemoryCache.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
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
            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        LibraryStore.preloadAsync(this)
        ProgressStore.preloadAsync(this)
        ExtensionHost.preloadAsync(this)
        Thread {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            runCatching { LibraryUpdateJobService.schedule(this) }
            runCatching { AutoBackupJobService.schedule(this) }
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
