package com.twig.fs.cloud.drive

import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/** Per-attempt byte offsets at the HTTP sink. Session probes and API metadata never count. */
internal fun RequestBody.metered(start: Long, progress: ((Long) -> Unit)?): RequestBody {
    if (progress == null) return this
    val payload = this
    return object : RequestBody() {
        override fun contentType() = payload.contentType()
        override fun contentLength() = payload.contentLength()
        override fun isOneShot() = payload.isOneShot()

        override fun writeTo(sink: BufferedSink) {
            var position = start
            val counting = object : ForwardingSink(sink) {
                override fun write(source: Buffer, byteCount: Long) {
                    var left = byteCount
                    while (left > 0) {
                        val count = minOf(left, 32L * 1024)
                        super.write(source, count)
                        position += count
                        progress(position)
                        left -= count
                    }
                }
            }.buffer()
            payload.writeTo(counting)
            counting.emit()
        }
    }
}
