package com.twig.fs.smb

import com.twig.core.XFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbCapacityEntryTest {
    @Test fun configuredShareShowsCapacityOnlyAtRoot() {
        val fs = SmbFileSystem(SmbConfig(host = "server", share = "share/folder"))
        assertTrue(fs.isCapacityEntry(fs.root()))
        assertFalse(fs.isCapacityEntry(XFile(fs.scheme, "/child", isDir = true)))
    }

    @Test fun legacyBackendUsesTheSameCapacityRows() {
        val share = Smb1FileSystem(SmbConfig(host = "server", share = "share/folder"))
        val server = Smb1FileSystem(SmbConfig(host = "server"))
        assertTrue(share.isCapacityEntry(share.root()))
        assertFalse(share.isCapacityEntry(XFile(share.scheme, "/child", isDir = true)))
        assertFalse(server.isCapacityEntry(server.root()))
        assertTrue(server.isCapacityEntry(XFile(server.scheme, "/share", isDir = true)))
        assertFalse(server.isCapacityEntry(XFile(server.scheme, "/share/folder", isDir = true)))
    }

    @Test fun wholeServerShowsCapacityOnSharesOnly() {
        val fs = SmbFileSystem(SmbConfig(host = "server"))
        assertFalse(fs.isCapacityEntry(fs.root()))
        assertTrue(fs.isCapacityEntry(XFile(fs.scheme, "/share", isDir = true)))
        assertFalse(fs.isCapacityEntry(XFile(fs.scheme, "/share", isDir = false)))
        assertFalse(fs.isCapacityEntry(XFile(fs.scheme, "/share/folder", isDir = true)))
    }
}
