package com.twig.fs.local

import org.junit.Assert.*
import org.junit.Test

class DirectoryIdentityTest {
    private fun mount(device: String, root: String, path: String, type: String = "f2fs") =
        "10 1 $device $root $path rw - $type /dev/test rw"
    private val mounts = listOf(mount("254:1","/","/data"),
        mount("254:1","/data","/data/user/0"),mount("254:1","/media","/mnt/pass/emulated"),
        mount("0:9","/","/storage/emulated","fuse"),mount("0:9","/","/mnt/user/0/emulated","fuse"),
        mount("0:9","/","/mnt/installer/0/emulated","fuse"))

    @Test fun systemRootExcludesSharedStorageAndEveryMountedUsbOrSdViewOnlyForRootScans() {
        val identity=DirectoryIdentity.fromMountInfo(mounts+listOf(
            mount("8:1","/","/usb"),mount("8:1","/","/storage/USB"),mount("8:1","/","/mnt/media_rw/USB"),
            "20 1 8:2 / /custom-sd rw - exfat /dev/block/vold/public:8,2 rw"),true)
        val excluded=identity.storageExclusions("/")
        for(path in listOf("/data/media","/storage","/mnt/media_rw","/mnt/pass/emulated","/mnt/user/0/emulated","/usb","/custom-sd")) {
            assertTrue("Missing excluded volume route: $path",path in excluded)
        }
        assertFalse("Application data is still scanned","/data" in excluded)
        for(root in listOf("/data/media/0","/storage/emulated/0","/storage/USB","/usb","/custom-sd")) {
            assertTrue("Explicit volume scans must remain available",identity.storageExclusions(root).isEmpty())
        }
        assertTrue(DirectoryIdentity.EMPTY.storageExclusions("/").containsAll(listOf("/data/media","/storage","/mnt/media_rw")))
    }

    @Test fun bindMountsUseTheDeviceAndRootWhileFuseNeedsVerifiedBacking() {
        val plain=DirectoryIdentity.fromMountInfo(mounts)
        assertEquals("/data/data/pkg",plain.resolve("/data/user/0/pkg"))
        assertEquals("/storage/emulated/0/DCIM",plain.resolve("/mnt/user/0/emulated/0/DCIM"))
        assertEquals("/storage/emulated/0",plain.resolve("/storage/emulated/0"))
        val bridged=DirectoryIdentity.fromMountInfo(mounts,true)
        assertEquals("/data/media/0/DCIM",bridged.resolve("/mnt/user/0/emulated/0/DCIM"))
        assertEquals("/data/media/0/DCIM",bridged.resolve("/storage/emulated/0/DCIM"))
        assertEquals("/storage/emulated-other",bridged.resolve("/storage/emulated-other"))
    }

    @Test fun oneAccessibleViewRemainsWhenTheTargetIsOutsideTheScan() {
        val identity=DirectoryIdentity.fromMountInfo(mounts,true)
        val pruned=identity.exclusions("/mnt") { it }
        assertTrue("/mnt/installer/0/emulated" in pruned)
        assertTrue("/mnt/user/0/emulated" in pruned)
        assertFalse("/mnt/pass/emulated" in pruned)
        assertTrue(identity.exclusions("/storage/emulated/0") { it }.isEmpty())
        assertTrue(identity.exclusions("/") { emptySet() }.isEmpty())
    }

    @Test fun uniqueNestedDevicesAndOvermountsPreventFalseEquivalence() {
        val identity=DirectoryIdentity.fromMountInfo(listOf(mount("1:1","/","/data"),
            mount("1:1","/view","/mirror"),mount("2:1","/","/mirror/disk")))
        assertEquals("/mirror/file",identity.resolve("/mirror/file"))
        val overmounted=DirectoryIdentity.fromMountInfo(listOf(mount("1:1","/","/data"),
            mount("1:1","/old","/saved"),mount("2:1","/","/data/old")))
        assertEquals("/saved/file",overmounted.resolve("/saved/file"))
    }

    @Test fun verifiedFuseBackingStillKeepsViewsWithDistinctNestedMountsSeparate() {
        for (path in listOf("/storage/emulated/0/disk","/data/media/0/disk")) {
            val identity=DirectoryIdentity.fromMountInfo(mounts+mount("9:9","/",path),true)
            assertEquals("/storage/emulated/0/file",identity.resolve("/storage/emulated/0/file"))
        }
    }

    @Test fun nestedOvermountsOnThePreferredSideAlsoPreventMergingTheViews() {
        val identity=DirectoryIdentity.fromMountInfo(listOf(mount("1:1","/","/data"),
            mount("1:1","/view","/mirror"),mount("2:1","/","/data/view/disk")))
        assertEquals("/mirror/file",identity.resolve("/mirror/file"))
    }

    @Test fun nestedBindRootsNeedEquivalentViewsRatherThanOnlyTheSameDevice() {
        val identity=DirectoryIdentity.fromMountInfo(listOf(mount("1:1","/","/data"),
            mount("1:1","/view","/mirror"),mount("1:1","/different","/mirror/child")))
        assertEquals("/mirror/file",identity.resolve("/mirror/file"))
        assertEquals("/data/different/file",identity.resolve("/mirror/child/file"))
    }
}
