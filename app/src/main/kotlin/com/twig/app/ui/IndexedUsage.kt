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
            incomplete = summary.scanState != IndexScanState.COMPLETE,
            index = read.selection, skippedDirectories = summary.totals.skippedDirectories.toInt())
        show(root, prepare(root, probe = false, checkpoint = checkpoint))
        return root
    }

    internal fun covers(node: TreemapEntry): Boolean = node.index?.let {
        it.source == read.selection.source && it.candidate.revision == read.selection.candidate.revision &&
            com.twig.app.index.indexContains(read.selection.candidate.directoryKey, it.candidate.directoryKey)
    } == true

    /** Worker-only preparation never mutates a visible list or walks descendants. */
    fun prepare(node: TreemapEntry, probe: Boolean = true, checkpoint: () -> Unit = {}): List<TreemapEntry> {
        checkpoint(); read.validate()
        if (probe) read.probe(node.file)
        val key = checkNotNull(node.index).candidate.directoryKey
        val summary = read.directory(key)
        check(summary.scanState != IndexScanState.FAILED) { "Skipped directory requires a fresh scan" }
        val details = ArrayList<TreemapEntry>()
        var directories = 0; var directoryBytes = 0L
        read.directories(key, checkpoint) { child ->
            val totals = child.totals
            directories++; directoryBytes += totals.knownBytes
            details += TreemapEntry(read.file(child.entry), true, totals.knownBytes, ArrayList(), node,
                incomplete = child.scanState in setOf(IndexScanState.UNVISITED, IndexScanState.INTERRUPTED),
                skippedDirectories = totals.skippedDirectories.toInt(),
                index = read.selection.copy(candidate = read.selection.candidate.copy(directoryKey = child.entry.key,
                    rootPath = child.entry.path, scanState = child.scanState, coveredMs = child.coveredMs)))
        }
        var leaves = 0; var known = 0L
        read.children(key, 2000, checkpoint) { entry ->
            val size = if (entry.kind == IndexKind.FILE) entry.sizeBytes ?: 0L else 0L
            details += TreemapEntry(read.file(entry), false, size, null, node)
            leaves++; known += size
        }
        val omitted = summary.directLeaves - leaves + summary.directDirectories - directories
        if (omitted > 0) details += TreemapEntry(
            XFile("twig-index-summary", key, false, displayName = ctx.getString(R.string.index_other_entries, omitted), canWrite = false),
            false, (summary.totals.knownBytes - directoryBytes - known).coerceAtLeast(0), null, node,
            aggregated = omitted)
        return details.sortedByDescending { it.size }
    }
    fun show(node: TreemapEntry, details: List<TreemapEntry>) {
        loaded?.children?.clear()
        node.children!!.clear(); node.children.addAll(details); loaded = node
    }
    override fun close() = read.close()
}

internal data class UsageResult(val root: TreemapEntry, val indexed: IndexedUsage? = null, val layered: Boolean = false)

/** One visible layer and at most one reader, including mixed live/indexed navigation. */
internal class UsageNavigation(private val ctx: Context, private val forceLive: Boolean, initial: UsageResult) : Closeable {
    private var reader = initial.indexed
    private var loaded = initial.root
    private var closed = false

    @Synchronized fun prepare(node: TreemapEntry, checkpoint: () -> Unit): UsageResult {
        check(!closed)
        reader?.takeIf { it.covers(node) }?.let { indexed ->
            val details = indexed.prepare(node, checkpoint = checkpoint)
            return UsageResult(TreemapEntry(node.file, true, node.size, details.toMutableList(), node.parent,
                incomplete = node.incomplete, index = node.index, skippedDirectories = node.skippedDirectories))
        }
        // A newly observed branch may write to this source. Release the old read first.
        reader?.close(); reader = null
        return readUsage(ctx, node.file, TreemapScanner(ctx.cacheDir), forceLive, checkpoint = checkpoint)
    }
    @Synchronized fun show(node: TreemapEntry, page: UsageResult) {
        check(!closed)
        loaded.children?.clear()
        node.children!!.clear()
        node.children.addAll(page.root.children.orEmpty())
        node.children.forEach { it.parent = node }
        page.root.children?.clear()
        node.size = page.root.size; node.incomplete = page.root.incomplete
        node.index = page.root.index; node.skippedDirectories = page.root.skippedDirectories
        if (page.indexed != null) reader = page.indexed
        loaded = node
    }
    @Synchronized override fun close() {
        closed = true; reader?.close(); reader = null
    }
}

internal fun readUsage(ctx: Context, target: XFile, scanner: TreemapScanner, forceLive: Boolean = false,
    selected: com.twig.app.index.IndexSelection? = null,
    checkpoint: () -> Unit = {},
): UsageResult {
    checkpoint()
    if (Secrets.locked(ctx)) throw IndexAccessException()
    if (target.isDir && !forceLive && com.twig.app.index.ScanExclusionSettings.usageUseIndex(ctx)) {
        var session: IndexedUsage? = null
        try {
            val read = FileIndexes.runtime(ctx).openRead(target, selected)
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
    scanner.checkpoint = checkpoint
    scanner.defaultObservations(FileIndexes.observations(ctx,"usage", useIndex = !forceLive && com.twig.app.index.ScanExclusionSettings.usageUseIndex(ctx)))
    val layered = target.isDir && FileIndexes.supports(target)
    val root = scanner.scanRoot(target, visibleLayer = layered)
    root.children?.filter { it.aggregated > 0 }?.forEach {
        it.file = it.file.copy(displayName = LanguagePref.appContext(ctx).getString(R.string.index_other_entries, it.aggregated))
    }
    checkpoint()
    if (Secrets.locked(ctx)) throw IndexAccessException()
    return UsageResult(root, layered = layered)
}
