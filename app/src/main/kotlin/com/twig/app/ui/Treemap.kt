package com.twig.app.ui

import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.archive.ArchiveFileSystem
import com.twig.fs.archive.Archives
import com.twig.fs.local.LocalFileSystem
import com.twig.app.index.IndexAttempt
import com.twig.app.index.ScanObservationFactory
import com.twig.core.TreeObservation

/** A treemap node: directories hold a child list and accumulate size, files are leaves. */
class TreemapEntry(
    var file: XFile,
    val isDir: Boolean,
    var size: Long,
    val children: MutableList<TreemapEntry>?,
    var parent: TreemapEntry?,
    var incomplete: Boolean = false,
    var index: com.twig.app.index.IndexSelection? = null,
    val aggregated: Int = 0,
    var skippedDirectories: Int = 0,
) {
    val name: String get() = file.name
}

/**
 * Thrown by [TreemapScanner] when a scan cannot proceed. The scanner is a pure class with
 * no [android.content.Context], so message strings are kept here as plain English for logs;
 * the UI layer ([PaneFragment]) catches these and substitutes a localised string.
 */
class TreemapException(message: String) : RuntimeException(message)

/**
 * Full recursive scan of a directory / archive into a [TreemapEntry] tree.
 * Local scans stream privileged subtrees; other sources use FileSystem.list(). [scanned]/[bytes] are polled
 * by the UI for progress; set [stop] to wind down (e.g. when leaving the occupying
 * view). Blocking IO — must be called from a worker thread.
 */
class TreemapScanner(private val cacheDir: java.io.File, private var observations: ScanObservationFactory? = null) {

    internal fun defaultObservations(factory: ScanObservationFactory) { if (observations == null) observations = factory }

    internal var checkpoint: () -> Unit = {}

    @Volatile var scanned = 0
        private set

    @Volatile var bytes = 0L
        private set

    @Volatile var stop = false

    /** Directory scopes use the shared walker; archives are mounted first, sharing the pane's cache. */
    fun scanRoot(target: XFile, visibleLayer: Boolean = false): TreemapEntry {
        scanned = 0; bytes = 0L
        val rootFile = if (target.isDir) {
            target
        } else {
            val scheme = Archives.schemeFor(target) ?: throw TreemapException("unsupported target: ${target.scheme}")
            val afs = FsRegistry.of(scheme) as ArchiveFileSystem
            val hostFs = runCatching { FsRegistry.of(target) }.getOrNull()
            val needLocal = hostFs is ArchiveFileSystem && !hostFs.fastRandom(target)
            afs.rootOf(if (needLocal) localArchive(target) else target)
        }
        val root = TreemapEntry(rootFile, true, 0, ArrayList(), null)
        var failed = false
        observedScan(rootFile, observations) { observation ->
            val result = if (visibleLayer) scanLayer(root, observation) else scanTree(root, observation)
            failed = result.failedListings
            root.skippedDirectories = result.skippedDirectories
            root.incomplete = root.incomplete || result.limited || result.failedListings || scanned >= MAX_ENTRIES
            if (stop) IndexAttempt.CANCELLED else result.attempt(scanned >= MAX_ENTRIES)
        }
        if (failed) throw TreemapException("Could not read the starting directory")
        return root
    }

