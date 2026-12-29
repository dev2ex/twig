package com.twig.app

import org.junit.Assert.*
import org.junit.Test

class DavCloudTest {
    @Test fun preservesInstallationPathAndEncodesUserOnce() {
        assertEquals("https://host:8443/a%20b/remote.php/dav/files/A%20B%23%25",
            DavCloud.endpoint("https://host:8443/a%20b/", "A B#%"))
        assertEquals("https://host/remote.php/dav/files/alice",
            DavCloud.endpoint("https://host", "alice"))
    }

    @Test fun rejectsAmbiguousRootsAndInvalidUsers() {
        for (url in listOf("https://user:pass@host", "https://host/?a", "https://host/#b",
            "https://host/remote.php/dav/files/a", "ftp://host")) {
            assertNull(DavCloud.serverRoot(url))
        }
        for (user in listOf("", "..", ".", "a/b", "a\\b")) assertFalse(DavCloud.validUser(user))
    }

    @Test fun accountsAndProvidersHaveSeparateIdentities() {
        val a = SavedConnection("cloud", "https://host", domain = "nextcloud", user = "alice")
        val b = a.copy(domain = "owncloud")
        assertTrue(a.isDavCloud)
        assertTrue(b.isDavCloud)
        assertEquals("alice@host", a.displayLabel())
        assertNotEquals(a.label(), b.label())
        assertNotEquals(a.label(), a.copy(user = "bob").label())
        assertEquals(a.label(), a.copy(password = "changed").label())
    }
}
