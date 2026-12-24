package com.twig.app.ui.pane

import com.twig.core.FsRegistry
import com.twig.core.ListingState
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem

/** One live analysis, retaining directory totals without retaining descendant file entries. */
internal class LiveUsageSummaries(root: XFile) {
    private class Summary(val parent: Summary?) {
        var bytes = 0L
        var skipped = 0
        var listed = false
    }

    private val rootSummary = Summary(null)
    private val source = FsRegistry.of(root)
    private val summaries = linkedMapOf(root.path to rootSummary)
    private var pathBudget = 8_000_000
    private var lastParent: XFile? = null
    private var lastSummary: Summary? = null

    private fun owner(file: XFile): Summary {
        var path = file.path
        while (true) {
            summaries[path]?.let { return it }
            if (path == "/") return rootSummary
            path = path.substringBeforeLast('/').ifEmpty { "/" }
        }
    }

    fun visit(parent: XFile, file: XFile, directory: Boolean, bytes: Long) {
        if (parent !== lastParent) {
            lastParent = parent
            lastSummary = owner(parent)
        }
        if (directory) {
            if (summaries.size < 100_000 && file.path.length <= pathBudget &&
                parent.path in summaries && file.path !in summaries
            ) {
                summaries[file.path] = Summary(lastSummary)
                pathBudget -= file.path.length
            }
        } else {
            lastSummary!!.bytes += bytes
        }
    }

    fun listed(directory: XFile, state: ListingState) {
        when (state) {
            ListingState.COMPLETE -> summaries[directory.path]?.listed = true
            ListingState.UNREADABLE -> owner(directory).skipped++
            ListingState.PARTIAL -> Unit
        }
    }

    fun finish(checkpoint: () -> Unit) {
        lastParent = null
        lastSummary = null
        for (summary in summaries.values.toList().asReversed()) {
            checkpoint()
            summary.parent?.let {
                it.bytes += summary.bytes
                it.skipped += summary.skipped
            }
        }
    }

    fun page(node: TreemapEntry, otherEntries: (Int) -> String, checkpoint: () -> Unit): TreemapEntry? {
        val summary = summaries[node.file.path]?.takeIf { it.listed } ?: return null
        if (FsRegistry.of(node.file) !== source) return null
        val files = if (source is LocalFileSystem) {
            val listing = source.scanListings(listOf(node.file), { checkpoint(); false }, ::localSizeEntry).getValue(node.file.path)
            if (listing.state != ListingState.COMPLETE) return null
            listing.entries
        } else source.list(node.file)
        val root = TreemapEntry(node.file, true, 0, ArrayList(), node.parent, skippedDirectories = summary.skipped)
        var directories = 0
        var leaves = 0
        var omittedBytes = 0L
        for (file in files) {
            checkpoint()
            val directory = file.isDir && !file.isSymbolicLink
            val child = if (directory) summaries[file.path] ?: return null else null
            val size = child?.bytes ?: UsageSizes.file(file)
            root.size += size
            if ((if (directory) ++directories else ++leaves) <= 2000) {
                root.children!!.add(TreemapEntry(file, directory, size, if (directory) ArrayList() else null, root,
                    skippedDirectories = child?.skipped ?: 0))
            } else omittedBytes += size
        }
        val omitted = directories + leaves - root.children!!.size
        if (omitted > 0) root.children.add(TreemapEntry(
            XFile("twig-index-summary", root.file.path, false, canWrite = false, displayName = otherEntries(omitted)),
            false, omittedBytes, null, root, aggregated = omitted))
        root.children.sortByDescending { it.size }
        return root
    }
}
