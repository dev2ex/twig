package com.twig.fs.smb

import com.twig.core.edit.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

/** Opt in only against disposable shares; runs the production JVM/JNI/library stack. */
class SmbSelectiveLiveTest {
    @Test fun smb3SelectiveEditor() = roundTrip(System.getenv("TWIG_SMB_EDIT_TEST_HOST"))
    @Test fun smb2SelectiveEditor() = roundTrip(System.getenv("TWIG_SMB_EDIT_TEST_HOST_2"))
    private fun roundTrip(host: String?) {
        assumeTrue(!host.isNullOrBlank())
        val fs = SmbFileSystem(SmbConfig(host!!, System.getenv("TWIG_SMB_EDIT_TEST_SHARE") ?: "edit",
            System.getenv("TWIG_SMB_EDIT_TEST_USER") ?: "editor", System.getenv("TWIG_SMB_EDIT_TEST_PASSWORD") ?: "fixture-pass"))
        val dir = fs.mkdir(fs.root(), "twig-editor-${UUID.randomUUID()}")
        val scratch = Files.createTempDirectory("twig-smb-editor-").toFile()
        try {
            val initial = ByteArray(1024 * 1024 + 17) { (it % 251).toByte() }
            val file = fs.createFile(dir, "selective.bin")
            fs.openOutput(file).use { it.write(initial) }
            fs.openRandomWrite(file).use { assertEquals(initial.size.toLong(), it.length()) }
            assertArrayEquals(initial, fs.openInput(file).use { it.readBytes() })
            RemoteEditFile(fs, fs.stat(file.path)!!, scratch).use { remote ->
                EditSpool(scratch).use { history -> EditSpool(scratch).use { added ->
                    val original = PreservedReader(remote, history)
                    val doc = ByteDocument(original, added)
                    fun save() {
                        val plan = SavePlan.between(doc.savedSnapshot(), doc.snapshot())
                        assertFalse(remote.prefersReplacement(plan))
                        assertTrue(remote.saveInPlace(original, doc.snapshot(), plan, remote.stamp(), scratch).stableStorage)
                        doc.markSaved(doc.snapshot())
                    }
                    doc.replace(700000, 4, byteArrayOf(1, 2, 3, 4)); save()
                    assertArrayEquals(initial.copyOf().also { byteArrayOf(1, 2, 3, 4).copyInto(it, 700000) }, fs.openInput(file).use { it.readBytes() })
                    doc.replace(doc.size, 0, byteArrayOf(8, 9)); save()
                    assertEquals(initial.size + 2L, fs.stat(file.path)!!.size)
                    doc.replace(doc.size - 1000, 1000, byteArrayOf()); save()
                    assertEquals(initial.size - 998L, fs.stat(file.path)!!.size)
                    doc.replace(doc.size - 100, 0, byteArrayOf(6, 7)); save()
                    while (doc.undo()) save()
                    assertArrayEquals(initial, fs.openInput(file).use { it.readBytes() })
                    assertEquals(1, fs.list(dir).size)
                } }
            }
        } finally {
            fs.list(dir).forEach { fs.delete(it) }; fs.delete(dir); fs.disconnect(); scratch.deleteRecursively()
        }
    }
}
