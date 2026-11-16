package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.app.index.AuthorizedIndexRead
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexCoverage
import com.twig.app.index.IndexKind
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import java.io.Closeable
import java.util.concurrent.CancellationException

/** Holds only directory summaries until a directory's leaf details are requested. */
internal class IndexedUsage(
    private val ctx: Context,
    private val read: AuthorizedIndexRead,
) : Closeable {
    private class Directory(val entry: TreemapEntry, val key: String) {
        var leaves = 0
        var directBytes = 0L
        var directUnknown = 0
        val children = ArrayList<TreemapEntry>()
    }
    private val directories = LinkedHashMap<String, Directory>()
    private val keys = HashMap<String, String>()
    private var loaded: Directory? = null
    lateinit var root: TreemapEntry
        private set

    fun build(target: XFile, checkpoint: () -> Unit = {}): TreemapEntry {
        root = TreemapEntry(target, true, 0, ArrayList(), null, index = read.selection)
        val rootKey = read.selection.candidate.directoryKey
        directories[rootKey] = Directory(root, rootKey)
        keys[target.path] = rootKey
        val limited = read.forEach(limit = 250_000, checkpoint = checkpoint) { entry, parentKey, coverage, covered ->
            val parent = checkNotNull(directories[parentKey]) { "Indexed parent unavailable" }
            if (entry.kind == IndexKind.DIRECTORY) {
                val node = TreemapEntry(read.file(entry), true, 0, ArrayList(), parent.entry,
                    incomplete = coverage != IndexCoverage.COMPLETE,
                    index = read.selection.copy(candidate = read.selection.candidate.copy(directoryKey = entry.key,
                        coverage = coverage, coveredMs = covered)))
                parent.entry.children!!.add(node)
                parent.children.add(node)
                directories[entry.key] = Directory(node, entry.key)
                keys[node.file.path] = entry.key
            } else {
                parent.leaves++
                if (entry.kind == IndexKind.FILE) {
                    parent.directBytes += entry.sizeBytes ?: 0L
                    if (entry.sizeBytes == null) parent.directUnknown++
                } else if (entry.kind == IndexKind.SPECIAL || entry.kind == IndexKind.UNSUPPORTED) parent.entry.incomplete = true
            }
        }
        check(!limited) { "Indexed usage exceeds the display traversal limit" }
        for (directory in directories.values.toList().asReversed()) {
            checkpoint()
            val node = directory.entry
            node.size += directory.directBytes
            node.unknownSizes += directory.directUnknown
            node.parent?.let { it.size += node.size; it.unknownSizes += node.unknownSizes; it.incomplete = it.incomplete || node.incomplete }
        }
        root.incomplete = root.incomplete || read.selection.candidate.coverage != IndexCoverage.COMPLETE
        show(root, prepare(root, probe = false, checkpoint = checkpoint))
        return root
    }

    /** Keep file detail memory bounded to the current directory, plus all directory summaries. */
    fun prepare(node: TreemapEntry, probe: Boolean = true, checkpoint: () -> Unit = {}): List<TreemapEntry> {
        checkpoint()
        read.validate()
        if (probe) read.probe(node.file)
        val next = directories[checkNotNull(keys[node.file.path])]!!
        val details = ArrayList<TreemapEntry>()
        var known = 0L
        var unknown = 0
        read.children(next.key, 2000, checkpoint) { entry ->
            val size = if (entry.kind == IndexKind.FILE) entry.sizeBytes ?: 0L else 0L
            val missing = if (entry.kind == IndexKind.FILE && entry.sizeBytes == null) 1 else 0
            details += TreemapEntry(read.file(entry), false, size, null, node, unknownSizes = missing,
                incomplete = entry.kind == IndexKind.SPECIAL || entry.kind == IndexKind.UNSUPPORTED)
            known += size; unknown += missing
        }
        val omitted = next.leaves - details.size
        if (omitted > 0) details += TreemapEntry(
            XFile("twig-index-summary", next.key, false, displayName = ctx.getString(R.string.index_other_entries, omitted), canWrite = false),
            false, (next.directBytes - known).coerceAtLeast(0), null, node,
            unknownSizes = (next.directUnknown - unknown).coerceAtLeast(0), aggregated = omitted)
        return (next.children + details).sortedByDescending { it.size }
    }

    /** Apply on the UI owner after preparing on a worker; no live ArrayList mutation from IO. */
    fun show(node: TreemapEntry, details: List<TreemapEntry>) {
        val next = directories[keys[node.file.path]]!!
        loaded?.entry?.children?.removeAll { !it.isDir }
        node.children!!.clear()
        node.children.addAll(details)
        loaded = next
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
