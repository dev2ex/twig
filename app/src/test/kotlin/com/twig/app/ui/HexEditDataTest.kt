package com.twig.app.ui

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
    @Test fun `conversion uses encoding replacement characters for invalid data`() {
        assertEquals("�", HexEditData.decode(byteArrayOf(-1), Charsets.UTF_8))
        assertArrayEquals("??".toByteArray(), HexEditData.encode("中文", Charsets.US_ASCII))
        val bytes = byteArrayOf(0, 32, 127, -1)
        assertArrayEquals(bytes, HexEditorSession.parseBytes(HexEditData.hex(bytes)))
        assertEquals("· ·�", HexEditData.textTokens(bytes, Charsets.UTF_8).joinToString("") { it.text })
    }
}
