package com.twig.fs.restic

import com.twig.core.FileSystem
import com.twig.core.FsException
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

class ResticSafPackRetryTest {
    private val local = LocalFileSystem()
    private val fixture = File(javaClass.classLoader.getResource("repo")!!.toURI())

    private inner class SafFixture : FileSystem by local {
        val paths = mutableMapOf("root" to fixture)
        val counts = mutableMapOf<File, Int>()
        var hidePrefixes = 0
        var hidePacks = 0
        var hideData = 0
        var failure: Exception? = null

        override fun list(dir: XFile): List<XFile> {
            val parent = paths.getValue(dir.path)
            counts[parent] = (counts[parent] ?: 0) + 1
            val isData = parent == File(fixture, "data")
            val isPrefix = parent.parentFile == File(fixture, "data")
            if (isData || isPrefix) failure?.let { throw it }
            if (isData && hidePrefixes-- > 0 || isPrefix && hidePacks-- > 0) return emptyList()
            return parent.listFiles()!!.filterNot { parent == fixture && it.name == "data" && hideData-- > 0 }.map { file ->
                val token = "doc:" + file.relativeTo(fixture).path
                paths[token] = file
                XFile("saf", token, file.isDirectory, displayName = file.name)
            }
        }

        override fun openInput(file: XFile) = paths.getValue(file.path).inputStream()
        override fun openRandom(file: XFile) = local.openRandom(XFile("file", paths.getValue(file.path).path, false))
        fun open(): ResticFileSystem = ResticFileSystem(
            ResticRepo.open(this, XFile("saf", "root", true), "test123", TEST_ZSTD),
            "restic-test",
        )
    }

    @Test fun missingDataAtRootIsRetriedDuringFirstFileOpen() {
        val source = SafFixture().apply { hideData = 2 }
        val fs = source.open()
        val file = XFile("restic-test", "/latest/tmp/twig_rsrc/hello.txt", false)
        assertEquals("hello restic\n", fs.openInput(file).bufferedReader().use { it.readText() })
        assertTrue(source.counts.getValue(fixture) >= 3)
    }

    @Test fun coldMissingPrefixAndPackSucceedOnFirstOpenAndCacheHits() {
        val source = SafFixture().apply {
            hidePrefixes = 1
            hidePacks = 1
        }
        val fs = source.open()
        val file = XFile("restic-test", "/latest/tmp/twig_rsrc/hello.txt", false)
        assertEquals("hello restic\n", fs.openInput(file).bufferedReader().use { it.readText() })
        val counts = source.counts.toMap()
        assertEquals("hello restic\n", fs.openInput(file).bufferedReader().use { it.readText() })
        assertEquals(counts, source.counts)
        assertEquals(2, source.counts[File(fixture, "data")])
        assertTrue(source.counts.any { (dir, count) -> dir.parentFile == File(fixture, "data") && count == 2 })
    }

    @Test fun permanentMissIsBoundedAndNotCached() {
        val source = SafFixture().apply { hidePrefixes = 5 }
        val fs = source.open()
        val file = XFile("restic-test", "/latest/tmp/twig_rsrc/hello.txt", false)
        assertThrows(FsException::class.java) { fs.openInput(file).use { it.readBytes() } }
        assertEquals(5, source.counts[File(fixture, "data")])
        assertEquals("hello restic\n", fs.openInput(file).bufferedReader().use { it.readText() })
        assertEquals(6, source.counts[File(fixture, "data")])
    }

    @Test fun listingExceptionsAreNotRetried() {
        for (error in listOf(SecurityException(), CancellationException(), IOException())) {
            val source = SafFixture().apply { failure = error }
            val fs = source.open()
            val file = XFile("restic-test", "/latest/tmp/twig_rsrc/hello.txt", false)
            val caught = assertThrows(error.javaClass) { fs.openInput(file).use { it.readBytes() } }
            assertTrue(caught === error)
            assertEquals(1, source.counts[File(fixture, "data")])
        }
    }

    @Test fun safPackHandlesAreReusedAndFailedListingsRetry() {
        val paths = mutableMapOf("root" to fixture)
        val counts = mutableMapOf<String, Int>()
        var failData = true
        val fs = object : FileSystem by local {
            override fun list(dir: XFile): List<XFile> {
                val parent = paths.getValue(dir.path)
                counts[parent.path] = (counts[parent.path] ?: 0) + 1
                if (parent.name == "data" && failData) {
                    failData = false
                    throw FsException("temporary failure")
                }
                return parent.listFiles()!!.map { file ->
                    val token = "handle:${file.path}"
                    paths[token] = file
                    XFile("saf", token, file.isDirectory, displayName = file.name)
                }
            }

            override fun openInput(file: XFile) = paths.getValue(file.path).inputStream()
            override fun openRandom(file: XFile) = local.openRandom(XFile("file", paths.getValue(file.path).path, false))
        }
        val repo = ResticRepo.open(fs, XFile("saf", "root", true), "test123", TEST_ZSTD)
        val rootTree = repo.snapshots.single().treeId
        assertThrows(FsException::class.java) { repo.childrenOfTree(rootTree) }
        val tmp = repo.childrenOfTree(rootTree).first { it.isDir }
        val nested = repo.childrenOfTree(tmp.subtree!!).first { it.isDir }
        repo.childrenOfTree(nested.subtree!!)
        assertEquals(2, counts[File(fixture, "data").path])
        val prefixCounts = counts.filterKeys { File(it).parentFile == File(fixture, "data") }
        assertTrue(prefixCounts.isNotEmpty())
        assertTrue(prefixCounts.values.all { it == 1 })
    }
}
