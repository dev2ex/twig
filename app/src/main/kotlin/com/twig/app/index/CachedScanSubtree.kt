package com.twig.app.index

import com.twig.core.XFile

/** Read-only reuse; explicit generation always performs a fresh traversal. */
class CachedScanSubtree(val totals: IndexTotals, val coveredMs: Long,
    val forEach: (maxDepth: Int, stopped: () -> Boolean, visit: (XFile, XFile) -> Unit) -> Boolean,
    private val release: () -> Unit = {},
) : java.io.Closeable {
    override fun close() = release()
}
