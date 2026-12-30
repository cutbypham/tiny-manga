package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class RepoExtensionItem(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val version: String,
    val nsfw: Boolean,
    val apkUrl: String,
    val iconUrl: String = ""
)

/**
 * Fetches user-provided Tachiyomi/Mihon/Keiyoushi extension repo index files
 * (`index.min.json` or `index.json`), with RAM + disk caching.
 * Zero default repo URLs are bundled in tiny-manga.
 */
object ExtensionRepoClient {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_REPOS = "user_extension_repos"
    private const val CACHE_FILE = "repo_index_cache.json"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    @Volatile private var memCache: List<RepoExtensionItem>? = null
    @Volatile private var memCacheTimeMs: Long = 0L

    fun getRepos(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_REPOS, emptySet()) ?: emptySet()
        return raw.sorted()
    }

    fun addRepo(context: Context, url: String) {
        val clean = normalizeRepoUrl(url)
        if (clean.isEmpty()) return
        val set = getRepos(context).toMutableSet()
        set.add(clean)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_REPOS, set)
            .apply()
        invalidateCache(context)
    }

    fun removeRepo(context: Context, url: String) {
        val set = getRepos(context).toMutableSet()
        set.remove(url)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_REPOS, set)
            .apply()
        invalidateCache(context)
    }

    fun invalidateCache(context: Context) {
        memCache = null
        memCacheTimeMs = 0L
        runCatching { File(context.cacheDir, CACHE_FILE).delete() }
    }

    fun normalizeRepoUrl(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        return when {
            clean.endsWith(".json", ignoreCase = true) -> clean
            clean.endsWith("/") -> "${clean}index.min.json"
            else -> "$clean/index.min.json"
        }
    }

    fun fetchAllCached(context: Context, forceRefresh: Boolean = false): List<RepoExtensionItem> {
        val repos = getRepos(context)
        if (repos.isEmpty()) return emptyList()

        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            val ram = memCache
            if (ram != null && (now - memCacheTimeMs) < CACHE_TTL_MS) return ram
            val file = File(context.cacheDir, CACHE_FILE)
            if (file.exists() && file.length() > 0L) {
                val disk = runCatching { parseCache(file.readText(Charsets.UTF_8)) }.getOrNull()
                if (disk != null && (now - disk.first) < CACHE_TTL_MS) {
                    memCache = disk.second
                    memCacheTimeMs = disk.first
                    return disk.second
                }
            }
        }

        val combined = linkedMapOf<String, RepoExtensionItem>()
        for (repoUrl in repos) {
            val items = fetchIndex(repoUrl).getOrDefault(emptyList())
            for (item in items) {
                val key = item.pkg.ifBlank { item.apk }
                combined.putIfAbsent(key, item)
            }
        }
        val list = combined.values.sortedBy { it.name.lowercase() }
        if (list.isNotEmpty()) {
            memCache = list
            memCacheTimeMs = now
            runCatching {
                File(context.cacheDir, CACHE_FILE).writeText(serializeCache(now, list), Charsets.UTF_8)
            }
        }
        return list
    }

    fun fetchIndex(repoUrl: String): Result<List<RepoExtensionItem>> = runCatching {
        val normalized = normalizeRepoUrl(repoUrl)
        val firstTry = runCatching { fetchRawIndex(normalized) }
        if (firstTry.isSuccess) return@runCatching firstTry.getOrThrow()

        // Fallback to index.json if index.min.json failed
        if (normalized.endsWith("index.min.json")) {
            val alt = normalized.removeSuffix("index.min.json") + "index.json"
            return@runCatching fetchRawIndex(alt)
        }
        throw firstTry.exceptionOrNull() ?: error("Failed to fetch repo index")
    }

    private fun fetchRawIndex(url: String): List<RepoExtensionItem> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", NetworkHelper.default.defaultUserAgent)
            .build()
        val body = NetworkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val baseUrl = url.substringBeforeLast('/') + "/"
        val trimmed = body.trim()
        val arr = if (trimmed.startsWith("[")) {
            JSONArray(trimmed)
        } else {
            JSONObject(trimmed).optJSONArray("extensions") ?: JSONArray()
        }
        val out = mutableListOf<RepoExtensionItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val apk = obj.optString("apk", "")
            val pkg = obj.optString("pkg", "")
            if (apk.isBlank()) continue
            val rawIcon = obj.optString("icon", "")
            val iconUrl = when {
                rawIcon.startsWith("http") -> rawIcon
                rawIcon.isNotBlank() -> "$baseUrl$rawIcon"
                pkg.isNotBlank() -> "${baseUrl}icon/$pkg.png"
                else -> ""
            }
            out.add(
                RepoExtensionItem(
                    name = obj.optString("name", apk).removePrefix("Tachiyomi: "),
                    pkg = pkg,
                    apk = apk,
                    lang = obj.optString("lang", ""),
                    version = obj.optString("version", ""),
                    nsfw = obj.optInt("nsfw", 0) == 1,
                    apkUrl = if (apk.startsWith("http")) apk else "${baseUrl}apk/$apk",
                    iconUrl = iconUrl
                )
            )
        }
        return out.sortedBy { it.name.lowercase() }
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

    private fun serializeCache(savedAtMs: Long, items: List<RepoExtensionItem>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("name", item.name)
                    .put("pkg", item.pkg)
                    .put("apk", item.apk)
                    .put("lang", item.lang)
                    .put("version", item.version)
                    .put("nsfw", item.nsfw)
                    .put("apkUrl", item.apkUrl)
                    .put("iconUrl", item.iconUrl)
            )
        }
        return JSONObject()
            .put("savedAtMs", savedAtMs)
            .put("items", arr)
            .toString()
    }

    private fun parseCache(raw: String): Pair<Long, List<RepoExtensionItem>> {
        val root = JSONObject(raw)
        val savedAt = root.optLong("savedAtMs", 0L)
        val arr = root.optJSONArray("items") ?: JSONArray()
        val out = ArrayList<RepoExtensionItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                RepoExtensionItem(
                    name = o.optString("name", ""),
                    pkg = o.optString("pkg", ""),
                    apk = o.optString("apk", ""),
                    lang = o.optString("lang", ""),
                    version = o.optString("version", ""),
                    nsfw = o.optBoolean("nsfw", false),
                    apkUrl = o.optString("apkUrl", ""),
                    iconUrl = o.optString("iconUrl", "")
                )
            )
        }
        return savedAt to out
    }
}
