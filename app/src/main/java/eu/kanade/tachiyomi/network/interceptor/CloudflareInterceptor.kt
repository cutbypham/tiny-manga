package eu.kanade.tachiyomi.network.interceptor

import android.util.Log
import eu.kanade.tachiyomi.network.CloudflareSolver
import eu.kanade.tachiyomi.network.NetworkHelper
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Detects Cloudflare browser challenges and resolves them through the in-app
 * WebView (shared CookieManager, matching User-Agent), then retries the
 * original request once with the fresh cf_clearance cookie.
 *
 * Non-solvable blocks still fail cleanly with an IOException.
 */
/**
 * Key for tagging OkHttp requests that must NOT trigger an interactive Cloudflare WebView prompt.
 * Background preloaders / updaters should tag requests with this to avoid stealing the screen.
 */
const val NO_CLOUDFLARE_PROMPT_TAG = "NoCloudflarePrompt"

class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!isCloudflareChallenge(response)) return response
        // Background-tagged requests must never launch an interactive WebView.
        val tag = request.tag()
        if (tag != null && tag == NO_CLOUDFLARE_PROMPT_TAG) {
            response.close()
            throw IOException("Cloudflare challenge blocked (background request)")
        }
        val challengeUrl = response.request.url.toString()
        val status = response.code
        val mitigated = response.header("cf-mitigated")
        val cfRay = response.header("cf-ray")
        response.close()
        Log.i(
            "TinyMangaNet",
            "Cloudflare challenge ($status, mitigated=$mitigated, cfRay=$cfRay) on $challengeUrl"
        )
        val context = NetworkHelper.appContextOrNull()
        if (context == null) {
            throw IOException("Cloudflare verification needs app context")
        }
        val userAgent = request.header("User-Agent") ?: NetworkHelper.default.defaultUserAgent
        val solved = CloudflareSolver.solve(context, challengeUrl, userAgent) {
            chain.call().isCanceled()
        }
        if (!solved) {
            throw IOException("Cloudflare verification not completed")
        }
        val retry = chain.proceed(request)
        if (isCloudflareChallenge(retry)) {
            retry.close()
            CloudflareSolver.markFailed(challengeUrl)
            throw IOException("Cloudflare challenge still active after verification")
        }
        Log.i("TinyMangaNet", "Cloudflare verification succeeded, retried ${request.url}")
        return retry
    }

    private fun isCloudflareChallenge(response: Response): Boolean {
        if (response.code != 403 && response.code != 429 && response.code != 503) return false
        if (response.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) return true
        val server = response.header("Server").orEmpty()
        val hasCfRay = response.header("cf-ray") != null
        if (!server.contains("cloudflare", ignoreCase = true) && !hasCfRay) return false
        val contentType = response.header("Content-Type").orEmpty()
        if (contentType.isNotEmpty() && !contentType.contains("text/html", ignoreCase = true)) return false
        val body = runCatching {
            response.peekBody(64L * 1024L).string().lowercase()
        }.getOrDefault("")
        if (body.isEmpty()) return false
        return "just a moment" in body ||
            "checking your browser" in body ||
            "enable javascript and cookies" in body ||
            "cf-browser-verification" in body ||
            "cf_chl_opt" in body ||
            "cf_chl_2" in body ||
            "challenge-platform" in body ||
            "verify you are human" in body
    }
}
