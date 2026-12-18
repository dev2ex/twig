package com.twig.app.secure

import com.twig.app.share.ShareStore

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.DirectoryView
import com.twig.app.DirectoryViewStore
import com.twig.app.Prefs
import com.twig.app.SavedConnection
import com.twig.app.SortSpec
import com.twig.core.XFile
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream

/**
 * Export / import of config backups.
 *
 * The one thing that matters most is **it still works on a different device**: the local
 * ciphertext is encrypted with the Keystore key and cannot be decrypted on another
 * machine, so export must first decrypt to plaintext and then re-encrypt with the export
 * password. "Switching devices" in these tests means clearing all SharedPreferences and
 * swapping in a fresh DEK — equivalent to installing a new app on a real device.
 */
@RunWith(RobolectricTestRunner::class)
class BackupTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private object MemoryWrapper : Secrets.Wrapper {
        var key: ByteArray? = null
        override fun wrap(dek: ByteArray): String { key = dek.copyOf(); return "mem" }
        override fun unwrap(blob: String): ByteArray? = key?.copyOf()
        override fun available() = true
    }

    @Before
    fun setUp() {
        MemoryWrapper.key = null
        Secrets.wrapper = MemoryWrapper
        Secrets.reset(ctx)
        wipeAll()
        seed()
    }

    @After
    fun tearDown() {
        Secrets.wrapper = Secrets.AndroidKeystore
    }

    /** Sets up an "old phone": one SMB connection, one archive password, one boolean preference. */
    private fun seed() {
        ConnectionStore.save(
            ctx,
            SavedConnection(
                type = "smb", host = "10.0.0.1", share = "public", user = "vale",
                password = "s3cret-smb", name = "Home NAS",
                token = "stale-token", hostKey = "SHA256:abcdef", smb1 = true,
            ),
        )
        Prefs.setArchivePassword(ctx, "/sdcard/x.zip", "zip-pw")
        Prefs.setThumbs(ctx, true)
    }

    @Test
    fun `SAF only sharing stays off the LAN after restore`() {
        ShareStore.save(ctx, ShareStore.load(ctx).copy(lan = false, saf = true, safReadOnly = false))
        val raw = export(null)
        freshDevice()
        Backup.import(ctx, raw, null)
        assertFalse(ShareStore.load(ctx).lan)
        assertTrue(ShareStore.load(ctx).saf)
        assertFalse(ShareStore.load(ctx).safReadOnly)
    }

    @Test
    fun `permission format choice survives configuration backup`() {
        assertTrue(Prefs.unixPermissionsOctal(ctx))
        Prefs.setUnixPermissionsOctal(ctx, false)
        val raw = export(null)
        freshDevice()
        assertTrue(Prefs.unixPermissionsOctal(ctx))
        Backup.import(ctx, raw, null)
        assertFalse(Prefs.unixPermissionsOctal(ctx))
    }

    @Test
    fun `remembered PDF passwords are encrypted and survive backup on another device`() {
        val key = "file:/sdcard/secret.pdf"
        Prefs.setPdfPassword(ctx, key, "pdf-secret")
        val stored = ctx.getSharedPreferences(Prefs.FILE_PDF_PW, Context.MODE_PRIVATE).getString(key, null)!!
        assertTrue(stored.startsWith(Secrets.PREFIX))
        assertEquals("pdf-secret", Prefs.pdfPassword(ctx, key))
        val raw = export("backup-secret".toCharArray())
        freshDevice()
        assertEquals(null, Prefs.pdfPassword(ctx, key))
        Backup.import(ctx, raw, "backup-secret".toCharArray())
        assertEquals("pdf-secret", Prefs.pdfPassword(ctx, key))
        val restored = ctx.getSharedPreferences(Prefs.FILE_PDF_PW, Context.MODE_PRIVATE).getString(key, null)!!
        assertTrue(restored.startsWith(Secrets.PREFIX))
        assertFalse(stored == restored)
        Prefs.setPdfPassword(ctx, key, null)
        assertEquals(null, Prefs.pdfPassword(ctx, key))
    }

    private fun wipeAll() {
        listOf(
            "twig_connections", "twig_prefs", "twig_archive_pw", "twig_restic_pw", Prefs.FILE_PDF_PW,
            "twig_share", "twig_favorites", "twig_secure", DirectoryViewStore.FILE,
        ).forEach { ctx.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
    }

    private fun export(pw: CharArray?): ByteArray =
        ByteArrayOutputStream().also { Backup.export(ctx, it, pw) }.toByteArray()

    @Test
    fun `directory sorting and view overrides survive backup on another device`() {
        val dir = XFile("file", "/storage/emulated/0/Pictures", isDir = true)
        val view = DirectoryView(SortSpec(reversed = true), 2, sortRecursive = true, viewRecursive = true)
        DirectoryViewStore.save(ctx, dir, view)
        val raw = export(null)
        freshDevice()
        assertTrue(DirectoryViewStore.load(ctx).isEmpty())
        Backup.import(ctx, raw, null)
        assertEquals(view, DirectoryViewStore.get(DirectoryViewStore.load(ctx), dir))
    }

    /** Switching devices: the config is entirely gone, and the DEK is a fresh one too. */
    private fun freshDevice() {
        wipeAll()
        Secrets.lock()
        MemoryWrapper.key = null
    }

    @Test
    fun `an unencrypted export is plain JSON - any text editor can open it`() {
        val raw = export(null)
        assertEquals('{'.code.toByte(), raw[0])
        assertFalse(Backup.isEncrypted(raw))
        val o = JSONObject(String(raw, Charsets.UTF_8))
        assertEquals(1, o.getInt("twigbak"))
        assertTrue("unencrypted means plaintext, the password is visible - that is exactly what the warning text says", String(raw).contains("s3cret-smb"))
    }

    @Test
    fun `no plaintext at all is visible in an encrypted export`() {
        val raw = export("export-pw".toCharArray())
        assertTrue(Backup.isEncrypted(raw))
        val text = String(raw, Charsets.ISO_8859_1)
        assertFalse(text.contains("s3cret-smb"))
        assertFalse(text.contains("zip-pw"))
        assertFalse("even the hostname must not leak", text.contains("10.0.0.1"))
    }

    /** ★ The whole reason this feature exists: switch phones, and the password really still works. */
    @Test
    fun `after importing an encrypted backup on a different device, the password comes back unchanged`() {
        val raw = export("export-pw".toCharArray())
        freshDevice()
        assertTrue("first confirm the switch was really clean", ConnectionStore.all(ctx).isEmpty())

        val r = Backup.import(ctx, raw, "export-pw".toCharArray())
        assertEquals(1, r.connections)

        val c = ConnectionStore.all(ctx).single()
        assertEquals("s3cret-smb", c.password)
        assertEquals("Home NAS", c.name)
        assertTrue("legacy dialect selection survives a backup on another device", c.smb1)
        assertEquals("zip-pw", Prefs.archivePassword(ctx, "/sdcard/x.zip"))
        assertTrue(Prefs.thumbs(ctx))
    }

    @Test
    fun `an unencrypted backup can be imported too`() {
        val raw = export(null)
        freshDevice()
        Backup.import(ctx, raw, null)
        assertEquals("s3cret-smb", ConnectionStore.all(ctx).single().password)
    }

    /** What is stored on disk after import is still ciphertext - encrypted with the new device's own DEK, not the one from the backup. */
    @Test
    fun `after import, the local store holds ciphertext, not plaintext`() {
        val raw = export("export-pw".toCharArray())
        freshDevice()
        Backup.import(ctx, raw, "export-pw".toCharArray())

        val stored = ctx.getSharedPreferences("twig_connections", Context.MODE_PRIVATE).getString("list", "")!!
        assertFalse("if importing flattens it straight to plaintext, the whole encrypted store was pointless", stored.contains("s3cret-smb"))
        assertTrue(stored.contains(Secrets.PREFIX))
    }

    @Test
    fun `a wrong password reports BadPassword, not a format error`() {
        val raw = export("right".toCharArray())
        freshDevice()
        try {
            Backup.import(ctx, raw, "wrong".toCharArray())
            throw AssertionError("should have thrown BadPassword")
        } catch (e: Backup.BadPassword) {
            // expected
        }
    }

    /**
     * ★ The plaintext header must be tamper-proof. scrypt's N/r/p and salt participate in
     * both **key derivation** and **GCM's AAD**, so anyone who tries to lower N from
     * 32768 to cut cracking cost only ends up with a file that can never be decrypted
     * again.
     *
     * Changed here to 16384 (a legal power of two, scrypt can actually run with it)
     * rather than 1 — the latter is an illegal parameter that BouncyCastle rejects
     * outright, which would only test "parameter validation", not "tampering makes it
     * undecryptable".
     */
    @Test
    fun `tampering with the scrypt parameters in the file header makes the file undecryptable`() {
        val raw = export("export-pw".toCharArray())
        // N is the first int (big-endian) after the magic: 32768 -> 16384
        raw[8] = 0; raw[9] = 0; raw[10] = 0x40; raw[11] = 0
        freshDevice()
        try {
            Backup.import(ctx, raw, "export-pw".toCharArray())
            throw AssertionError("a tampered file should not be decryptable")
        } catch (e: Backup.BadPassword) {
            // expected: to the user it is just "this file can't be used", no distinction
            // between corrupted and wrong password
        }
    }

    /**
     * ★ The KDF runs before the tag can be checked, so an absurd cost in a crafted file must
     * be refused before scrypt starts. BouncyCastle rejects an N that overflows by itself,
     * but not a large p within its own bound (p < 2^31 / (128·r·8), ~209k at r = 8): time grows
     * linearly with p, and p = 196608 at our N is hours of CPU
     * spent on a file that was never going to open. (Verified: the old code hangs here.)
     */
    @Test
    fun `an absurd scrypt cost in the header is refused up front`() {
        val raw = export("export-pw".toCharArray())
        raw[8] = 0x40; raw[9] = 0; raw[10] = 0; raw[11] = 0 // N = 2^30
        freshDevice()
        val started = System.nanoTime()
        try {
            Backup.import(ctx, raw, "export-pw".toCharArray())
            throw AssertionError("should have been refused")
        } catch (e: Backup.BadFormat) {
            assertTrue("refused before any real work", System.nanoTime() - started < 2_000_000_000L)
        }
        // p = 196608 with the file's normal N and r: legal for scrypt, and ruinous
        val raw2 = export("export-pw".toCharArray())
        raw2[16] = 0; raw2[17] = 0x03; raw2[18] = 0; raw2[19] = 0
        val started2 = System.nanoTime()
        try {
            Backup.import(ctx, raw2, "export-pw".toCharArray())
            throw AssertionError("should have been refused")
        } catch (e: Backup.BadFormat) {
            // The old code "failed" here too, but only after allocating p × 1 KiB and dying of
            // OOM (5 s on the test JVM); refusing up front takes no time at all.
            assertTrue(System.nanoTime() - started2 < 2_000_000_000L)
        }
    }

    @Test
    fun `scrypt parameter bounds`() {
        assertTrue(Backup.scryptParamsOk(Secrets.SCRYPT_N, Secrets.SCRYPT_R, Secrets.SCRYPT_P))
        assertTrue(Backup.scryptParamsOk(1 shl 20, 16, 4))
        for ((n, r, p) in listOf(
            Triple(1 shl 21, 8, 1), Triple(30000, 8, 1), Triple(1, 8, 1), Triple(0, 8, 1),
            Triple(32768, 0, 1), Triple(32768, 17, 1), Triple(32768, 8, 0), Triple(32768, 8, 5),
            Triple(Int.MIN_VALUE, 8, 1),
        )) {
            assertFalse("$n/$r/$p", Backup.scryptParamsOk(n, r, p))
        }
    }

    /** Changing even a single byte of the ciphertext body makes it undecryptable - that is exactly what GCM's tag guards against. */
    @Test
    fun `tampering with the ciphertext makes the file undecryptable`() {
        val raw = export("export-pw".toCharArray())
        raw[raw.size - 20] = (raw[raw.size - 20] + 1).toByte()
        freshDevice()
        try {
            Backup.import(ctx, raw, "export-pw".toCharArray())
            throw AssertionError("tampered ciphertext should not be decryptable")
        } catch (e: Backup.BadPassword) {
            // expected
        }
    }

    @Test
    fun `something that is not a backup file reports BadFormat`() {
        try {
            Backup.import(ctx, "hello world".toByteArray(), null)
            throw AssertionError("should have thrown BadFormat")
        } catch (e: Backup.BadFormat) {
            // expected
        }
    }

    /**
     * The token is bound to become invalid on a different device - carrying it over would
     * only make the first connection hit a 401 before logging in again; hostKey is SFTP's
     * TOFU fingerprint, and moving it over directly would bypass the "first connection
     * must be verified" safeguard entirely.
     */
    @Test
    fun `the token and hostKey are not included in the backup`() {
        val text = String(export(null), Charsets.UTF_8)
        assertFalse(text.contains("stale-token"))
        assertFalse(text.contains("SHA256:abcdef"))
    }

    /**
     * ★ Secrets' own DEK must never be exported: it is key material wrapped by the
     * Keystore, cannot be decrypted on a different device, and has no reason to ever
     * leave this machine.
     */
    @Test
    fun `the DEK is not included in the backup`() {
        val o = JSONObject(String(export(null), Charsets.UTF_8))
        val prefs = o.getJSONObject("prefs")
        assertFalse("twig_secure is not on the export whitelist", prefs.has("twig_secure"))
    }

    /**
     * SharedPreferences values have six types. Writing them back with the type
     * information lost makes `getBoolean` throw ClassCastException — the symptom is "the
     * settings page crashes the moment it opens after import".
     */
    @Test
    fun `preference types survive export and import unchanged`() {
        val sp = ctx.getSharedPreferences("twig_prefs", Context.MODE_PRIVATE)
        sp.edit().putBoolean("b", true).putInt("i", 42).putLong("l", 7L)
            .putFloat("f", 1.5f).putString("s", "x")
            .putStringSet("ss", setOf("a", "b")).commit()

        Prefs.setPaneLayout(ctx, Prefs.PANE_LAYOUT_DUAL)
        val raw = export(null)
        freshDevice()
        Backup.import(ctx, raw, null)
        assertEquals(Prefs.PANE_LAYOUT_DUAL, Prefs.paneLayout(ctx))

        val back = ctx.getSharedPreferences("twig_prefs", Context.MODE_PRIVATE)
        assertEquals(true, back.getBoolean("b", false))
        assertEquals(42, back.getInt("i", 0))
        assertEquals(7L, back.getLong("l", 0))
        assertEquals(1.5f, back.getFloat("f", 0f), 0.0001f)
        assertEquals("x", back.getString("s", null))
        assertEquals(setOf("a", "b"), back.getStringSet("ss", null))
    }

    /**
     * Import is a **merge**: a connection already present on the new machine must be
     * kept. A backup is "bring over what was on that machine", not "turn this machine
     * into that one" — if the latter were a mistake there would be no way back.
     */
    @Test
    fun `import merges, it does not delete connections already on this device`() {
        val raw = export(null)
        freshDevice()
        ConnectionStore.save(
            ctx,
            SavedConnection(type = "ftp", host = "192.168.1.2", user = "u", password = "local-only"),
        )

        Backup.import(ctx, raw, null)

        val all = ConnectionStore.all(ctx)
        assertEquals(2, all.size)
        assertEquals("local-only", all.first { it.type == "ftp" }.password)
        assertEquals("s3cret-smb", all.first { it.type == "smb" }.password)
    }

    /** The keyPath in the backup is an absolute path on that other device, which does not exist here, and must be relocated by file name. */
    @Test
    fun `the private key travels with the backup, keyPath is relocated to this device`() {
        val old = java.io.File(ctx.filesDir, "keys").apply { mkdirs() }
        java.io.File(old, "id_ed25519").writeText("-----BEGIN OPENSSH PRIVATE KEY-----\n")
        ConnectionStore.save(
            ctx,
            SavedConnection(
                type = "sftp", host = "h", port = 22, user = "u",
                keyPath = "/data/user/0/com.twig.app/files/keys/id_ed25519",
            ),
        )
        val raw = export(null)

        freshDevice()
        java.io.File(old, "id_ed25519").delete()

        val r = Backup.import(ctx, raw, null)
        assertEquals(1, r.keys)
        val c = ConnectionStore.all(ctx).first { it.type == "sftp" }
        assertTrue("the path must point to a file that really exists on this device", java.io.File(c.keyPath).exists())
        assertTrue(java.io.File(c.keyPath).readText().startsWith("-----BEGIN"))
    }
}
