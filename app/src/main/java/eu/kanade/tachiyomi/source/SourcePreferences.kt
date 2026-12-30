package eu.kanade.tachiyomi.source

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

fun Source.getPreferenceKey(): String = "source_$id"

fun Source.sourcePreferences(): SharedPreferences {
    val app = runCatching { Injekt.get<Application>() }.getOrNull()
        ?: error("Application not registered in Injekt")
    return app.getSharedPreferences(getPreferenceKey(), Context.MODE_PRIVATE)
}