    /** Retain only bounded direct children; deeper entries contribute bytes without UI nodes. */
    private fun scanLayer(root: TreemapEntry, observation: TreeObservation?): ScanWalkResult {
        val directories = HashMap<String, TreemapEntry>()
        val prefix = root.file.path.trimEnd('/') + "/"
        var leaves = 0
        var omitted = 0
        var lastParent: XFile? = null
        var lastOwner: TreemapEntry? = null
        fun owner(directory: XFile): TreemapEntry? {
            if (directory.path == root.file.path) return root
            if (!directory.path.startsWith(prefix)) return null
            val end = directory.path.indexOf('/', prefix.length).let { if (it < 0) directory.path.length else it }
            return directories[directory.path.substring(0, end)]
        }
        fun addBytes(node: TreemapEntry?, size: Long) {
            root.size += size; bytes += size
            if (node !== root) node?.let { it.size += size }
        }
        val coverage = object : com.twig.app.index.ScanObservation {
            private val delegate = observation as? com.twig.app.index.ScanObservation
            override fun finished(outcome: IndexAttempt) = Unit
            override val exclusions get() = delegate?.exclusions
            override val appliesExclusions get() = delegate?.appliesExclusions != false
            override val reusesSubtrees get() = delegate?.reusesSubtrees == true
            override fun completedSubtree(directory: XFile) = delegate?.completedSubtree(directory)
            override fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) {
                delegate?.prepareSubtrees(directories, stopped)
            }
            override fun entry(parent: XFile, file: XFile) { observation?.entry(parent, file) }
            override fun listed(directory: XFile, state: com.twig.core.ListingState, completedAtMs: Long) {
                observation?.listed(directory, state, completedAtMs)
                if (state == com.twig.core.ListingState.UNREADABLE) owner(directory)?.let { it.skippedDirectories++ }
                if (state == com.twig.core.ListingState.PARTIAL) owner(directory)?.let { it.incomplete = true }
            }
        }
        val result = walkTree(root.file, ScanLimits.MAX_DEPTH + 1, forSize = true,
            stopped = { checkpoint(); stop || scanned >= MAX_ENTRIES }, observation = coverage,
            reuseTotals = { directory, totals ->
                addBytes(owner(directory), totals.knownBytes)
                scanned = (scanned.toLong() + totals.files + totals.directories).coerceAtMost(MAX_ENTRIES.toLong()).toInt()
                owner(directory)?.let { it.skippedDirectories += totals.skippedDirectories.toInt() }
                if (directory.path == root.file.path) omitted += (totals.files + totals.directories).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            },
        ) { parent, file ->
            scanned++
            if (lastParent !== parent) { lastParent = parent; lastOwner = owner(parent) }
            val directory = file.isDir && !file.isSymbolicLink
            val size = if (directory || !file.isScanRegularFile()) 0L else file.size.coerceAtLeast(0)
            addBytes(lastOwner, size)
            if (parent.path == root.file.path) {
                if (if (directory) directories.size < 2000 else leaves < 2000) {
                    val child = TreemapEntry(file, directory, size, if (directory) ArrayList() else null, root)
                    root.children!!.add(child)
                    if (directory) directories[file.path] = child else leaves++
                } else omitted++
            }
        }
        if (omitted > 0) root.children!!.add(TreemapEntry(
            XFile("twig-index-summary", root.file.path, false, canWrite = false), false,
            (root.size - root.children.sumOf { it.size }).coerceAtLeast(0), null, root, aggregated = omitted))
        root.children!!.sortByDescending { it.size }
        return result
    }

    private fun scanTree(root: TreemapEntry, observation: TreeObservation?): ScanWalkResult {
        fun key(file: XFile) = file.scheme to
            if (file.scheme == LocalFileSystem.SCHEME) java.io.File(file.path).absolutePath else file.path
        val dirs = HashMap<Pair<String, String>, TreemapEntry>()
        dirs[key(root.file)] = root
        val order = ArrayList<TreemapEntry>().apply { add(root) }
        val coverage = object : com.twig.app.index.ScanObservation {
            override val reusesSubtrees: Boolean get() = (observation as? com.twig.app.index.ScanObservation)?.reusesSubtrees == true
            override val exclusions get() = (observation as? com.twig.app.index.ScanObservation)?.exclusions
            override val appliesExclusions get() = (observation as? com.twig.app.index.ScanObservation)?.appliesExclusions != false
            override fun completedSubtree(directory: XFile) = (observation as? com.twig.app.index.ScanObservation)?.completedSubtree(directory)
            override fun prepareSubtrees(directories: List<XFile>, stopped: () -> Boolean) {
                (observation as? com.twig.app.index.ScanObservation)?.prepareSubtrees(directories, stopped)
            }
            override fun finished(outcome: IndexAttempt) = Unit
            override fun entry(parent: XFile, file: XFile) { observation?.entry(parent, file) }
            override fun listed(directory: XFile, state: com.twig.core.ListingState, completedAtMs: Long) {
                observation?.listed(directory, state, completedAtMs)
                if (state == com.twig.core.ListingState.UNREADABLE) dirs[key(directory)]?.skippedDirectories = 1
                if (state != com.twig.core.ListingState.COMPLETE &&
                    (state != com.twig.core.ListingState.UNREADABLE || key(directory) == key(root.file)))
                    dirs[key(directory)]?.incomplete = true
            }
        }
        val result = walkTree(root.file, ScanLimits.MAX_DEPTH + 1, forSize = true,
            stopped = { checkpoint(); stop || scanned >= MAX_ENTRIES }, observation = coverage,
        ) { listingParent, file ->
            val parent = dirs[key(listingParent)] ?: return@walkTree
            scanned++
            val directory = file.isDir && !file.isSymbolicLink
            val size = if (directory || !file.isScanRegularFile()) 0L else file.size.coerceAtLeast(0)
            val child = TreemapEntry(file, directory, size, if (directory) ArrayList() else null, parent)
            parent.children!!.add(child)
            if (directory) {
                dirs[key(file)] = child
                order.add(child)
            } else {
                parent.incomplete = parent.incomplete || child.incomplete
                parent.size += size
                bytes += size
            }
        }
        // Both walkers deliver parents before descendants. Reverse order folds
        // directory totals upward once, rather than once per file per ancestor.
        for (dir in order.asReversed()) {
            dir.children!!.sortByDescending { it.size }
            dir.parent?.let { it.size += dir.size; it.incomplete = it.incomplete || dir.incomplete; it.skippedDirectories += dir.skippedDirectories }
        }
        return result
    }

    /** Shares the cache directory/key with PaneViewModel.localArchive, so repeat opens don't redownload. */
    private fun localArchive(file: XFile): XFile {
        val dir = java.io.File(cacheDir, "arc").apply { mkdirs() }
        val key = Integer.toHexString(
            "${file.scheme}:${file.path}:${file.size}:${file.lastModified}".hashCode(),
        )
        val out = java.io.File(dir, "${key}_${file.name}")
        if (!out.exists() || out.length() != file.size) {
            val tmp = java.io.File(dir, "$key.part")
            try {
                // 1MB buffer (the default 8KB amplifies network round-trip latency into many small reads, see CopyEngine)
                FsRegistry.of(file).openInput(file).use { ins ->
                    tmp.outputStream().use { ins.copyTo(it, 1 shl 20) }
                }
                out.delete()
                if (!tmp.renameTo(out)) throw TreemapException("failed to materialise archive cache for ${file.path}")
            } finally {
                tmp.delete()
            }
        }
        return XFile(
            scheme = ArchiveFileSystem.HOST_SCHEME, path = out.path,
            isDir = false, size = out.length(), lastModified = file.lastModified,
        )
    }

    companion object {
        private const val MAX_ENTRIES = ScanLimits.MAX_ENTRIES
    }
}
