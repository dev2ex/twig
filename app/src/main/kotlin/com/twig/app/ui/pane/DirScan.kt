package com.twig.app.ui.pane

import com.twig.core.XFile
import com.twig.app.index.ScanObservationFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flow
import com.twig.app.ui.ScanLimits
import com.twig.app.ui.observedScan
import com.twig.app.ui.walkTree
import com.twig.app.ui.attempt
import com.twig.app.ui.index.plus

/** Realtime result of a recursive directory scan (displayed by the properties card as the scan progresses). */
data class DirStat(val files: Int = 0, val dirs: Int = 0, val bytes: Long = 0,
    val incomplete: Boolean = false, val failed: Boolean = false,
    val indexes: List<com.twig.app.index.IndexSelection> = emptyList(), val liveDirectories: Int = 0,
    val skippedDirectories: Int = 0,
    val scanEntryLimitReached: Boolean = false,
)

private const val DIR_SCAN_MAX_DEPTH = ScanLimits.MAX_DEPTH
private const val DIR_SCAN_MAX_ENTRIES = ScanLimits.MAX_ENTRIES
/** Maximum interval between UI refreshes after each directory level is listed: emitting per entry would rebuild the entire tree and overwhelm the UI. */
private const val DIR_SCAN_UI_MS = 200L

/**
 * Minimum spinner display duration. A small local directory finishes in tens of
 * milliseconds, so the spinner cannot survive even a single frame — what the user sees
 * is "no spinner at all" (real-world feedback on 2026-08-04). Better to spin an extra
 * half-second than to make the status indicator look meaningless.
 */
internal const val DIR_SCAN_MIN_SPIN_MS = 600L

/** Union of selected entries and their descendants; nested selections count only once. */
fun scanSelectionStat(targets: List<XFile>, io: CoroutineDispatcher = Dispatchers.IO, observations: ScanObservationFactory? = null): Flow<DirStat> = flow {
    val unique = targets.distinctBy { it.scheme to it.path.trimEnd('/') }
    val roots = unique.filter { file ->
        unique.none { parent ->
            parent.isDir && parent.scheme == file.scheme && parent !== file &&
                file.path.startsWith(parent.path.trimEnd('/') + "/")
        }
    }
    var total = DirStat(
        files = roots.count { !it.isDir },
        dirs = roots.count { it.isDir },
        bytes = roots.filter { !it.isDir }.sumOf { it.size.coerceAtLeast(0) },
    )
    emit(total)
    for (root in roots.filter { it.isDir }) {
        var scanned = DirStat()
        scanDirStat(root, io, observations).collect { current ->
            scanned = current
            emit(total + current)
        }
        total += scanned
    }
}

/**
 * Recursively count files / directories / total bytes under [root],
 * emitting intermediate results as it scans (at most once every [DIR_SCAN_UI_MS], with
 * a guaranteed final emission of the observed totals).
 * A single directory listing failure (permission / network glitch) is skipped per the
 * existing convention of [scanSearch] / [TreemapScanner] and does not abort the whole
 * tally.
 * Local scans stream unreadable subtrees through one privileged command and check
 * cancellation per entry. Other backends use BFS; a network round-trip blocked
 * inside `list()` only exits at the checkpoint after it returns.
 *
 * UI state belongs to the collector on the main thread. Optional observations
 * run with traversal on [io]; no database or filesystem work is moved into rendering.
 * [io] is injectable so unit tests can drive the worker with a test dispatcher.
 */
internal fun scanDirStat(root: XFile, io: CoroutineDispatcher = Dispatchers.IO,
    observations: ScanObservationFactory? = null, onDirectory: ((String) -> Unit)? = null,
    excludeBeyondDepth: Boolean = false,
    finalize: suspend (DirStat) -> DirStat = { it },
): Flow<DirStat> = channelFlow {
    lateinit var final: DirStat
    observedScan(root, observations) { observation ->
        var files = 0
        var dirs = 0
        var bytes = 0L
        var lastUi = 0L
        var visited = 0
        val context = coroutineContext
        val result = walkTree(root, DIR_SCAN_MAX_DEPTH + 1, forSize = true,
            stopped = { context.ensureActive(); visited >= DIR_SCAN_MAX_ENTRIES }, observation = observation,
            onDirectory = onDirectory, excludeBeyondDepth = excludeBeyondDepth,
        ) { _, file ->
            visited++
            if (file.isDir && !file.isSymbolicLink) dirs++ else if (file.isScanRegularFile()) {
                files++; bytes += file.size.coerceAtLeast(0)
            }
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastUi > DIR_SCAN_UI_MS) {
                lastUi = now
                trySend(DirStat(files, dirs, bytes))
            }
        }
        context.ensureActive()
        final = DirStat(files, dirs, bytes,
            incomplete = result.limited || result.failedListings || visited >= DIR_SCAN_MAX_ENTRIES,
            failed = result.failedListings, skippedDirectories = result.skippedDirectories,
            scanEntryLimitReached = visited >= DIR_SCAN_MAX_ENTRIES)
        result.attempt(visited >= DIR_SCAN_MAX_ENTRIES)
    }
    send(finalize(final))
}.flowOn(io)
