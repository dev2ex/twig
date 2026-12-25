package com.twig.app.ui.hex

import android.app.Application
import com.twig.app.ui.largeeditor.LargeEditorSession

/** Hex and text share the same byte document and saving engine; rendering stays independent. */
class HexEditorSession(application: Application) : LargeEditorSession(application) {
    var viewport = 0L
    private var display: HexByteSource? = null
    fun displaySource(): HexByteSource = checkNotNull(display)
    fun refreshDisplay() {
        val snapshot = document.snapshot()
        val changes = HexDocumentChanges(document.savedSnapshot(), snapshot)
        val next = ChunkedHexSource(snapshot.size,
            readChanges = { at, bytes -> work { changes.kinds(at, bytes, ::readBytes) }.await() },
            read = { at, count -> work { readBytes(snapshot, at, count) }.await() })
        display?.close()
        display = next
    }
    fun hasDisplay() = display != null
    override fun onCleared() { display?.close(); super.onCleared() }

    internal enum class InputError { TOO_LONG, INVALID_BYTES }
    internal class InvalidInput(val reason: InputError) : IllegalArgumentException()

    data class ByteMatch(val revision: Long, val offset: Long)
    companion object {
        /** Editing must reject odd nibbles and foreign characters, never silently drop them. */
        fun parseBytes(text: String): ByteArray {
            if (text.length > 256 * 1024) throw InvalidInput(InputError.TOO_LONG)
            val digits = HexEditData.hexDigitOffsets(text).map { text[it] }
            if ((digits.isEmpty() && text.isNotBlank()) || digits.size % 2 != 0 || !digits.all(HexEditData::isHexDigit)) {
                throw InvalidInput(InputError.INVALID_BYTES)
            }
            return ByteArray(digits.size / 2) {
                ((digits[it * 2].digitToInt(16) shl 4) or digits[it * 2 + 1].digitToInt(16)).toByte()
            }
        }
    }
}
