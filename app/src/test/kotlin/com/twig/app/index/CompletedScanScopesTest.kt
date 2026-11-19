package com.twig.app.index

import com.twig.core.XFile
import com.twig.fs.local.DirectoryIdentity
import org.junit.Assert.*
import org.junit.Test

class CompletedScanScopesTest {
    private fun dir(path: String) = XFile("file", path, true)

    @Test fun containmentKeepsDirectoryBoundariesAndTrailingSlashSemantics() {
        for ((root, path, expected) in listOf(
            Triple("/", "/child", true), Triple("/", "/", true),
            Triple("/a", "/a", true), Triple("/a", "/a/child", true),
            Triple("/a/", "/a/child", true), Triple("/a/", "/a", false),
            Triple("/a", "/ab/child", false), Triple("/a", "/other/a", false),
            Triple("/é", "/é/child", true), Triple("/é", "/ê/child", false))) {
            assertEquals("$root contains $path", expected, indexContains(root, path))
        }
    }

    @Test fun fragmentedCoverageDoesNotIterateEveryTaskForEachDirectory() {
        val paths = (0 until 32768).mapTo(HashSet()) { "/root/cached-$it" }
        var iterations = 0
        val counted = object : Set<String> by paths {
            override fun iterator(): Iterator<String> { iterations++; return paths.iterator() }
        }
        val coverage = CompletedScanScopes(counted, { it.path }, { setOf(it.path) })
        val prepared = iterations
        repeat(1000) {
            assertTrue(coverage.reuses(dir("/root/cached-$it/deep")))
            assertEquals("/root/live", coverage.writableRoot(dir("/root"), dir("/root/live/deep"))?.path)
        }
        assertEquals("Directory checks must use lookups instead of full task scans", prepared, iterations)
    }

    @Test fun siblingDirectoriesShareBoundedAncestorScopeChecks() {
        var scopeChecks = 0
        val coverage = CompletedScanScopes(setOf("/root/cached"), { it.path }, {
            scopeChecks++
            setOf(it.path)
        })
        val parent = "/root/live/" + (0 until 12).joinToString("/") { "level-$it" }
        repeat(4096) {
            assertEquals("/root/live", coverage.writableRoot(dir("/root"), dir("$parent/child-$it"))?.path)
        }
        assertTrue("Shared ancestors must not repeat mount-scope resolution: $scopeChecks", scopeChecks < 4200)
        // Old entries may be evicted; revisiting them must still preserve purity.
        assertNull(coverage.writableRoot(dir("/root"), dir("/root")))
        assertNull(coverage.writableRoot(dir("/root"), dir("/root/cached/inside")))
        assertEquals("/root/live", coverage.writableRoot(dir("/root"), dir("$parent/child-0"))?.path)
        assertEquals("/root/live", coverage.writableRoot(dir("/root/live"), dir("/root/live/other"))?.path)
    }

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
