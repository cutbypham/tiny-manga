package eu.kanade.tachiyomi.source.online

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.asObservableSuccess
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.security.MessageDigest

abstract class HttpSource : CatalogueSource {

    protected val network: NetworkHelper by lazy {
        runCatching { Injekt.get<NetworkHelper>() }.getOrDefault(NetworkHelper.default)
    }

    abstract val baseUrl: String
    open val versionId: Int = 1

    override val id: Long by lazy {
        val key = "${name.lowercase()}/$lang/$versionId"
        val bytes = MessageDigest.getInstance("MD5").digest(key.toByteArray())
        (0..7).map { bytes[it].toLong() and 0xff shl 8 * (7 - it) }.reduce(Long::or) and Long.MAX_VALUE
    }

    val headers: Headers by lazy { headersBuilder().build() }

    open val client: OkHttpClient
        get() = network.client

    protected open fun headersBuilder(): Headers.Builder = Headers.Builder().apply {
        add("User-Agent", network.defaultUserAgent)
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        return client.newCall(popularMangaRequest(page)).awaitSuccess().use { popularMangaParse(it) }
    }

    @Deprecated("Use suspend getPopularManga", ReplaceWith("getPopularManga(page)"))
    override fun fetchPopularManga(page: Int): Observable<MangasPage> {
        return client.newCall(popularMangaRequest(page))
            .asObservableSuccess()
            .map { response -> popularMangaParse(response) }
    }

    protected open fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException("popularMangaRequest not implemented")
    protected open fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException("popularMangaParse not implemented")

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        return client.newCall(searchMangaRequest(page, query, filters)).awaitSuccess().use { searchMangaParse(it) }
    }

    @Deprecated("Use suspend getSearchManga", ReplaceWith("getSearchManga(page, query, filters)"))
    override fun fetchSearchManga(page: Int, query: String, filters: FilterList): Observable<MangasPage> {
        return client.newCall(searchMangaRequest(page, query, filters))
            .asObservableSuccess()
            .map { response -> searchMangaParse(response) }
    }

    protected open fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = throw UnsupportedOperationException("searchMangaRequest not implemented")
    protected open fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException("searchMangaParse not implemented")

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        return client.newCall(latestUpdatesRequest(page)).awaitSuccess().use { latestUpdatesParse(it) }
    }

    @Deprecated("Use suspend getLatestUpdates", ReplaceWith("getLatestUpdates(page)"))
    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> {
        return client.newCall(latestUpdatesRequest(page))
            .asObservableSuccess()
            .map { response -> latestUpdatesParse(response) }
    }

    protected open fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException("latestUpdatesRequest not implemented")
    protected open fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException("latestUpdatesParse not implemented")

    override suspend fun getMangaDetails(manga: SManga): SManga {
        return client.newCall(mangaDetailsRequest(manga)).awaitSuccess().use {
            mangaDetailsParse(it).apply { initialized = true }
        }
    }

    @Deprecated("Use suspend getMangaDetails", ReplaceWith("getMangaDetails(manga)"))
    override fun fetchMangaDetails(manga: SManga): Observable<SManga> {
        return client.newCall(mangaDetailsRequest(manga))
            .asObservableSuccess()
            .map { response -> mangaDetailsParse(response).apply { initialized = true } }
    }

    private fun resolveUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = baseUrl.trimEnd('/')
        val rel = path.trimStart('/')
        return "$base/$rel"
    }

    open fun mangaDetailsRequest(manga: SManga): Request = GET(resolveUrl(manga.url), headers)
    protected open fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException("mangaDetailsParse not implemented")

    override suspend fun getChapterList(manga: SManga): List<SChapter> {
        return client.newCall(chapterListRequest(manga)).awaitSuccess().use { chapterListParse(it) }
    }

    @Deprecated("Use suspend getChapterList", ReplaceWith("getChapterList(manga)"))
    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> {
        return client.newCall(chapterListRequest(manga))
            .asObservableSuccess()
            .map { response -> chapterListParse(response) }
    }

    open fun chapterListRequest(manga: SManga): Request = GET(resolveUrl(manga.url), headers)
    protected open fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException("chapterListParse not implemented")

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        return client.newCall(pageListRequest(chapter)).awaitSuccess().use { pageListParse(it) }
    }

    @Deprecated("Use suspend getPageList", ReplaceWith("getPageList(chapter)"))
    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> {
        return client.newCall(pageListRequest(chapter))
            .asObservableSuccess()
            .map { response -> pageListParse(response) }
    }

    open fun pageListRequest(chapter: SChapter): Request = GET(resolveUrl(chapter.url), headers)
    protected open fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException("pageListParse not implemented")

    open suspend fun getImageUrl(page: Page): String {
        return client.newCall(imageUrlRequest(page)).awaitSuccess().use { imageUrlParse(it) }
    }

    open fun fetchImageUrl(page: Page): Observable<String> {
        return client.newCall(imageUrlRequest(page))
            .asObservableSuccess()
            .map { response -> imageUrlParse(response) }
    }

    open fun imageUrlRequest(page: Page): Request = GET(page.url, headers)
    protected open fun imageUrlParse(response: Response): String = throw UnsupportedOperationException("imageUrlParse not implemented")

    open suspend fun getImage(page: Page): Response {
        return client.newCall(imageRequest(page)).awaitSuccess()
    }

    open fun fetchImage(page: Page): Observable<Response> {
        return client.newCall(imageRequest(page)).asObservableSuccess()
    }

    open fun imageRequest(page: Page): Request = GET(page.imageUrl!!, headers)

    open fun getMangaUrl(manga: SManga): String = baseUrl + manga.url
    open fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    fun SManga.setUrlWithoutDomain(url: String) {
        this.url = getUrlWithoutDomain(url)
    }

    fun SChapter.setUrlWithoutDomain(url: String) {
        this.url = getUrlWithoutDomain(url)
    }

    private fun getUrlWithoutDomain(orig: String): String {
        return try {
            val uri = java.net.URI(orig.replace(" ", "%20"))
            var out = uri.path
            if (uri.query != null) out += "?" + uri.query
            if (uri.fragment != null) out += "#" + uri.fragment
            out
        } catch (e: Exception) {
            orig
        }
    }

    override fun toString(): String = "$name (${lang.uppercase()})"
}
