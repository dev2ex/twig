package com.twig.core.edit

/** Streaming KMP over edited bytes, including matches crossing source and cache boundaries. */
object ByteSearch {
    fun find(source: ByteReader, pattern: ByteArray, fold: Boolean, limit: Int,
        active: () -> Boolean = { true }): List<Long> {
        require(limit >= 0 && pattern.size <= 256 * 1024)
        if (pattern.isEmpty() || limit == 0) return emptyList()
        fun normalized(byte: Byte): Byte = if (fold && byte in 65..90) (byte + 32).toByte() else byte
        val needle = ByteArray(pattern.size) { normalized(pattern[it]) }
        val prefix = IntArray(needle.size)
        var matched = 0
        for (i in 1 until needle.size) {
            while (matched > 0 && needle[i] != needle[matched]) matched = prefix[matched - 1]
            if (needle[i] == needle[matched]) matched++
            prefix[i] = matched
        }
        matched = 0
        val hits = ArrayList<Long>()
        val buffer = ByteArray(64 * 1024)
        var at = 0L
        while (at < source.size) {
            if (!active()) throw java.io.InterruptedIOException("Hex search cancelled")
            val count = minOf(buffer.size.toLong(), source.size - at).toInt()
            source.readFully(at, buffer, 0, count)
            for (i in 0 until count) {
                if (i % 4096 == 0 && !active()) throw java.io.InterruptedIOException("Hex search cancelled")
                val byte = normalized(buffer[i])
                while (matched > 0 && byte != needle[matched]) matched = prefix[matched - 1]
                if (byte == needle[matched]) matched++
                if (matched == needle.size) {
                    hits.add(at + i - needle.size + 1)
                    if (hits.size == limit) return hits
                    matched = prefix[matched - 1]
                }
            }
            at += count
        }
        return hits
    }
}
