package com.twig.core

import java.io.OutputStream

/** Explicit opt-in: append must preserve all existing bytes, including after a failed write. */
interface ResumableWrite : WriteEntryLookup {
    fun canResumeWrites(directory: XFile): Boolean = true
    fun appendPartial(file: XFile): OutputStream

    /** True when named lookups in this directory can avoid enumerating its children. */
    fun supportsDirectWriteLookup(directory: XFile): Boolean = false

    override fun findWriteEntries(directory: XFile, names: Set<String>): List<XFile> =
        (this as FileSystem).list(directory).filter { it.name in names }
}

/** A pipelined writer can leave unconfirmed bytes beyond the last successful flush. */
interface PositionedPartialWrite : ResumableWrite {
    fun openPartialAt(file: XFile, offset: Long): OutputStream
}

/** Exact child lookups for staging validation. Only confirmed missing entries may be omitted. */
interface WriteEntryLookup {
    fun findWriteEntries(directory: XFile, names: Set<String>): List<XFile>
}

/** Optional source listings tailored to transfer planning and execution. */
interface CopyListingSource {
    fun listForCopyPlan(directory: XFile): List<XFile>
    fun listForCopy(directory: XFile): List<XFile>
}

/** Sequential copy input that can start at a checkpoint without reading the prefix. */
interface CopyReadSource {
    fun openCopyInput(file: XFile, offset: Long): java.io.InputStream
}

/** Optional exclusive creation of a new final file, with cleanup on write failure. */
interface DirectNewFileWrite {
    /** Returns null only if direct creation is unavailable before any write. */
    fun writeNewFile(directory: XFile, name: String, write: (OutputStream) -> Unit): XFile?
}

/** Owned by one transfer, reused only by its manual retries. Never infer completion from file size. */
class TransferCheckpoint {
    data class Partial(
        val file: XFile,
        val name: String,
        val replacing: XFile? = null,
        val confirmedSize: Long? = null,
    )
    data class Failure(val source: XFile, val directory: XFile, var targetName: String = source.name)
    var failure: Failure? = null
    private val skipped = mutableMapOf<String, MutableSet<String>>()
    internal var skipFutureFailures = false
        private set
    var skippedCount = 0
        private set

    fun skip(failed: Failure, skipFuture: Boolean = false) {
        if (skipFuture) skipFutureFailures = true
        if (skipped.getOrPut(failed.source.toUri()) { mutableSetOf() }.add(failed.directory.toUri())) skippedCount++
        uploads.remove(key(failed.source, failed.directory))
        partials.remove(key(failed.source, failed.directory))?.let { partial ->
            runCatching { FsRegistry.of(partial.file).delete(partial.file) }
        }
    }
    fun isSkipped(source: XFile, directory: XFile): Boolean =
        skipped[source.toUri()]?.contains(directory.toUri()) == true

    /** Sequential entry identities are unique within their one transfer, even before parents exist. */
    internal fun isSourceSkipped(source: XFile): Boolean = source.toUri() in skipped

    val metadataFailures = linkedSetOf<String>()
    val completed = linkedSetOf<String>()
    val outputs = linkedMapOf<String, XFile>()
    internal val uploads = mutableMapOf<String, UploadSession>()
    val partials = linkedMapOf<String, Partial>()

    fun complete(key: String, target: XFile? = null) {
        if (target != null) outputs[key] = target
        uploads.remove(key)
        completed.add(key)
    }

    fun partial(key: String, value: Partial?) {
        if (value == null) partials.remove(key) else partials[key] = value
    }

    fun key(source: XFile, destination: XFile): String =
        listOf(source.toUri(), source.size.toString(), source.lastModified.toString(), source.revision.orEmpty(), destination.toUri())
            .joinToString("\u0000")
}
