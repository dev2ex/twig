package com.twig.app.index

import com.twig.core.XFile

/** Explicit scan choice; completed child tasks retain their recorded subtree observations. */
data class IndexScanOptions(val skipScanned: Boolean = true) {
    companion object { val FULL = IndexScanOptions(false) }
}

internal typealias IndexScanRequest = suspend (List<XFile>) -> IndexScanOptions
/** A completed task can supply totals directly or stream recorded search/usage details. */
class CachedScanSubtree(val totals: IndexTotals, val coveredMs: Long,
    val forEach: (maxDepth: Int, stopped: () -> Boolean, visit: (XFile, XFile) -> Unit) -> Boolean,
)
