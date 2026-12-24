package com.twig.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The stored order of connections **is** the order the sidebar lists servers in
 * ([com.twig.app.ui.pane.PaneViewModel.addGroup] walks `ConnectionStore.all` as-is), so a
 * write that only updates a field must never move the row.
 *
 * The incident (reported 2026-09-09): after importing a config backup, expanding the
 * first or second server moved it to the bottom of the group. The backup deliberately
 * exports `token` / `userId` / `hostKey` empty, so the *first* expansion of every server
 * writes those back ([Connections.rememberAuth] / `rememberHostKey`) — and `save` was
 * "drop the old entry, append the new one", which reordered the list behind the user's
 * back. Nothing about expanding a server is supposed to be persistent state at all.
 */
@RunWith(RobolectricTestRunner::class)
class ConnectionStoreOrderTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private fun conn(host: String) = SavedConnection(type = "jellyfin", host = "http://$host", user = "u")

    private fun labels() = ConnectionStore.all(ctx).map { it.host }

    @Test
    fun `old SMB connections keep the default dialect and legacy mode round trips`() {
        val smb = SavedConnection(type = "smb", host = "nas", share = "Public")
        val oldJson = smb.toJson().apply { remove("smb1") }
        assertFalse(SavedConnection.fromJson(oldJson).smb1)
        val legacy = smb.copy(smb1 = true)
        ConnectionStore.save(ctx, legacy)
        assertEquals(legacy, ConnectionStore.all(ctx).last())
        assertEquals("dialect changes keep the existing tree and favorite paths", smb.label(), legacy.label())
    }

    @Before
    fun setup() {
        ctx.getSharedPreferences(ConnectionStore.FILE, Application.MODE_PRIVATE).edit().clear().apply()
        ConnectionStore.replaceAll(ctx, listOf(conn("a"), conn("b"), conn("c")))
    }

    @Test
    fun `SMB domain stays optional while saved authentication domains are preserved`() {
        val smb = SavedConnection(type = "smb", host = "nas", smb1 = true)
        assertEquals("", smb.domain)
        for (domain in listOf("WORKGROUP", "EXAMPLE", "")) {
            ConnectionStore.save(ctx, smb.copy(domain = domain))
            assertEquals(domain, ConnectionStore.all(ctx).last().domain)
        }
        assertEquals("WORKGROUP", SavedConnection.fromJson(smb.toJson().apply { remove("domain") }).domain)
    }

    @Test
    fun `writing a token back keeps the server where it was`() {
        // What the first expansion of the second server does
        ConnectionStore.save(ctx, ConnectionStore.all(ctx)[1].copy(token = "t", userId = "uid"))
        assertEquals(listOf("http://a", "http://b", "http://c"), labels())
        assertEquals("t", ConnectionStore.all(ctx)[1].token)
    }

    @Test
    fun `reordering media servers keeps other groups in place and retains a token write`() {
        val jellyfin = conn("jellyfin")
        val emby = conn("emby").copy(type = "emby")
        val smb = SavedConnection(type = "smb", host = "nas")
        ConnectionStore.replaceAll(ctx, listOf(jellyfin, smb, emby))

        val updated = emby.copy(token = "latest", userId = "uid")
        ConnectionStore.save(ctx, updated)
        ConnectionStore.reorder(ctx, listOf(emby.label(), jellyfin.label()))

        assertEquals(listOf(updated, smb, jellyfin), ConnectionStore.all(ctx))
        ConnectionStore.save(ctx, jellyfin.copy(token = "new"))
        assertEquals(listOf(emby.host, smb.host, jellyfin.host), labels())
    }

    @Test
    fun `a genuinely new connection still goes to the end`() {
        ConnectionStore.save(ctx, conn("d"))
        assertEquals(listOf("http://a", "http://b", "http://c", "http://d"), labels())
    }

    @Test
    fun `editing a server keeps its slot even when the label changes`() {
        // Renaming the host rewrites label(), so this cannot match on the new label
        val old = ConnectionStore.all(ctx)[0]
        ConnectionStore.replace(ctx, old, old.copy(host = "http://a2"))
        assertEquals(listOf("http://a2", "http://b", "http://c"), labels())
    }

    @Test
    fun `an edit that collides with another entry drops the other one`() {
        // Editing "a" into "c" leaves one connection, and it stays in a's slot
        val old = ConnectionStore.all(ctx)[0]
        ConnectionStore.replace(ctx, old, old.copy(host = "http://c"))
        assertEquals(listOf("http://c", "http://b"), labels())
    }
}
