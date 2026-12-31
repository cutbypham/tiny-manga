package com.cutbypham.tinymanga

import android.util.Log
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.math.BigDecimal
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

data class ChapterFetchResult(
    val mangaDetails: SManga?,
    val rawCount: Int,
    val chapters: List<SChapter>,
    val discoveredReadKeys: Set<String>
)

/**
 * Shared 1.6.x chapter fetcher, deduplicator, and canonical chapter matcher
 * used by both MangaDetailActivity and MainActivity.checkLibraryUpdates().
 */
object SourceChapterFetcher {
    private val CHAPTER_NUM_REGEX = Regex(
        "(?:chapter|ch\\.?|ep\\.?|episode)\\s*#?\\s*(\\d+(?:\\.\\d+)?)",
        RegexOption.IGNORE_CASE
    )
    private val VOL_SEASON_REGEX = Regex(
        "\\b(?:vol(?:ume)?\\.?|season|part|pt\\.?)\\s*#?\\s*(\\d+)|\\bs(\\d+)\\s*(?:ch|ep|chapter|episode)\\b",
        RegexOption.IGNORE_CASE
    )

    fun canonicalChapterKey(name: String, chapterNumber: Float = -1f): String {
        val volMatch = VOL_SEASON_REGEX.find(name)
        val scope = if (volMatch != null) {
            val num = volMatch.groupValues[1].ifBlank { volMatch.groupValues[2] }
            "s$num:"
        } else ""
        if (chapterNumber >= 0f && !chapterNumber.isNaN()) {
            return "${scope}num:${formatChapterNumber(chapterNumber)}"
        }
        val match = CHAPTER_NUM_REGEX.find(name)
        if (match != null) {
            val parsed = match.groupValues[1].toFloatOrNull()
            if (parsed != null && parsed >= 0f) {
                return "${scope}num:${formatChapterNumber(parsed)}"
            }
        }
        return "${scope}name:${ProgressStore.normalizeId(name)}"
    }

    private fun formatChapterNumber(value: Float): String {
        return runCatching {
            BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        }.getOrElse {
            val s = value.toString()
            if (s.endsWith(".0")) s.dropLast(2) else s
        }
    }

    fun isChapterRead(
        ch: SChapter,
        readUrls: Set<String>,
        readKeys: Set<String>
    ): Boolean {
        if (ch.url in readUrls) return true
        if (canonicalChapterKey(ch.name, ch.chapter_number) in readKeys) return true
        if (ProgressStore.normalizeId(ch.name) in readKeys) return true
        return false
    }

    fun deduplicateChapters(
        rawChapters: List<SChapter>,
        readUrls: Set<String> = emptySet(),
        readKeys: Set<String> = emptySet()
    ): Pair<List<SChapter>, Set<String>> {
        val groups = linkedMapOf<String, MutableList<SChapter>>()
        for (ch in rawChapters) {
            val key = canonicalChapterKey(ch.name, ch.chapter_number)
            groups.getOrPut(key) { mutableListOf() }.add(ch)
        }
        val discoveredReadKeys = mutableSetOf<String>()
        val result = ArrayList<SChapter>(groups.size)
        for ((key, group) in groups) {
            val anyRead = group.any { isChapterRead(it, readUrls, readKeys) }
            if (anyRead) discoveredReadKeys.add(key)

            val urlMatched = group.filter { it.url in readUrls }
            val best = if (urlMatched.isNotEmpty()) {
                urlMatched.maxBy { it.date_upload }
            } else {
                group.maxBy { it.date_upload }
            }
            result.add(best)
        }
        return result to discoveredReadKeys
    }

    fun fetch(
        source: Source,
        manga: SManga,
        readUrls: Set<String> = emptySet(),
        readKeys: Set<String> = emptySet()
    ): ChapterFetchResult {
        if (manga.memo == null) {
            manga.memo = JsonObject(emptyMap())
        }
        val pair: Pair<SManga?, List<SChapter>> = runBlocking {
            withTimeout(55_000L) {
                val updateMethod = source.javaClass.methods.firstOrNull {
                    it.name == "getMangaUpdate" && it.parameterTypes.size == 5
                }
                if (updateMethod != null) {
                    val raw = suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                        updateMethod.invoke(source, manga, emptyList<SChapter>(), true, true, cont)
                    }
                    extractUpdateResult(raw)
                } else {
                    coroutineScope {
                        val chDef = async(Dispatchers.IO) { source.getChapterList(manga) }
                        val detDef = if (manga.description.isNullOrBlank()) {
                            async(Dispatchers.IO) { runCatching { source.getMangaDetails(manga) }.getOrNull() }
                        } else {
                            null
                        }
                        detDef?.await() to chDef.await()
                    }
                }
            }
        }
        val rawChapters = pair.second
        val (deduped, discoveredReadKeys) = deduplicateChapters(rawChapters, readUrls, readKeys)
        Log.d(
            "TinyMangaNet",
            "Fetched ${rawChapters.size} raw -> ${deduped.size} unique for ${manga.title}"
        )
        return ChapterFetchResult(
            mangaDetails = pair.first,
            rawCount = rawChapters.size,
            chapters = deduped,
            discoveredReadKeys = discoveredReadKeys
        )
    }

    /**
     * Given newest-first chapters, prefers the oldest unread chapter above the
     * highest read chapter so unread promo Chapter 0 never hijacks Resume.
     */
    fun pickResumeChapter(
        chapters: List<SChapter>,
        isRead: (SChapter) -> Boolean
    ): SChapter? {
        if (chapters.isEmpty()) return null
        val readIndices = chapters.indices.filter { isRead(chapters[it]) }
        if (readIndices.isNotEmpty()) {
            val highestReadIdx = readIndices.minOrNull()!!
            val newerUnread = (highestReadIdx - 1 downTo 0)
                .map { chapters[it] }
                .firstOrNull { !isRead(it) }
            if (newerUnread != null) return newerUnread
        }
        return chapters.asReversed().firstOrNull { !isRead(it) } ?: chapters.first()
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractUpdateResult(raw: Any?): Pair<SManga?, List<SChapter>> {
        if (raw == null) return null to emptyList()
        if (raw is Pair<*, *>) {
            return (raw.first as? SManga) to ((raw.second as? List<SChapter>) ?: emptyList())
        }
        val m = runCatching { raw.javaClass.getMethod("getManga").invoke(raw) as? SManga }.getOrNull()
        val c = runCatching { raw.javaClass.getMethod("getChapters").invoke(raw) as? List<SChapter> }.getOrNull()
            ?: runCatching { raw.javaClass.getMethod("getChapterList").invoke(raw) as? List<SChapter> }.getOrNull()
            ?: emptyList()
        return m to c
    }
}
