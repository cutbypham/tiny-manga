package eu.kanade.tachiyomi.network

import android.webkit.CookieManager
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * Shares cookies between OkHttp and Android's built-in WebView CookieManager.
 * No external browser cookies are accessed or imported.
 */
class AndroidCookieJar : CookieJar {
    private val manager: CookieManager? by lazy { runCatching { CookieManager.getInstance() }.getOrNull() }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val m = manager ?: return
        val urlString = url.toString()
        for (cookie in cookies) {
            m.setCookie(urlString, cookie.toString())
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val m = manager ?: return emptyList()
        val raw = m.getCookie(url.toString()) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split(';')
            .mapNotNull { Cookie.parse(url, it.trim()) }
    }

    fun get(url: HttpUrl): List<Cookie> = loadForRequest(url)

    fun remove(url: HttpUrl, cookieNames: List<String>? = null, maxAge: Int = -1): Int {
        val m = manager ?: return 0
        val urlString = url.toString()
        val existing = loadForRequest(url)
        var removed = 0
        for (cookie in existing) {
            if (cookieNames == null || cookie.name in cookieNames) {
                m.setCookie(urlString, "${cookie.name}=; Max-Age=$maxAge; Path=${cookie.path}")
                removed++
            }
        }
        return removed
    }
}
