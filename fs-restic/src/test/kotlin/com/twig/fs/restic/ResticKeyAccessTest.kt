package com.twig.fs.restic

import com.twig.core.FileSystem
import com.twig.core.FsException
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ResticKeyAccessTest {
    @get:Rule val temp = TemporaryFolder()
    private val local = LocalFileSystem()
    private val fixture = File(javaClass.classLoader.getResource("repo")!!.toURI())

    private fun restic(repo: File, pass: String, vararg args: String) {
        val process = ProcessBuilder(listOf("timeout", "180s", "restic", "--repo", repo.path, "--no-cache") + args)
            .redirectErrorStream(true).apply {
                environment().keys.removeAll { it.startsWith("RESTIC_") || it.startsWith("RCLONE_") }
                environment()["RESTIC_PASSWORD"] = pass
            }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "restic fixture command failed: $output" }
    }

    @Test fun specialCharactersWorkWithSingleKey() {
        assumeTrue(runCatching { ProcessBuilder("timeout", "180s", "restic", "version").start().waitFor() == 0 }.getOrDefault(false))
        val repo = File(temp.root, "repo")
        restic(repo, "only/=password", "init")
        assertEquals(0, ResticRepo.open(LocalFileSystem(), XFile("file", repo.path, true), "only/=password", TEST_ZSTD).snapshots.size)
    }

    @Test fun listingErrorsRemainVisible() {
        val fs = object : FileSystem by local {
            override fun list(dir: XFile): List<XFile> = throw FsException("test access denied")
        }
        val error = assertThrows(FsException::class.java) {
            ResticRepo.open(fs, XFile("file", temp.root.path, true), "test", TEST_ZSTD)
        }
        assertTrue(error.message!!.contains("test access denied"))
    }

    @Test fun configFailureIsSanitized() {
        val fs = object : FileSystem by local {
            override fun openInput(file: XFile) =
                if (file.path.endsWith("/config")) throw FsException("private detail") else local.openInput(file)
        }
        val error = assertThrows(FsException::class.java) {
            ResticRepo.open(fs, XFile("file", fixture.path, true), "test123", TEST_ZSTD)
        }
        assertEquals("restic: cannot read repository config", error.message)
        assertNull(error.cause)
    }
}
