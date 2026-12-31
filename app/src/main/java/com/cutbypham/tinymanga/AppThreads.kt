package com.cutbypham.tinymanga

import android.os.Process
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared thread factory helper that assigns Linux/Android scheduling priority
 * so background decode, prefetch, and cache I/O threads never starve the UI
 * or RenderThread on big.LITTLE SoCs.
 */
object AppThreads {
    fun factory(
        prefix: String,
        androidPriority: Int = Process.THREAD_PRIORITY_BACKGROUND
    ): ThreadFactory {
        val count = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(androidPriority) }
                r.run()
            }, "$prefix-${count.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
    }
}
