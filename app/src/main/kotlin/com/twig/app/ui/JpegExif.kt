package com.twig.app.ui

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.twig.app.R
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal object JpegExif {
    private val signature = "Exif\u0000\u0000".toByteArray()

    fun available(file: File) = file.isFile && file.canWrite() && strip(file, null)

    fun confirmRemoval(activity: Activity, source: File, onRemoved: () -> Unit = {}) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.remove_exif)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                Thread {
                    val result = runCatching { JpegExif.remove(source) }
                    activity.runOnUiThread {
                        if (result.isSuccess) onRemoved()
                        val message = if (result.isSuccess) R.string.msg_done else R.string.err_operation_failed
                        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_SHORT).show()
                    }
                }.start()
            }.show()
    }

    fun remove(file: File) {
        val original = android.system.Os.lstat(file.path)
        require(android.system.OsConstants.S_ISREG(original.st_mode))
        val temp = File.createTempFile(".twig-", ".jpg", file.parentFile)
        try {
            temp.outputStream().buffered().use { check(strip(file, it)) }
            val current = android.system.Os.lstat(file.path)
            check(current.st_ino == original.st_ino && current.st_size == original.st_size &&
                current.st_mtime == original.st_mtime)
            android.system.Os.chmod(temp.path, original.st_mode and 511)
            android.system.Os.rename(temp.path, file.path)
        } finally {
            temp.delete()
        }
    }

    // Read only the primary TIFF directory. Thumbnail orientation is independent.
    private fun orientation(data: ByteArray): Int {
        if (data.size < 14) return 0
        val tiff = ByteBuffer.wrap(data, signature.size, data.size - signature.size).slice()
        when (tiff.short.toInt()) {
            0x4949 -> tiff.order(ByteOrder.LITTLE_ENDIAN)
            0x4d4d -> tiff.order(ByteOrder.BIG_ENDIAN)
            else -> return 0
        }
        if (tiff.short.toInt() != 42) return 0
        val offset = tiff.int
        if (offset !in 8..tiff.limit() - 2) return 0
        tiff.position(offset)
        val count = tiff.short.toInt() and 0xffff
        repeat(count) {
            if (tiff.remaining() < 12) return 0
            if (tiff.short.toInt() == 0x112 && tiff.short.toInt() == 3 && tiff.int == 1) {
                return tiff.short.toInt().coerceIn(0, 8)
            }
            tiff.position(offset + 2 + (it + 1) * 12)
        }
        return 0
    }

    // One big-endian SHORT entry, no linked directories or embedded preview.
    private fun orientationOnly(value: Int) = signature + byteArrayOf(
        0x4d, 0x4d, 0, 42, 0, 0, 0, 8,
        0, 1, 1, 0x12, 0, 3, 0, 0, 0, 1, 0, value.toByte(), 0, 0,
        0, 0, 0, 0
    )

    // APP1 also carries XMP. Match the EXIF identifier before dropping a segment.
    private fun strip(file: File, output: OutputStream?): Boolean {
        DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readUnsignedShort() != 0xffd8) return false
            output?.write(byteArrayOf(-1, -40))
            var found = false
            var keptOrientation = false
            while (true) {
                require(input.readUnsignedByte() == 255)
                var marker = input.readUnsignedByte()
                while (marker == 255) marker = input.readUnsignedByte()
                if (marker == 0xda || marker == 0xd9) {
                    output?.write(255)
                    output?.write(marker)
                    if (output != null) input.copyTo(output)
                    return found
                }
                require(marker in 0xc0..0xfe && marker !in 0xd0..0xd8)
                var length = input.readUnsignedShort()
                require(length >= 2)
                var data = ByteArray(length - 2)
                input.readFully(data)
                if (marker == 0xe1 && data.size >= signature.size &&
                    signature.indices.all { data[it] == signature[it] }) {
                    val direction = orientation(data)
                    if (direction <= 1 || keptOrientation) {
                        if (output == null) return true
                        found = true
                        continue
                    }
                    keptOrientation = true
                    val minimal = orientationOnly(direction)
                    if (!data.contentEquals(minimal)) {
                        if (output == null) return true
                        found = true
                        data = minimal
                        length = data.size + 2
                    }
                }
                output?.write(255)
                output?.write(marker)
                output?.write(length shr 8)
                output?.write(length)
                output?.write(data)
            }
        }
    }
}
