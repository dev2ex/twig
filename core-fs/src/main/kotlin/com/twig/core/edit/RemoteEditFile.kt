package com.twig.core.edit

import com.twig.core.FileSystem
import com.twig.core.StagedUpload
import com.twig.core.FsException
import com.twig.core.XFile
import com.twig.core.RandomSource
import com.twig.core.RandomOverwrite
import com.twig.core.RandomWrite
import com.twig.core.RandomWriteHandle
import java.io.File
import java.util.UUID

/** Remote editor adapter: lazy original pages, capability-based selective writes or complete uploads.
 * The two renames are not atomic. Never delete the old copy as part of committing the new one.
 */
class RemoteEditFile(private val fs: FileSystem, file: XFile, scratch: File,
    private val initialBytes: ByteArray? = null, knownSize: Long? = null,
    private val initialSource: ByteReader? = null, private val parent: XFile? = null,
    openingMetadata: XFile? = null) : EditTarget {
    // Reuse the editor's fresh size probe. Keep the server stamp independent of a probed stream size.
    private val firstMetadata = openingMetadata ?: metadata(file.path) ?: throw FsException("Cannot read file metadata: ${file.path}")
    val openingStamp = version(firstMetadata)
    var file: XFile = firstMetadata.let {
        if (knownSize != null) it.copy(size = knownSize) else it
    }
        private set
    val fileSystem get() = fs
    val sourceFile get() = file.copy(scheme = fs.scheme)
    val writable = fs.writable() && this.file.canWrite
    private fun metadata(path: String): XFile? = if (parent != null) fs.list(parent).firstOrNull { it.path == path } else fs.stat(path)
    private val initial = this.file
    private var source: RandomSource? = null
    private fun closeSource() { val old = source; source = null; old?.close() }
    private fun readOriginal(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        initialSource?.let { return it.read(position, buffer, offset, length) }
        initialBytes?.let { bytes ->
            if (position < bytes.size) {
                val count = minOf(length.toLong(), bytes.size - position).toInt()
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                return count
            }
        }
        val reader = source ?: fs.openRandom(initial.copy(path = file.path)).also { source = it }
        try { return reader.readAt(position, buffer, offset, length) }
        catch (e: Exception) {
            try { closeSource() } catch (close: Exception) { e.addSuppressed(close) }
            throw e // Reopen on a later read only; never replay writes.
        }
    }
    private val cache = CachedByteReader(object : ByteReader {
        override val size = initial.size
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = readOriginal(position, buffer, offset, length)
    }, scratch, ::closeSource)
    /** A failed rename may have committed remotely despite a lost acknowledgement. Require reopening. */
    var uncertain = false
        private set
    private var cachedOnly = false
    private fun ownsInitial(): Boolean = initialSource != null || initialBytes?.size?.toLong() == size
    fun retainedRanges(start: Long, length: Long): List<WriteRange> =
        if (ownsInitial()) listOf(WriteRange(start, length)) else cache.retainedRanges(start, length)
    fun checkpoint() = cache.checkpoint()
    fun sealCached() { cachedOnly = true; cache.sealCached() }
    fun retained(start: Long, length: Long) = ownsInitial() || cache.contains(start, length)
    override val size get() = cache.size
    var onOriginalPage: ((Long, ByteArray) -> Unit)?
        get() = cache.onPageRead
        set(value) { cache.onPageRead = value }
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        // Seeded snapshots are independent of the changed path; fetching them is not remote IO.
        if (cachedOnly && ownsInitial()) return readOriginal(position, buffer, offset, length)
        return cache.read(position, buffer, offset, length)
    }
    companion object {
        fun version(entry: XFile) = "${entry.path}:${entry.size}:${entry.lastModified}:${entry.revision.orEmpty()}"
    }

    override fun stamp(): String {
        check(!uncertain) { "Remote save outcome is uncertain; reopen the file before saving again" }
        val current = metadata(file.path) ?: throw FsException("Cannot read file metadata: ${file.path}")
        return version(current)
    }
    override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int = error("Remote positional writes are unsupported")
    override fun truncate(length: Long): Unit = error("Remote truncation is unsupported")
    override fun sync(): Unit = error("Remote sync is unsupported")

    val supportsSelectiveSave: Boolean get() = writable && (fs is RandomWrite || fs is RandomOverwrite)
    private fun supports(plan: SavePlan) =
        supportsSelectiveSave && (fs is RandomWrite || plan.oldSize == plan.newSize)

    /** Only raised when opening an optional overwrite handle failed before any write. */
    class OverwriteUnavailable(val plan: SavePlan) : java.io.IOException("Positioned overwrite unavailable")

    private fun destructiveRanges(plan: SavePlan): List<WriteRange> = plan.ranges +
        if (plan.newSize < plan.oldSize) listOf(WriteRange(plan.newSize, plan.oldSize - plan.newSize)) else emptyList()
    fun retainedBytesNeeded(plan: SavePlan): Long = cache.bytesToRetain(destructiveRanges(plan))
    fun prefersReplacement(plan: SavePlan): Boolean {
        if (!supports(plan)) return true
        if (plan.kind == SaveKind.UNCHANGED) return false
        val retained = retainedBytesNeeded(plan)
        val complete = cache.bytesToRetain(listOf(WriteRange(0, cache.size)))
        // Selective IO: staging + target + affected old pages = 2*S + H.
        // Replacement also downloads every missing original page for undo: N + C.
        // H <= C. Compare 2*S > N + (C-H) without overflowing Long.
        val extra = complete - retained
        val half = plan.newSize / 2 + extra / 2 + (plan.newSize % 2 + extra % 2) / 2
        return plan.writeBytes > half
    }

    data class SelectiveResult(val stamp: String, val stableStorage: Boolean)

    fun saveInPlace(original: PreservedReader, snapshot: ByteSnapshot, plan: SavePlan,
        expectedStamp: String, scratch: File, active: () -> Boolean = { true }): SelectiveResult {
        check(supports(plan) && !uncertain)
        check(stamp() == expectedStamp) { "File changed outside the editor" }
        cache.retain(destructiveRanges(plan), active)
        check(stamp() == expectedStamp) { "File changed outside the editor" }
        if (!active()) throw java.io.InterruptedIOException("Save cancelled before mutation")
        // All future mutations go through this preparation too. The original reader remains
        // immutable without duplicating cached pages into the local in-place history spool.
        val writer = if (fs is RandomWrite) fs.openRandomWrite(file)
            else (fs as RandomOverwrite).openOverwrite(file) ?: throw OverwriteUnavailable(plan)
        original.detach()
        var stable = false
        var mutating = false
        var closed = false
        val live = object : EditTarget {
            override val size: Long get() = writer.length()
            override fun stamp() = this@RemoteEditFile.stamp()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = error("Read original through its cache")
            override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
                mutating = true
                return writer.writeAt(position, bytes, offset, length)
            }
            override fun truncate(length: Long) { mutating = true; (writer as RandomWriteHandle).truncate(length) }
            override fun sync() { stable = writer.sync() }
            override fun close() { if (!closed) { closed = true; writer.close() } }
        }
        try {
            InPlaceSave.save(live, original, snapshot, plan, expectedStamp, scratch, active)
            // A failed CLOSE can mean an uncertain server result too. Do not mark saved early.
            live.close()
            val stamp = stamp()
            file = file.copy(size = plan.newSize)
            return SelectiveResult(stamp, stable)
        } catch (e: Exception) {
            if (e is InPlaceSave.PartialSave || !mutating) throw e
            throw InPlaceSave.PartialSave(e)
        } finally {
            if (!closed) try { live.close() } catch (_: Exception) { /* Retain the first failure. */ }
        }
    }

    /** Also used before exporting a snapshot: its old paths may be replaced by the destination flow. */
    fun retainOriginal(expectedStamp: String, active: () -> Boolean = { true }) {
        if (!uncertain) check(stamp() == expectedStamp) { "File changed outside the editor" }
        cache.freeze(active)
        if (!uncertain) check(stamp() == expectedStamp) { "File changed outside the editor" }
    }

    /** Returns a warning if backup cleanup fails after the new file has already been committed. */
    fun replace(snapshot: ByteSnapshot, expectedStamp: String, retainBase: Boolean = true, active: () -> Boolean = { true }): String? {
        check(writable && !uncertain)
        if (retainBase) retainOriginal(expectedStamp, active)
        val parent = parent ?: fs.parentOf(file) ?: throw FsException("Cannot locate file parent")
        val id = UUID.randomUUID().toString()
        val temp = fs.createFile(parent, "twig-$id.twigpart")
        val backupName = "twig-$id.twigbackup"
        // Upload failures only affect the unique temporary sibling. Keep it named in the error.
        try {
            fs.openOutput(temp, false).use { out ->
                try {
                    snapshot.copyTo(out, active = active)
                    if (!active()) throw java.io.InterruptedIOException("Save cancelled before upload")
                } catch (failure: Throwable) {
                    (out as? StagedUpload)?.abort()
                    throw failure
                }
            }
            val uploaded = fs.stat(temp.path) ?: throw FsException("Cannot verify uploaded file")
            check(uploaded.size == snapshot.size) { "Uploaded size mismatch" }
            check(stamp() == expectedStamp) { "File changed outside the editor" }
            if (!active()) throw java.io.InterruptedIOException("Upload cancelled before replacement")
        } catch (e: Exception) {
            throw FsException("Upload not committed; original retained. Temporary file: ${temp.path}. ${e.message}", e)
        }
        val old = file
        // From this point cancellation is deferred until the rename exchange is resolved.
        val backup = try { fs.rename(old, backupName) } catch (e: Exception) {
            uncertain = true
            throw FsException("Cannot confirm backup rename. Inspect ${old.path}, $backupName and ${temp.path} before retrying", e)
        }
        val saved = try { fs.rename(temp, old.name) } catch (e: Exception) {
            uncertain = true
            // Do not overwrite a possibly committed destination after a lost acknowledgement.
            val restored = runCatching {
                if (fs.exists(old)) false else { fs.rename(backup, old.name); true }
            }.getOrDefault(false)
            throw FsException("Remote replacement not confirmed. Old data: ${backup.path}; new data: ${temp.path}. Original restored: $restored. Reopen before retrying", e)
        }
        file = saved.copy(size = snapshot.size)
        return try { fs.delete(backup); null } catch (e: Exception) {
            "Saved successfully; old backup remains at ${backup.path}: ${e.message}"
        }
    }
    override fun close() = cache.close()
}
