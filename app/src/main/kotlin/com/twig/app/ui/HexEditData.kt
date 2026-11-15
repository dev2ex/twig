package com.twig.app.ui

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal object HexEditData {
    const val MAX_BYTES = 64 * 1024
    fun hex(bytes: ByteArray): String = buildString(bytes.size * 3) {
        val digits = "0123456789ABCDEF"
        for ((index, byte) in bytes.withIndex()) {
            if (index > 0) append(' ')
            val value = byte.toInt() and 255
            append(digits[value ushr 4]); append(digits[value and 15])
        }
    }
    /** Original offsets after removing the same prefixes and separators accepted by the parser. */
    fun hexDigitOffsets(text: String): List<Int> = buildList {
        var index = 0
        while (index < text.length) {
            if (text[index] == '0' && index + 1 < text.length && text[index + 1] in "xX") index += 2
            else {
                if (!text[index].isWhitespace() && text[index] != ',') add(index)
                index++
            }
        }
    }
    fun decode(bytes: ByteArray, charset: Charset): String = String(bytes, charset)
    fun encode(text: String, charset: Charset): ByteArray = text.toByteArray(charset).also {
        require(it.size <= MAX_BYTES)
    }
    data class TextToken(val byte: Int, val endByte: Int, val raw: String) {
        val text get() = visible(raw)
    }
    fun visible(text: String): String = buildString {
        for (char in text) append(when (char) {
            '\n' -> '↵'; '\r' -> '␍'; '\t' -> '⇥'
            else -> if (char.isISOControl()) '·' else char
        })
    }
    /** Decode continuously across row boundaries; never split a multibyte token into separate decoders. */
    fun textTokens(bytes: ByteArray, charset: Charset, checkActive: () -> Unit = {}): List<TextToken> {
        val tokens = ArrayList<TextToken>()
        val input = ByteBuffer.wrap(bytes).apply { limit(0) }
        val output = CharBuffer.allocate(8)
        val decoder = charset.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
        var tokenStart = 0
        for (limit in 1..bytes.size) {
            if (limit % 256 == 0) checkActive()
            input.limit(limit)
            output.clear()
            decoder.decode(input, output, limit == bytes.size)
            output.flip()
            if (output.hasRemaining()) {
                tokens.add(TextToken(tokenStart, input.position(), output.toString()))
                tokenStart = input.position()
            }
        }
        return tokens
    }
    fun textRows(bytes: ByteArray, charset: Charset, bpr: Int, checkActive: () -> Unit = {}): List<String> {
        if (bytes.isEmpty()) return emptyList()
        val rows = List((bytes.size + bpr - 1) / bpr) { StringBuilder() }
        for (token in textTokens(bytes, charset, checkActive)) rows[(token.byte / bpr).coerceAtMost(rows.lastIndex)].append(token.text)
        return rows.map { it.toString() }
    }
}
