package com.twig.app.ui

import com.twig.app.index.IndexAttempt
import com.twig.app.index.ScanObservationFactory
import com.twig.app.index.ScanObservation
import com.twig.core.FsRegistry
import com.twig.core.ListingState
import com.twig.core.TreeObservation
import com.twig.core.TreeWalkResult
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.util.concurrent.CancellationException

/** Observation failures belong to optional indexing; task cancellation still propagates. */
internal inline fun observedScan(
    root: XFile,
    noinline factory: ScanObservationFactory?,
    scan: (TreeObservation?) -> IndexAttempt,
) {
    val observation = try { factory?.invoke(root)?.let(::OptionalObservation) } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }
    try {
        val outcome = scan(observation)
        observation?.finished(outcome)
    } catch (e: Exception) {
        observation?.finished(if (e is CancellationException) IndexAttempt.CANCELLED else IndexAttempt.FAILED)
        throw e
    }
}

internal data class ScanWalkResult(val limited: Boolean, val failedListings: Boolean, val skippedDirectories: Int)

internal fun ScanWalkResult.attempt(reachedLimit: Boolean = false): IndexAttempt = when {
    failedListings -> IndexAttempt.FAILED
    limited || reachedLimit -> IndexAttempt.LIMITED
    else -> IndexAttempt.COMPLETE
}

/** Completion policy is shared by local and remote scans, independently of index storage. */
internal fun walkTree(
    root: XFile,
    maxDepth: Int,
    forSize: Boolean,
    stopped: () -> Boolean,
    observation: TreeObservation?,
    reuseTotals: ((XFile, com.twig.app.index.IndexTotals) -> Unit)? = null,
    visit: (parent: XFile, file: XFile) -> Unit,
): ScanWalkResult {
    var rootFailed = false
    var partialListing = false
    var skipped = 0
    val progress = object : ScanObservation {
        override val reusesSubtrees: Boolean get() = (observation as? ScanObservation)?.reusesSubtrees == true
        override fun preferFreshSubtree(directory: XFile) = (observation as? ScanObservation)?.preferFreshSubtree(directory) == true
        override fun completedSubtree(directory: XFile): com.twig.app.index.CachedScanSubtree? {
            val subtree = (observation as? ScanObservation)?.completedSubtree(directory)
            if (subtree != null) skipped += subtree.totals.skippedDirectories.toInt()
            return subtree
        }
        override fun finished(outcome: IndexAttempt) = Unit
        override fun entry(parent: XFile, file: XFile) { observation?.entry(parent, file) }
        override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
            if (state == ListingState.UNREADABLE) {
                if (directory.scheme == root.scheme && directory.path == root.path) rootFailed = true else skipped++
            }
            if (state == ListingState.PARTIAL) partialListing = true
            observation?.listed(directory, state, completedAtMs)
        }
    }
    val result = walkTreeRaw(root, maxDepth, forSize, stopped, progress, reuseTotals, visit)
    return ScanWalkResult(result.limited || partialListing,
        rootFailed || (result.failedListings && skipped == 0), skipped)
}

