package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InterruptedIOException
import kotlin.random.Random

class CachedByteReaderTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun `conflict sealing rejects unverified pages and never fetches missing originals`() {
        var reads = 0
        val source = object : ByteReader {
            override val size = 4L * 65536
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                reads++; buffer.fill(42, offset, offset + length); return length
            }
        }
        CachedByteReader(source, temp.root).use { cache ->
            cache.readFully(0, ByteArray(1)); cache.checkpoint()
            cache.readFully(65536, ByteArray(1)) // Not verified before the conflict was found.
            cache.sealCached()
            assertTrue(cache.contains(0, 65536)); assertFalse(cache.contains(65536, 1))
            cache.readFully(0, ByteArray(1))
            try { cache.readFully(65536, ByteArray(1)); fail() } catch (_: IllegalStateException) { }
            try { cache.readFully(131072, ByteArray(1)); fail() } catch (_: IllegalStateException) { }
            assertEquals(2, reads)
        }
    }

    @Test fun `eight gigabyte original caches only touched pages at Long offsets`() {
        var fetched = 0L
        val source = object : ByteReader {
            override val size = 8L * 1024 * 1024 * 1024 + 23
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                fetched += length
                repeat(length) { buffer[offset + it] = ((position + it) % 251).toByte() }
                return length
            }
        }
        CachedByteReader(source, temp.root).use { cache ->
            val at = 7L * 1024 * 1024 * 1024 + 123
            val bytes = ByteArray(10); cache.readFully(at, bytes)
            assertEquals(65536L, fetched)
            assertArrayEquals(ByteArray(10) { ((at + it) % 251).toByte() }, bytes)
            cache.readFully(at, bytes); assertEquals(65536L, fetched)
            cache.readFully(source.size - 10, bytes)
            assertEquals(65559L, fetched)
            assertArrayEquals(ByteArray(10) { ((source.size - 10 + it) % 251).toByte() }, bytes)
        }
        assertTrue(temp.root.list()!!.isEmpty())
    }

    @Test fun `scattered reads cancelled freeze and retry fetch every original byte exactly once`() {
        val bytes = Random(188).nextBytes(8 * 1024 * 1024 + 53)
        val expected = bytes.copyOf()
        var fetched = 0L; var closed = false
        val source = object : ByteReader {
            override val size = bytes.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                check(!closed)
                fetched += length
                bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + length)
                return length
            }
        }
        CachedByteReader(source, temp.root, { closed = true }).use { cache ->
            val random = Random(933)
            repeat(100) {
                val at = random.nextInt(bytes.size - 1000)
                val got = ByteArray(1000); cache.readFully(at.toLong(), got)
                assertArrayEquals(expected.copyOfRange(at, at + got.size), got)
            }
            var steps = 0
            assertThrows(InterruptedIOException::class.java) { cache.freeze { steps++ < 2 } }
            assertFalse(closed)
            cache.freeze()
            assertTrue(closed); assertEquals(bytes.size.toLong(), fetched)
            bytes.fill(0)
            val got = ByteArray(bytes.size); cache.readFully(0, got)
            assertArrayEquals(expected, got)
            assertEquals(bytes.size.toLong(), fetched)
        }
    }
}
