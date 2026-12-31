package com.twig.fs.cloud.drive

import com.twig.core.RandomSource
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

internal class CloudRangeSource(
    private val size: Long,
    private val provider: String,
    private val allowSequentialFallback: Boolean = false,
    private val playback: Boolean = false,
    private val fetch: (String) -> Response,
) : RandomSource {
    private var stream: InputStream? = null
    private var cursor = 0L
    private var endExclusive = 0L
    private var window = 64 * 1024
    private var closed = false

    override fun length() = size

    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("Source is closed")
        require(position >= 0 && offset >= 0 && length >= 0 && offset <= buffer.size - length)
        if (length == 0) return 0
        if (size > 0 && position >= size) return -1
        if (stream == null || position != cursor) {
            release()
            // A jump usually needs just one editor page. Grow only on consecutive windows.
            window = if (position == cursor && cursor == endExclusive && cursor > 0)
                minOf(window * 2, 4 * 1024 * 1024) else 64 * 1024
            val limit = if (size > 0) size else Long.MAX_VALUE
            val end = if (playback) limit - 1 else position + minOf(limit - position, window.toLong()) - 1
            val response = fetch(if (playback) "bytes=$position-" else "bytes=$position-$end")
            if (response.code == 416) {
                response.close()
                return -1
            }
            if (response.code == 200 && (allowSequentialFallback || playback && position == 0L)) {
                val input = response.body!!.byteStream()
                try {
                    var left = position
                    while (left > 0) {
                        val skipped = input.skip(left)
                        if (skipped > 0) left -= skipped
                        else if (input.read() < 0) {
                            response.close()
                            return -1
                        } else left--
                    }
                } catch (e: IOException) {
                    response.close()
                    throw e
                }
                endExclusive = if (size > 0) size else Long.MAX_VALUE
                stream = input
            } else {
                val range = response.header("Content-Range")
                val last = range?.substringBefore('/')?.substringAfter("bytes $position-", "")?.toLongOrNull()
                if (response.code != 206 || range?.startsWith("bytes $position-") != true ||
                    last == null || last !in position..end) {
                    response.close()
                    throw IOException("$provider HTTP ${response.code}: unexpected byte range")
                }
                endExclusive = last + 1
                stream = response.body!!.byteStream()
            }
            cursor = position

        }
        try {
            val count = stream!!.read(buffer, offset, minOf(length.toLong(), endExclusive - cursor).toInt())
            if (count < 0 && endExclusive == Long.MAX_VALUE) {
                release()
                return -1
            }
            if (count < 0) throw EOFException("Truncated $provider range")
            cursor += count
            if (cursor == endExclusive) release()
            return count
        } catch (e: IOException) {
            release()
            throw e
        }
    }

    private fun release() {
        val previous = stream
        stream = null
        previous?.close()
    }

    @Synchronized override fun close() {
        closed = true
        release()
    }
}
