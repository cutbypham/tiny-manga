package eu.kanade.tachiyomi.util

import kotlinx.serialization.json.Json
import okhttp3.Response

val jsonInstance: Json by lazy {
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = true
    }
}

inline fun <reified T> Response.parseAs(json: Json = jsonInstance): T = use {
    json.decodeFromString(body?.string().orEmpty())
}

inline fun <reified T> String.parseAs(json: Json = jsonInstance): T =
    json.decodeFromString(this)
