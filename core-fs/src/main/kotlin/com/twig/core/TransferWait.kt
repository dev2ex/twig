package com.twig.core

import java.io.InterruptedIOException
import kotlin.random.Random

/** Blocking transfer workers only. Never install a task callback on a shared filesystem. */
object TransferWait {
    private val current = ThreadLocal<() -> Unit>()

    fun <T> withCancellation(check: () -> Unit, block: () -> T): T {
        val previous = current.get()
        current.set(check)
        return try { block() } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    fun delayMillis(attempt: Int, retryAfter: String?): Long {
        val seconds = retryAfter?.toLongOrNull()?.coerceIn(0, 120) ?: 0
        return maxOf(seconds * 1000, (1000L shl attempt) + Random.nextLong(1000))
    }

    fun pause(millis: Long) {
        val check = current.get()
        var left = millis
        try {
            check?.invoke()
            while (left > 0) {
                val interval = if (check == null) left else minOf(left, 100L)
                Thread.sleep(interval)
                left -= interval
                check?.invoke()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }
}
