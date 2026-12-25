package com.twig.app.ui.hex

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset

class HexEditDataTest {
    @Test fun `preview tokens preserve complete multibyte characters`() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charset.forName("GB18030"), Charset.forName("ISO-2022-JP"))) {
            val value = if (charset.name() == "ISO-2022-JP") "abc日本語xyz" else "abc中文😀xyz"
            val bytes = HexEditData.encode(value, charset)
            assertEquals(value, HexEditData.textTokens(bytes, charset).joinToString("") { it.raw })
            assertEquals(value, HexEditData.decode(bytes, charset))
        }
    }
    @Test fun `malformed UTF-8 prefix and following character have separate byte ranges`() {
        val charset = Charsets.UTF_8
        val bytes = byteArrayOf(0xE4.toByte(), 0xB8.toByte(), 65) + "中".toByteArray(charset)
        assertEquals(listOf(
            HexEditData.TextToken(0, 2, "\uFFFD", malformed = true),
            HexEditData.TextToken(2, 3, "A"),
            HexEditData.TextToken(3, 6, "中"),
        ), HexEditData.textTokens(bytes, charset))
    }

    @Test fun `conversion uses encoding replacement characters for invalid data`() {
        assertEquals("�", HexEditData.decode(byteArrayOf(-1), Charsets.UTF_8))
        assertArrayEquals("??".toByteArray(), HexEditData.encode("中文", Charsets.US_ASCII))
        val bytes = byteArrayOf(0, 32, 127, -1)
        assertArrayEquals(bytes, HexEditorSession.parseBytes(HexEditData.hex(bytes)))
        assertEquals("· ·�", HexEditData.textTokens(bytes, Charsets.UTF_8).joinToString("") { it.text })
    }
}
