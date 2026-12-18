package com.twig.app.share

import com.twig.app.SafFileSystem
import com.twig.core.AtomicServerSideCopy
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.RandomWrite
import com.twig.core.RandomWriteHandle
import com.twig.core.XFile
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/** The file must already exist. Truncation waits until Android has created the proxy. */
internal fun openShareWriter(
    fs: FileSystem, file: XFile, parent: XFile, mode: String, checkActive: () -> Unit,
): RandomWriteHandle = when {
    fs is RandomWrite -> fs.openRandomWrite(file)
    file.scheme == "file" -> LocalWriter(file)
    mode == "w" || mode == "wt" -> SequentialWriter(fs, parent, file, checkActive)
    else -> throw java.io.FileNotFoundException()
}

@android.annotation.TargetApi(26)
private class LocalWriter(file: XFile) : RandomWriteHandle {
    private val channel = FileChannel.open(
        File(file.path).toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
    )

    override fun length() = channel.size()
    override fun truncate(length: Long) { channel.truncate(length) }
    override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int) =
        channel.write(ByteBuffer.wrap(buffer, offset, length), position)
    override fun sync(): Boolean {
        channel.force(true)
        return true
    }
    override fun close() = channel.close()
}

/**
 * A write-only replacement never downloads the original. Keep an unlinked, disk-backed
 * spool across fsync calls so the client can keep writing after a successful flush.
 * Closing an abandoned handle only discards the spool.
 */
internal class SequentialWriter(
    private val fs: FileSystem,
    private val parent: XFile,
    private var original: XFile,
    private val checkActive: () -> Unit,
) : RandomWriteHandle {
    private val spool = File.createTempFile("twig-saf-", null).let { tmp ->
        try { RandomAccessFile(tmp, "rw") } finally { tmp.delete() }
    }
    private var dirty = false

    override fun length() = spool.length()
    override fun truncate(length: Long) {
        require(length == 0L)
        spool.setLength(0)
        dirty = true
    }

    override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position == spool.length())
        spool.seek(position)
        spool.write(buffer, offset, length)
        dirty = true
        return length
    }

    private fun unchanged(): XFile {
        val current = FsRegistry.of(parent).list(parent).single { it.path == original.path }
        check(!current.isDir && !current.isSymbolicLink && current.isWritable &&
            current.size == original.size && current.lastModified == original.lastModified)
        return current
    }

    private fun upload(target: XFile) {
        spool.seek(0)
        val buffer = ByteArray(128 * 1024)
        checkActive()
        fs.openOutput(target).use { out ->
            while (true) {
                // Once an in-place commit starts, early close could publish a prefix.
                if (target.path != original.path) checkActive()
                val n = spool.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
        }
    }

    override fun sync(): Boolean {
        if (!dirty) return true
        val current = unchanged()
        if (fs is SafFileSystem || (fs.atomicOverwrite() && fs !is AtomicServerSideCopy)) {
            // Opaque document URIs must survive the write. The underlying provider
            // controls replacement semantics and may only support in-place output.
            upload(current)
        } else {
            replace(current)
        }
        dirty = false
        original = FsRegistry.of(parent).list(parent).single { it.path == current.path }
        return true
    }

    private fun replace(current: XFile) {
        // Never truncate the original on a failed PUT or publish an incomplete multipart upload.
        val token = UUID.randomUUID().toString()
        checkActive()
        val tmp = fs.createFile(parent, "$token.twigpart")
        var moved = false
        try {
            upload(tmp)
            unchanged()
            checkActive()
            if (fs is AtomicServerSideCopy) {
                fs.copyAtomically(tmp.copy(size = spool.length()), current, true, checkActive, {}, {})
                return
            }
            val old = fs.rename(current, "$token.twigold")
            try {
                fs.rename(tmp, current.name)
                moved = true
            } catch (failure: Exception) {
                runCatching { fs.rename(old, current.name) }
                throw failure
            }
            runCatching { fs.delete(old) }
        } finally {
            if (!moved) runCatching { fs.delete(tmp) }
        }
    }

    override fun close() = spool.close()
}
