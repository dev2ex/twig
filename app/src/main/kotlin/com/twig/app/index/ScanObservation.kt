package com.twig.app.index

import com.twig.core.ListingState
import com.twig.core.TreeObservation
import com.twig.core.XFile
import java.util.concurrent.CancellationException

/** One live task owns this sink's completion; native searches do not create a sink. */
interface ScanObservation : TreeObservation {
    val exclusions: ScanExclusions? get() = null
    val appliesExclusions: Boolean get() = true
    val reusesSubtrees: Boolean get() = false
    fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) = Unit
    fun completedSubtree(directory: XFile): CachedScanSubtree? = null
    fun finished(outcome: IndexAttempt)
}

typealias ScanObservationFactory = (root: XFile) -> ScanObservation?

/**
 * Adapts actual traversal events without extra listings/stats. The source adapter
 * must explicitly map metadata availability and stable keys; XFile's zero defaults
 * alone cannot distinguish missing metadata from a real empty file/epoch time.
 */
class FileIndexObservation private constructor(
    private val writer: FileIndexWriter,
    private val metadata: (XFile) -> IndexEntry,
    private val key: (XFile) -> String,
    root: XFile,
) : ScanObservation {
    private var stopped = false
    private var adapterFailure: Exception? = null
    val failure: Exception? get() = adapterFailure ?: writer.failure
    private val routes = hashMapOf<String, String?>(key(root) to root.path)

    private var currentDirectory: XFile? = null
    private var currentKey = ""
    private fun directoryKey(directory: XFile): String {
        if (directory !== currentDirectory) {
            currentKey = key(directory)
            currentDirectory = directory
        }
        return currentKey
    }

    private fun firstRoute(directory: XFile): Boolean {
        val identity = directoryKey(directory)
        if (!routes.containsKey(identity)) routes[identity] = directory.path
        return routes[identity] == directory.path
    }

    override fun entry(parent: XFile, file: XFile) = optional {
        if (!firstRoute(parent)) return@optional
        val entry = metadata(file)
        require((entry.targetPath ?: entry.key) == key(file)) { "Observation identity differs from its metadata key" }
        if (!writer.observe(directoryKey(parent), entry)) stopped = true
    }

    override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) = optional {
        if (!firstRoute(directory)) return@optional
        val coverage = when (state) {
            ListingState.COMPLETE -> IndexListing.COMPLETE
            ListingState.PARTIAL -> IndexListing.PARTIAL
            ListingState.UNREADABLE -> IndexListing.UNREADABLE
        }
        if (!writer.listed(directoryKey(directory), coverage, completedAtMs)) stopped = true
        routes[directoryKey(directory)] = null
    }

    override fun finished(outcome: IndexAttempt) = finish(outcome, true)

    internal fun finish(outcome: IndexAttempt, publishCompleted: Boolean) {
        routes.clear(); currentDirectory = null
        optional {
            writer.finish(outcome, publishCompleted)
            stopped = true
        }
    }

    private inline fun optional(action: () -> Unit) {
        if (stopped) return
        try {
            action()
        } catch (e: Exception) {
            stopped = true
            adapterFailure = e
            writer.finish(if (e is CancellationException) IndexAttempt.CANCELLED else IndexAttempt.FAILED)
            if (e is CancellationException) throw e
        }
    }

    companion object {
        /** Returns no sink if optional index storage or the adapter is unavailable. */
        fun begin(
            repository: FileIndexRepository,
            root: XFile,
            trigger: String,
            metadata: (XFile) -> IndexEntry,
            key: (XFile) -> String,
            excludedRoots: Set<String> = emptySet(),
            retainCompletedRoot: Boolean = false,
        ): FileIndexObservation? = try {
            val mapped = metadata(root)
            // The user explicitly selected this directory alias as the scope;
            // only descendant links remain leaves (e.g. /sdcard as a start).
            val entry = if (root.isDir && mapped.targetPath == null && mapped.kind in setOf(IndexKind.SYMLINK, IndexKind.DIRECTORY_SYMLINK)) mapped.copy(kind = IndexKind.DIRECTORY) else mapped
            require((entry.targetPath ?: entry.key) == key(root))
            repository.begin(entry, trigger, excludedRoots)?.let {
                it.retainCompletedRoot = retainCompletedRoot
                it.bufferedListings = true
                FileIndexObservation(it, metadata, key, root)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}
