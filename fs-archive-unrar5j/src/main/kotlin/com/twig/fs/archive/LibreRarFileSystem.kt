package com.twig.fs.archive

import be.stef.rar.util.Blake2sp
import be.stef.rar.util.Blake2spOutputStream
import be.stef.rar.util.CrcOutputStream
import be.stef.rar.util.NullOutputStream
import be.stef.rar4.Rar4HeaderParser
import be.stef.rar4.blocks.Rar4FileBlock
import be.stef.rar4.crypto.Rar4Crypto
import be.stef.rar4.crypto.Rar4DecryptInputStream
import be.stef.rar4.decompress.Rar4DecompressorRegistry
import be.stef.rar5.Rar5Reader
import be.stef.rar5.blocks.Rar5FileBlock
import be.stef.rar5.crypto.Rar5Crypto
import be.stef.rar5.decompress.Rar5LZDecoder
import com.twig.core.FsException
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.GregorianCalendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.concurrent.thread

/** Read-only RAR backend for libre, with decoder state scoped to each opened entry. */
class LibreRarFileSystem : ArchiveFileSystem() {
    override val scheme = Archives.RAR_SCHEME
    override val displayName = "RAR archive"

    private class Entry(
        val metadata: ArchiveEntry,
        val encrypted: Boolean,
        val solid: Boolean,
        val rar4: Rar4FileBlock? = null,
        val rar5: Rar5FileBlock? = null,
    )

    private class Listing(
        val entries: List<Entry>,
        val headersEncrypted: Boolean = false,
    )

    private fun readListing(channel: SeekableByteChannel, password: String?): Listing {
        val signature = ByteBuffer.allocate(8)
        while (signature.hasRemaining() && channel.read(signature) > 0) {
            // A remote channel may return short reads.
        }
        if (Rar5Reader.verifySignature(signature.array())) {
            val reader = Rar5Reader(password)
            if (!reader.read(channel)) throw IOException("Invalid RAR5 archive")
            if (reader.hasEncryptedHeaders() && password == null) return Listing(emptyList(), headersEncrypted = true)
            val main = reader.mainArchive ?: throw IOException("Missing RAR5 main header")
            if (main.isVolume) throw FsException("Multi-volume RAR is unsupported in libre")
            return Listing(reader.fileBlocks.map { file ->
                Entry(
                    metadata(file.fileName, file.isDirectory, file.unpackedSize, file.unixMTime * 1000),
                    file.isEncrypted, file.isSolid, rar5 = file,
                )
            })
        }
        val parser = Rar4HeaderParser()
        val parsed = parser.parse(channel, password)
        if (parser.hasEncryptedHeaders() && password == null) {
            return Listing(emptyList(), headersEncrypted = true)
        }
        if (!parsed || parser.mainBlock == null) throw IOException("Invalid RAR4 archive")
        if (parser.isVolume) throw FsException("Multi-volume RAR is unsupported in libre")
        return Listing(parser.fileBlocks.map { file ->
            Entry(
                metadata(file.fileName, file.isDirectory, file.unpackedSize, dosTime(file.fileTime)),
                file.isEncrypted, file.isSolid, rar4 = file,
            )
        })
    }

    private fun metadata(name: String, directory: Boolean, size: Long, time: Long): ArchiveEntry {
        if (!directory && size < 0) throw IOException("Unknown RAR entry size")
        return ArchiveEntry(name.replace('\\', '/'), directory, if (directory) 0 else size, time)
    }

    private fun dosTime(value: Long): Long {
        if (value == 0L) return 0
        val bits = value.toInt()
        return GregorianCalendar(
            1980 + (bits ushr 25), ((bits ushr 21) and 15) - 1, (bits ushr 16) and 31,
            (bits ushr 11) and 31, (bits ushr 5) and 63, (bits and 31) * 2,
        ).timeInMillis
    }

