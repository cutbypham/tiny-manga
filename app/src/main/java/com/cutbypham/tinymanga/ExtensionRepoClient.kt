package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import org.json.JSONArray
import java.io.File

data class RepoExtensionItem(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val version: String,
    val nsfw: Boolean,
    val apkUrl: String
)

/**
 * Fetches user-provided Tachiyomi/Mihon extension repo index.min.json files.
 * Zero default repo URLs are bundled in tiny-manga.
 */
object ExtensionRepoClient {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_REPOS = "user_extension_repos"

    fun getRepos(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_REPOS, emptySet()) ?: emptySet()
        return raw.sorted()
    }

    fun addRepo(context: Context, url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        val set = getRepos(context).toMutableSet()
        set.add(clean)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_REPOS, set)
            .apply()
    }

    fun removeRepo(context: Context, url: String) {
        val set = getRepos(context).toMutableSet()
        set.remove(url)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_REPOS, set)
            .apply()
    }

    fun fetchIndex(repoUrl: String): Result<List<RepoExtensionItem>> = runCatching {
        val req = Request.Builder()
            .url(repoUrl)
            .header("User-Agent", NetworkHelper.default.defaultUserAgent)
            .build()
        val body = NetworkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val baseUrl = repoUrl.substringBeforeLast('/') + "/"
        val arr = JSONArray(body)
        val out = mutableListOf<RepoExtensionItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val apk = obj.optString("apk", "")
            if (apk.isBlank()) continue
            out.add(
                RepoExtensionItem(
                    name = obj.optString("name", apk),
                    pkg = obj.optString("pkg", ""),
                    apk = apk,
                    lang = obj.optString("lang", ""),
                    version = obj.optString("version", ""),
                    nsfw = obj.optInt("nsfw", 0) == 1,
                    apkUrl = if (apk.startsWith("http")) apk else "${baseUrl}apk/$apk"
                )
            )
        }
        out.sortedBy { it.name.lowercase() }
    }

    fun downloadApk(context: Context, item: RepoExtensionItem): Result<File> = runCatching {
        val req = Request.Builder()
            .url(item.apkUrl)
            .header("User-Agent", NetworkHelper.default.defaultUserAgent)
            .build()
        val outDir = File(context.cacheDir, "ext_apks").apply { mkdirs() }
        val outFile = File(outDir, item.apk.substringAfterLast('/'))
        NetworkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.byteStream()?.use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Empty APK body")
        }
        outFile
    }
}
