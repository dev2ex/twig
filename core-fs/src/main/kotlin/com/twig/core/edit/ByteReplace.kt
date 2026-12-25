package com.twig.core.edit

/** Exact binary replacement over an immutable snapshot; publication belongs to the caller. */
object ByteReplace {
    fun prepare(source: ByteSnapshot, builder: BatchBuilder, pattern: ByteArray, replacement: ByteArray,
        start: Long = 0, end: Long = source.size, active: () -> Boolean = { true },
        progress: (Long, Long) -> Unit = { _, _ -> }, fold: Boolean = false): ReplaceResult {
        require(pattern.isNotEmpty() && pattern.size <= 256 * 1024 && replacement.size <= 256 * 1024)
        require(start >= 0 && end in start..source.size)
        ensureActive(active)
        if (!fold && pattern.contentEquals(replacement)) return ReplaceResult(source, 0, emptyList(), 0)
        builder.checkpoint(active)
        var previous = 0L
        var visited = 0L
        val count = ByteSearch.scan(source, pattern, fold = fold, start = start, end = end, overlap = false,
            active = active, progress = progress) { from ->
            builder.changed(pattern.size.toLong()); builder.changed(replacement.size.toLong())
            builder.original(previous, from - previous); builder.bytes(replacement)
            previous = from + pattern.size
            if (++visited % 1024 == 0L) builder.checkpoint(active)
            true
        }
        ensureActive(active)
        if (count == 0L) return ReplaceResult(source, 0, emptyList(), 0)
        builder.checkpoint(active)
        return ReplaceResult(builder.finish(previous), count, emptyList(), builder.materializedBytes)
    }
}
