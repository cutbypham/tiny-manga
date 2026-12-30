package com.cutbypham.tinymanga

import android.app.Application
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.util.jsonInstance
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.api.InjektScope

class TinyMangaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        InjektScope.registerSingleton(Application::class.java, this)
        InjektScope.registerSingleton(NetworkHelper::class.java, NetworkHelper(this))
        InjektScope.registerSingleton(Json::class.java, jsonInstance)
        ExtensionHost.preloadAsync(this)
        LibraryUpdateJobService.schedule(this)
        AutoBackupJobService.schedule(this)
    }
}
