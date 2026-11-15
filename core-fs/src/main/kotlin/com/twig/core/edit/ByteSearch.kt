package com.twig.core.edit

/** Streaming KMP over edited bytes, including matches crossing source and cache boundaries. */
object ByteSearch {
    fun find(source: ByteReader, pattern: ByteArray, fold: Boolean, limit: Int,
        active: () -> Boolean = { true }): List<Long> {
        require(limit >= 0)
        if (pattern.isEmpty() || limit == 0) return emptyList()
        val hits = ArrayList<Long>()
        scan(source, pattern, fold = fold, active = active) {
            hits.add(it)
            hits.size < limit
        }
        return hits
    }

    /** Callback-based scanning never retains a hit list. False stops after the current hit.
     * Rejected candidates retain overlapping prefixes, even when accepted hits may not overlap.
     */
    fun scan(source: ByteReader, pattern: ByteArray, fold: Boolean = false,
        start: Long = 0, end: Long = source.size, overlap: Boolean = true,
        active: () -> Boolean = { true }, progress: (Long, Long) -> Unit = { _, _ -> },
        accept: (Long) -> Boolean = { true }, hit: (Long) -> Boolean): Long {
        require(pattern.isNotEmpty() && pattern.size <= 256 * 1024)
        require(start >= 0 && end in start..source.size)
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
        var count = 0L
        val buffer = ByteArray(64 * 1024)
        var at = start
        while (at < end) {
            ensureActive(active)
            val bytes = minOf(buffer.size.toLong(), end - at).toInt()
            source.readFully(at, buffer, 0, bytes)
            for (i in 0 until bytes) {
                if (i % 4096 == 0) ensureActive(active)
                val byte = normalized(buffer[i])
                while (matched > 0 && byte != needle[matched]) matched = prefix[matched - 1]
                if (byte == needle[matched]) matched++
                if (matched == needle.size) {
                    val from = at + i - needle.size + 1
                    if (accept(from)) {
                        count++
                        if (!hit(from)) { progress(at + i + 1, count); return count }
                        matched = if (overlap) prefix[matched - 1] else 0
                    } else matched = prefix[matched - 1]
                }
            }
            at += bytes
            progress(at, count)
        }
        ensureActive(active)
        return count
    }
}
