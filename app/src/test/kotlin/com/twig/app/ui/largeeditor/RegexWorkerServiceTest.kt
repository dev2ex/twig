package com.twig.app.ui.largeeditor

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.core.edit.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files

/** Exercises the worker protocol under Robolectric; java.util.regex uses the host JVM. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class RegexWorkerServiceTest {
    @Test fun `worker protocol maps batched lines captures and Unicode to document offsets`() {
        val dir = Files.createTempDirectory("regex-worker").toFile()
        try {
            val input = File(dir, "input"); val output = File(dir, "output")
            var batches = 0
            val runner = object : RegexRunner {
                override fun matches(text: String, pattern: String, replacement: String, emit: (Int, Int, String) -> Unit) =
                    batch(listOf(text), pattern, replacement) { _, a, b, value -> emit(a, b, value) }
                override fun batch(lines: List<String>, pattern: String, replacement: String, emit: (Int, Int, Int, String) -> Unit) {
                    batches++
                    DataOutputStream(input.outputStream()).use { out ->
                        out.writeInt(lines.size)
                        lines.forEach { val bytes = it.toByteArray(); out.writeInt(bytes.size); out.write(bytes) }
                    }
                    RegexWorkerService.evaluate(input, output, pattern, replacement)
                    DataInputStream(output.inputStream()).use { source ->
                        while (true) {
                            val line = source.readInt(); if (line == -1) break
                            val a = source.readInt(); val b = source.readInt()
                            val bytes = ByteArray(source.readInt()); source.readFully(bytes)
                            emit(line, a, b, bytes.toString(Charsets.UTF_8))
                        }
                        assertEquals(-1, source.read())
                    }
                }
            }
            val text = "中文😀:12\r\n".repeat(1100)
            val bytes = text.toByteArray()
            val reader = object : ByteReader {
                override val size = bytes.size.toLong()
                override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    val n = minOf(length, bytes.size - position.toInt())
                    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n); return n
                }
            }
            EditSpool(dir).use { spool ->
                val doc = ByteDocument(reader, spool)
                val r = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                    ReplaceRequest("(?<name>中文😀):(\\d+)", if (android.os.Build.VERSION.SDK_INT >= 26) "${'$'}2:${'$'}{name}" else "${'$'}2:${'$'}1", ReplaceMode.REGEX_LINES), runner)
                assertEquals(1100L, r.count); assertEquals(3, batches)
                val result = ByteArray(r.snapshot.size.toInt()).also { r.snapshot.readFully(0, it) }
                assertEquals("12:中文😀\r\n".repeat(1100), result.toString(Charsets.UTF_8))
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun `old Android rejects named replacement without invoking unavailable platform APIs`() {
        val dir = Files.createTempDirectory("regex-worker-api").toFile()
        try {
            val input = File(dir, "input"); val output = File(dir, "output")
            DataOutputStream(input.outputStream()).use { it.writeInt(1); it.writeInt(1); it.writeByte(97) }
            if (android.os.Build.VERSION.SDK_INT < 26) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    RegexWorkerService.evaluate(input, output, "(?<key>a)", "${'$'}{key}")
                }
                assertTrue(error.message!!.contains("Android 8"))
                RegexWorkerService.evaluate(input, output, "a", "\\${'$'}{key}")
            } else RegexWorkerService.evaluate(input, output, "(?<key>a)", "${'$'}{key}")
        } finally { dir.deleteRecursively() }
    }

    @Test fun `worker rejects expanded output instead of returning a partial success`() {
        val dir = Files.createTempDirectory("regex-worker-limit").toFile()
        try {
            val input = File(dir, "input"); val output = File(dir, "output")
            DataOutputStream(input.outputStream()).use { it.writeInt(1); it.writeInt(3000); it.write(ByteArray(3000) { 97 }) }
            assertThrows(IllegalArgumentException::class.java) {
                RegexWorkerService.evaluate(input, output, "a", "x".repeat(16384))
            }
            assertTrue(output.length() <= RegexWorkerService.MAX_OUTPUT)
        } finally { dir.deleteRecursively() }
    }
}