    private fun listingForRead(channel: SeekableByteChannel, path: String, password: String?): Listing {
        val listing = readListing(channel, password)
        if (listing.headersEncrypted) throw ArchivePasswordException(path)
        return listing
    }

    override fun readEntries(archivePath: String): List<ArchiveEntry> = openChannel(archivePath).use {
        listingForRead(it, archivePath, passwordOf(archivePath)).entries.map { entry -> entry.metadata }
    }

    override fun needsPassword(archivePath: String): Boolean = openChannel(archivePath).use {
        val listing = readListing(it, null)
        listing.headersEncrypted || listing.entries.any { entry -> entry.encrypted }
    }

    override fun checkPassword(archivePath: String, password: String): Boolean = try {
        openChannel(archivePath).use {
            val entries = listingForRead(it, archivePath, password).entries
            val target = entries.indexOfFirst { entry -> !entry.metadata.isDir && entry.encrypted }
            if (target >= 0) decode(it, entries, target, password, NullOutputStream())
        }
        true
    } catch (e: Exception) {
        false
    }

    override fun openEntry(archivePath: String, inner: String): InputStream {
        val password = passwordOf(archivePath)
        val channel = openChannel(archivePath)
        try {
            val entries = listingForRead(channel, archivePath, password).entries
            val target = entries.indexOfFirst { !it.metadata.isDir && it.metadata.name == inner }
            if (target < 0) throw FsException("No such file in RAR archive: $inner")
            if (password == null && entries.subList(startOfChain(entries, target), target + 1).any { it.encrypted }) {
                throw ArchivePasswordException(archivePath)
            }
            val input = PipedInputStream(64 * 1024)
            val output = PipedOutputStream(input)
            val failure = AtomicReference<Throwable>()
            val channelClosed = AtomicBoolean()
            fun closeChannel() {
                if (channelClosed.compareAndSet(false, true)) channel.close()
            }
            val worker = thread(isDaemon = true, name = "Twig RAR decoder") {
                try {
                    decode(channel, entries, target, password, output)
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
                    if (result == -1) failure.get()?.let { throw IOException("Cannot decode RAR entry", it) }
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

    private fun startOfChain(entries: List<Entry>, target: Int): Int {
        var start = target
        while (start > 0 && entries[start].solid) {
            do {
                start--
            } while (start > 0 && entries[start].metadata.isDir)
        }
        return start
    }

    private fun decode(
        channel: SeekableByteChannel,
        entries: List<Entry>,
        target: Int,
        password: String?,
        output: OutputStream,
    ) {
        val registry = if (entries[target].rar4 != null) Rar4DecompressorRegistry() else null
        val decoder = if (registry == null) Rar5LZDecoder() else null
        val discard = NullOutputStream()
        try {
            for (index in startOfChain(entries, target)..target) {
                val entry = entries[index]
                if (entry.metadata.isDir) continue
                val sink = if (index == target) output else discard
                if (entry.rar4 != null) {
                    decodeRar4(channel, entry.rar4, password, checkNotNull(registry), sink)
                } else {
                    decodeRar5(channel, checkNotNull(entry.rar5), password, checkNotNull(decoder), sink)
                }
            }
        } finally {
            decoder?.releaseResources()
        }
    }

    private fun decodeRar4(
        channel: SeekableByteChannel,
        file: Rar4FileBlock,
        password: String?,
        registry: Rar4DecompressorRegistry,
        output: OutputStream,
    ) {
        val packed = packedInput(channel, file.dataStart, file.packedSize)
        val source = if (file.isEncrypted) {
            if (password == null) throw IOException("RAR password required")
            val cipher = Rar4Crypto.buildDecipher(password, file.salt)
            Rar4DecryptInputStream(packed, cipher)
        } else packed
        val crc = CRC32()
        val checked = SizedOutput(CrcOutputStream(output, crc), file.unpackedSize)
        source.use {
            val decoder = registry.resolve(file.compressionMethod, file.requiredVersion)
            decoder.resetState(file.isSolid)
            decoder.decompress(it, checked, file)
        }
        checked.verifySize()
        if (crc.value != file.crc32) throw IOException("RAR4 entry checksum mismatch")
    }

    private fun decodeRar5(
        channel: SeekableByteChannel,
        file: Rar5FileBlock,
        password: String?,
        decoder: Rar5LZDecoder,
        output: OutputStream,
    ) {
        val packedSize = file.dataEnd - file.dataStart
        val packed = packedInput(channel, file.dataStart, packedSize)
        val crypto = file.crypto
        val source = if (crypto != null) {
            if (password == null) throw IOException("RAR password required")
            if (crypto.kdfIterationExponent > 24) throw IOException("RAR5 password derivation exceeds limit")
            if (crypto.hasPasswordCheck() && !Rar5Crypto.verifyPassword(password, crypto)) {
                throw IOException("Incorrect RAR password")
            }
            Rar5Reader(password).createDecryptingStream(file, packed)
        } else packed
        val crc = CRC32()
        val hash = file.hash?.takeIf { it.isBlake2sp }
        val digest = hash?.let { Blake2sp.Digest() }
        var verified = if (file.hasCRC()) CrcOutputStream(output, crc) else output
        if (digest != null) verified = Blake2spOutputStream(verified, digest)
        val checked = SizedOutput(verified, file.unpackedSize)
        source.use {
            if (file.compressionMethod == 0) {
                copyStored(it, checked, file.unpackedSize)
            } else {
                if (file.compressionMethod !in 1..5 || file.windowSize !in 1..MAX_DICTIONARY) {
                    throw IOException("Unsupported RAR5 compression settings")
                }
                if (!file.isSolid) decoder.reset()
                decoder.setDecoderProperties(file.decoderProperties)
                decoder.decode(it, checked, packedSize, file.unpackedSize)
            }
        }
        checked.verifySize()
        if (file.hasCRC()) {
            val matches = if (crypto != null && crypto.useMAC()) {
                val key = Rar5Crypto.deriveCrcHashKeyN16_Standard(password, crypto)
                Rar5Crypto.verifyCrcWithHMAC(crc.value, file.crc, key)
            } else crc.value == file.crc
            if (!matches) throw IOException("RAR5 entry checksum mismatch")
        }
        if (digest != null && !digest.matches(checkNotNull(hash).hash)) {
            throw IOException("RAR5 entry BLAKE2sp mismatch")
        }
    }

    private fun copyStored(input: InputStream, output: OutputStream, size: Long) {
        val buffer = ByteArray(8192)
        var remaining = size
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("Truncated stored RAR entry")
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun packedInput(channel: SeekableByteChannel, start: Long, size: Long): InputStream {
        if (start < 0 || size < 0 || start > channel.size() - size) {
            throw EOFException("Invalid RAR entry extent")
        }
        channel.position(start)
        return object : InputStream() {
            private var remaining = size
            private val single = ByteArray(1)

            override fun read(): Int =
                if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (remaining == 0L) return -1
                val count = channel.read(ByteBuffer.wrap(bytes, offset, minOf(remaining, length.toLong()).toInt()))
                if (count <= 0) throw EOFException("Truncated RAR entry")
                remaining -= count
                return count
            }
        }
    }

    private class SizedOutput(private val output: OutputStream, private var remaining: Long) : OutputStream() {
        override fun write(value: Int) {
            consume(1)
            output.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            consume(length)
            output.write(bytes, offset, length)
        }

        private fun consume(count: Int) {
            if (count > remaining) throw IOException("RAR entry exceeds its declared size")
            remaining -= count
        }

        fun verifySize() {
            if (remaining != 0L) throw EOFException("Truncated RAR entry output")
        }
    }

    private companion object {
        const val MAX_DICTIONARY = 128L * 1024 * 1024
    }
}
