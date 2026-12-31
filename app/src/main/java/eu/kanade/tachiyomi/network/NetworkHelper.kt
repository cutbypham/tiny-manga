package eu.kanade.tachiyomi.network

import android.content.Context
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.UncaughtExceptionInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttp client backed by AndroidCookieJar (in-app WebView CookieManager).
 */
class NetworkHelper(val context: Context? = null) {
    val cookieJar: AndroidCookieJar by lazy { AndroidCookieJar() }

    val defaultUserAgent: String
        get() {
            cachedUserAgent?.let { return it }
            val ctx = context ?: appContextRef
            val resolved = if (ctx != null) {
                runCatching { android.webkit.WebSettings.getDefaultUserAgent(ctx) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            } else null
            return (resolved ?: FALLBACK_USER_AGENT).also { cachedUserAgent = it }
        }

    val defaultUserAgentProvider: () -> String
        get() = { defaultUserAgent }

    val client: OkHttpClient by lazy {
        val dispatcher = okhttp3.Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 12
        }
        val httpCacheDir = appContextRef?.cacheDir
        val builder = OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(okhttp3.ConnectionPool(10, 5, TimeUnit.MINUTES))
            .cookieJar(cookieJar)
            .addInterceptor(UncaughtExceptionInterceptor())
            .addInterceptor(UserAgentInterceptor(defaultUserAgentProvider))
            .addInterceptor(CloudflareInterceptor())
            .addInterceptor { chain ->
                val req = chain.request()
                val resp = chain.proceed(req)
                if (!resp.isSuccessful) {
                    android.util.Log.e("TinyMangaNet", "${resp.code} ${req.method} ${req.url}")
                }
                resp
            }
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(65, TimeUnit.SECONDS)
        httpCacheDir?.let { dir ->
            builder.cache(okhttp3.Cache(dir, 50L * 1024 * 1024))
        }
        builder.build()
    }

    /**
     * Alias kept for extension API compatibility. Shares the same client so
     * Cloudflare challenge handling applies there too.
     */
    @Suppress("unused")
    val cloudflareClient: OkHttpClient
        get() = client

    companion object {
        private const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        @Volatile private var appContextRef: Context? = null
        @Volatile private var cachedUserAgent: String? = null

        fun init(context: Context) {
            appContextRef = context.applicationContext
        }

        fun appContextOrNull(): Context? = appContextRef

        val default: NetworkHelper by lazy { NetworkHelper(appContextRef) }
        val cookieJar: AndroidCookieJar get() = default.cookieJar
        val client: OkHttpClient get() = default.client
    }
}
