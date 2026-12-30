package com.cutbypham.tinymanga

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import java.util.Locale

data class FuzzyMatch(
    val score: Int,
    val indices: IntArray
)

/**
 * Lightweight fuzzy subsequence matcher with character-level highlighting.
 */
object FuzzyMatcher {

    fun match(text: String, rawQuery: String): FuzzyMatch? {
        val query = rawQuery.trim()
        if (query.isEmpty()) return FuzzyMatch(0, IntArray(0))

        val lowerText = text.lowercase(Locale.ROOT)
        val lowerQuery = query.lowercase(Locale.ROOT)

        // Fast path: contiguous substring match gets a strong score boost
        val subIdx = lowerText.indexOf(lowerQuery)
        if (subIdx >= 0) {
            val indices = IntArray(lowerQuery.length) { subIdx + it }
            val startBonus = if (subIdx == 0) 60 else if (isBoundary(lowerText, subIdx)) 30 else 0
            val score = 120 + startBonus + (lowerQuery.length * 10) - subIdx
            return FuzzyMatch(score, indices)
        }

        // Ordered subsequence fuzzy match
        val matched = IntArray(lowerQuery.length)
        var qi = 0
        var prevIdx = -2
        var score = 0
        for (ti in lowerText.indices) {
            if (lowerText[ti] == lowerQuery[qi]) {
                matched[qi] = ti
                score += 10
                if (ti == 0 || isBoundary(lowerText, ti)) score += 15
                if (ti == prevIdx + 1) score += 12
                prevIdx = ti
                qi++
                if (qi == lowerQuery.length) {
                    // Slight penalty for long gaps
                    val span = matched.last() - matched.first() + 1
                    score -= (span - lowerQuery.length).coerceAtMost(40)
                    return FuzzyMatch(score, matched)
                }
            }
        }
        return null
    }

    private fun isBoundary(s: String, idx: Int): Boolean {
        if (idx <= 0) return true
        val c = s[idx - 1]
        return c == ' ' || c == '-' || c == ':' || c == '_' || c == '/' || c == '.'
    }

    fun highlight(
        text: String,
        indices: IntArray,
        fgColor: Int = 0xFF000000.toInt(),
        bgColor: Int = 0xFFFFFFFF.toInt()
    ): CharSequence {
        if (indices.isEmpty() || text.isEmpty()) return text
        val span = SpannableString(text)
        for (i in indices) {
            if (i in text.indices) {
                span.setSpan(ForegroundColorSpan(fgColor), i, i + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                span.setSpan(StyleSpan(Typeface.BOLD), i, i + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                span.setSpan(BackgroundColorSpan(bgColor), i, i + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return span
    }
}
