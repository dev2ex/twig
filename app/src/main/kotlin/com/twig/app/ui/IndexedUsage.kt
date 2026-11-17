package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.app.index.AuthorizedIndexRead
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexKind
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import java.io.Closeable
import java.util.concurrent.CancellationException

/** Reads only persisted summaries and the current directory's direct entries. */
internal class IndexedUsage(private val ctx: Context, private val read: AuthorizedIndexRead) : Closeable {
    private var loaded: TreemapEntry? = null
    lateinit var root: TreemapEntry
        private set

    fun build(target: XFile, checkpoint: () -> Unit = {}): TreemapEntry {
        checkpoint()
        val summary = read.directory()
        root = TreemapEntry(target, true, summary.totals.knownBytes, ArrayList(), null,
            unknownSizes = summary.totals.unknownSizeFiles.toInt(),
            incomplete = summary.scanState != IndexScanState.COMPLETE || summary.totals.unsupportedEntries > 0,
            index = read.selection, skippedDirectories = summary.totals.skippedDirectories.toInt())
        show(root, prepare(root, probe = false, checkpoint = checkpoint))
        return root
    }

    /** Worker-only preparation never mutates a visible list or walks descendants. */
    fun prepare(node: TreemapEntry, probe: Boolean = true, checkpoint: () -> Unit = {}): List<TreemapEntry> {
        checkpoint(); read.validate()
        if (probe) read.probe(node.file)
        val key = checkNotNull(node.index).candidate.directoryKey
        val summary = read.directory(key)
        check(summary.scanState != IndexScanState.FAILED) { "Skipped directory requires a fresh scan" }
        val details = ArrayList<TreemapEntry>()
        var directories = 0; var directoryBytes = 0L; var directoryUnknown = 0
        read.directories(key, checkpoint) { child ->
            val totals = child.totals
            directories++; directoryBytes += totals.knownBytes; directoryUnknown += totals.unknownSizeFiles.toInt()
            details += TreemapEntry(read.file(child.entry), true, totals.knownBytes, ArrayList(), node,
                unknownSizes = totals.unknownSizeFiles.toInt(),
                incomplete = child.scanState in setOf(IndexScanState.UNVISITED, IndexScanState.INTERRUPTED) || totals.unsupportedEntries > 0,
                skippedDirectories = totals.skippedDirectories.toInt(),
                index = read.selection.copy(candidate = read.selection.candidate.copy(directoryKey = child.entry.key,
                    rootPath = child.entry.path, scanState = child.scanState, coveredMs = child.coveredMs)))
        }
        var leaves = 0; var known = 0L; var unknown = 0
        read.children(key, 2000, checkpoint) { entry ->
            val size = if (entry.kind == IndexKind.FILE) entry.sizeBytes ?: 0L else 0L
            val missing = if (entry.kind == IndexKind.FILE && entry.sizeBytes == null) 1 else 0
            details += TreemapEntry(read.file(entry), false, size, null, node, unknownSizes = missing,
                incomplete = entry.kind == IndexKind.SPECIAL || entry.kind == IndexKind.UNSUPPORTED)
            leaves++; known += size; unknown += missing
        }
        val omitted = summary.directLeaves - leaves + summary.directDirectories - directories
        if (omitted > 0) details += TreemapEntry(
            XFile("twig-index-summary", key, false, displayName = ctx.getString(R.string.index_other_entries, omitted), canWrite = false),
            false, (summary.totals.knownBytes - directoryBytes - known).coerceAtLeast(0), null, node,
            unknownSizes = (summary.totals.unknownSizeFiles.toInt() - directoryUnknown - unknown).coerceAtLeast(0), aggregated = omitted)
        return details.sortedByDescending { it.size }
    }
    fun show(node: TreemapEntry, details: List<TreemapEntry>) {
        loaded?.children?.removeAll { !it.isDir }
        node.children!!.clear(); node.children.addAll(details); loaded = node
    }
    override fun close() = read.close()
}

internal data class UsageResult(val root: TreemapEntry, val indexed: IndexedUsage? = null)

internal fun readUsage(ctx: Context, target: XFile, scanner: TreemapScanner, forceLive: Boolean = false,
    selected: com.twig.app.index.IndexSelection? = null, checkpoint: () -> Unit = {},
): UsageResult {
    checkpoint()
    if (Secrets.locked(ctx)) throw IndexAccessException()
    if (target.isDir && !forceLive) {
        var session: IndexedUsage? = null
        try {
            val read = FileIndexes.runtime(ctx).openRead(target, selected, exactSizes = true)
            if (read != null) {
                session = IndexedUsage(LanguagePref.appContext(ctx), read)
                val root = session.build(target, checkpoint)
                checkpoint()
                return UsageResult(root, session)
            }
        } catch (e: CancellationException) { session?.close(); throw e
        } catch (e: SecurityException) { session?.close(); throw e
        } catch (_: Exception) { session?.close() /* Optional index failure: scan live. */ }
    }
    val root = scanner.scanRoot(target)
    checkpoint()
    if (Secrets.locked(ctx)) throw IndexAccessException()
    return UsageResult(root)
}
