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

    @Test fun subtreeWalksRetainTheWholeTaskExclusionsInNativeAndPrivilegedScans() {
        val root=temp.newFolder("inherited-exclusions")
        val alias=File(root,"alias").apply { mkdir() }
        File(alias,"duplicate-content").writeText("x")
        File(root,"visible").writeText("x")
        val native=Observed()
        fs.walk(dir(root),64,stopped={false},observation=native,followLinks=false,excludedPaths=setOf(alias.path)) { _,_ -> }
        assertEquals(setOf("alias","visible"),native.entries.map { it.second.name }.toSet())
        assertEquals(ListingState.UNREADABLE,native.listings[alias.path])
        PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
            val privileged=Observed()
            val result=PrivilegedFs(shell).walk(root.path,64,{false},privileged,false,excludedPaths=setOf(alias.path)) { }
            assertFalse(result.limited)
            assertEquals(setOf("alias","visible"),privileged.entries.map { it.second.name }.toSet())
            assertEquals(ListingState.UNREADABLE,privileged.listings[alias.path])
        }
    }

    @Test fun freshSubtreesShareOneMountSnapshotInsteadOfQueryingTheShellPerDirectory() {
        val root=temp.newFolder("shared-policy")
        val tools=temp.newFolder("policy-tools")
        val counter=File(temp.root,"mount-queries")
        File(tools,"cat").apply {
            writeText("#!/bin/sh\nif [ \"\$1\" = /proc/self/mountinfo ]; then printf x >> ${PrivilegedShell.quote(counter.path)}; fi\nexec /bin/cat \"\$@\"\n")
            assertTrue(setExecutable(true))
        }
        val launcher=PrivilegedLauncher { command ->
            val builder=if(command==null) ProcessBuilder("/bin/sh") else ProcessBuilder("/bin/sh","-c",command)
            builder.environment()["PATH"]=tools.path+":"+System.getenv("PATH")
            JvmPrivilegedProcess(builder.start())
        }
        PrivilegedShell(launcher).use { shell ->
            val privileged=PrivilegedFs(shell)
            val snapshot=privileged.scanPolicy(root.path)
            repeat(3) { index ->
                val child=File(root,"child-$index").apply { mkdir() }
                File(child,"data").writeText("x")
                val files=ArrayList<XFile>()
                assertFalse(privileged.walk(child.path,64,{false},followLinks=false,policy=snapshot,visit=files::add).failedListings)
                assertEquals(listOf("data"),files.map { it.name })
            }
            assertEquals("A shared scan must read mountinfo once",1L,counter.length())
        }
    }

    @Test fun batchListingsNeverEnterDescendantsAndPreserveNewlineNamesAndFailures() {
        val first = temp.newFolder("batch-first")
        val second = temp.newFolder("batch-second")
        File(first, "line\nbreak").writeText("abc")
        File(first, "sub").mkdir()
        File(first, "sub/deep").writeText("hidden")
        val missing = File(temp.root, "missing")
        PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
            val listings = PrivilegedFs(shell).scanListings(listOf(first.path, second.path, missing.path)) { false }
            assertEquals(setOf("line\nbreak", "sub"), listings.getValue(first.path).entries.map { it.name }.toSet())
            assertEquals(ListingState.COMPLETE, listings.getValue(first.path).state)
            assertEquals(ListingState.COMPLETE, listings.getValue(second.path).state)
            assertTrue(listings.getValue(second.path).entries.isEmpty())
            assertEquals(ListingState.UNREADABLE, listings.getValue(missing.path).state)
        }
    }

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
            val result = PrivilegedFs(shell).walk(root.path, 64, { false }, observation, false, visit = visited::add)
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
            val result = PrivilegedFs(shell).walk(root.path, 64, { false }, observation, false, visit = visited::add)
            assertTrue(result.failedListings)
            assertEquals(listOf(file.path), visited.map { it.path })
            assertEquals(ListingState.PARTIAL, observation.listings[root.path])
        }
    }

    @Test fun privilegedExpectedEntryErrorsSkipOnlyAffectedDirectories() {
        val root = temp.newFolder("skip-root")
        val child = File(root, "denied")
        val good = File(root, "good")
        val records = listOf("drwxr-xr-x|0|1700000000|$child",
            "drwxr-xr-x|0|1700000000|$good",
            "-rw-r--r--|3|1700000000|$good/data").joinToString("\\0", postfix = "\\0")
        val errors = listOf("find: '$child': Permission denied",
            "find: $root/gone: No such file or directory", "find: $root/stale: Stale file handle")
        syntheticWalk(root, records, errors, 1) { result, observation ->
            assertFalse(result.failedListings)
            assertFalse(result.limited)
            assertEquals(mapOf(root.path to ListingState.COMPLETE, child.path to ListingState.UNREADABLE,
                good.path to ListingState.COMPLETE), observation.listings)
        }
    }

    @Test fun disconnectedMountDoesNotMakeTheWholeBatchPartial() {
        val paths = listOf("/mnt/appfuse", "/system/bin", "/other/disconnected")
        val errors = listOf("find: '/mnt/appfuse/10329_9126': Transport endpoint is not connected",
            "find: '/other/disconnected': Transport endpoint is not connected",
            "find: /system/bin/bad: Input/output error",
            "stat: cannot stat '/system/bin/other': Unknown provider error")
        syntheticScan("-rw-r--r--|3|1700000000|/system/bin/tool\\0", errors, 1) { privileged ->
            val listings = privileged.scanListings(paths) { false }
            assertEquals(ListingState.COMPLETE, listings.getValue("/mnt/appfuse").state)
            assertEquals(ListingState.COMPLETE, listings.getValue("/system/bin").state)
            assertEquals("tool", listings.getValue("/system/bin").entries.single().name)
            assertEquals(ListingState.UNREADABLE, listings.getValue("/other/disconnected").state)
        }
        for (unexpected in listOf("find: write error: Input/output error",
            "find: /system/bin/../escape: Input/output error", "find: /system/bin/bad: ",
            "find: /mnt/appfuse-other: Transport endpoint is not connected")) {
            syntheticScan("", errors + unexpected, 1) { privileged ->
                assertEquals(ListingState.PARTIAL, privileged.scanListings(paths) { false }.getValue("/system/bin").state)
            }
        }
    }

    @Test fun privilegedCommandErrorsCannotHideBehindManyEntryErrors() {
        val root = temp.newFolder("error-root")
        val records = "-rw-r--r--|3|1700000000|$root/data\\0"
        val errors = listOf("find: write error: Input/output error") +
            List(100) { "find: $root/gone$it: No such file or directory" }
        syntheticWalk(root, records, errors, 1) { result, observation ->
            assertTrue(result.failedListings)
            assertEquals(ListingState.PARTIAL, observation.listings[root.path])
        }
    }

    @Test fun privilegedAbnormalExitAndMalformedRecordsRemainPartial() {
        val root = temp.newFolder("broken-root")
        for ((records, code) in listOf("-rw-r--r--|3|1700000000|$root/data\\0" to 137,
            "invalid-record\\0" to 1)) {
            syntheticWalk(root, records, listOf("find: $root/gone: No such file or directory"), code) { result, observation ->
                assertTrue(result.failedListings)
                assertEquals(if (code == 137) ListingState.PARTIAL else ListingState.UNREADABLE, observation.listings[root.path])
            }
        }
    }

    @Test fun legacyWalkSkipsUnavailableEntriesWithoutChangingNormalListingPolicy() {
        val root = temp.newFolder("legacy-skips")
        File(root, "data").writeText("x")
        val bin = temp.newFolder("legacy-skip-bin")
        File(bin, "find").apply {
            writeText("""#!/bin/sh
                for twig_find_arg do
                    [ "${'$'}twig_find_arg" = '-printf' ] && exit 1
                done
                /usr/bin/find "${'$'}@"
                printf '%s\n' ${PrivilegedShell.quote("stat: cannot stat '$root/gone': No such file or directory")} >&2
                exit 1
            """.trimIndent())
            assertTrue(setExecutable(true))
        }
        val launcher = PrivilegedLauncher { command ->
            val builder = if (command == null) ProcessBuilder("/bin/sh") else ProcessBuilder("/bin/sh", "-c", command)
            builder.environment()["PATH"] = "${bin.path}:${System.getenv("PATH")}"
            JvmPrivilegedProcess(builder.start())
        }
        PrivilegedShell(launcher).use { shell ->
            val fs = PrivilegedFs(shell)
            val observation = Observed()
            val result = fs.walk(root.path, 64, { false }, observation, false) { }
            assertFalse(result.failedListings)
            assertEquals(ListingState.COMPLETE, observation.listings[root.path])
            assertEquals(ListingState.COMPLETE, fs.scanListings(listOf(root.path)) { false }.getValue(root.path).state)
            var incomplete = false
            assertEquals(1, fs.list(root.path) { incomplete = true }!!.size)
            assertTrue("Ordinary listings must still report omitted entries to callers", incomplete)
        }
    }

    @Test fun wholeSystemScanPrunesKernelTreesButExplicitScopesStillScanThem() {
        val wholeRecords = listOf("drwxr-xr-x|0|1700000000|/proc",
            "drwxr-xr-x|0|1700000000|/sys", "drwxr-xr-x|0|1700000000|/dev",
            "-rw-r--r--|3|1700000000|/data-file").joinToString("\\0", postfix = "\\0")
        PrivilegedShell(PrivilegedLauncher { command ->
            if (command == null) JvmPrivilegedProcess(ProcessBuilder("/bin/sh").start()) else {
                val whole = "find -H '/' " in command
                assertEquals(whole, "-prune" in command)
                if (whole) SYSTEM_SCAN_SKIPS.forEach { assertTrue("-path '$it'" in command) }
                val records = if (whole) wholeRecords else "-rw-r--r--|3|1700000000|/proc/item\\0"
                JvmPrivilegedProcess(ProcessBuilder("/bin/sh", "-c", "printf '%b' ${PrivilegedShell.quote(records)}").start())
            }
        }).use { shell ->
            val fs = PrivilegedFs(shell)
            val whole = Observed()
            val result = fs.walk("/", 64, { false }, whole, false) { }
            assertFalse(result.limited)
            assertFalse(result.failedListings)
            assertEquals(ListingState.COMPLETE, whole.listings["/"])
            SYSTEM_SCAN_SKIPS.forEach { assertEquals(ListingState.UNREADABLE, whole.listings[it]) }
            assertEquals(4, whole.entries.size)
            val explicit = Observed()
            assertFalse(fs.walk("/proc", 64, { false }, explicit, false) { }.failedListings)
            assertEquals(ListingState.COMPLETE, explicit.listings["/proc"])
            assertEquals("/proc/item", explicit.entries.single().second.path)
        }
    }

    private fun syntheticWalk(root: File, records: String, errors: List<String>, code: Int,
        verify: (com.twig.core.TreeWalkResult, Observed) -> Unit,
    ) {
        syntheticScan(records, errors, code) { privileged ->
            val observation = Observed()
            verify(privileged.walk(root.path, 64, { false }, observation, false) { }, observation)
        }
    }

    private fun syntheticScan(records: String, errors: List<String>, code: Int, verify: (PrivilegedFs) -> Unit) {
        val script = "printf '%b' ${PrivilegedShell.quote(records)}\n" +
            errors.joinToString("\n") { "printf '%s\\n' ${PrivilegedShell.quote(it)} >&2" } + "\nexit $code"
        val launcher = PrivilegedLauncher { command ->
            JvmPrivilegedProcess(if (command == null) ProcessBuilder("/bin/sh").start()
                else ProcessBuilder("/bin/sh", "-c", script).start())
        }
        PrivilegedShell(launcher).use { shell -> verify(PrivilegedFs(shell)) }
    }

}
