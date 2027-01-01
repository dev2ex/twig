package com.twig.core

import java.io.File
import java.io.FileOutputStream

/** In-memory capability scoped to one task. Bind it to the exact staged bytes and destination. */
class UploadSession {
    // Keep the unique sibling stable across retries of this operation only.
    internal val partialName by lazy { SafeWrite.uniquePartialName() }
    private var destination: String? = null
    private var fingerprint: ByteArray? = null
    var token: String? = null
    var offset = 0L

    fun reset() {
        token = null
        offset = 0L
    }

    internal fun bind(target: String, digest: ByteArray) {
        if (destination != target || !digest.contentEquals(fingerprint)) reset()
        destination = target
        fingerprint = digest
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
    private val digest = if (target.isEmpty()) null else java.security.MessageDigest.getInstance("SHA-256")
    private var closed = false
    private var aborted = false

    override fun write(data: ByteArray) = write(data, 0, data.size)

    override fun write(data: ByteArray, off: Int, len: Int) {
        super.write(data, off, len)
        if (session != null) digest?.update(data, off, len)
    }

    override fun write(value: Int) {
        super.write(value)
        if (session != null) digest?.update(value.toByte())
    }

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
            if (digest != null && session != null) state.bind(target, digest.digest())
            send(temp, { sent -> onUpload?.invoke(sent, size) }, state)
            state.reset()
            onUpload?.invoke(size, size)
        } finally {
            temp.delete()
        }
    }
}

/** A failed producer must abort the stage before close can publish it. */
inline fun java.io.OutputStream.useProducer(write: (java.io.OutputStream) -> Unit) = use { out ->
    try {
        write(out)
    } catch (failure: Throwable) {
        (out as? StagedUpload)?.abort()
        throw failure
    }
}

/** Report absolute progress after each successful sink write, including replayed parts. */
inline fun meterUpload(start: Long, length: Long, write: (offset: Long, count: Int) -> Unit,
    progress: (Long) -> Unit): Long {
    var offset = 0L
    while (offset < length) {
        val count = minOf(32L * 1024, length - offset).toInt()
        write(offset, count)
        offset += count
        progress(start + offset)
    }
    return start + offset
}
