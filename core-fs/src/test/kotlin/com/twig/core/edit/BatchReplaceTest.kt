package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BatchReplaceTest {
    private fun run(text: String, request: ReplaceRequest, charset: java.nio.charset.Charset = Charsets.UTF_8,
        bom: ByteArray = byteArrayOf(), check: (ByteDocument, ReplaceResult) -> Unit) {
        val dir = Files.createTempDirectory("batch-test").toFile()
        val bytes = bom + text.toByteArray(charset)
        val reader = object : ByteReader {
            override val size = bytes.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, bytes.size - position.toInt())
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
        }
        try {
            EditSpool(dir).use { spool ->
                val doc = ByteDocument(reader, spool)
                val result = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), charset, bom.size, request)
                check(doc, result)
            }
        } finally { dir.deleteRecursively() }
    }
    private fun ByteSnapshot.bytes() = ByteArray(size.toInt()).also { readFully(0, it) }
    private fun ByteSnapshot.text() = bytes().toString(Charsets.UTF_8)

    @Test fun `case insensitive literals preserve Unicode byte endpoints and preview spelling`() {
        val prefix = "x".repeat(16383)
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            run(prefix + "Ék𐐀 éK𐐨", ReplaceRequest("ék𐐨", "Q", matchCase = false), cs) { _, r ->
                assertEquals(2L, r.count)
                assertArrayEquals((prefix + "Q Q").toByteArray(cs), r.snapshot.bytes())
                assertEquals(listOf("Ék𐐀", "éK𐐨"), r.previews.map { it.before })
            }
            run("Kk", ReplaceRequest("k", "!", matchCase = false), cs) { _, r ->
                assertEquals(2L, r.count)
                assertArrayEquals("!!".toByteArray(cs), r.snapshot.bytes())
            }
        }
        for (cs in listOf(java.nio.charset.Charset.forName("GBK"), Charsets.ISO_8859_1)) {
            run("Ab aB", ReplaceRequest("ab", "Q", matchCase = false), cs) { _, r ->
                assertEquals(2L, r.count); assertArrayEquals("Q Q".toByteArray(cs), r.snapshot.bytes())
            }
        }
        // A case-equivalent query need not be representable in the file encoding.
        run("Kk", ReplaceRequest("K", "!", matchCase = false), Charsets.ISO_8859_1) { _, r ->
            assertEquals(2L, r.count); assertEquals("!!", r.snapshot.text())
        }
    }

    @Test fun `literal case toggle retains streaming size support and defaults to sensitive`() {
        val prefix = "x".repeat(300000)
        run(prefix + "Ab aB", ReplaceRequest("ab", "Q", matchCase = false)) { _, r ->
            assertEquals(2L, r.count); assertEquals(prefix + "Q Q", r.snapshot.text())
        }
        run("Ab ab", ReplaceRequest("ab", "Q")) { _, r ->
            assertEquals(1L, r.count); assertEquals("Ab Q", r.snapshot.text())
        }
    }

    @Test fun `regex case toggle keeps original captures and permits explicit inline overrides`() {
        for (mode in listOf(ReplaceMode.REGEX_LINES, ReplaceMode.REGEX_RANGE)) {
            run("É\né", ReplaceRequest("(é)", "<$1>", mode, matchCase = false)) { _, r ->
                assertEquals(2L, r.count); assertEquals("<É>\n<é>", r.snapshot.text())
            }
            run("É\né", ReplaceRequest("(?-i)é", "Q", mode, matchCase = false)) { _, r ->
                assertEquals(1L, r.count); assertEquals("É\nQ", r.snapshot.text())
            }
        }
    }

    @Test fun `literal crosses chunks and pieces and commits as one undo`() {
        val input = "x".repeat(65534) + "中文😀aba".repeat(4)
        run(input, ReplaceRequest("中文😀aba", "Q")) { doc, result ->
            assertEquals(4L, result.count); assertEquals("x".repeat(65534) + "QQQQ", result.snapshot.text())
            assertFalse(doc.dirty); assertTrue(doc.commitBatch(0, result.snapshot))
            assertTrue(doc.undo()); assertEquals(input, doc.snapshot().text()); assertFalse(doc.canUndo)
            assertTrue(doc.redo()); assertEquals(result.snapshot.text(), doc.snapshot().text())
        }
    }
    @Test fun `regex captures named groups unmatched groups escapes and original offsets`() {
        run("a=12\r\nb=3\rc=456\n", ReplaceRequest("(?<key>[a-z])=(\\d+)(x)?", "${'$'}{key}:${'$'}2:${'$'}3:\\${'$'}", ReplaceMode.REGEX_LINES)) { _, r ->
            assertEquals("a:12::${'$'}\r\nb:3::${'$'}\rc:456::${'$'}\n", r.snapshot.text())
            assertEquals(listOf(0L, 6L, 10L), r.previews.map { it.start })
        }
    }
    @Test fun `zero length matches include empty final line and preserve CRLF`() {
        run("a\r\n\r\nb\n", ReplaceRequest("^|$", "!", ReplaceMode.REGEX_LINES)) { _, r ->
            assertEquals("!a!\r\n!\r\n!b!\n!", r.snapshot.text()); assertEquals(6L, r.count)
        }
    }
    @Test fun `cross line range supports dotall and leaves outside unchanged`() {
        run("x\na\nb\ny", ReplaceRequest("(?s)a.*b", "Z", ReplaceMode.REGEX_RANGE, 2, 5)) { _, r ->
            assertEquals("x\nZ\ny", r.snapshot.text())
        }
    }
    @Test fun `UTF16 byte alignment BOM and surrogate boundaries survive all modes`() {
        for (cs in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) for (mode in ReplaceMode.entries) {
            val bom = if (cs == Charsets.UTF_16LE) byteArrayOf(-1, -2) else byteArrayOf(-2, -1)
            run("甲😀乙\r\n甲😀乙", ReplaceRequest("😀", "中文", mode), cs, bom) { _, r ->
                assertArrayEquals(bom + "甲中文乙\r\n甲中文乙".toByteArray(cs), r.snapshot.bytes())
            }
        }
        // U+4100 U+0042 contains unaligned LE bytes 41 42, which must not match U+4241.
        run("\u4100\u0042", ReplaceRequest("\u4241", "bad"), Charsets.UTF_16LE) { _, r -> assertEquals(0L, r.count) }
    }
    @Test fun `dense replacements bound tree metadata and reuse literal payload`() {
        run("ab".repeat(100000), ReplaceRequest("a", "XY")) { doc, r ->
            assertEquals(100000L, r.count); assertEquals("XYb".repeat(100000), r.snapshot.text())
            assertTrue(r.materializedBytes > 0)
            assertTrue(r.snapshot.pieces().count() < 4096)
            assertEquals(20, r.previews.size)
            assertEquals("ab".repeat(100000), doc.snapshot().text())
        }
    }
    @Test fun `no match is no transaction and stale revision cannot commit`() {
        run("abc", ReplaceRequest("z", "X")) { doc, r ->
            assertFalse(doc.commitBatch(0, r.snapshot)); assertFalse(doc.canUndo)
            doc.replace(0, 0, byteArrayOf(33))
            assertThrows(IllegalStateException::class.java) { doc.commitBatch(0, r.snapshot) }
        }
    }
    @Test fun `an unaligned UTF16 candidate cannot hide the following aligned overlapping match`() {
        for (cs in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val prefix = if (cs == Charsets.UTF_16LE) "\u6100" else "\u0061"
            val suffix = if (cs == Charsets.UTF_16LE) "\u0061" else "\u6100"
            val bom = if (cs == Charsets.UTF_16LE) byteArrayOf(-1, -2) else byteArrayOf(-2, -1)
            run(prefix + "\u6161" + suffix, ReplaceRequest("\u6161", "X"), cs, bom) { _, r ->
                assertEquals(1L, r.count)
                assertEquals(listOf(4L), r.previews.map { it.start })
                assertArrayEquals(bom + (prefix + "X" + suffix).toByteArray(cs), r.snapshot.bytes())
            }
        }
    }
    @Test fun `non overlapping replacement does not rescan inserted text`() {
        run("aaaaa", ReplaceRequest("aa", "aaa")) { _, r -> assertEquals("aaaaaaa", r.snapshot.text()); assertEquals(2L, r.count) }
    }
    @Test fun `regex mode detects line breaks and respects escaped literals`() {
        for (pattern in listOf("foo\\nbar", "a\nb", "(?is:.*)", "[\\s\\S]", "[^x]", "\\R", "\\Aabc")) {
            assertEquals(pattern, ReplaceMode.REGEX_RANGE, ReplaceMode.forRegex(pattern))
        }
        for (pattern in listOf("^foo.*$", "\\d+", "a\\\\nb", "\\Q[^a]\\E", "(?i)abc")) {
            assertEquals(pattern, ReplaceMode.REGEX_LINES, ReplaceMode.forRegex(pattern))
        }
    }
    @Test fun `line and cross line limits reject rather than silently split`() {
        for (mode in listOf(ReplaceMode.REGEX_LINES, ReplaceMode.REGEX_RANGE)) {
            val limit = if (mode == ReplaceMode.REGEX_RANGE) 4 * 1024 * 1024 else 256 * 1024
            assertThrows(IllegalArgumentException::class.java) {
                run("a".repeat(limit + 1), ReplaceRequest("a", "x", mode)) { _, _ -> fail() }
            }
        }
    }
    @Test fun `cancel and malformed expressions never mutate input`() {
        run("abc", ReplaceRequest("z", "x")) { doc, _ ->
            val original = doc.snapshot().text()
            assertThrows(java.io.InterruptedIOException::class.java) {
                BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("a", "b"), active = { false })
            }
            for (query in listOf(ReplaceRequest("[", "x", ReplaceMode.REGEX_LINES),
                ReplaceRequest("a", "${'$'}2", ReplaceMode.REGEX_LINES))) {
                assertThrows(IllegalArgumentException::class.java) {
                    BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0, query)
                }
            }
            assertEquals(original, doc.snapshot().text()); assertFalse(doc.dirty)
        }
    }
    @Test fun `sparse large offsets preserve original prefix without copying it`() {
        val dir = Files.createTempDirectory("batch-large-offset").toFile()
        try {
            var read = 0L
            val size = 8L * 1024 * 1024 * 1024
            val reader = object : ByteReader {
                override val size = size
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = minOf(length.toLong(), size - position).toInt()
                    buffer.fill(97, offset, offset + n); read += n; return n
                }
            }
            EditSpool(dir).use { spool ->
                val doc = ByteDocument(reader, spool)
                val r = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("aa", "X", start = size - 10))
                assertEquals(5L, r.count); assertEquals(size - 10, r.previews.first().start)
                assertEquals(size - 5, r.snapshot.size); assertEquals(0L, r.materializedBytes)
                assertTrue(read < 65536)
                val tail = ByteArray(5).also { r.snapshot.readFully(size - 10, it) }
                assertEquals("XXXXX", tail.toString(Charsets.UTF_8))
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `matching across existing piece boundaries uses snapshot offsets`() {
        run("abcdef", ReplaceRequest("z", "x")) { doc, _ ->
            doc.replace(2, 2, "XY".toByteArray())
            val r = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0, ReplaceRequest("bXYe", "!"))
            assertEquals("a!f", r.snapshot.text())
            assertTrue(doc.commitBatch(1, r.snapshot)); assertTrue(doc.undo())
            assertEquals("abXYef", doc.snapshot().text()); assertTrue(doc.undo()); assertEquals("abcdef", doc.snapshot().text())
        }
    }
    @Test fun `zero width Unicode matches advance by whole characters`() {
        run("😀甲", ReplaceRequest("(?=)", "!", ReplaceMode.REGEX_RANGE)) { _, r ->
            assertEquals("!😀!甲!", r.snapshot.text())
        }
    }

    @Test fun `dense tail editing does not materialize the huge untouched prefix`() {
        val dir = Files.createTempDirectory("batch-dense-tail").toFile()
        try {
            val size = 8L * 1024 * 1024 * 1024
            var reads = 0L
            val source = object : ByteReader {
                override val size = size
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = minOf(length.toLong(), size - position).toInt()
                    buffer.fill(97, offset, offset + n); reads += n; return n
                }
            }
            EditSpool(dir).use { spool ->
                val doc = ByteDocument(source, spool)
                val r = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("a", "bb", start = size - 10000))
                assertEquals(10000L, r.count); assertEquals(20000L, r.materializedBytes)
                assertEquals(size + 10000, r.snapshot.size); assertTrue(reads < 65536)
                assertEquals(20000L, SavePlan.between(doc.snapshot(), r.snapshot).writeBytes)
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun `CRLF split across read buffers retains correct regex offsets`() {
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val prefix = "x".repeat(if (cs == Charsets.UTF_8) 65535 else 32767)
            run(prefix + "\r\na1", ReplaceRequest("^a(\\d)$", "b${'$'}1", ReplaceMode.REGEX_LINES), cs) { _, r ->
                assertEquals(1L, r.count)
                assertEquals((prefix + "\r\n").toByteArray(cs).size.toLong(), r.previews.single().start)
                assertArrayEquals((prefix + "\r\nb1").toByteArray(cs), r.snapshot.bytes())
            }
        }
    }
    @Test fun `mid scan cancellation and runner failure cannot publish partial output`() {
        run("a".repeat(10000), ReplaceRequest("z", "x")) { doc, _ ->
            var calls = 0
            assertThrows(java.io.InterruptedIOException::class.java) {
                BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("a", "b"), active = { ++calls < 100 })
            }
            val failing = RegexRunner { _, _, _, emit -> emit(0, 1, "!"); error("Worker failed") }
            assertThrows(IllegalStateException::class.java) {
                BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("a", "b", ReplaceMode.REGEX_LINES), failing)
            }
            assertFalse(doc.dirty); assertFalse(doc.canUndo); assertEquals("a".repeat(10000), doc.snapshot().text())
        }
    }

    @Test fun `BOM only documents support regex insertion and one step undo`() {
        for ((cs, bom) in listOf(Charsets.UTF_8 to byteArrayOf(-17, -69, -65),
            Charsets.UTF_16LE to byteArrayOf(-1, -2), Charsets.UTF_16BE to byteArrayOf(-2, -1))) {
            run("", ReplaceRequest("^$", "😀", ReplaceMode.REGEX_LINES), cs, bom) { doc, r ->
                assertEquals(1L, r.count); assertArrayEquals(bom + "😀".toByteArray(cs), r.snapshot.bytes())
                doc.commitBatch(0, r.snapshot); assertTrue(doc.undo()); assertArrayEquals(bom, doc.snapshot().bytes())
            }
        }
        run("", ReplaceRequest("a", "b")) { doc, r -> assertEquals(0L, r.count); assertFalse(doc.commitBatch(0, r.snapshot)) }
    }

    @Test fun `many sparse matches keep source references instead of copying a wide interval`() {
        run(("a" + "b".repeat(1000)).repeat(5000), ReplaceRequest("a", "X")) { _, r ->
            assertEquals(5000L, r.count); assertEquals(0L, r.materializedBytes)
            assertEquals(10000, r.snapshot.pieces().count())
            assertEquals(("X" + "b".repeat(1000)).repeat(5000), r.snapshot.text())
        }
    }

    @Test fun `sparse metadata hard limit eventually switches to bounded disk output`() {
        val input = ("a" + "b".repeat(100)).repeat(40000)
        run(input, ReplaceRequest("a", "X")) { _, r ->
            assertEquals(40000L, r.count); assertTrue(r.materializedBytes > 0)
            assertTrue(r.snapshot.pieces().count() < 4096)
            assertEquals(input.replace("a", "X"), r.snapshot.text())
        }
    }

    @Test fun `sealed scratch stays readable without keeping descriptors open`() {
        val dir = Files.createTempDirectory("sealed-batch").toFile()
        try {
            EditSpool(dir).use { spool ->
                spool.append("abc".toByteArray()); spool.seal()
                assertEquals("abc", ByteArray(3).also { spool.readFully(0, it) }.toString(Charsets.UTF_8))
                assertThrows(IllegalStateException::class.java) { spool.append(byteArrayOf(1)) }
            }
            assertEquals(0, dir.listFiles()!!.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `seeded literal differential replacement`() {
        val random = java.util.Random(1234)
        repeat(100) {
            val text = (0 until 1000).joinToString("") { listOf("a", "b", "😀", "甲", "\n")[random.nextInt(5)] }
            val needle = listOf("ab", "😀", "甲\na", "aa")[random.nextInt(4)]
            val replacement = listOf("", "QQ", "中文😀")[random.nextInt(3)]
            run(text, ReplaceRequest(needle, replacement)) { _, r -> assertEquals(text.replace(needle, replacement), r.snapshot.text()) }
        }
    }
}
