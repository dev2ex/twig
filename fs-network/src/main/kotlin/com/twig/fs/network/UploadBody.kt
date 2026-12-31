package com.twig.fs.network

import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

/** Count the bytes sent from a buffered part, including parts sent on close. */
internal fun uploadBody(bytes: ByteArray, length: Int, start: Long, size: Long,
    report: ((Long, Long) -> Unit)?): RequestBody {
    if (report == null) return bytes.toRequestBody(null, 0, length)
    return object : RequestBody() {
        override fun contentType() = null
        override fun contentLength() = length.toLong()
        override fun writeTo(sink: BufferedSink) {
            var cursor = 0
            while (cursor < length) {
                val count = minOf(32 * 1024, length - cursor)
                sink.write(bytes, cursor, count)
                cursor += count
                report(start + cursor, size)
            }
        }
    }
}
