package eu.kanade.tachiyomi.source

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import rx.Observable

interface Source {
    val id: Long
    val name: String
    val lang: String
        get() = ""

    @Deprecated("Use suspend getMangaDetails", ReplaceWith("getMangaDetails(manga)"))
    fun fetchMangaDetails(manga: SManga): Observable<SManga> = Observable.just(manga)

    @Deprecated("Use suspend getChapterList", ReplaceWith("getChapterList(manga)"))
    fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = Observable.empty()

    @Deprecated("Use suspend getPageList", ReplaceWith("getPageList(chapter)"))
    fun fetchPageList(chapter: SChapter): Observable<List<Page>> = Observable.empty()

    suspend fun getMangaDetails(manga: SManga): SManga = fetchMangaDetails(manga).toBlocking().first()
    suspend fun getChapterList(manga: SManga): List<SChapter> = fetchChapterList(manga).toBlocking().first()
    suspend fun getPageList(chapter: SChapter): List<Page> = fetchPageList(chapter).toBlocking().first()
}

interface SourceFactory {
    fun createSources(): List<Source>
}

interface CatalogueSource : Source {
    override val lang: String
    val supportsLatest: Boolean

    @Deprecated("Use suspend getPopularManga", ReplaceWith("getPopularManga(page)"))
    fun fetchPopularManga(page: Int): Observable<MangasPage>

    @Deprecated("Use suspend getSearchManga", ReplaceWith("getSearchManga(page, query, filters)"))
    fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage>

    @Deprecated("Use suspend getLatestUpdates", ReplaceWith("getLatestUpdates(page)"))
    fun fetchLatestUpdates(page: Int): Observable<MangasPage>

    suspend fun getPopularManga(page: Int): MangasPage = fetchPopularManga(page).toBlocking().first()
    suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        fetchSearchManga(page, query, filters).toBlocking().first()
    suspend fun getLatestUpdates(page: Int): MangasPage = fetchLatestUpdates(page).toBlocking().first()

    fun getFilterList(): FilterList = FilterList()
}
