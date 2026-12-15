package com.twig.fs.restic

import com.twig.core.FileSystem
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A document provider that returns opaque ids. Concatenating a repository path would not
 * name any of these entries; only the handle from a successful listing can be opened.
 */
class ResticSafHandleTest {
    private val local = LocalFileSystem()
    private val fixture = File(javaClass.classLoader.getResource("repo")!!.toURI())

    @Test fun opaqueDocumentHandlesReadSnapshotBytesAndReuseListings() {
        val paths = mutableMapOf("opaque-root" to fixture)
        val counts = mutableMapOf<String, Int>()
        var serial = 0
        val fs = object : FileSystem by local {
            override fun list(dir: XFile): List<XFile> {
                val parent = paths.getValue(dir.path)
                counts[parent.path] = (counts[parent.path] ?: 0) + 1
                return parent.listFiles()!!.map { file ->
                    val token = "doc-" + (++serial)
                    paths[token] = file
                    XFile("saf", token, file.isDirectory, displayName = file.name)
                }
            }

            override fun openInput(file: XFile) = paths.getValue(file.path).inputStream()
            override fun openRandom(file: XFile) =
                local.openRandom(XFile("file", paths.getValue(file.path).path, false))
        }
        val repo = ResticRepo.open(fs, XFile("saf", "opaque-root", true), "test123", TEST_ZSTD)
        val restic = ResticFileSystem(repo, "restic-saf")
        val file = XFile("restic-saf", "/latest/tmp/twig_rsrc/hello.txt", false)
        assertEquals("hello restic\n", restic.openInput(file).bufferedReader().use { it.readText() })
        val afterFirst = counts.toMap()
        assertTrue(afterFirst.getValue(fixture.path) >= 1)
        assertTrue(afterFirst.getValue(File(fixture, "snapshots").path) >= 1)
        assertTrue(afterFirst.getValue(File(fixture, "index").path) >= 1)
        assertTrue(afterFirst.getValue(File(fixture, "data").path) >= 1)
        assertTrue(afterFirst.keys.any { File(it).parentFile == File(fixture, "data") })

        assertEquals("hello restic\n", restic.openInput(file).bufferedReader().use { it.readText() })
        assertEquals(afterFirst, counts)
    }

    @Test fun aWrongTypeIsNotCachedAndALaterMatchingEntryIsUsed() {
        var listings = 0
        val fs = object : FileSystem by local {
            override fun list(dir: XFile): List<XFile> {
                listings++
                return if (listings == 1) {
                    listOf(XFile("saf", "dir-token", true, displayName = "config"))
                } else {
                    listOf(XFile("saf", "file-token", false, displayName = "config"))
                }
            }
        }
        val paths = RepositoryPaths(fs)
        val parent = XFile("saf", "opaque-root", true)
        assertThrows(com.twig.core.FsException::class.java) {
            paths.child(parent, "config", false)
        }
        assertEquals("file-token", paths.child(parent, "config", false).path)
        assertEquals(2, listings)
        assertEquals("file-token", paths.child(parent, "config", false).path)
        assertEquals(2, listings)
    }

    @Test fun oneListingIsReusedForEveryReturnedName() {
        var listings = 0
        val fs = object : FileSystem by local {
            override fun list(dir: XFile): List<XFile> {
                listings++
                return (0 until 1100).map { XFile("saf", "doc:$it", false, displayName = "pack$it") }
            }
        }
        val paths = RepositoryPaths(fs)
        val parent = XFile("saf", "parent", true)
        for (i in 0 until 1100) {
            assertEquals("doc:$i", paths.child(parent, "pack$i", false).path)
        }
        assertEquals(1, listings)
    }
}
