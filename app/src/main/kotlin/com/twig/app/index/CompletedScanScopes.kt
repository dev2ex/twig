package com.twig.app.index

import com.twig.core.XFile

/** Scan-start hints; actual reuse still goes through the current reader authorization gate. */
internal class CompletedScanScopes(
    private val tasks: Set<String>,
    private val key: (XFile) -> String,
    private val scopes: (XFile) -> Set<String>,
) {
    private val ordered = tasks.sorted()
    private data class ScopeKey(val scheme: String, val path: String, val link: Boolean)
    private val overlaps = object : LinkedHashMap<ScopeKey, Boolean>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ScopeKey, Boolean>?) = size > 512
    }
    fun reuses(directory: XFile): Boolean {
        return covered(key(directory))
    }

    private fun covered(path: String): Boolean {
        var parent = path
        while (true) {
            if (parent in tasks) return true
            if (parent == "/") return false
            parent = parentPath(parent)
        }
    }

    private fun overlaps(directory: XFile): Boolean {
        val key = ScopeKey(directory.scheme, directory.path, directory.isSymbolicLink)
        return overlaps.getOrPut(key) {
            scopes(directory).any { scope ->
                if (covered(scope)) true else {
                    val prefix = scope.trimEnd('/') + "/"
                    val found = ordered.binarySearch(prefix).let { if (it < 0) -it-1 else it }
                    found < ordered.size && ordered[found].startsWith(prefix)
                }
            }
        }
    }

    /** Highest live branch that cannot contain or belong to a cached subtree. */
    fun writableRoot(selected: XFile, directory: XFile): XFile? {
        if (overlaps(directory)) return null
        var branch = directory
        val selectedPath = selected.path.trimEnd('/').ifEmpty { "/" }
        while (branch.path.trimEnd('/').ifEmpty { "/" } != selectedPath && branch.path != "/") {
            val parent = XFile(directory.scheme, branch.parentPath, true)
            if (overlaps(parent)) break
            branch = parent
        }
        return branch
    }
}
