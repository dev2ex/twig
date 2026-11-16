package com.twig.fs.local

import com.twig.core.ListingState
import com.twig.core.TreeObservation
import com.twig.core.XFile
import com.twig.fs.local.priv.PrivilegedFs
import com.twig.fs.local.priv.PrivilegedLauncher
import com.twig.fs.local.priv.JvmPrivilegedProcess
import com.twig.fs.local.priv.PrivilegedShell
import com.twig.fs.local.priv.SuLauncher
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class TreeWalkObservationTest {
    @get:Rule val temp = TemporaryFolder()
    private val fs = LocalFileSystem(readUnix = { null }, readLink = { null })
    private val previousElevation = LocalFileSystem.elevation

    @After fun cleanup() { LocalFileSystem.elevation = previousElevation }

    private class Observed : TreeObservation {
        val entries = ArrayList<Pair<XFile, XFile>>()
        val listings = LinkedHashMap<String, ListingState>()
        override fun entry(parent: XFile, file: XFile) { entries += parent to file }
        override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
            assertTrue(completedAtMs > 0)
            assertNull("Every directory is listed only once", listings.put(directory.path, state))
        }
    }
    private fun dir(file: File) = XFile("file", file.path, true)

    @Test fun emptyAndUnreadableNativeListingsAreDifferentEvents() {
        LocalFileSystem.elevation = null
        val empty = temp.newFolder("empty")
        val missing = File(temp.root, "missing")
        val observation = Observed()
        assertFalse(fs.walk(dir(empty), 64, stopped = { false }, observation = observation) { _, _ -> }.failedListings)
        assertTrue(fs.walk(dir(missing), 64, stopped = { false }, observation = observation) { _, _ -> }.failedListings)
        assertEquals(mapOf(empty.path to ListingState.COMPLETE, missing.path to ListingState.UNREADABLE), observation.listings)
    }

    @Test fun descendantLinksAreLeavesEvenWithoutAndroidMetadataHooks() {
        val root = temp.newFolder("root")
        val outside = temp.newFolder("outside")
        File(outside, "escape").writeText("x")
        Files.createSymbolicLink(File(root, "outside-link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "cycle").toPath(), root.toPath())
        // Explicitly selecting a starting link still lists that scope.
        val start = File(temp.root, "start")
        Files.createSymbolicLink(start.toPath(), root.toPath())
        val observation = Observed()
        val visited = ArrayList<XFile>()
        val result = fs.walk(dir(start), 64, stopped = { false }, observation = observation, followLinks = false) { _, file -> visited += file }
        assertFalse(result.limited)
        assertFalse(result.failedListings)
        assertEquals(2, visited.size)
        assertTrue(visited.all { it.isSymbolicLink })
        assertEquals(listOf(start.path), observation.listings.keys.toList())
    }

    @Test fun stoppedListingIsPartialAndDoesNotConsumeMoreEntries() {
        val root = temp.newFolder("root")
        repeat(10) { File(root, "f$it").writeText("x") }
        val observation = Observed()
        var count = 0
        val result = fs.walk(dir(root), 64, stopped = { count >= 1 }, observation = observation) { _, _ -> count++ }
        assertTrue(result.limited)
        assertEquals(1, count)
        assertEquals(ListingState.PARTIAL, observation.listings[root.path])
        assertEquals(1, observation.entries.size)
    }

    @Test fun depthLimitLeavesChildDirectoryUnvisitedRatherThanConfirmingItEmpty() {
        val root = temp.newFolder("root")
        val child = File(root, "child").apply { mkdir() }
        File(child, "hidden-by-depth").writeText("x")
        val observation = Observed()
        val result = fs.walk(dir(root), 1, stopped = { false }, observation = observation) { _, _ -> }
        assertTrue(result.limited)
        assertEquals(ListingState.COMPLETE, observation.listings[root.path])
        assertFalse(observation.listings.containsKey(child.path))
        assertEquals(listOf(child.path), observation.entries.map { it.second.path })
    }

    @Test fun privilegedNofollowTraversalReportsEmptyDirectoriesAndPreservesParentIdentity() {
        val root = temp.newFolder("root")
        val child = File(root, "empty").apply { mkdir() }
        val outside = temp.newFolder("outside")
        File(outside, "escape").writeText("x")
        Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
        PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
            val observation = Observed()
            val visited = ArrayList<XFile>()
            val result = PrivilegedFs(shell).walk(root.path, 64, { false }, observation, false, visited::add)
            assertFalse(result.limited)
            assertFalse(result.failedListings)
            assertEquals(2, visited.size)
            assertTrue(visited.single { it.name == "link" }.isSymbolicLink)
            assertEquals(mapOf(root.path to ListingState.COMPLETE, child.path to ListingState.COMPLETE), observation.listings)
            assertTrue(observation.entries.all { it.first.path == root.path })
        }
    }

    @Test fun privilegedMissingRootIsNotACompleteEmptyDirectory() {
        val empty = temp.newFolder("empty")
        val missing = File(temp.root, "missing")
        PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
            val privileged = PrivilegedFs(shell)
            val observation = Observed()
            assertFalse(privileged.walk(empty.path, 64, { false }, observation, false) { }.failedListings)
            assertTrue(privileged.walk(missing.path, 64, { false }, observation, false) { }.failedListings)
            assertEquals(mapOf(empty.path to ListingState.COMPLETE, missing.path to ListingState.UNREADABLE), observation.listings)
        }
    }
    @Test fun privilegedDirectoryCoverageTimePrecedesTheLargerScopesProcessExit() {
        val root = temp.newFolder("timed")
        val child = File(root, "child")
        val records = listOf("drwxr-xr-x|0|1700000000.0|$child",
            "-rw-r--r--|3|1700000000.0|$child/data",
            "-rw-r--r--|2|1700000000.0|$root/sibling").joinToString("\\0", postfix = "\\0")
        val release = File(temp.root, "release-stream")
        val launcher = PrivilegedLauncher { command ->
            if (command == null) JvmPrivilegedProcess(ProcessBuilder("/bin/sh").start()) else {
                JvmPrivilegedProcess(ProcessBuilder("/bin/sh", "-c",
                    """printf '%b' ${PrivilegedShell.quote(records)}
                        twig_stream_wait=0
                        while [ ! -e ${PrivilegedShell.quote(release.path)} ] && [ "${'$'}twig_stream_wait" -lt 200 ]; do
                            sleep 0.01
                            twig_stream_wait=${'$'}((twig_stream_wait + 1))
                        done
                        sleep 0.05
                    """.trimIndent()).start())
            }
        }
        PrivilegedShell(launcher).use { shell ->
            val times = HashMap<String, Long>()
            val observation = object : TreeObservation {
                override fun entry(parent: XFile, file: XFile) {
                    if (file.name == "sibling") release.writeText("ready")
                }
                override fun listed(directory: XFile, state: ListingState, completedAtMs: Long) {
                    assertEquals(ListingState.COMPLETE, state)
                    times[directory.path] = completedAtMs
                }
            }
            PrivilegedFs(shell).walk(root.path, 64, { false }, observation, false) { }
            assertTrue("Child coverage must not inherit the larger scope's finish time",
                times.getValue(child.path) < times.getValue(root.path))
        }
    }

    @Test fun legacyFindPartialListingRetainsEntriesButNeverClaimsCompleteCoverage() {
        val root = temp.newFolder("legacy-root")
        val file = File(root, "data").apply { writeText("123") }
        val bin = temp.newFolder("legacy-bin")
        File(bin, "find").apply {
            writeText("""#!/bin/sh
                for twig_find_arg do
                    [ "${'$'}twig_find_arg" = '-printf' ] && exit 1
                done
                /usr/bin/find "${'$'}@"
                exit 7
            """.trimIndent())
            assertTrue(setExecutable(true))
        }
        val launcher = PrivilegedLauncher { command ->
            val builder = if (command == null) ProcessBuilder("/bin/sh") else ProcessBuilder("/bin/sh", "-c", command)
            builder.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            JvmPrivilegedProcess(builder.start())
        }
        PrivilegedShell(launcher).use { shell ->
            val observation = Observed()
            val visited = ArrayList<XFile>()
            val result = PrivilegedFs(shell).walk(root.path, 64, { false }, observation, false, visited::add)
            assertTrue(result.failedListings)
            assertEquals(listOf(file.path), visited.map { it.path })
            assertEquals(ListingState.PARTIAL, observation.listings[root.path])
        }
    }

}
