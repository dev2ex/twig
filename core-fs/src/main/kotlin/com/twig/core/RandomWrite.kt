package com.twig.core

import java.io.Closeable

/** Optional positioned mutation capability. Opening must neither create nor truncate a file.
 * Handles must never reconnect/replay mutations after an ambiguous transport failure.
 */
interface RandomWrite {
    fun openRandomWrite(file: XFile): RandomWriteHandle
}

interface RandomWriteHandle : Closeable {
    fun length(): Long
    /** A positive short write is permitted; zero progress and errors must be reported. */
    fun writeAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
    fun truncate(length: Long)
    /** All writes acknowledged; true additionally means the server accepted a stable-storage flush.
     * False is useful for base SFTP, which has no mandatory fsync operation.
     */
    fun sync(): Boolean
}
