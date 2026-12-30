package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.zip.GZIPInputStream

data class RepoExtensionItem(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val version: String,
    val versionCode: Long = 0L,
    val nsfw: Boolean,
    val apkUrl: String,
    val iconUrl: String = "",
    val baseUrl: String = "",
    val repoShortName: String = ""
)

/**
 * Fetches user-provided Tachiyomi/Mihon/Keiyoushi extension repo index files
 * (`index.pb` gzipped Protobuf, `index.min.json`, or `index.json`), with RAM + disk caching.
 * Zero default repo URLs are bundled in tiny-manga.
 */
object ExtensionRepoClient {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_REPOS = "user_extension_repos"
    private const val CACHE_FILE = "repo_index_cache_v2.json"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    @Volatile private var memCache: List<RepoExtensionItem>? = null
    @Volatile private var memCacheTimeMs: Long = 0L
    @Volatile var lastError: String? = null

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
        lastError = null
        runCatching { File(context.cacheDir, CACHE_FILE).delete() }
    }

    fun normalizeRepoUrl(raw: String): String {
        var clean = raw.trim()
        if (clean.isEmpty()) return ""
        if (clean.endsWith(".pb/index.min.json", ignoreCase = true)) {
            clean = clean.removeSuffix("/index.min.json")
        } else if (clean.endsWith(".pb/index.json", ignoreCase = true)) {
            clean = clean.removeSuffix("/index.json")
        }
        return when {
            clean.endsWith(".pb", ignoreCase = true) || clean.endsWith(".json", ignoreCase = true) -> clean
            clean.endsWith("/") -> "${clean}index.pb"
            else -> "$clean/index.pb"
        }
    }

    fun languageLabel(code: String): String {
        val norm = code.trim().lowercase(Locale.ENGLISH)
        return when (norm) {
            "", "all" -> "Multi"
            "en" -> "English"
            "ja" -> "Japanese"
            "ko" -> "Korean"
            "zh", "zh-hans", "zh-hant" -> "Chinese"
            "vi" -> "Vietnamese"
            "es", "es-419" -> "Spanish"
            "fr" -> "French"
            "de" -> "German"
            "pt", "pt-br" -> "Portuguese"
            "id" -> "Indonesian"
            "ru" -> "Russian"
            "ar" -> "Arabic"
            "th" -> "Thai"
            else -> runCatching {
                Locale(norm.substringBefore('-')).getDisplayLanguage(Locale.ENGLISH)
                    .takeIf { it.isNotBlank() && !it.equals(norm, ignoreCase = true) }
            }.getOrNull() ?: code.uppercase(Locale.ENGLISH)
        }
    }

    fun fetchAllCached(context: Context, forceRefresh: Boolean = false): List<RepoExtensionItem> {
        val repos = getRepos(context)
        if (repos.isEmpty()) {
            lastError = null
            return emptyList()
        }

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
                    lastError = null
                    return disk.second
                }
            }
        }

        lastError = null
        val errors = mutableListOf<String>()
        val combined = linkedMapOf<String, RepoExtensionItem>()
        for (repoUrl in repos) {
            val result = fetchIndex(repoUrl)
            result.onFailure { err ->
                errors.add(err.message ?: err.javaClass.simpleName)
            }
            val items = result.getOrDefault(emptyList())
            for (item in items) {
                val key = item.pkg.ifBlank { item.apk }
                combined.putIfAbsent(key, item)
            }
        }
        val list = combined.values.sortedBy { it.name.lowercase(Locale.ENGLISH) }
        if (list.isNotEmpty()) {
            memCache = list
            memCacheTimeMs = now
            lastError = null
            runCatching {
                File(context.cacheDir, CACHE_FILE).writeText(serializeCache(now, list), Charsets.UTF_8)
            }
        } else if (errors.isNotEmpty()) {
            lastError = errors.first()
        }
        return list
    }

    fun fetchIndex(repoUrl: String): Result<List<RepoExtensionItem>> = runCatching {
        val normalized = normalizeRepoUrl(repoUrl)
        val baseDir = normalized.substringBeforeLast('/') + "/"
        val candidates = buildList {
            add(normalized)
            when {
                normalized.endsWith(".pb", ignoreCase = true) -> {
                    add("${baseDir}index.min.json")
                    add("${baseDir}index.json")
                }
                normalized.endsWith("index.min.json", ignoreCase = true) -> {
                    add("${baseDir}index.pb")
                    add("${baseDir}index.json")
                }
                normalized.endsWith("index.json", ignoreCase = true) -> {
                    add("${baseDir}index.pb")
                    add("${baseDir}index.min.json")
                }
            }
        }.distinct()

        var firstErr: Throwable? = null
        for (candidate in candidates) {
            val res = runCatching { fetchRawIndex(candidate) }
            if (res.isSuccess) return@runCatching res.getOrThrow()
            if (firstErr == null) firstErr = res.exceptionOrNull()
        }
        throw firstErr ?: error("Failed to fetch repo index")
    }

    private fun fetchRawIndex(url: String): List<RepoExtensionItem> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", NetworkHelper.default.defaultUserAgent)
            .build()
        val rawBytes = NetworkHelper.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body?.bytes() ?: error("Empty response")
        }
        val bytes = if (rawBytes.size >= 2 &&
            rawBytes[0] == 0x1F.toByte() &&
            rawBytes[1] == 0x8B.toByte()
        ) {
            GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
        } else {
            rawBytes
        }

        val firstNonWs = bytes.firstOrNull { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
        return if (firstNonWs == '['.code.toByte() || firstNonWs == '{'.code.toByte()) {
            parseJsonIndex(url, String(bytes, Charsets.UTF_8))
        } else {
            parseProtobufIndex(bytes)
        }
    }

    private fun parseJsonIndex(url: String, body: String): List<RepoExtensionItem> {
        val baseDir = url.substringBeforeLast('/') + "/"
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
                rawIcon.isNotBlank() -> "$baseDir$rawIcon"
                pkg.isNotBlank() -> "${baseDir}icon/$pkg.png"
                else -> ""
            }
            val sourcesArr = obj.optJSONArray("sources")
            val firstBaseUrl = if (sourcesArr != null && sourcesArr.length() > 0) {
                sourcesArr.optJSONObject(0)?.optString("baseUrl", "").orEmpty()
            } else {
                ""
            }
            out.add(
                RepoExtensionItem(
                    name = cleanName(obj.optString("name", apk)),
                    pkg = pkg,
                    apk = apk.substringAfterLast('/'),
                    lang = obj.optString("lang", ""),
                    version = obj.optString("version", ""),
                    versionCode = obj.optLong("code", 0L),
                    nsfw = obj.optInt("nsfw", 0) == 1,
                    apkUrl = if (apk.startsWith("http")) apk else "${baseDir}apk/$apk",
                    iconUrl = iconUrl,
                    baseUrl = firstBaseUrl,
                    repoShortName = ""
                )
            )
        }
        return out.sortedBy { it.name.lowercase(Locale.ENGLISH) }
    }

    private fun parseProtobufIndex(data: ByteArray): List<RepoExtensionItem> {
        var repoName = ""
        var repoShortName = ""
        val extRanges = mutableListOf<Pair<Int, Int>>()

        val pos = intArrayOf(0)
        val end = data.size
        while (pos[0] < end) {
            val tag = readVarint(data, pos, end) ?: break
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when (wireType) {
                2 -> {
                    val len = readVarint(data, pos, end)?.toInt() ?: break
                    val start = pos[0]
                    if (len < 0 || start + len > end) break
                    pos[0] = start + len
                    when (field) {
                        1 -> repoName = String(data, start, len, Charsets.UTF_8)
                        2 -> repoShortName = String(data, start, len, Charsets.UTF_8)
                        101 -> extRanges.add(start to (start + len))
                    }
                }
                else -> if (!skipField(data, pos, end, wireType)) break
            }
        }

        val shortTag = repoShortName.ifBlank { repoName }
        val out = ArrayList<RepoExtensionItem>()
        for ((listStart, listEnd) in extRanges) {
            val lpos = intArrayOf(listStart)
            while (lpos[0] < listEnd) {
                val tag = readVarint(data, lpos, listEnd) ?: break
                val field = (tag ushr 3).toInt()
                val wireType = (tag and 7L).toInt()
                if (wireType == 2) {
                    val len = readVarint(data, lpos, listEnd)?.toInt() ?: break
                    val estart = lpos[0]
                    if (len < 0 || estart + len > listEnd) break
                    lpos[0] = estart + len
                    if (field == 1) {
                        parseProtobufExtension(data, estart, estart + len, shortTag)?.let { out.add(it) }
                    }
                } else if (!skipField(data, lpos, listEnd, wireType)) {
                    break
                }
            }
        }
        return out.sortedBy { it.name.lowercase(Locale.ENGLISH) }
    }

    private fun parseProtobufExtension(
        data: ByteArray,
        start: Int,
        end: Int,
        repoShortName: String
    ): RepoExtensionItem? {
        var name = ""
        var pkg = ""
        var apkUrl = ""
        var iconUrl = ""
        var versionCode = 0L
        var version = ""
        var contentRating = 0L
        val sourceLangs = mutableListOf<String>()
        var firstBaseUrl = ""

        val pos = intArrayOf(start)
        while (pos[0] < end) {
            val tag = readVarint(data, pos, end) ?: break
            val field = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when (wireType) {
                0 -> {
                    val v = readVarint(data, pos, end) ?: break
                    when (field) {
                        5 -> versionCode = v
                        7 -> contentRating = v
                    }
                }
                2 -> {
                    val len = readVarint(data, pos, end)?.toInt() ?: break
                    val fStart = pos[0]
                    if (len < 0 || fStart + len > end) break
                    val fEnd = fStart + len
                    pos[0] = fEnd
                    when (field) {
                        1 -> name = String(data, fStart, len, Charsets.UTF_8)
                        2 -> pkg = String(data, fStart, len, Charsets.UTF_8)
                        3 -> {
                            val apos = intArrayOf(fStart)
                            while (apos[0] < fEnd) {
                                val atag = readVarint(data, apos, fEnd) ?: break
                                val af = (atag ushr 3).toInt()
                                val awt = (atag and 7L).toInt()
                                if (awt == 2) {
                                    val alen = readVarint(data, apos, fEnd)?.toInt() ?: break
                                    val aStart = apos[0]
                                    if (alen < 0 || aStart + alen > fEnd) break
                                    apos[0] = aStart + alen
                                    when (af) {
                                        1 -> apkUrl = String(data, aStart, alen, Charsets.UTF_8)
                                        2 -> iconUrl = String(data, aStart, alen, Charsets.UTF_8)
                                    }
                                } else if (!skipField(data, apos, fEnd, awt)) {
                                    break
                                }
                            }
                        }
                        6 -> version = String(data, fStart, len, Charsets.UTF_8)
                        8 -> {
                            val spos = intArrayOf(fStart)
                            var sLang = ""
                            var sBaseUrl = ""
                            while (spos[0] < fEnd) {
                                val stag = readVarint(data, spos, fEnd) ?: break
                                val sf = (stag ushr 3).toInt()
                                val swt = (stag and 7L).toInt()
                                if (swt == 2) {
                                    val slen = readVarint(data, spos, fEnd)?.toInt() ?: break
                                    val sStart = spos[0]
                                    if (slen < 0 || sStart + slen > fEnd) break
                                    spos[0] = sStart + slen
                                    when (sf) {
                                        3 -> sLang = String(data, sStart, slen, Charsets.UTF_8)
                                        4 -> sBaseUrl = String(data, sStart, slen, Charsets.UTF_8)
                                    }
                                } else if (!skipField(data, spos, fEnd, swt)) {
                                    break
                                }
                            }
                            if (sLang.isNotBlank()) sourceLangs.add(sLang)
                            if (firstBaseUrl.isBlank() && sBaseUrl.isNotBlank()) firstBaseUrl = sBaseUrl
                        }
                    }
                }
                else -> if (!skipField(data, pos, end, wireType)) break
            }
        }

        if (apkUrl.isBlank()) return null
        val pkgLang = pkg.substringAfter(".extension.", "").substringBefore('.').lowercase(Locale.ENGLISH)
        val distinctLangs = sourceLangs.map { it.lowercase(Locale.ENGLISH) }.distinct()
        val lang = when {
            pkgLang == "all" || "all" in distinctLangs || distinctLangs.size > 1 -> "all"
            sourceLangs.isNotEmpty() -> sourceLangs.first()
            pkgLang.isNotBlank() -> pkgLang
            else -> "en"
        }

        return RepoExtensionItem(
            name = cleanName(name.ifBlank { pkg.ifBlank { apkUrl.substringAfterLast('/') } }),
            pkg = pkg,
            apk = apkUrl.substringAfterLast('/'),
            lang = lang,
            version = version,
            versionCode = versionCode,
            nsfw = contentRating >= 3L,
            apkUrl = apkUrl,
            iconUrl = iconUrl,
            baseUrl = firstBaseUrl,
            repoShortName = repoShortName
        )
    }

    private fun readVarint(data: ByteArray, pos: IntArray, end: Int): Long? {
        var result = 0L
        var shift = 0
        while (pos[0] < end && shift < 64) {
            val b = data[pos[0]++].toInt() and 0xFF
            result = result or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
        return null
    }

    private fun skipField(data: ByteArray, pos: IntArray, end: Int, wireType: Int): Boolean {
        return when (wireType) {
            0 -> readVarint(data, pos, end) != null
            1 -> {
                if (pos[0] + 8 > end) return false
                pos[0] += 8
                true
            }
            2 -> {
                val len = readVarint(data, pos, end)?.toInt() ?: return false
                if (len < 0 || pos[0] + len > end) return false
                pos[0] += len
                true
            }
            5 -> {
                if (pos[0] + 4 > end) return false
                pos[0] += 4
                true
            }
            else -> false
        }
    }

    private fun cleanName(raw: String): String =
        raw.removePrefix("Tachiyomi: ").removePrefix("Mihon: ").trim()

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
                    .put("versionCode", item.versionCode)
                    .put("nsfw", item.nsfw)
                    .put("apkUrl", item.apkUrl)
                    .put("iconUrl", item.iconUrl)
                    .put("baseUrl", item.baseUrl)
                    .put("repoShortName", item.repoShortName)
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
                    versionCode = o.optLong("versionCode", 0L),
                    nsfw = o.optBoolean("nsfw", false),
                    apkUrl = o.optString("apkUrl", ""),
                    iconUrl = o.optString("iconUrl", ""),
                    baseUrl = o.optString("baseUrl", ""),
                    repoShortName = o.optString("repoShortName", "")
                )
            )
        }
        return savedAt to out
    }
}
