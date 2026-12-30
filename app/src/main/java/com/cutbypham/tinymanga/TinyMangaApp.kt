package com.cutbypham.tinymanga

import android.app.Application
import eu.kanade.tachiyomi.network.NetworkHelper
import uy.kohesive.injekt.api.InjektScope

class TinyMangaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        InjektScope.registerSingleton(Application::class.java, this)
        InjektScope.registerSingleton(NetworkHelper::class.java, NetworkHelper(this))
    }
}
