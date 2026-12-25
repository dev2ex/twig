package com.twig.app.ui.pane

import com.twig.app.index.FileIndexSource
import com.twig.app.index.IndexBrowserEntry
import com.twig.app.index.IndexEntry
import com.twig.app.index.IndexKind
import com.twig.app.index.IndexTotals
import com.twig.core.XFile

/** Byte policy shared by indexed layers and live treemaps. */
internal object UsageSizes {
    // Directory summaries already account for alias ownership in the reader. Preserve
    // that allocation rather than using a directory entry's own metadata size.
    fun indexed(entry: IndexEntry, totals: IndexTotals? = null): Long =
        (totals?.knownBytes ?: if (entry.kind == IndexKind.FILE) entry.sizeBytes ?: 0L else 0L).coerceAtLeast(0)

    fun indexed(row: IndexBrowserEntry): Long = indexed(row.entry, row.totals)

    fun file(file: XFile): Long = if (file.isScanRegularFile()) file.size.coerceAtLeast(0) else 0L
}

/** Immutable analysis identity; navigation pages and list overlays keep this original scope. */
internal data class UsageAnalysis(val root: XFile, val totalBytes: Long, val library: FileIndexSource? = null) {
    fun isRoot(file: XFile): Boolean = file.scheme == root.scheme && file.path == root.path

    fun fraction(file: XFile, bytes: Long): Float = if (isRoot(file) || totalBytes <= 0) 0f
        else (bytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f)
}
