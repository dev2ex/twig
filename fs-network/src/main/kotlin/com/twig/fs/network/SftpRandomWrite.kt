package com.twig.fs.network

import com.twig.core.RandomWriteHandle
import net.schmizz.sshj.sftp.*
import java.util.EnumSet
import java.util.concurrent.TimeUnit

/** The standard WRITE carries an offset. Only fsync needs an optional OpenSSH extension. */
internal fun openSftpRandomWrite(client: SFTPClient, path: String,
    packetLimit: (RemoteFile) -> Int): RandomWriteHandle {
    val engine = client.sftpEngine
    val stable = engine.operativeProtocolVersion == 3 && engine.supportsServerExtension("fsync", "openssh.com") &&
        engine.getServerExtensionData("fsync", "openssh.com") == "1"
    val file = if (stable) SyncFile.open(engine, path) else client.open(path, EnumSet.of(OpenMode.READ, OpenMode.WRITE))
    val limit = packetLimit(file)
    return object : RandomWriteHandle {
        private var closed = false
        @Synchronized override fun length(): Long { check(!closed); return file.length() }
        @Synchronized override fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            check(!closed)
            require(position >= 0 && length >= 0 && offset >= 0 && length <= buffer.size - offset && length.toLong() <= Long.MAX_VALUE - position)
            if (length == 0) return 0
            val n = minOf(length, limit)
            file.write(position, buffer, offset, n) // Waits for the server's WRITE status. Never retry.
            return n
        }
        @Synchronized override fun truncate(length: Long) { check(!closed); require(length >= 0); file.setLength(length) }
        @Synchronized override fun sync(): Boolean {
            check(!closed)
            if (file is SyncFile) { file.flushStable(); return true }
            return false // Base SFTP acknowledges WRITE, but defines no stable-storage flush.
        }
        @Synchronized override fun close() { if (!closed) { closed = true; file.close() } }
    }
}

/** SSHJ 0.38 has no public fsync or handle accessor. Obtain a v3 handle through its packet API,
 * then use RemoteFile for ordinary reads/writes, without reflection or changing the dependency.
 */
private class SyncFile(private val engine: SFTPEngine, path: String, handle: ByteArray) : RemoteFile(engine, path, handle) {
    fun flushStable() {
        val request = engine.newExtendedRequest("fsync@openssh.com").putBytes(handle)
        engine.request(request).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
    }
    companion object {
        fun open(engine: SFTPEngine, path: String): SyncFile {
            val request = engine.newRequest(PacketType.OPEN).putString(path)
                .putUInt32(OpenMode.toMask(EnumSet.of(OpenMode.READ, OpenMode.WRITE)).toLong())
                .putFileAttributes(FileAttributes.EMPTY)
            val response = engine.request(request).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .ensurePacketTypeIs(PacketType.HANDLE)
            return SyncFile(engine, path, response.readBytes())
        }
    }
}
