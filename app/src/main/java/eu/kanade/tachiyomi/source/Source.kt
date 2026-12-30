package eu.kanade.tachiyomi.source

/**
 * Minimal runtime contract for user-installed Tachiyomi/Mihon extension APKs.
 */
interface Source {
    val id: Long
    val name: String
    val lang: String
        get() = ""
}

interface SourceFactory {
    fun createSources(): List<Source>
}
