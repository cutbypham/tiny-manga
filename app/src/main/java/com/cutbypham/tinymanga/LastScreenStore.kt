package com.cutbypham.tinymanga

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/** Small private navigation checkpoint used when Android recreates the app task. */
object LastScreenStore {
    private const val PREFS_NAME = "tiny_manga_prefs"
    private const val KEY_SCREEN = "last_screen"
    private const val KEY_MAIN_TAB = "last_main_tab"
    private const val KEY_READER_ROUTE = "last_reader_route"
    private const val SCREEN_MAIN = "main"
    private const val SCREEN_READER = "reader"

    fun lastMainTab(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MAIN_TAB, "LIBRARY") ?: "LIBRARY"

    fun isReaderLastScreen(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SCREEN, SCREEN_MAIN) == SCREEN_READER

    fun saveMainTab(context: Context, tab: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MAIN_TAB, tab)
            .putString(KEY_SCREEN, SCREEN_MAIN)
            .apply()
    }

    fun saveReader(
        context: Context,
        uri: String?,
        isTree: Boolean,
        sourceId: Long,
        sourceName: String,
        mangaUrl: String,
        mangaThumb: String?,
        chapterUrl: String,
        chapterName: String,
        chapterMemo: String?,
        mangaTitle: String,
        chapterIndex: Int,
        fromDetail: Boolean,
        page: Int,
        mode: String,
        scrollOffset: Int
    ) {
        val route = JSONObject()
            .put("uri", uri.orEmpty())
            .put("isTree", isTree)
            .put("sourceId", sourceId)
            .put("sourceName", sourceName)
            .put("mangaUrl", mangaUrl)
            .put("mangaThumb", mangaThumb.orEmpty())
            .put("chapterUrl", chapterUrl)
            .put("chapterName", chapterName)
            .put("chapterMemo", chapterMemo.orEmpty())
            .put("mangaTitle", mangaTitle)
            .put("chapterIndex", chapterIndex)
            .put("fromDetail", fromDetail)
            .put("page", page.coerceAtLeast(0))
            .put("mode", mode)
            .put("scrollOffset", scrollOffset)

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SCREEN, SCREEN_READER)
            .putString(KEY_READER_ROUTE, route.toString())
            .apply()
    }

    fun readerIntent(context: Context): Intent? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val route = runCatching {
            JSONObject(prefs.getString(KEY_READER_ROUTE, null) ?: return null)
        }.getOrNull() ?: return null
        val uri = route.optString("uri", "").ifBlank { null }
        val sourceId = route.optLong("sourceId", -1L)
        val chapterUrl = route.optString("chapterUrl", "")
        if (uri.isNullOrBlank() && (sourceId == -1L || chapterUrl.isBlank())) return null

        return Intent(context, ReaderActivity::class.java).apply {
            if (uri != null) putExtra(ReaderActivity.EXTRA_URI, uri)
            putExtra(ReaderActivity.EXTRA_IS_TREE, route.optBoolean("isTree", false))
            putExtra(ReaderActivity.EXTRA_SOURCE_ID, sourceId)
            putExtra(ReaderActivity.EXTRA_SOURCE_NAME, route.optString("sourceName", ""))
            putExtra(ReaderActivity.EXTRA_MANGA_URL, route.optString("mangaUrl", ""))
            putExtra(ReaderActivity.EXTRA_MANGA_THUMB, route.optString("mangaThumb", ""))
            putExtra(ReaderActivity.EXTRA_CHAPTER_URL, chapterUrl)
            putExtra(ReaderActivity.EXTRA_CHAPTER_NAME, route.optString("chapterName", "1"))
            putExtra(ReaderActivity.EXTRA_CHAPTER_MEMO, route.optString("chapterMemo", ""))
            putExtra(ReaderActivity.EXTRA_MANGA_TITLE, route.optString("mangaTitle", "tiny-manga"))
            putExtra(ReaderActivity.EXTRA_CHAPTER_INDEX, route.optInt("chapterIndex", -1))
            putExtra(ReaderActivity.EXTRA_FROM_DETAIL, route.optBoolean("fromDetail", false))
            putExtra(ReaderActivity.EXTRA_INITIAL_PAGE, route.optInt("page", 0).coerceAtLeast(0))
            putExtra(ReaderActivity.EXTRA_INITIAL_SCROLL_OFFSET, route.optInt("scrollOffset", 0))
            putExtra(ReaderActivity.EXTRA_MODE, route.optString("mode", ProgressStore.MODE_VERTICAL))
            putExtra(ReaderActivity.EXTRA_RESTORE_CHAPTER_LIST, sourceId != -1L && route.optString("mangaUrl").isNotBlank())
        }
    }

    fun clearReader(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_READER_ROUTE)
            .putString(KEY_SCREEN, SCREEN_MAIN)
            .apply()
    }
}
