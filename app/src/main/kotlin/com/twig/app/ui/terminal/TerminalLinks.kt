package com.twig.app.ui.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalRow
import java.util.WeakHashMap

/** Termux discards OSC 8. Record the rendered cells while the stream is still available. */
internal class TerminalLinks {
    private data class Link(val column: Int, val end: Int, val text: String, val url: String)
    private val rows = WeakHashMap<TerminalRow, MutableList<Link>>()
    private val sequence = StringBuilder()
    private var target: String? = null

    fun append(emulator: TerminalEmulator, bytes: ByteArray) {
        var offset = 0
        fun flush(end: Int) {
            if (end <= offset) return
            val row = emulator.cursorRow
            val column = emulator.cursorCol
            val data = if (offset == 0 && end == bytes.size) bytes else bytes.copyOfRange(offset, end)
            emulator.append(data, data.size)
            offset = end
            val url = target ?: return
            if (emulator.cursorRow != row || emulator.cursorCol <= column) return
            val screen = emulator.screen
            val last = emulator.cursorCol - 1
            val text = screen.getSelectedText(column, row, last, row)
            val links = rows.getOrPut(screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))) { mutableListOf() }
            links.removeAll { it.column <= last && it.end >= column }
            links.add(Link(column, last, text, url))
        }
        for (i in bytes.indices) {
            val c = bytes[i].toInt().toChar()
            if (sequence.isEmpty()) {
                if (c != '\u001b') continue
                if (target != null) flush(i)
            }
            sequence.append(c)
            if (sequence.length <= 4 && !"\u001b]8;".startsWith(sequence)) {
                sequence.clear()
            } else if (c == '\u0007' || sequence.endsWith("\u001b\\")) {
                flush(i + 1)
                val uri = sequence.toString().dropLast(if (c == '\u0007') 1 else 2).substringAfter(';').substringAfter(';', "")
                target = uri.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                sequence.clear()
            } else if (sequence.length > 8192) {
                sequence.clear()
                target = null
            }
        }
        flush(bytes.size)
    }

    fun at(emulator: TerminalEmulator, column: Int, row: Int): String? {
        if (rows.isEmpty()) return null
        val screen = emulator.screen
        val links = rows[screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))] ?: return null
        return links.firstOrNull {
            column in it.column..it.end && screen.getSelectedText(it.column, row, it.end, row) == it.text
        }?.url
    }
}
