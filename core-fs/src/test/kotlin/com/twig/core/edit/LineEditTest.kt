package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class LineEditTest {
    @Test fun editsPreserveBoundariesAndCaretAcrossEncodings() {
        val directory = Files.createTempDirectory("line-edit").toFile()
        try {
            EditSpool(directory).use { spool ->
                for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
                    fun checkLine(input: String, expected: String?, duplicate: Boolean, down: Boolean) {
                        fun String.bytes() = replace("|", "").toByteArray(encoding)
                        val original = MemoryBytes(input.bytes())
                        val document = ByteDocument(original, spool)
                        val result = document.snapshot().editLine(input.substringBefore('|').bytes().size.toLong(),
                            encoding, "\uFEFF".bytes().size, "\r\n", duplicate, down)
                        if (expected == null) return assertNull(result)
                        val (snapshot, caret) = checkNotNull(result)
                        assertEquals(expected.substringBefore('|').bytes().size.toLong(), caret)
                        assertArrayEquals(expected.bytes(), ByteArray(snapshot.size.toInt()).also { snapshot.readFully(0, it) })
                        assertTrue(document.commitBatch(0, snapshot))
                        assertTrue(document.undo())
                        assertFalse(document.dirty)
                        assertTrue(document.redo())
                    }
                    checkLine("\uFEFFa\r\n中|文", "\uFEFF中|文\r\na", false, false)
                    checkLine("\uFEFF中|文\r\na", "\uFEFFa\r\n中|文", false, true)
                    checkLine("\uFEFFa|\nb", "\uFEFFa|\na\nb", true, false)
                    checkLine("\uFEFFa\r\nb|", "\uFEFFa\r\nb\r\nb|", true, true)
                    checkLine("\uFEFFa\r\n|", "\uFEFF|\r\na", false, false)
                    checkLine("\uFEFF|", "\uFEFF\r\n|", true, true)
                    checkLine("\uFEFF|a", null, false, false)
                    checkLine("\uFEFFa|", null, false, true)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
