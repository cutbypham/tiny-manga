package eu.kanade.tachiyomi.network.interceptor

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Simple rate-limiting OkHttp interceptor expected by many Tachiyomi/Mihon extensions.
 */
class RateLimitInterceptor(
    private val permits: Int,
    private val period: Long,
    private val unit: TimeUnit
) : Interceptor {
    private val periodMs = unit.toMillis(period).coerceAtLeast(1L)
    private val minIntervalMs = (periodMs / permits.coerceAtLeast(1)).coerceAtLeast(1L)
    private var lastRequestMs = 0L

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val now = System.currentTimeMillis()
        val elapsed = now - lastRequestMs
        if (elapsed < minIntervalMs) {
            runCatching { Thread.sleep(minIntervalMs - elapsed) }
        }
        lastRequestMs = System.currentTimeMillis()
        return chain.proceed(chain.request())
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
): OkHttpClient.Builder = addInterceptor(RateLimitInterceptor(permits, period, unit))

fun OkHttpClient.Builder.rateLimitHost(
    url: okhttp3.HttpUrl,
    permits: Int,
    period: Long = 1,
    unit: TimeUnit = TimeUnit.SECONDS
): OkHttpClient.Builder = addInterceptor(RateLimitInterceptor(permits, period, unit))
