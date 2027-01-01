package com.cutbypham.tinymanga

import android.content.SharedPreferences

/**
 * Safe accessors for SharedPreferences keys that are supposed to hold a `Set<String>`.
 *
 * Old backup restores could overwrite a StringSet key with its `toString()` form
 * (e.g. `"[pkg.a, pkg.b]"`), causing `getStringSet` to throw `ClassCastException`.
 * [read] tolerates that legacy String form and self-heals the stored value back
 * into a proper StringSet.
 */
internal object StringSetPrefs {

    fun read(prefs: SharedPreferences, key: String): Set<String> {
        val raw = prefs.all[key]
        val parsed = when (raw) {
            is Set<*> -> raw.mapNotNull { it as? String }.filter { it.isNotBlank() }.toSet()
            is String -> parseLegacyString(raw)
            else -> emptySet()
        }
        if (raw is String) {
            runCatching { prefs.edit().putStringSet(key, parsed).apply() }
        }
        return parsed
    }

    fun write(prefs: SharedPreferences, key: String, values: Set<String>) {
        prefs.edit().putStringSet(key, values.toSet()).apply()
    }

    /**
     * Parses the legacy `Set.toString()` form (`[a, b]`) as well as a single raw value.
     */
    fun parseLegacyString(raw: String): Set<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptySet()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val inner = trimmed.substring(1, trimmed.length - 1).trim()
            if (inner.isEmpty()) return emptySet()
            return inner.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        }
        return setOf(trimmed)
    }
}