/** Shared listing policy for search, properties and usage; never follows child symlinks. */
private fun walkTreeRaw(
    root: XFile,
    maxDepth: Int,
    forSize: Boolean,
    stopped: () -> Boolean,
    observation: TreeObservation?,
    reuseTotals: ((XFile, com.twig.app.index.IndexTotals) -> Unit)?,
    visit: (parent: XFile, file: XFile) -> Unit,
): TreeWalkResult {
    val fs = FsRegistry.of(root)
    if (fs is LocalFileSystem && (observation as? ScanObservation)?.reusesSubtrees != true) {
        return if (forSize) walkLocalForSize(root, maxDepth, stopped, observation, visit)
        else fs.walk(root, maxDepth, stopped = stopped, observation = observation, followLinks = false, visit = visit)
    }
    val exclusions = (fs as? LocalFileSystem)?.scanExclusions(root).orEmpty()
    val queue = ArrayDeque<Pair<XFile, Int>>().apply { addLast(root to 0) }
    val seen = HashSet<Pair<String, String>>().apply { add(root.scheme to root.path) }
    var limited = false
    var failed = false
    while (queue.isNotEmpty()) {
        if (stopped()) return TreeWalkResult(true, failed)
        val (dir, depth) = queue.removeFirst()
        if (depth >= maxDepth) { limited = true; continue }
        val subtree = (observation as? ScanObservation)?.completedSubtree(dir)
        if (subtree != null) {
            if (reuseTotals != null) reuseTotals(dir, subtree.totals)
            else if (subtree.forEach(maxDepth - depth, stopped, visit)) {
                limited = true
                if (stopped()) return TreeWalkResult(true, failed)
            }
            observation.listed(dir, ListingState.COMPLETE, subtree.coveredMs)
            continue
        }
        if (fs is LocalFileSystem &&
            (observation as? ScanObservation)?.preferFreshSubtree(dir) == true) {
            val result = if (forSize) walkLocalForSize(dir, maxDepth - depth, stopped, observation, visit)
            else fs.walk(dir, maxDepth - depth, stopped = stopped, observation = observation, followLinks = false, visit = visit)
            limited = limited || result.limited
            failed = failed || result.failedListings
            continue
        }
        val entries = try { if (forSize) listForSize(dir) else FsRegistry.of(dir).list(dir) } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            observation?.listed(dir, ListingState.UNREADABLE)
            failed = true
            continue
        }
        for (file in entries) {
            if (stopped()) {
                observation?.listed(dir, ListingState.PARTIAL)
                return TreeWalkResult(true, failed)
            }
            observation?.entry(dir, file)
            visit(dir, file)
            if (file.isDir && !file.isSymbolicLink) {
                if (file.path in exclusions) observation?.listed(file, ListingState.UNREADABLE)
                else if (depth + 1 >= maxDepth) limited = true
                else if (seen.add(file.scheme to file.path)) queue.addLast(file to depth + 1)
                else limited = true
            }
        }
        observation?.listed(dir, ListingState.COMPLETE, System.currentTimeMillis())
    }
    return TreeWalkResult(limited, failed)
}

/** Keep optional sink implementations from changing the live operation's outcome. */
@PublishedApi
internal class OptionalObservation(private val delegate: ScanObservation) : ScanObservation {
    private var enabled = true
    override val reusesSubtrees: Boolean get() = enabled && delegate.reusesSubtrees
    override fun preferFreshSubtree(directory: XFile): Boolean {
        if (!enabled) return false
        return try { delegate.preferFreshSubtree(directory) } catch (e: Exception) {
            if (e is CancellationException || e is SecurityException) throw e
            record { throw e }
            false
        }
    }

    override fun completedSubtree(directory: XFile): com.twig.app.index.CachedScanSubtree? {
        if (!enabled) return null
        return try { delegate.completedSubtree(directory) } catch (e: Exception) {
            if (e is CancellationException || e is SecurityException) throw e
            record { throw e }
            null
        }
    }

    override fun entry(parent: XFile, file: XFile) = record { delegate.entry(parent, file) }
    override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) = record {
        delegate.listed(directory, state, completedAtMs)
    }
    override fun finished(outcome: IndexAttempt) = record {
        enabled = false
        delegate.finished(outcome)
    }

    private inline fun record(action: () -> Unit) {
        if (!enabled) return
        try {
            action()
        } catch (e: Exception) {
            enabled = false
            try {
                delegate.finished(if (e is CancellationException) IndexAttempt.CANCELLED else IndexAttempt.FAILED)
            } catch (_: Exception) { /* Recovery will discard any remaining staging rows. */ }
            if (e is CancellationException) throw e
        }
    }
}
