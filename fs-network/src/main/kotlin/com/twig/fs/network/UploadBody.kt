package com.twig.fs.network

import com.twig.core.meterUpload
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
            meterUpload(start, length.toLong(), { offset, count ->
                sink.write(bytes, offset.toInt(), count)
            }) { report(it, size) }
        }
    }
}
