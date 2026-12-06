package com.twig.fs.local

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import com.twig.fs.local.priv.PrivilegedShell
import com.twig.fs.local.priv.SuLauncher

class SystemScanPolicyTest {
    private fun mount(device: String, root: String, path: String, type: String = "f2fs") =
        "10 1 $device $root $path rw - $type /dev/test rw"

    @Test fun kernelMountsAreSkippedWithoutDroppingTemporaryOrRealFileSystems() {
        val result = systemScanSkips("/") { listOf(
            mount("1:1", "/", "/config", "configfs"), mount("1:2", "/", "/tmp", "tmpfs"),
            mount("1:3", "/", "/data"), mount("1:4", "/", "/mnt/disk", "ext4")) }
        assertEquals(SYSTEM_SCAN_SKIPS + "/config", result)
    }

    @Test fun aliasesUseDeviceAndFileSystemRootRatherThanDirectoryNames() {
        val result = systemScanSkips("/") { listOf(
            mount("2:1", "/", "/data"), mount("2:1", "/data", "/data/user/0"),
            mount("2:1", "/data", "/data_mirror/data_ce/null/0"),
            mount("2:1", "/user", "/data_mirror/data_ce/null"),
            mount("3:1", "/", "/storage/emulated", "fuse"),
            mount("3:1", "/", "/mnt/user/0/emulated", "fuse"),
            mount("4:1", "/", "/mnt/unique", "ext4")) }
        assertEquals(SYSTEM_SCAN_SKIPS + setOf("/data/user/0", "/data_mirror/data_ce/null", "/mnt/user/0/emulated"), result)
    }

    @Test fun overmountedOriginalLocationKeepsTheOnlyAccessibleAlias() {
        val result = systemScanSkips("/") { listOf(mount("2:1", "/", "/data"),
            mount("2:1", "/old", "/saved"), mount("3:1", "/", "/data/old", "ext4")) }
        assertFalse("Original bytes are hidden by another device", "/saved" in result)
    }

    @Test fun uniqueNestedDisksPreventPruningTheContainingAlias() {
        val result = systemScanSkips("/") { listOf(mount("2:1", "/", "/data"),
            mount("2:1", "/alias", "/mirror"), mount("3:1", "/", "/mirror/disk", "ext4")) }
        assertFalse("A unique nested mount must remain reachable", "/mirror" in result)
        assertFalse("A unique disk must remain reachable", "/mirror/disk" in result)
    }

    @Test fun versionedApexAliasesPreferTheStableMountAndDecodeEscapedPaths() {
        val result = systemScanSkips("/") { listOf(mount("2:1", "/", "/apex/runtime@123", "erofs"),
            mount("2:1", "/", "/apex/runtime", "erofs"), mount("3:1", "/", "/disk"),
            mount("3:1", "/folder\\040name", "/mirror\\040folder")) }
        assertTrue("/apex/runtime@123" in result)
        assertTrue("/mirror folder" in result)
        assertFalse("/apex/runtime" in result)
    }

    @Test fun explicitScopesDoNotReadMountsOrPruneTheirContents() {
        assertTrue(systemScanSkips("/proc") { error("No mount query for an explicit scope") }.isEmpty())
        assertEquals(SYSTEM_SCAN_SKIPS, systemScanSkips("/") { throw java.io.IOException("Denied") })
    }

    @Test fun inaccessibleOriginalDirectoriesKeepTheirAlternateViews() {
        val result = systemScanSkips("/", accessible = { emptySet() }) {
            listOf(mount("2:1", "/", "/data"), mount("2:1", "/data", "/mirror"))
        }
        assertFalse("An inaccessible original is not a replacement for a readable alias", "/mirror" in result)
    }

    @Test fun findPrunesOnlyTheLiteralMountPathWhenItContainsPatternCharacters() {
        val root = Files.createTempDirectory("mount-pattern").toFile()
        try {
            val skipped = File(root, "disk[1]*?\\view").apply { mkdir() }
            val hidden = File(skipped, "hidden").apply { writeText("x") }
            val kept = File(root, "disk1-any-view").apply { mkdir() }
            val visible = File(kept, "visible").apply { writeText("x") }
            PrivilegedShell(SuLauncher("/bin/sh")).use { shell ->
                val command = "exec find -H ${PrivilegedShell.quote(root.path)} -mindepth 1 -printf '%p\\0' " +
                    "-path ${PrivilegedShell.quote(literalFindPath(skipped.path))} -prune"
                val paths = shell.openInput(command).use { String(it.readBytes()).split('\u0000') }
                assertTrue(skipped.path in paths)
                assertFalse(hidden.path in paths)
                assertTrue(visible.path in paths)
            }
        } finally { root.deleteRecursively() }
    }
}
