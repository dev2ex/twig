package com.twig.fs.cloud.drive

import com.twig.core.StagedUpload
import com.twig.core.UploadSession
import com.twig.core.XFile
import com.twig.core.meterUpload
import java.io.File
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer

/** Bind retries to the destination and write mode before the provider opens a session. */
internal fun stageUpload(cache: File, file: XFile, replace: Boolean,
    send: (File, (Long) -> Unit, UploadSession) -> Unit): StagedUpload {
    require(file.path != "/" && !file.isDir)
    return StagedUpload(File.createTempFile("cloud", ".tmp", cache), "$replace:${file.toUri()}", send)
}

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
                    position = meterUpload(position, byteCount, { _, count ->
                        super.write(source, count.toLong())
                    }, progress)
                }
            }.buffer()
            payload.writeTo(counting)
            counting.emit()
        }
    }
}
