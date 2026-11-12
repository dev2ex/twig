package com.twig.core.edit

import com.twig.core.FileSystem
import com.twig.core.FsException
import com.twig.core.XFile
import java.io.File
import java.util.UUID

/** Remote editor adapter: lazy original pages, complete staged upload, recoverable rename exchange.
 * The two renames are not atomic. Never delete the old copy as part of committing the new one.
 */
class RemoteEditFile(private val fs: FileSystem, file: XFile, scratch: File) : EditTarget {
    var file: XFile = fs.stat(file.path) ?: throw FsException("Cannot read file metadata: ${file.path}")
        private set
    val writable = fs.writable() && this.file.canWrite
    private val initial = this.file
    private val source = fs.openRandom(initial)
    private val cache = CachedByteReader(object : ByteReader {
        override val size = initial.size
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = source.readAt(position, buffer, offset, length)
    }, scratch, source::close)
    /** A failed rename may have committed remotely despite a lost acknowledgement. Require reopening. */
    var uncertain = false
        private set
    override val size get() = cache.size
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = cache.read(position, buffer, offset, length)
    override fun stamp(): String {
        check(!uncertain) { "Remote save outcome is uncertain; reopen the file before saving again" }
        val current = fs.stat(file.path) ?: throw FsException("Cannot read file metadata: ${file.path}")
        return "${current.path}:${current.size}:${current.lastModified}"
    }
    override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int = error("Remote positional writes are unsupported")
    override fun truncate(length: Long): Unit = error("Remote truncation is unsupported")
    override fun sync(): Unit = error("Remote sync is unsupported")

    /** Also used before exporting a snapshot: its old paths may be replaced by the destination flow. */
    fun retainOriginal(expectedStamp: String, active: () -> Boolean = { true }) {
        if (!uncertain) check(stamp() == expectedStamp) { "File changed outside the editor" }
        cache.freeze(active)
        if (!uncertain) check(stamp() == expectedStamp) { "File changed outside the editor" }
    }

    /** Returns a warning if backup cleanup fails after the new file has already been committed. */
    fun replace(snapshot: ByteSnapshot, expectedStamp: String, active: () -> Boolean = { true }): String? {
        check(writable && !uncertain)
        retainOriginal(expectedStamp, active)
        val parent = fs.parentOf(file) ?: throw FsException("Cannot locate file parent")
        val id = UUID.randomUUID().toString()
        val temp = fs.createFile(parent, "twig-$id.twigpart")
        val backupName = "twig-$id.twigbackup"
        // Upload failures only affect the unique temporary sibling. Keep it named in the error.
        try {
            fs.openOutput(temp, false).use { out -> snapshot.copyTo(out, active = active) }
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
