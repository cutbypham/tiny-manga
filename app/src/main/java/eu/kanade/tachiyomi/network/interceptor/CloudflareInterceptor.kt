package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Compatibility stub required by Tachiyomi/Mihon extension APKs that check for
 * `CloudflareInterceptor` in `NetworkHelper.client.interceptors`.
 *
 * Does NOT perform any automatic CAPTCHA or anti-bot bypass.
 * If a server returns a challenge response, fails cleanly so the user can open
 * the page manually in the in-app WebView.
 */
class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val isChallenge = response.code in listOf(403, 503) &&
            response.header("cf-mitigated") == "challenge"
        if (isChallenge) {
            response.close()
            throw IOException("Site requires manual verification — open WebView")
        }
        return response
    }
}
