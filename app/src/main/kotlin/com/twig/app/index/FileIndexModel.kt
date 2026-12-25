package com.twig.app.index

import com.twig.app.Connections
import com.twig.core.XFile
import java.security.MessageDigest

/** Persistent identity supplied by an adapter, never a session scheme or display label. */
@ConsistentCopyVisibility
data class FileIndexSource private constructor(val id: String) {
    init { require(id.length == 64 && id.all { it in '0'..'9' || it in 'a'..'f' }) }
    companion object {
        internal fun stored(id: String) = FileIndexSource(id)
        /** Same stable locator as favorites/history; credentials are never part of the digest. */
        internal fun connection(label: String): FileIndexSource {
            require(label.isNotEmpty())
            return FileIndexSource(MessageDigest.getInstance("SHA-256").digest(label.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) })
        }
        /**
         * Include the persistent account, endpoint, logical root and access context.
         * Length framing preserves opaque identities (including delimiters and newlines).
         * Callers must reject a locked/revoked binding before opening its repository.
         */
        fun of(backend: String, identity: String, root: String, accessContext: String): FileIndexSource {
            require(backend.isNotEmpty() && identity.isNotEmpty() && accessContext.isNotEmpty())
            val hash = MessageDigest.getInstance("SHA-256")
            for (part in listOf("twig-file-index-v2", backend, identity, root, accessContext)) {
                val bytes = part.toByteArray(Charsets.UTF_8)
                hash.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.size).array())
                hash.update(bytes)
            }
            return FileIndexSource(hash.digest().joinToString("") { "%02x".format(it) })
        }
    }
}

// Ordinals belong to the on-disk schema; development databases are disposable.
enum class IndexKind { FILE, DIRECTORY, SYMLINK, SPECIAL, UNSUPPORTED, DIRECTORY_SYMLINK }
/** Direct listing facts are independent of recursive scan completion. */
enum class IndexListing { UNVISITED, COMPLETE, PARTIAL, UNREADABLE }
/** Unreadable children are skipped; an unreadable requested root fails its scan. */
enum class IndexScanState { UNVISITED, COMPLETE, INTERRUPTED, FAILED }
enum class IndexAttempt { RUNNING, COMPLETE, CANCELLED, FAILED, LIMITED, INTERRUPTED, STORAGE_LIMIT }

/** Metadata from the existing listing; adapters explicitly map unknown values to null. */
data class IndexEntry(
    val key: String,
    val path: String,
    val name: String,
    val kind: IndexKind,
    val sizeBytes: Long? = null,
    val mtimeMs: Long? = null,
    /** Directory placement may point at contents stored under a different identity. */
    val targetPath: String? = null,
    /** Excludes this edge from system-root reads; null preserves its previous policy. */
    val excludedFromParent: Boolean? = null,
    val excludedByRules: Boolean? = null,
) {
    init {
        require(sizeBytes == null || sizeBytes >= 0)
        require(mtimeMs == null || mtimeMs >= 0)
    }
}

data class IndexCandidate(
    val directoryKey: String,
    val rootPath: String,
    val revision: Long,
    val coveredMs: Long?,
    val scanState: IndexScanState,
    val lastAttempt: IndexAttempt,
)

/** Stored recursive and direct totals, read without enumerating the subtree. */
data class IndexDirectory(
    val entry: IndexEntry,
    val scanState: IndexScanState,
    val coveredMs: Long?,
    val totals: IndexTotals,
    val directLeaves: Int,
    val directBytes: Long,
    val directDirectories: Int,
)

data class IndexTotals(
    val files: Long,
    val directories: Long,
    val knownBytes: Long,
    val unknownSizeFiles: Long,
    val unsupportedEntries: Long,
    val scanState: IndexScanState,
    val skippedDirectories: Long = 0,
) {
    // Missing sizes and unsupported leaves contribute zero without blocking reuse.
    val exact: Boolean get() = scanState == IndexScanState.COMPLETE
}

/** Optional size/time bounds are inclusive; null metadata never satisfies a bound. */
data class IndexFilter(
    val minBytes: Long? = null,
    val maxBytes: Long? = null,
    val minMtimeMs: Long? = null,
    val maxMtimeMs: Long? = null,
)

/** A read hint tied to its authorized source, rechecked before opening a reader. */
data class IndexSelection(val source: FileIndexSource, val candidate: IndexCandidate)

/** One row in the management browser; totals include the entire stored subtree. */
data class IndexBrowserEntry(val entry: IndexEntry, val totals: IndexTotals? = null, val indexedMs: Long? = null)

/** A library can be browsed while its original backend is disconnected. */
data class IndexLibrary(val source: FileIndexSource, val connection: com.twig.app.SavedConnection? = null) {
    internal val root: XFile get() = XFile(connection?.let(Connections::schemeOf) ?: "file", "/", isDir = true, canWrite = false)
}

internal fun IndexEntry.toFile(scheme: String, path: String = this.path, canWrite: Boolean = false): XFile =
    XFile(scheme, path, kind == IndexKind.DIRECTORY || kind == IndexKind.DIRECTORY_SYMLINK,
        sizeBytes ?: -1, mtimeMs ?: 0, canWrite = canWrite, displayName = name,
        isSymbolicLink = kind == IndexKind.SYMLINK || kind == IndexKind.DIRECTORY_SYMLINK)

/** A library can contain overlapping explicit records; each subtree contributes once. */
internal fun List<IndexBrowserEntry>.outermostRoots(): List<IndexBrowserEntry> {
    val accepted = HashSet<String>()
    return sortedBy { it.entry.path }.filter { row ->
        val path = row.entry.path
        var ancestor = path
        while (ancestor != "/") {
            ancestor = parentPath(ancestor)
            if (ancestor in accepted) return@filter false
        }
        accepted.add(path)
    }
}
