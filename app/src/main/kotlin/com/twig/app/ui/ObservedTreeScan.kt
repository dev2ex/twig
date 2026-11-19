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
    } catch (e: SecurityException) { throw e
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
        override val exclusions get() = (observation as? ScanObservation)?.exclusions
        override val reusesSubtrees: Boolean get() = (observation as? ScanObservation)?.reusesSubtrees == true
        override val appliesExclusions get() = (observation as? ScanObservation)?.appliesExclusions != false
        override fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) {
            (observation as? ScanObservation)?.prepareSubtrees(directories, stopped)
        }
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
    val rules = (observation as? ScanObservation)?.exclusions
    val applyRules = (observation as? ScanObservation)?.appliesExclusions != false
    if (rules == null && fs is LocalFileSystem && (observation as? ScanObservation)?.reusesSubtrees != true) {
        return if (forSize) walkLocalForSize(root, maxDepth, stopped, observation, visit = visit)
        else fs.walk(root, maxDepth, stopped = stopped, observation = observation, followLinks = false, visit = visit)
    }
    val policy = rules?.localPolicy ?: (fs as? LocalFileSystem)?.scanPolicy(root)
    rules?.rootPaths(policy?.identities?.storageExclusions(root.path).orEmpty())
    val exclusions = if (rules != null) policy?.let {
        // Live properties/usage ignore configured rules, but still prune kernel trees.
        // Search/generation expose those paths through the configurable root preset.
        val configurableKernelPaths = if (applyRules) setOf("/proc", "/sys", "/dev") else emptySet()
        it.excludedPaths - it.identities.storageExclusions(root.path) - configurableKernelPaths
    }.orEmpty() else policy?.excludedPaths.orEmpty()
    val identities = policy?.identities
    val queue = ArrayDeque<Pair<XFile, Int>>().apply { addLast(root to 0) }
    fun identity(file: XFile) = file.scheme to (identities?.resolve(file.path) ?: file.path)
    val seen = HashSet<Pair<String, String>>().apply { add(identity(root)) }
    var limited = false
    var failed = false
    while (queue.isNotEmpty()) {
        if (stopped()) return TreeWalkResult(true, failed)
        val frontier = ArrayList<Pair<XFile, Int>>()
        val candidates = ArrayList<Pair<XFile, Int>>()
        repeat(if (fs is LocalFileSystem && rules != null) 128 else 1) {
            val next = queue.removeFirstOrNull() ?: return@repeat
            val (dir, depth) = next
            if (depth >= maxDepth) { limited = true; return@repeat }
            if (dir.path in exclusions) { observation?.listed(dir, ListingState.UNREADABLE); return@repeat }
            candidates += next
        }
        (observation as? ScanObservation)?.prepareSubtrees(candidates.map { it.first }, stopped)
        for (next in candidates) {
            val (dir, depth) = next
            val subtree = (observation as? ScanObservation)?.completedSubtree(dir)
            if (subtree != null) {
                subtree.use {
                    if (reuseTotals != null) reuseTotals(dir, subtree.totals)
                    else if (subtree.forEach(maxDepth - depth, stopped, visit)) limited = true
                }
            } else frontier += next
        }
        if (stopped()) return TreeWalkResult(true, failed)
        if (frontier.isEmpty()) continue
        val batch = if (fs is LocalFileSystem && rules != null) {
            if (forSize) fs.scanListings(frontier.map { it.first }, stopped, ::localSizeEntry)
            else fs.scanListings(frontier.map { it.first }, stopped)
        } else emptyMap()
        for ((dir, depth) in frontier) {
            var state = ListingState.COMPLETE
            val entries = try {
                if (batch.isNotEmpty()) batch.getValue(dir.path).let { state = it.state; it.entries }
                else if (forSize) listForSize(dir) else FsRegistry.of(dir).list(dir)
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                observation?.listed(dir, ListingState.UNREADABLE)
                failed = true
                continue
            }
            if (state == ListingState.UNREADABLE) {
                observation?.listed(dir, state); failed = true; continue
            }
            rules?.listed(dir, entries)
            for (file in entries) {
                if (stopped()) {
                    observation?.listed(dir, ListingState.PARTIAL)
                    return TreeWalkResult(true, failed)
                }
                val excludedByRule = applyRules && file.isDir && rules?.omitted(file) == true
                observation?.entry(dir, file)
                if (excludedByRule) continue
                visit(dir, file)
                if (file.isDir && !file.isSymbolicLink) {
                    if (file.path in exclusions) observation?.listed(file, ListingState.UNREADABLE)
                    else if (depth + 1 >= maxDepth) limited = true
                    else if (seen.add(identity(file))) queue.addLast(file to depth + 1)
                }
            }
            if (state == ListingState.PARTIAL) limited = true
            observation?.listed(dir, state, System.currentTimeMillis())
        }
    }
    return TreeWalkResult(limited, failed)
}

/** Keep optional sink implementations from changing the live operation's outcome. */
@PublishedApi
internal class OptionalObservation(private val delegate: ScanObservation) : ScanObservation {
    private var enabled = true
    override val exclusions get() = delegate.exclusions
    override val appliesExclusions get() = delegate.appliesExclusions
    override val reusesSubtrees: Boolean get() = enabled && delegate.reusesSubtrees
    override fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) {
        if (enabled) delegate.prepareSubtrees(directories, stopped)
    }
    override fun completedSubtree(directory: XFile): com.twig.app.index.CachedScanSubtree? {
        if (!enabled) return null
        return delegate.completedSubtree(directory)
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
            if (e is CancellationException || e is SecurityException) throw e
        }
    }
}
