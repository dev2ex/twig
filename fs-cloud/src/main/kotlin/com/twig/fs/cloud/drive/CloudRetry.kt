package com.twig.fs.cloud.drive

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.random.Random

internal fun backoff(attempt: Int, retryAfter: String?) {
    val seconds = retryAfter?.toLongOrNull()?.coerceIn(0, 120) ?: 0
    try {
        Thread.sleep(maxOf(seconds * 1000, (1000L shl attempt) + Random.nextLong(1000)))
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException()
    }
}

// Only use for reads or explicitly rejected requests. Lost mutation replies need reconciliation.
internal fun OkHttpClient.readWithBackoff(request: Request): Response {
    for (attempt in 0..3) {
        val response = newCall(request).execute()
        if (attempt == 3 || response.code != 429 && response.code !in 500..599) return response
        response.close()
        backoff(attempt, response.header("Retry-After"))
    }
    throw IOException("Read retry limit reached")
}
