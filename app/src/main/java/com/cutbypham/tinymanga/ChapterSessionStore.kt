package com.cutbypham.tinymanga

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Lightweight in-process session store for chapter lists, keyed by a short session token.
 * Replaces passing full chapter URL/name/memo ArrayLists through Intent extras, which
 * breaches Android's ~1 MB Binder limit on long series (TransactionTooLargeException).
 *
 * Bounded to the last 4 sessions; oldest entries are evicted automatically.
 */
object ChapterSessionStore {
    private const val MAX_SESSIONS = 4

    private val sessions = ConcurrentHashMap<String, List<ChapterRef>>()
    private val order = ConcurrentLinkedQueue<String>()

    data class ChapterRef(val url: String, val name: String, val memo: String?)

    /** Store a chapter list under [token], evicting the oldest session if at capacity. */
    fun put(token: String, chapters: List<ChapterRef>) {
        if (!sessions.containsKey(token)) {
            order.offer(token)
            while (order.size > MAX_SESSIONS) {
                order.poll()?.let { sessions.remove(it) }
            }
        }
        sessions[token] = chapters
    }

    /** Retrieve the chapter list for [token], or null if absent/evicted. */
    fun get(token: String): List<ChapterRef>? = sessions[token]

    /** Remove [token] after the ReaderActivity has consumed it (optional cleanup). */
    fun remove(token: String) {
        sessions.remove(token)
        order.remove(token)
    }
}
