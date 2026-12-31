package com.twig.core

import java.io.File
import java.io.FileOutputStream

/** Keep cache writes separate from the network phase. A failed producer must not publish its prefix. */
class StagedUpload(
    private val temp: File,
    private val send: (File, (Long) -> Unit) -> Unit,
) : FileOutputStream(temp), DeferredUpload, UploadProgress {
    override var onUpload: ((Long, Long) -> Unit)? = null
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
            send(temp) { sent -> onUpload?.invoke(sent, size) }
            onUpload?.invoke(size, size)
        } finally {
            temp.delete()
        }
    }
}
