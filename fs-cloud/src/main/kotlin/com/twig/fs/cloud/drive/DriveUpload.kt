package com.twig.fs.cloud.drive

import com.twig.core.TransferWait
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/** Retry within one staged upload. Only Drive's acknowledged range advances the cursor. */
internal class DriveUpload(
    private val http: OkHttpClient,
    private val request: (String) -> Request.Builder,
    private val sleep: (Long) -> Unit = TransferWait::pause
) {
    private class Retry(val delay: Long, message: String) : IOException(message)

    private fun execute(call: Request): Response {
        val response = try {
            http.newCall(call).execute()
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted || e is javax.net.ssl.SSLHandshakeException ||
                e is javax.net.ssl.SSLPeerUnverifiedException || e is java.net.ProtocolException) throw e
            throw Retry(0, "Google Drive upload interrupted").apply { initCause(e) }
        }
        if (response.isSuccessful || response.code == 308 || response.code == 404) return response
        response.use {
            val reason = if (it.code == 403) driveReason(it.peekBody(16384).string()) else null
            val detail = reason?.let { code -> " (${call.method}, $code)" }.orEmpty()
            val message = "Google Drive HTTP ${it.code}$detail"
            if (it.code == 429 || it.code in 500..599 || reason == "rateLimitExceeded" ||
                reason == "userRateLimitExceeded") {
                val delay = it.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 120) ?: 0
                throw Retry(delay * 1000, message)
            }
            throw IOException(message)
        }
    }

    fun send(file: File, progress: ((Long) -> Unit)? = null, state: com.twig.core.UploadSession = com.twig.core.UploadSession(), initiate: () -> Request) {
        val total = file.length()
        require(total > 0)
        val buffer = ByteArray(minOf(total, 8L * 1024 * 1024).toInt())
        val media = "application/octet-stream".toMediaType()
        var session = state.token
        var offset = 0L
        var probe = session != null
        var failures = 0
        var restarts = 0
        RandomAccessFile(file, "r").use { input ->
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                try {
                    val url = session ?: execute(initiate()).use {
                        val location = it.header("Location")?.let(it.request.url::resolve)
                        if (!it.isSuccessful || location == null || !location.isHttps ||
                            location.host != "www.googleapis.com" || location.port != 443) {
                            throw IOException("Google Drive HTTP ${it.code}: invalid upload session")
                        }
                        location.toString().also { value -> session = value; state.token = value }
                    }
                    val count = if (probe) 0 else minOf(total - offset, buffer.size.toLong()).toInt()
                    if (count > 0) {
                        input.seek(offset)
                        input.readFully(buffer, 0, count)
                    }
                    val range = if (probe) "bytes */$total" else "bytes $offset-${offset + count - 1}/$total"
                    val put = request(url).header("Content-Range", range)
                        .put(buffer.toRequestBody(media, 0, count).metered(offset, progress)).build()
                    execute(put).use { response ->
                        if (response.isSuccessful) {
                            if (!probe && offset + count != total) throw IOException("Premature Drive upload completion")
                            return
                        }
                        if (response.code == 404) {
                            if (++restarts > 1) throw IOException("Google Drive HTTP 404 (upload)")
                            state.reset()
                            session = null
                            offset = 0
                        } else {
                            val received = response.header("Range")
                            val next = if (received == null) 0L else {
                                val end = received.removePrefix("bytes=0-").toLongOrNull()
                                if (!received.startsWith("bytes=0-") || end == null || end !in 0 until total - 1) {
                                    throw IOException("Invalid Drive upload range")
                                }
                                end + 1
                            }
                            if (!probe && next > offset + count) throw IOException("Unexpected Drive upload offset")
                            if (!probe && next <= offset) throw Retry(0, "Drive upload stalled")
                            if (next > offset) failures = 0
                            if (probe) progress?.invoke(next)
                            offset = next
                        }
                        probe = false
                    }
                } catch (e: Retry) {
                    if (failures >= 5) throw e
                    val delay = TransferWait.delayMillis(failures++, null)
                    try {
                        sleep(maxOf(delay, e.delay))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException()
                    }
                    probe = session != null
                }
            }
        }
    }
}
