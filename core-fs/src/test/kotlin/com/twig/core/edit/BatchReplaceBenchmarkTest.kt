package com.twig.core.edit

import com.sun.management.ThreadMXBean
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.lang.management.ManagementFactory
import java.security.MessageDigest

/** Opt-in warm-cache host measurements; allocated bytes are cumulative, not peak live heap. */
class BatchReplaceBenchmarkTest {
    private class Reader(file: File) : ByteReader, java.io.Closeable {
        val data = RandomAccessFile(file, "r")
        override val size get() = data.length()
        override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            data.seek(position); return data.read(buffer, offset, length)
        }
        override fun close() = data.close()
    }
    private fun digest(snapshot: ByteSnapshot): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536); var at = 0L
        while (at < snapshot.size) {
            val n = minOf(buffer.size.toLong(), snapshot.size - at).toInt()
            snapshot.readFully(at, buffer, 0, n); hash.update(buffer, 0, n); at += n
        }
        return hash.digest()
    }
    @Test fun `compare bounded replacement with whole string replacement`() {
        val path = System.getenv("TWIG_BATCH_BENCHMARK_DIR")
        assumeTrue("Set TWIG_BATCH_BENCHMARK_DIR for comparisons", path != null)
        val output = File(path!!).apply { mkdirs() }
        val directory = File("build/batch-benchmark").apply { mkdirs() }
        val bean = (ManagementFactory.getThreadMXBean() as ThreadMXBean).apply { isThreadAllocatedMemoryEnabled = true }
        fun allocation() = bean.getThreadAllocatedBytes(Thread.currentThread().id)
        File(output, "batch-samples.csv").bufferedWriter().use { csv ->
            csv.appendLine("scenario,size_bytes,method,sample,elapsed_ns,allocated_bytes,matches,materialized_bytes,output_pieces,sha256_match")
            for ((scenario, sizes) in listOf("sparse" to listOf(1, 16, 64), "dense" to listOf(1, 16), "sparse-many" to listOf(64))) {
                for (mib in sizes) {
                    val file = File(directory, "source.txt")
                    val block = if (scenario == "dense") "ab".repeat(32768).toByteArray()
                        else ("a".repeat(if (scenario == "sparse-many") 16378 else 65530) + "needle").toByteArray()
                    file.outputStream().use { out -> repeat(mib * 1024 * 1024 / block.size) { out.write(block) }; out.fd.sync() }
                    val find = if (scenario == "dense") "a" else "needle"
                    val replacement = if (scenario == "dense") "XY" else "marker"
                    for (sample in -1..2) {
                        val methods = if (sample % 2 == 0) listOf("bounded", "whole-string") else listOf("whole-string", "bounded")
                        var expected: ByteArray? = null
                        for (method in methods) {
                            val before = allocation(); val start = System.nanoTime()
                            var elapsed = 0L; var allocated = 0L; var hash = byteArrayOf()
                            var count = 0L; var materialized = 0L; var pieces = 0
                            if (method == "whole-string") {
                                val value = file.readText().replace(find, replacement)
                                elapsed = System.nanoTime() - start; allocated = allocation() - before
                                hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
                            } else {
                                Reader(file).use { reader -> EditSpool(directory).use { spool ->
                                    val doc = ByteDocument(reader, spool)
                                    val result = BatchReplace.prepare(doc.snapshot(), doc.batchBuilder(), Charsets.UTF_8, 0,
                                        ReplaceRequest(find, replacement))
                                    elapsed = System.nanoTime() - start; allocated = allocation() - before
                                    count = result.count; materialized = result.materializedBytes; pieces = result.snapshot.pieces().count()
                                    hash = digest(result.snapshot)
                                } }
                            }
                            if (expected == null) expected = hash else assertArrayEquals(expected, hash)
                            if (sample >= 0) csv.appendLine("$scenario,${file.length()},$method,$sample,$elapsed,$allocated,$count,$materialized,$pieces,true")
                        }
                    }
                }
            }
        }
        directory.deleteRecursively()
    }
}
