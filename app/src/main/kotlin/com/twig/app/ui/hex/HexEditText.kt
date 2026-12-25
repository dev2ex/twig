package com.twig.app.ui.hex

import android.text.SpannableStringBuilder
import android.text.Spanned
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset

/** Keeps undecodable bytes attached to their replacement characters while the buffer is edited. */
internal object HexEditText {
    class RawBytes(val bytes: ByteArray)

    fun decode(bytes: ByteArray, charset: Charset): CharSequence {
        if (charset == Charsets.UTF_8) {
            val text = SpannableStringBuilder()
            for (token in HexEditData.textTokens(bytes, charset)) {
                val start = text.length
                text.append(token.raw)
                if (token.malformed) {
                    text.setSpan(RawBytes(bytes.copyOfRange(token.byte, token.endByte)),
                        start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            return text
        }
        val decoder = charset.newDecoder()
        val input = ByteBuffer.wrap(bytes)
        val output = CharBuffer.allocate(256)
        val text = SpannableStringBuilder()
        while (true) {
            val result = decoder.decode(input, output, true)
            output.flip()
            text.append(output)
            output.clear()
            if (result.isUnderflow) break
            if (result.isError) {
                val start = input.position()
                val end = (start + result.length()).coerceAtMost(input.limit())
                if (end == start) break
                val marker = text.length
                text.append(decoder.replacement())
                text.setSpan(RawBytes(bytes.copyOfRange(start, end)), marker, text.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                input.position(end)
            }
        }
        while (true) {
            val result = decoder.flush(output)
            output.flip()
            text.append(output)
            output.clear()
            if (result.isUnderflow) return text
        }
    }

    fun encode(text: Spanned, charset: Charset): ByteArray {
        val spans = text.getSpans(0, text.length, RawBytes::class.java)
        if (spans.isEmpty()) return HexEditData.encode(text.toString(), charset)
        val output = ByteArrayOutputStream()
        var start = 0
        for (span in spans.sortedBy { text.getSpanStart(it) }) {
            val end = text.getSpanStart(span)
            if (end > start) output.write(HexEditData.encode(text.substring(start, end), charset))
            output.write(span.bytes)
            require(output.size() <= HexEditData.MAX_BYTES)
            start = text.getSpanEnd(span)
        }
        if (start < text.length) output.write(HexEditData.encode(text.substring(start), charset))
        require(output.size() <= HexEditData.MAX_BYTES)
        return output.toByteArray()
    }
}
