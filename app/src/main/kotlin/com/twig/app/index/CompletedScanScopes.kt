package com.twig.app.index

import com.twig.core.XFile

/** Scan-start hints; actual reuse still goes through the current reader authorization gate. */
internal class CompletedScanScopes(
    private val tasks: Set<String>,
    private val key: (XFile) -> String,
    private val scopes: (XFile) -> Set<String>,
) {
    fun reuses(directory: XFile): Boolean {
        val path = key(directory)
        return tasks.any { indexContains(it, path) }
    }

    private fun overlaps(directory: XFile): Boolean = scopes(directory).any { scope ->
        tasks.any { indexContains(it, scope) || indexContains(scope, it) }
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
