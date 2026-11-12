package com.twig.app.ui.largeeditor

import com.twig.app.TextCodec
import com.twig.app.ui.CodeHighlighter
import com.twig.core.edit.ByteReader
import com.twig.core.edit.TextWindow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WindowHighlighterTest {
    private fun colors(text: String, tokens: List<CodeHighlighter.Token>): IntArray = IntArray(text.length) { -1 }.also { result ->
        for (t in tokens) for (i in t.start until t.end) result[i] = t.kind
    }
    @Test fun `every chunk boundary preserves block string escape XML SQL and fence states`() {
        val cases = mapOf(
            "kt" to "val abc = \"中文\\\"😀\" /* block\n x */ val y = \"\"\"raw\ntext\"\"\"\nreturn abc",
            "js" to "const a = `template\ntext`; // comment\ntrue && false",
            "sql" to "SELECT 'it''s\nquoted' FROM x -- note\nWHERE n = 123.4",
            "xml" to "<root attr=\"中文\"><!-- long\ncomment --><x/></root>",
            "md" to "# Title\n```kt\nval code = true\n```\nplain text"
        )
        for ((extension, text) in cases) {
            val lang = CodeHighlighter.langFor("file.$extension")!!
            val expected = colors(text, WindowLexer.scan(text, lang).tokens)
            for (split in 1 until text.length) {
                val first = WindowLexer.scan(text, lang, limit = split)
                val second = WindowLexer.scan(text.substring(split), lang, first.state)
                val actual = colors(text.take(split), first.tokens) + colors(text.drop(split), second.tokens)
                assertArrayEquals("$extension split $split", expected, actual)
            }
        }
    }
    @Test fun `distant highlight yields bounded turns and retains multiline comment state`() {
        val text = "/* start\n" + "comment 中文😀\n".repeat(50000) + "*/\nval done = true\n"
        val bytes = text.toByteArray()
        var reads = 0L
        val source = object : ByteReader {
            override val size = bytes.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                val n = minOf(length, bytes.size - position.toInt()); reads += n
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
            }
        }
        val start = bytes.size - 200L
        val page = TextWindow.load(source, start, Charsets.UTF_8, 0, TextCodec::strict)
        val engine = WindowHighlighter(Charsets.UTF_8, 0)
        var result = engine.step(source, 0, page.start, page.text, "file.kt")
        assertNull(result); assertTrue(reads < 400000)
        var turns = 1
        while (result == null && turns++ < 10) result = engine.step(source, 0, page.start, page.text, "file.kt")
        assertNotNull(result)
        assertEquals(2, result!!.first().kind)
        assertTrue(result!!.any { it.kind == 0 })
        val before = reads
        engine.step(source, 0, page.start, page.text, "file.kt")
        assertEquals(before, reads)
        // Removing the opening marker invalidates all later states.
        bytes[0] = ' '.code.toByte(); bytes[1] = ' '.code.toByte()
        engine.invalidate(0, 1)
        result = null; turns = 0
        while (result == null && turns++ < 10) result = engine.step(source, 1, page.start, page.text, "file.kt")
        assertTrue(result!!.firstOrNull()?.kind != 2)
    }
}
