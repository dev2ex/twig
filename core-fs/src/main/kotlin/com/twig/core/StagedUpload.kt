package com.twig.core

import java.io.File
import java.io.FileOutputStream

/** In-memory capability scoped to one task. Bind it to the exact staged bytes and destination. */
class UploadSession {
    private var identity: String? = null
    var token: String? = null
    var offset = 0L

    fun reset() {
        token = null
        offset = 0L
    }

    internal fun bind(target: String, digest: ByteArray) {
        val next = target + ":" + digest.contentToString()
        if (identity != next) reset()
        identity = next
    }

}

/** Keep cache writes separate from the network phase. A failed producer must not publish its prefix. */
class StagedUpload(
    private val temp: File,
    private val target: String,
    private val send: (File, (Long) -> Unit, UploadSession) -> Unit,
) : FileOutputStream(temp), DeferredUpload, UploadProgress {
    constructor(temp: File, send: (File, (Long) -> Unit) -> Unit) :
        this(temp, "", { file, progress, _ -> send(file, progress) })

    override var onUpload: ((Long, Long) -> Unit)? = null
    internal var session: UploadSession? = null
    private var closed = false
    private var aborted = false

    fun abort() { aborted = true }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        try {
            super.close()
            if (aborted) return
            val size = temp.length()
            onUpload?.invoke(0, size)
            val state = session ?: UploadSession()
            if (target.isNotEmpty() && session != null) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                temp.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                state.bind(target, digest.digest())
            }
            send(temp, { sent -> onUpload?.invoke(sent, size) }, state)
            state.reset()
            onUpload?.invoke(size, size)
        } finally {
            temp.delete()
        }
    }
}
