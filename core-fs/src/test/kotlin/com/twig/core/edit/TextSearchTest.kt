package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.charset.Charset

class TextSearchTest {
    private fun document(text: String, cs: Charset = Charsets.UTF_8, bom: ByteArray = byteArrayOf(),
        body: (ByteDocument, ByteSnapshot, Int) -> Unit) {
        val dir = Files.createTempDirectory("text-search").toFile()
        val bytes = bom + text.toByteArray(cs)
        val source = object : ByteReader {
            override val size = bytes.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, bytes.size - position.toInt())
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
        }
        try { EditSpool(dir).use { val doc = ByteDocument(source, it); body(doc, doc.snapshot(), bom.size) } }
        finally { dir.deleteRecursively() }
    }
    @Test fun `case insensitive navigation and highlights agree across encodings and window edges`() {
        val prefix = "x".repeat(16383)
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE, Charset.forName("GB18030"))) {
            val text = prefix + "Ék𐐀 éK𐐨"
            document(text, cs) { _, source, bom ->
                val request = ReplaceRequest("ék𐐨", "Q", matchCase = false)
                val first = prefix.toByteArray(cs).size.toLong()
                val firstEnd = (prefix + "Ék𐐀").toByteArray(cs).size.toLong()
                val second = (prefix + "Ék𐐀 ").toByteArray(cs).size.toLong()
                val expected = listOf(first to firstEnd, second to source.size)
                assertEquals(expected, TextSearch.highlights(source, cs, bom, request, 0, source.size))
                assertEquals(TextMatch(first, firstEnd, "Q"), TextSearch.find(source, cs, bom, request, 0))
                assertEquals(TextMatch(second, source.size, "Q"), TextSearch.find(source, cs, bom, request, firstEnd))
                assertEquals(TextMatch(second, source.size, "Q"), TextSearch.find(source, cs, bom, request, source.size, true))
                assertEquals(TextMatch(first, firstEnd, "Q"), TextSearch.find(source, cs, bom, request, second, true))
                assertNull(TextSearch.find(source, cs, bom, request.copy(matchCase = true), 0))
            }
        }
    }

    @Test fun `window highlights include Unicode hits crossing either window boundary`() {
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charset.forName("GB18030"))) {
            document("x甲😀y甲😀z", cs) { _, source, bom ->
                val map = TextWindow.fromText(0, "x甲😀y甲😀z", cs)
                val hits = TextSearch.highlights(source, cs, bom, ReplaceRequest("甲😀", ""), map.byteAt(2), map.byteAt(6))
                assertEquals(listOf(map.byteAt(1) to map.byteAt(4), map.byteAt(5) to map.byteAt(8)), hits)
            }
        }
    }
    @Test fun `window regex highlights retain complete line and explicit range context`() {
        document("prefix=12\r\nprefix=34\nsuffix") { _, source, bom ->
            assertEquals(listOf(7L to 9L, 18L to 20L), TextSearch.highlights(source, Charsets.UTF_8, bom,
                ReplaceRequest("(?<=prefix=)\\d+$", "", ReplaceMode.REGEX_LINES), 8, 19))
            assertTrue(TextSearch.highlights(source, Charsets.UTF_8, bom,
                ReplaceRequest("^2", "", ReplaceMode.REGEX_LINES), 8, 19).isEmpty())
            assertEquals(listOf(0L to 20L), TextSearch.highlights(source, Charsets.UTF_8, bom,
                ReplaceRequest("(?s)^prefix.*34$", "", ReplaceMode.REGEX_RANGE, 0, 20), 8, 19))
        }
    }
    @Test fun `oversized regex highlight units do not block independently retained short rows`() {
        document("a".repeat(300000) + "\nhit") { _, source, bom ->
            val request = ReplaceRequest("hit", "", ReplaceMode.REGEX_LINES)
            assertTrue(TextSearch.highlights(source, Charsets.UTF_8, bom, request, 0, 16384).isEmpty())
            assertEquals(listOf(300001L to 300004L),
                TextSearch.highlights(source, Charsets.UTF_8, bom, request, 300001, 300004))
        }
    }
    @Test fun `highlighting a distant literal window reads bounded data`() {
        val dir = Files.createTempDirectory("highlight-budget").toFile()
        var readBytes = 0L
        val source = object : ByteReader {
            override val size = 1024L * 1024 * 1024
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                readBytes += length
                buffer.fill('a'.code.toByte(), offset, offset + length)
                return length
            }
        }
        try { EditSpool(dir).use {
            val hits = TextSearch.highlights(ByteDocument(source, it).snapshot(), Charsets.UTF_8, 0,
                ReplaceRequest("a", ""), source.size / 2, source.size / 2 + 16384)
            assertEquals(16384, hits.size)
            assertTrue("Read $readBytes bytes", readBytes < 512 * 1024)
        } } finally { dir.deleteRecursively() }
    }
    @Test fun `literal directions agree with flat Unicode references at chunk boundaries`() {
        val text = "x".repeat(65534) + "甲😀aba甲😀aba\n" + "x".repeat(65536) + "甲😀"
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            document(text, cs) { _, source, bom ->
                for (needle in listOf("甲😀", "aba", "not here")) {
                    for (index in listOf(0, 65533, 65534, 65537, text.length)) {
                        val cursor = text.take(index).toByteArray(cs).size.toLong()
                        val next = TextSearch.find(source, cs, bom, ReplaceRequest(needle, "Z"), cursor)
                        val prev = TextSearch.find(source, cs, bom, ReplaceRequest(needle, "Z"), cursor, true)
                        val ni = text.indexOf(needle, index)
                        val pi = text.lastIndexOf(needle, index - needle.length)
                        assertEquals(if (ni < 0) null else text.take(ni).toByteArray(cs).size.toLong(), next?.start)
                        assertEquals(if (pi < 0) null else text.take(pi).toByteArray(cs).size.toLong(), prev?.start)
                    }
                }
            }
        }
    }
    @Test fun `line regex preserves anchors and lookbehind when searching from mid line`() {
        document("a=12\r\nb=34\nc=56") { _, source, bom ->
            val request = ReplaceRequest("(?<=b=)(\\d+)$", "[$1]", ReplaceMode.REGEX_LINES)
            val next = TextSearch.find(source, Charsets.UTF_8, bom, request, 7)!!
            assertEquals(TextMatch(8, 10, "[34]"), next)
            assertNull(TextSearch.find(source, Charsets.UTF_8, bom, request, 9))
            assertEquals(next, TextSearch.find(source, Charsets.UTF_8, bom, request, 11, true))
            assertNull(TextSearch.find(source, Charsets.UTF_8, bom, ReplaceRequest("^=", "", ReplaceMode.REGEX_LINES), 7))
        }
    }
    @Test fun `previous regex returns actual end anchor and skips synthetic chunk final line`() {
        val text = "z\n".repeat(40000) + "nonempty"
        document(text) { _, source, bom ->
            assertNull(TextSearch.find(source, Charsets.UTF_8, bom, ReplaceRequest("^$", "", ReplaceMode.REGEX_LINES), source.size, true))
            val hit = TextSearch.find(source, Charsets.UTF_8, bom, ReplaceRequest("$", "!", ReplaceMode.REGEX_LINES), 80008, true)
            assertEquals(80008L, hit!!.start)
            assertEquals(1L, TextSearch.find(source, Charsets.UTF_8, bom, ReplaceRequest("$", "!", ReplaceMode.REGEX_LINES), 1, true)!!.start)
        }
    }
    @Test fun `cross line search uses complete bounded scope in both directions`() {
        document("a\nb\na\nb") { _, source, bom ->
            val request = ReplaceRequest("(?s)(a\\nb)", "$1!", ReplaceMode.REGEX_RANGE)
            assertEquals(TextMatch(4, 7, "a\nb!"), TextSearch.find(source, Charsets.UTF_8, bom, request, 1))
            assertEquals(TextMatch(0, 3, "a\nb!"), TextSearch.find(source, Charsets.UTF_8, bom, request, 4, true))
        }
    }
    @Test fun `zero width navigation steps complete supplementary characters and BOM`() {
        for (cs in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val bom = if (cs == Charsets.UTF_8) byteArrayOf(-17,-69,-65) else if (cs == Charsets.UTF_16LE) byteArrayOf(-1,-2) else byteArrayOf(-2,-1)
            document("😀甲", cs, bom) { _, source, n ->
                val afterEmoji = n + "😀".toByteArray(cs).size.toLong()
                val request = ReplaceRequest("(?=)", "", ReplaceMode.REGEX_LINES)
                assertEquals(afterEmoji, TextSearch.find(source, cs, n, request, n.toLong(), excludeZeroAt = n.toLong())!!.start)
                assertEquals(n.toLong(), TextSearch.find(source, cs, n, request, afterEmoji, true, excludeZeroAt = afterEmoji)!!.start)
                assertNull(TextSearch.find(source, cs, n, request, n.toLong(), true, excludeZeroAt = n.toLong()))
                assertNull(TextSearch.find(source, cs, n, request, source.size, excludeZeroAt = source.size))
            }
        }
    }
    @Test fun `large tail searches stop before a complete source scan in both directions`() {
        val dir = Files.createTempDirectory("text-search-tail").toFile()
        try {
            val size = 8L * 1024 * 1024 * 1024
            var read = 0L
            val source = object : ByteReader {
                override val size = size
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = minOf(length.toLong(), size - position).toInt()
                    buffer.fill(97, offset, offset + n); read += n; return n
                }
            }
            EditSpool(dir).use {
                val snapshot = ByteDocument(source, it).snapshot()
                for (mode in listOf(ReplaceMode.LITERAL, ReplaceMode.REGEX_LINES)) {
                    // A regex line cannot be multi-GiB: exercise a bounded scope at the file tail.
                    val request = ReplaceRequest("aaa", "Z", mode, start = size - 10000)
                    val f = TextSearch.find(snapshot, Charsets.UTF_8, 0, request, size - 9999)!!
                    assertEquals(size - if (mode == ReplaceMode.LITERAL) 9999 else 9997, f.start)
                    val b = TextSearch.find(snapshot, Charsets.UTF_8, 0, request, size, true)!!
                    assertTrue(b.end <= size)
                }
                assertTrue(read < 1024 * 1024)
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `seeded directional regex searches agree with independent complete line matches`() {
        val random = java.util.Random(88123)
        repeat(100) {
            val text = (0 until 50).joinToString("") {
                listOf("a=12", "xx", "", "甲😀aaa", "a=3x")[random.nextInt(5)] + listOf("\n", "\r", "\r\n")[random.nextInt(3)]
            }
            val pattern = listOf("a+", "(?<=a)=\\d+", "^xx$", "^$", "${'$'}", "(?=a)")[random.nextInt(6)]
            val expected = ArrayList<Pair<Int, Int>>()
            var start = 0
            fun line(end: Int) {
                val matcher = java.util.regex.Pattern.compile(pattern).matcher(text.substring(start, end))
                while (matcher.find()) expected.add((start + matcher.start()) to (start + matcher.end()))
            }
            Regex("\\r\\n|\\r|\\n").findAll(text).forEach { delimiter -> line(delimiter.range.first); start = delimiter.range.last + 1 }
            line(text.length)
            document(text) { _, source, bom ->
                val cursor = expected.getOrNull(random.nextInt(expected.size + 1))?.first ?: text.length
                val byte = text.take(cursor).toByteArray().size.toLong()
                val request = ReplaceRequest(pattern, "!", ReplaceMode.REGEX_LINES)
                val next = TextSearch.find(source, Charsets.UTF_8, bom, request, byte)
                val previous = TextSearch.find(source, Charsets.UTF_8, bom, request, byte, true)
                val n = expected.firstOrNull { it.first >= cursor }?.first
                val p = expected.lastOrNull { it.second <= cursor }?.first
                assertEquals("Next $pattern at $cursor", n?.let { text.take(it).toByteArray().size.toLong() }, next?.start)
                assertEquals("Previous $pattern at $cursor", p?.let { text.take(it).toByteArray().size.toLong() }, previous?.start)
            }
        }
    }

    @Test fun `previous literal reads bounded tail compared with a forward prefix rescan`() {
        val dir = Files.createTempDirectory("search-io-compare").toFile()
        try {
            var reads = 0L
            val size = 64L * 1024 * 1024
            val needle = "needle".toByteArray()
            val source = object : ByteReader {
                override val size = size
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = minOf(length.toLong(), size - position).toInt()
                    buffer.fill(97, offset, offset + n)
                    for (block in position / 65536..(position + n - 1) / 65536) {
                        val at = block * 65536 + 65530
                        for (i in needle.indices) if (at + i >= position && at + i < position + n)
                            buffer[offset + (at + i - position).toInt()] = needle[i]
                    }
                    reads += n; return n
                }
            }
            EditSpool(dir).use {
                val snapshot = ByteDocument(source, it).snapshot()
                val request = ReplaceRequest("needle", "")
                val backward = TextSearch.find(snapshot, Charsets.UTF_8, 0, request, size, true)!!
                val backwardRead = reads; reads = 0
                var last = -1L
                BatchReplace.scan(snapshot, Charsets.UTF_8, 0, request) { a, _, _, _, _ -> last = a; true }
                val forwardRead = reads
                assertEquals(last, backward.start); assertEquals(size - 6, last)
                assertTrue(backwardRead < 100 * 1024); assertTrue(forwardRead > backwardRead * 100)
                println("SEARCH_IO_COMPARE size=$size backward=$backwardRead forward=$forwardRead same=true")
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun `skipping a zero match retains an adjacent consuming match and wraps bounded scopes`() {
        document("aaaNEXT") { _, source, bom ->
            val request = ReplaceRequest("a*", "!", ReplaceMode.REGEX_RANGE, 0, 3)
            assertEquals(TextMatch(0, 3, "!"), TextSearch.find(source, Charsets.UTF_8, bom, request, 3, true, excludeZeroAt = 3))
            assertNull(TextSearch.find(source, Charsets.UTF_8, bom, request, 3, excludeZeroAt = 3))
            assertEquals(TextMatch(0, 3, "!"), TextSearch.find(source, Charsets.UTF_8, bom, request, 0))
        }
        document("😀a") { _, source, bom ->
            val request = ReplaceRequest("(?=)", "", ReplaceMode.REGEX_LINES)
            assertEquals(4L, TextSearch.find(source, Charsets.UTF_8, bom, request, 0, excludeZeroAt = 0)!!.start)
        }
    }

    @Test fun `early scan stop does not build document edits and cancellation propagates`() {
        document("a\n".repeat(10000)) { doc, source, bom ->
            val count = BatchReplace.scan(source, Charsets.UTF_8, bom, ReplaceRequest("a", "b")) { _, _, _, _, _ -> false }
            assertEquals(1L, count); assertFalse(doc.dirty); assertFalse(doc.canUndo)
            assertThrows(java.io.InterruptedIOException::class.java) {
                TextSearch.find(source, Charsets.UTF_8, bom, ReplaceRequest("missing", ""), 0, active = { false })
            }
        }
    }
}
