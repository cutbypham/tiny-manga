package eu.kanade.tachiyomi.network.interceptor

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Non-blocking sliding-window rate-limiting OkHttp interceptor.
 * Only holds the lock to reserve a timestamp slot — never across chain.proceed(),
 * so concurrent covers and API calls run in parallel.
 */
class RateLimitInterceptor(
    private val permits: Int,
    private val period: Long,
    private val unit: TimeUnit,
    private val host: String? = null
) : Interceptor {

    constructor(permits: Int, period: Long, unit: TimeUnit) : this(permits, period, unit, null)

    private val periodMs = unit.toMillis(period).coerceAtLeast(1L)
    private val maxPermits = permits.coerceAtLeast(1)
    private val timestamps = ArrayDeque<Long>()
    private val lock = Any()

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (host != null && !req.url.host.equals(host, ignoreCase = true)) {
            return chain.proceed(req)
        }
        val waitMs: Long
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val cutoff = now - periodMs
            while (timestamps.isNotEmpty() && timestamps.first() <= cutoff) {
                timestamps.removeFirst()
            }
            if (timestamps.size < maxPermits) {
                timestamps.addLast(now)
                waitMs = 0L
            } else {
                val slotTime = timestamps.removeFirst() + periodMs
                waitMs = (slotTime - now).coerceAtLeast(0L)
                timestamps.addLast(slotTime)
            }
        }
        if (waitMs > 0L) {
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Canceled")
            }
        }
        if (chain.call().isCanceled()) throw IOException("Canceled")
        return chain.proceed(req)
    }
}

fun OkHttpClient.Builder.rateLimit(
    permits: Int,
    period: Long = 1,
    unit: TimeUnit = TimeUnit.SECONDS
): OkHttpClient.Builder = addInterceptor(RateLimitInterceptor(permits, period, unit))

fun OkHttpClient.Builder.rateLimitHost(
    url: String,
    permits: Int,
    period: Long = 1,
    unit: TimeUnit = TimeUnit.SECONDS
): OkHttpClient.Builder = addInterceptor(
    RateLimitInterceptor(permits, period, unit, url.toHttpUrlOrNull()?.host)
)

fun OkHttpClient.Builder.rateLimitHost(
    url: HttpUrl,
    permits: Int,
    period: Long = 1,
    unit: TimeUnit = TimeUnit.SECONDS
): OkHttpClient.Builder = addInterceptor(
    RateLimitInterceptor(permits, period, unit, url.host)
)
