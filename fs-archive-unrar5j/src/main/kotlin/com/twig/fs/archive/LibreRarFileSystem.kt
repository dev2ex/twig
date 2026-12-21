package com.twig.fs.archive

import be.stef.rar.RarArchive
import be.stef.rar.util.NullOutputStream
import com.twig.core.FsException
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Read-only RAR backend for libre, with decoder state scoped to each opened entry. */
class LibreRarFileSystem : ArchiveFileSystem() {
    override val scheme = Archives.RAR_SCHEME
    override val displayName = "RAR archive"

    private fun openArchive(channel: SeekableByteChannel, path: String, password: String?): RarArchive {
        val archive = RarArchive.open(channel, password)
        if (archive.areHeadersLocked()) throw ArchivePasswordException(path)
        archive.setMaxDictionarySize(128L * 1024 * 1024)
        return archive
    }

    override fun readEntries(archivePath: String): List<ArchiveEntry> = openChannel(archivePath).use {
        openArchive(it, archivePath, passwordOf(archivePath)).entries.map { entry ->
            if (entry.unpackedSize < 0) throw IOException("Unknown RAR entry size")
            ArchiveEntry(entry.name.replace('\\', '/'), entry.isDirectory, entry.unpackedSize, entry.modifiedTimeMillis)
        }
    }

    override fun needsPassword(archivePath: String): Boolean = openChannel(archivePath).use {
        val archive = RarArchive.open(it, null)
        archive.areHeadersLocked() || archive.entries.any { entry -> entry.isEncrypted }
    }

    override fun checkPassword(archivePath: String, password: String): Boolean = try {
        openChannel(archivePath).use {
            val archive = openArchive(it, archivePath, password)
            val entry = archive.entries.firstOrNull { entry -> !entry.isDirectory && entry.isEncrypted }
            if (entry != null) archive.extract(entry, NullOutputStream())
        }
        true
    } catch (e: Exception) {
        false
    }

    override fun openEntry(archivePath: String, inner: String): InputStream {
        val password = passwordOf(archivePath)
        val channel = openChannel(archivePath)
        try {
            val archive = openArchive(channel, archivePath, password)
            val entry = archive.entries.firstOrNull { !it.isDirectory && it.name.replace('\\', '/') == inner }
                ?: throw FsException("No such file in RAR archive: $inner")
            if (password == null && archive.requiresPassword(entry)) throw ArchivePasswordException(archivePath)
            val input = PipedInputStream(64 * 1024)
            val output = PipedOutputStream(input)
            val failure = AtomicReference<Throwable>()
            val channelClosed = AtomicBoolean()
            fun closeChannel() {
                if (channelClosed.compareAndSet(false, true)) channel.close()
            }
            val worker = thread(isDaemon = true, name = "Twig RAR decoder") {
                try {
                    archive.extract(entry, output)
                } catch (t: Throwable) {
                    failure.set(t)
                } finally {
                    try {
                        closeChannel()
                    } catch (e: IOException) {
                        failure.compareAndSet(null, e)
                    } finally {
                        output.close()
                    }
                }
            }
            return object : InputStream() {
                override fun read(): Int = checked(input.read())

                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    checked(input.read(bytes, offset, length))

                private fun checked(result: Int): Int {
                    if (result == -1) failure.get()?.let { cause ->
                        if (cause is IOException) throw cause
                        throw IOException("Cannot decode RAR entry: ${cause.message ?: cause.javaClass.simpleName}", cause)
                    }
                    return result
                }

                override fun close() {
                    try {
                        input.close()
                    } finally {
                        worker.interrupt()
                        closeChannel()
                    }
                }
            }
        } catch (t: Throwable) {
            channel.close()
            throw t
        }
    }
}
