package eu.kanade.tachiyomi.network

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.webkit.CookieManager
import com.cutbypham.tinymanga.TinyMangaApp
import com.cutbypham.tinymanga.WebViewActivity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

/**
 * Resolves Cloudflare browser challenges by loading the challenged URL in the
 * in-app WebView (shared CookieManager + matching User-Agent) and waiting for
 * the resulting cf_clearance cookie.
 *
 * Solves are serialized so at most one verification WebView is shown at a time,
 * and concurrent requests for the same host reuse a solve that just finished.
 */
object CloudflareSolver {
    private const val TAG = "TinyMangaNet"
    private const val WAIT_TIMEOUT_MS = 45_000L
    private const val FAIL_COOLDOWN_MS = 15_000L
    private const val POLL_SLICE_MS = 250L

    private val solveGate = ReentrantLock()
    private val lastSolvedAtByHost = ConcurrentHashMap<String, Long>()
    private val blockedUntilByHost = ConcurrentHashMap<String, Long>()
    /** Snapshot of the cf_clearance value per host before solving, to detect stale cookies. */
    private val preSolveClearanceByHost = ConcurrentHashMap<String, String>()

    private var activeToken: String? = null
    private var activeFuture: CompletableFuture<Boolean>? = null
    private val activeLock = Any()

    fun hostOf(url: String): String? = runCatching { url.toHttpUrlOrNull()?.host }.getOrNull()

    fun hasClearanceCookie(url: String): Boolean = runCatching {
        val cookie = CookieManager.getInstance().getCookie(url).orEmpty()
        if (cookie.contains("cf_clearance=", ignoreCase = true)) return@runCatching true
        val allCookies = CookieManager.getInstance().getCookie("*").orEmpty()
        allCookies.contains("cf_clearance=", ignoreCase = true)
    }.getOrDefault(false)

    /** Returns the current cf_clearance cookie value for the exact host (no wildcard "*" fallthrough). */
    fun clearanceCookieValue(url: String): String = runCatching {
        CookieManager.getInstance().getCookie(url)?.let { cookie ->
            cookie.split(';').firstOrNull { it.trim().startsWith("cf_clearance=", ignoreCase = true) }
                ?.substringAfter("=") ?: ""
        } ?: ""
    }.getOrDefault("")

    /**
     * Checks whether a fresh, non-stale cf_clearance cookie exists for [url].
     * Returns true only if the cookie value differs from the pre-solve snapshot
     * (i.e. a real solve happened, not a stale/expired cookie).
     */
    fun hasFreshClearanceCookie(url: String): Boolean {
        val host = hostOf(url) ?: return false
        val current = clearanceCookieValue(url)
        if (current.isBlank()) return false
        val pre = preSolveClearanceByHost[host]
        return pre == null || current != pre
    }

    fun solve(
        context: Context,
        url: String,
        userAgent: String,
        isCancelled: () -> Boolean = { false }
    ): Boolean {
        val host = hostOf(url) ?: return false
        val waitStartedAt = SystemClock.elapsedRealtime()
        if ((blockedUntilByHost[host] ?: 0L) > waitStartedAt) {
            Log.i(TAG, "Cloudflare verification cooldown active for $host")
            return false
        }
        if (!TinyMangaApp.isAppInForeground()) {
            Log.w(TAG, "Cloudflare challenge for $host skipped: app not in foreground")
            return false
        }
        while (true) {
            if (isCancelled()) return false
            if (solveGate.tryLock(POLL_SLICE_MS, TimeUnit.MILLISECONDS)) break
        }
        try {
            if (isCancelled()) return false
            val now = SystemClock.elapsedRealtime()
            if ((blockedUntilByHost[host] ?: 0L) > now) {
                Log.i(TAG, "Cloudflare verification cooldown active for $host")
                return false
            }
            val lastSolved = lastSolvedAtByHost[host] ?: 0L
            if (lastSolved >= waitStartedAt) {
                Log.i(TAG, "Cloudflare verification already completed for $host")
                return true
            }
            if (!TinyMangaApp.isAppInForeground()) {
                Log.w(TAG, "Cloudflare challenge for $host skipped: app not in foreground")
                return false
            }
            val token = UUID.randomUUID().toString()
            val future = CompletableFuture<Boolean>()
            synchronized(activeLock) {
                activeToken = token
                activeFuture = future
            }
            if (!launch(context, url, userAgent, host, token)) {
                synchronized(activeLock) {
                    if (activeToken == token) {
                        activeToken = null
                        activeFuture = null
                    }
                }
                setCooldown(host)
                return false
            }
            Log.i(TAG, "Cloudflare challenge on $host, waiting for WebView verification")
            val ok = await(host, token, future)
            synchronized(activeLock) {
                if (activeToken == token) {
                    activeToken = null
                    activeFuture = null
                }
            }
            return ok
        } finally {
            solveGate.unlock()
        }
    }

    private fun launch(
        context: Context,
        url: String,
        userAgent: String,
        host: String,
        token: String
    ): Boolean = try {
        val intent = Intent(context.applicationContext, WebViewActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
            putExtra(WebViewActivity.EXTRA_URL, url)
            putExtra(WebViewActivity.EXTRA_AUTO_SOLVE, true)
            putExtra(WebViewActivity.EXTRA_SOLVE_TOKEN, token)
            putExtra(WebViewActivity.EXTRA_SOLVE_HOST, host)
            putExtra(WebViewActivity.EXTRA_USER_AGENT, userAgent)
        }
        context.applicationContext.startActivity(intent)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "Could not start Cloudflare verification: ${t.javaClass.simpleName}: ${t.message}")
        false
    }

    private fun await(host: String, token: String, future: CompletableFuture<Boolean>): Boolean {
        val deadline = SystemClock.elapsedRealtime() + WAIT_TIMEOUT_MS
        while (true) {
            if (future.isDone) {
                return runCatching { future.get() }.getOrDefault(false)
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) {
                synchronized(activeLock) {
                    if (activeToken == token) {
                        activeToken = null
                        activeFuture = null
                    }
                }
                future.complete(false)
                setCooldown(host)
                Log.w(TAG, "Cloudflare verification timed out for $host")
                return false
            }
            try {
                return future.get(minOf(remaining, POLL_SLICE_MS), TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // keep polling until the WebView returns a result or times out
            } catch (_: Throwable) {
                return false
            }
        }
    }

    fun submitResult(host: String, token: String, success: Boolean) {
        val (curToken, curFuture) = synchronized(activeLock) {
            activeToken to activeFuture
        }
        if (curToken != token) return
        val future = curFuture ?: return
        synchronized(activeLock) {
            activeToken = null
            activeFuture = null
        }
        if (success) {
            blockedUntilByHost.remove(host)
            lastSolvedAtByHost[host] = SystemClock.elapsedRealtime()
            preSolveClearanceByHost.remove(host)
            Log.i(TAG, "Cloudflare verification passed for $host")
        } else {
            setCooldown(host)
            Log.w(TAG, "Cloudflare verification failed for $host")
        }
        future.complete(success)
    }

    fun markFailed(url: String) {
        val host = hostOf(url) ?: return
        setCooldown(host)
        Log.w(TAG, "Cloudflare verification still blocked on $host")
    }

    private fun setCooldown(host: String) {
        blockedUntilByHost[host] = SystemClock.elapsedRealtime() + FAIL_COOLDOWN_MS
    }
}
