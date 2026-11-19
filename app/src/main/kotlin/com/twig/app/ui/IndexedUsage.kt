package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.app.index.AuthorizedIndexRead
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexScanState
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import java.io.Closeable
import java.util.concurrent.CancellationException

/** Reads only persisted summaries and the current directory's direct entries. */
internal class IndexedUsage(private val ctx: Context, private val read: AuthorizedIndexRead, val metadataOnly: Boolean = false) : Closeable {
    private var loaded: TreemapEntry? = null
    lateinit var root: TreemapEntry
        private set

    fun build(target: XFile, checkpoint: () -> Unit = {}): TreemapEntry {
        checkpoint()
        val summary = read.directory()
        root = TreemapEntry(target, true, UsageSizes.indexed(summary.entry, summary.totals), ArrayList(), null,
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
        if (probe && !metadataOnly) read.probe(node.file)
        val key = checkNotNull(node.index).candidate.directoryKey
        val summary = read.directory(key)
        check(metadataOnly || summary.scanState != IndexScanState.FAILED) { "Skipped directory requires a fresh scan" }
        val details = ArrayList<TreemapEntry>()
        var directories = 0; var directoryBytes = 0L
        read.directories(key, checkpoint) { child ->
            val totals = child.totals
            val size = UsageSizes.indexed(child.entry, totals)
            directories++; directoryBytes += size
            details += TreemapEntry(read.file(child.entry), true, size, ArrayList(), node,
                incomplete = child.scanState in setOf(IndexScanState.UNVISITED, IndexScanState.INTERRUPTED),
                skippedDirectories = totals.skippedDirectories.toInt(),
                index = read.selection.copy(candidate = read.selection.candidate.copy(directoryKey = child.entry.key,
                    rootPath = child.entry.path, scanState = child.scanState, coveredMs = child.coveredMs)))
        }
        var leaves = 0; var known = 0L
        read.children(key, 2000, checkpoint) { entry ->
            val size = UsageSizes.indexed(entry)
            details += TreemapEntry(read.file(entry), false, size, null, node)
            leaves++; known += size
        }
        val omitted = summary.directLeaves - leaves + summary.directDirectories - directories
        if (omitted > 0) details += TreemapEntry(
            XFile("twig-index-summary", key, false, displayName = ctx.getString(R.string.index_other_entries, omitted), canWrite = false),
            false, (UsageSizes.indexed(summary.entry, summary.totals) - directoryBytes - known).coerceAtLeast(0), null, node,
            aggregated = omitted)
        return details.sortedByDescending { it.size }
    }
    fun show(node: TreemapEntry, details: List<TreemapEntry>) {
        loaded?.children?.clear()
        node.children!!.clear(); node.children.addAll(details); loaded = node
    }
    override fun close() = read.close()
}

internal data class UsageResult(val root: TreemapEntry, val indexed: IndexedUsage? = null,
    val layered: Boolean = false, val analysis: UsageAnalysis,
) {
    val library get() = analysis.library
}

/** One visible layer and at most one reader, including mixed live/indexed navigation. */
internal class UsageNavigation(private val ctx: Context, private val forceLive: Boolean, initial: UsageResult) : Closeable {
    val analysis = initial.analysis
    private var reader = initial.indexed
    private var loaded = initial.root
    private var closed = false

    @Synchronized fun prepare(node: TreemapEntry, checkpoint: () -> Unit): UsageResult {
        check(!closed)
        reader?.takeIf { it.covers(node) }?.let { indexed ->
            val details = indexed.prepare(node, checkpoint = checkpoint)
            return UsageResult(TreemapEntry(node.file, true, node.size, details.toMutableList(), node.parent,
                incomplete = node.incomplete, index = node.index, skippedDirectories = node.skippedDirectories),analysis=analysis)
        }
        // A newly observed branch may write to this source. Release the old read first.
        reader?.close(); reader = null
        return readUsage(ctx, node.file, TreemapScanner(ctx.cacheDir), forceLive,
            library = analysis.library, checkpoint = checkpoint).copy(analysis=analysis)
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
    library: com.twig.app.index.FileIndexSource? = null,
    checkpoint: () -> Unit = {},
): UsageResult {
    checkpoint()
    if (Secrets.locked(ctx)) throw IndexAccessException()
    if (library != null) return readStoredUsage(ctx,library,target,checkpoint)
    if (target.isDir && !forceLive && com.twig.app.index.ScanExclusionSettings.usageUseIndex(ctx)) {
        var session: IndexedUsage? = null
        try {
            val read = FileIndexes.runtime(ctx).openRead(target, selected)
            if (read != null) {
                session = IndexedUsage(LanguagePref.appContext(ctx), read)
                val root = session.build(target, checkpoint)
                checkpoint()
                return UsageResult(root, session, analysis=UsageAnalysis(target,root.size))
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
    return UsageResult(root, layered = layered, analysis=UsageAnalysis(target,root.size))
}

/** Offline management analysis never falls back to a live scan, including partial libraries. */
private fun readStoredUsage(ctx: Context, library: com.twig.app.index.FileIndexSource, target: XFile,
    checkpoint: () -> Unit,
): UsageResult {
    val runtime = FileIndexes.runtime(ctx)
    val read = runtime.openStoredRead(library,target)
    if (read != null) {
        val session = IndexedUsage(LanguagePref.appContext(ctx),read,metadataOnly=true)
        try {
            val root = session.build(target.copy(canWrite=false),checkpoint)
            return UsageResult(root,session,analysis=UsageAnalysis(target,root.size,library))
        } catch (e: Exception) { session.close(); throw e }
    }
    // A fragmented library has explicit records without a recorded '/' directory.
    if (target.path != "/") throw IndexAccessException()
    val roots = ArrayList<com.twig.app.index.IndexBrowserEntry>()
    val accepted = HashSet<String>()
    runtime.browseLibrary(library,target,true,checkpoint).sortedBy { it.entry.path }.forEach { row ->
        checkpoint()
        var parent = com.twig.app.index.parentPath(row.entry.path)
        var covered = false
        while (true) {
            if (parent in accepted) { covered=true; break }
            if (parent=="/") break
            parent=com.twig.app.index.parentPath(parent)
        }
        if (!covered) { roots += row; accepted += row.entry.path }
    }
    val root = TreemapEntry(target.copy(canWrite=false),true,roots.sumOf { UsageSizes.indexed(it) },ArrayList(),null,incomplete=true)
    val visible = roots.sortedByDescending { UsageSizes.indexed(it) }.take(2000)
    visible.forEach { row ->
        val file=XFile(target.scheme,row.entry.path,true,canWrite=false,displayName=row.entry.name)
        root.children!!.add(TreemapEntry(file,true,UsageSizes.indexed(row),ArrayList(),root,
            incomplete=row.totals?.exact != true))
    }
    if (roots.size>visible.size) root.children!!.add(TreemapEntry(
        XFile("twig-index-summary","/",false,canWrite=false,
            displayName=LanguagePref.appContext(ctx).getString(R.string.index_other_entries,roots.size-visible.size)),
        false,(root.size-visible.sumOf { UsageSizes.indexed(it) }).coerceAtLeast(0),null,root,
        aggregated=roots.size-visible.size))
    return UsageResult(root,analysis=UsageAnalysis(target,root.size,library))
}
