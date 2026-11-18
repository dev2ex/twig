package com.twig.app.index

import com.twig.core.XFile
import com.twig.fs.local.DirectoryIdentity
import org.junit.Assert.*
import org.junit.Test

class CompletedScanScopesTest {
    private fun dir(path: String) = XFile("file", path, true)

    @Test fun onlyHighestNonOverlappingLiveBranchesAreWritable() {
        val coverage = CompletedScanScopes(setOf("/a/group/cached"), { it.path }, { setOf(it.path) })
        assertTrue(coverage.reuses(dir("/a/group/cached/deep")))
        assertFalse(coverage.reuses(dir("/a/group")))
        assertNull(coverage.writableRoot(dir("/a"), dir("/a")))
        assertNull(coverage.writableRoot(dir("/a"), dir("/a/group")))
        assertNull(coverage.writableRoot(dir("/a"), dir("/a/group/cached/deep")))
        assertEquals("/a/group/live", coverage.writableRoot(dir("/a"), dir("/a/group/live/deep"))?.path)
        assertEquals("/a/sibling", coverage.writableRoot(dir("/a"), dir("/a/sibling/deep"))?.path)
        assertEquals("/a/sibling", coverage.writableRoot(dir("/a/"), dir("/a/sibling/deep"))?.path)
    }

    @Test fun mountAliasesProtectBothCachedContentsAndTheirLogicalAncestors() {
        val identity = DirectoryIdentity.fromMountInfo(listOf(
            "10 1 8:1 / /storage rw - ext4 /dev/test rw",
            "11 1 8:1 / /a/alias rw - ext4 /dev/test rw"))
        val coverage = CompletedScanScopes(setOf(identity.resolve("/storage/cached")), { identity.resolve(it.path) }, { directory ->
            identity.aliases.filterKeys { indexContains(directory.path, it) }.values
                .mapTo(hashSetOf(identity.resolve(directory.path)), identity::resolve)
        })
        assertTrue(coverage.reuses(dir("/a/alias/cached")))
        assertNull(coverage.writableRoot(dir("/a"), dir("/a/alias")))
        assertNull(coverage.writableRoot(dir("/a"), dir("/a")))
        assertEquals("/a/alias/live", coverage.writableRoot(dir("/a"), dir("/a/alias/live/deep"))?.path)
        assertEquals("/a/sibling", coverage.writableRoot(dir("/a"), dir("/a/sibling"))?.path)
    }
}
