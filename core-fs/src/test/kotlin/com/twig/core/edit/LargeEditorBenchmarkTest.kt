package com.twig.core.edit

import com.sun.management.ThreadMXBean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.security.MessageDigest

/** Opt-in host benchmark. Results describe warm-cache local IO, not Android storage/frames. */
class LargeEditorBenchmarkTest {
    private class Target(val file: File) : EditTarget {
        private val handle = RandomAccessFile(file, "rw")
        var readBytes = 0L
        var writeBytes = 0L
        override val size get() = handle.length()
        override fun stamp() = "${size}:${file.lastModified()}"
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            handle.seek(position)
            val n = handle.read(buffer, offset, length)
            if (n > 0) readBytes += n
            return n
        }
        override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
            handle.seek(position); handle.write(bytes, offset, length); writeBytes += length; return length
        }
        override fun truncate(length: Long) = handle.setLength(length)
        override fun sync() = handle.fd.sync()
        override fun close() = handle.close()
    }
    private val allocation: ThreadMXBean by lazy {
        (ManagementFactory.getThreadMXBean() as ThreadMXBean).apply { isThreadAllocatedMemoryEnabled = true }
    }
    private fun allocated() = allocation.getThreadAllocatedBytes(Thread.currentThread().id)
    private fun create(file: File, size: Long) {
        val block = ByteArray(1024 * 1024) { (32 + it % 95).toByte() }
        file.outputStream().use { out ->
            var left = size
            while (left > 0) { val n = minOf(left, block.size.toLong()).toInt(); out.write(block, 0, n); left -= n }
            // Fixture creation must not leave dirty pages for the *measured* save's sync to flush.
            out.fd.sync()
        }
    }
    private fun digest(reader: ByteReader): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024); var at = 0L
        while (at < reader.size) {
            val n = minOf(buffer.size.toLong(), reader.size - at).toInt()
            reader.readFully(at, buffer, 0, n); hash.update(buffer, 0, n); at += n
        }
        return hash.digest()
    }
    private fun edit(doc: ByteDocument, scenario: String) {
        val size = doc.size
        when (scenario) {
            "patch-16" -> doc.replace(8192, 16, ByteArray(16) { 90 })
            "append-64" -> doc.replace(size, 0, ByteArray(64) { 65 })
            "truncate-4KiB" -> doc.replace(size - 4096, 4096, byteArrayOf())
            "tail-insert-64" -> doc.replace(size - 4096, 0, ByteArray(64) { 65 })
            "patch-and-tail-insert" -> {
                doc.replace(8192, 16, ByteArray(16) { 90 }); doc.replace(size - 4096, 0, ByteArray(64) { 65 })
            }
            "head-insert-64" -> doc.replace(8192, 0, ByteArray(64) { 65 })
            "truncate-half" -> doc.replace(size / 2, size - size / 2, byteArrayOf())
            else -> error(scenario)
        }
    }

    @Test fun `record selective and complete streaming save comparisons`() {
        val output = System.getenv("TWIG_EDITOR_BENCHMARK_DIR")
        assumeTrue("Set TWIG_EDITOR_BENCHMARK_DIR to run measurements", output != null)
        val report = File(output!!).apply { mkdirs() }
        // Keep timed IO on the checkout's disk, not /tmp (which may be tmpfs).
        val work = File("build/editor-benchmark-data").apply { mkdirs() }
        val scenarios = listOf("patch-16", "append-64", "truncate-4KiB", "tail-insert-64", "patch-and-tail-insert", "head-insert-64", "truncate-half")
        File(report, "save-samples.csv").bufferedWriter().use { csv ->
            csv.appendLine("size_bytes,scenario,method,sample,edit_ns,plan_ns,save_ns,target_read_bytes,target_write_bytes,history_bytes,staging_bytes,jvm_allocated_bytes,sha256_match")
            for (sizeMiB in listOf(1, 64, 256)) for (scenario in scenarios) for (sample in -1..2) {
                // -1 is a per-case warmup, not included in output. Alternate execution order.
                val methods = if (sample % 2 == 0) listOf("selective", "full-stream") else listOf("full-stream", "selective")
                for (method in methods) {
                    val file = File(work, "input.bin")
                    create(file, sizeMiB.toLong() * 1024 * 1024)
                    Target(file).use { target -> EditSpool(work).use { additions -> EditSpool(work).use { history ->
                        val original = PreservedReader(target, history)
                        val doc = ByteDocument(original, additions)
                        val editStart = System.nanoTime(); edit(doc, scenario); val editTime = System.nanoTime() - editStart
                        val snapshot = doc.snapshot()
                        val planStart = System.nanoTime()
                        val plan = SavePlan.between(doc.savedSnapshot(), snapshot)
                        val planTime = System.nanoTime() - planStart
                        val allocatedBefore = allocated(); val start = System.nanoTime()
                        if (method == "selective") {
                            InPlaceSave.save(target, original, snapshot, plan, target.stamp(), work)
                        } else {
                            val replacement = File(work, "replacement.bin")
                            java.io.FileOutputStream(replacement).use { out -> snapshot.copyTo(out); out.fd.sync() }
                            check(replacement.renameTo(file))
                        }
                        val elapsed = System.nanoTime() - start
                        val allocatedBytes = allocated() - allocatedBefore
                        val reads = target.readBytes
                        val writes = if (method == "selective") target.writeBytes else snapshot.size
                        val historyBytes = history.size
                        // Integrity scans are intentionally outside the measured interval and counters.
                        Target(file).use { actual -> assertArrayEquals(digest(snapshot), digest(actual)) }
                        if (method == "selective") assertEquals(plan.writeBytes, target.writeBytes)
                        if (sample >= 0) {
                            csv.appendLine("${sizeMiB.toLong() * 1024 * 1024},$scenario,$method,$sample,$editTime,$planTime,$elapsed,$reads,$writes,$historyBytes,${if (method == "selective") plan.writeBytes else snapshot.size},$allocatedBytes,true")
                            csv.flush()
                        }
                    } } }
                    assertTrue(file.delete())
                }
            }
        }
        work.delete()
    }
}
