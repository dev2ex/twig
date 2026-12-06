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

/** Exact child lookups for staging validation. Only confirmed missing entries may be omitted. */
interface WriteEntryLookup {
    fun findWriteEntries(directory: XFile, names: Set<String>): List<XFile>
}

/** Optional source listings tailored to transfer planning and execution. */
interface CopyListingSource {
    fun listForCopyPlan(directory: XFile): List<XFile>
    fun listForCopy(directory: XFile): List<XFile>
}

/** Optional exclusive creation of a new final file, with cleanup on write failure. */
interface DirectNewFileWrite {
    /** Returns null only if direct creation is unavailable before any write. */
    fun writeNewFile(directory: XFile, name: String, write: (OutputStream) -> Unit): XFile?
}

/** Owned by one transfer, reused only by its manual retries. Never infer completion from file size. */
class TransferCheckpoint {
    data class Partial(val file: XFile, val name: String, val replacing: XFile? = null)
    data class Failure(val source: XFile, val directory: XFile, var targetName: String = source.name)
    var failure: Failure? = null
    private val skipped = linkedSetOf<String>()
    fun skip(failed: Failure) { skipped.add(locationKey(failed.source, failed.directory)) }
    fun isSkipped(source: XFile, directory: XFile): Boolean = locationKey(source, directory) in skipped
    /** Sequential entry identities are unique within their one transfer, even before parents exist. */
    internal fun isSourceSkipped(source: XFile): Boolean = skipped.any { it.startsWith(source.toUri() + "\u0000") }
    private fun locationKey(source: XFile, directory: XFile) = source.toUri() + "\u0000" + directory.toUri()

    val metadataFailures = linkedSetOf<String>()
    val completed = linkedSetOf<String>()
    val outputs = linkedMapOf<String, XFile>()
    val partials = linkedMapOf<String, Partial>()

    fun complete(key: String, target: XFile? = null) {
        if (target != null) outputs[key] = target
        completed.add(key)
    }

    fun partial(key: String, value: Partial?) {
        if (value == null) partials.remove(key) else partials[key] = value
    }

    fun key(source: XFile, destination: XFile): String =
        listOf(source.toUri(), source.size.toString(), source.lastModified.toString(), destination.toUri())
            .joinToString("\u0000")
}
