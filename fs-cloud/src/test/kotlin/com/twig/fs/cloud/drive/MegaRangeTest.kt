package com.twig.fs.cloud.drive

import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MegaRangeTest {
    private val plain = ByteArray(6_000_003) { (it * 97 + it / 251).toByte() }
    private val encrypted = ByteArrayOutputStream()
    private val key = MegaOutput(plain.size.toLong()) { _, bytes, count ->
        encrypted.write(bytes, 0, count)
        if (encrypted.size() == plain.size) ByteArray(36) else byteArrayOf()
    }.also { it.write(plain) }.finish().second
    private val data = encrypted.toByteArray()
    private val ranges = mutableListOf<LongRange>()
    private var links = 0

    private fun download(): MegaDownload {
        val http = fakeCloud { req, res ->
            val part = req.url.pathSegments.last()
            val first = part.substringBefore('-').toLong()
            val last = part.substringAfter('-').toLong()
            ranges += first..last
            assertEquals(0L, first % 16)
            assertEquals("identity", req.header("Accept-Encoding"))
            res.body(data.copyOfRange(first.toInt(), last.toInt() + 1).toResponseBody())
        }
        return MegaDownload(data.size.toLong(), key, http) { links++; "https://download.test/file" }
    }

    @Test fun playbackReusesTheStreamAndSeeksToAnAlignedBlock() {
        download().playback().use { reader ->
            val buffer = ByteArray(8192)
            var pos = 0
            while (pos < 1500000) {
                val n = reader.readAt(pos.toLong(), buffer, 0, buffer.size)
                assertTrue(n > 0)
                assertArrayEquals(plain.copyOfRange(pos, pos + n), buffer.copyOf(n))
                pos += n
            }
            assertEquals(1, ranges.size)
            val n = reader.readAt(3333333L, buffer, 0, buffer.size)
            assertTrue(n > 0)
            assertArrayEquals(plain.copyOfRange(3333333, 3333333 + n), buffer.copyOf(n))
            assertEquals(3333328L..plain.lastIndex.toLong(), ranges.last())
        }
    }

    @Test fun zipTailAndUnalignedSeeksAvoidThePrefix() {
        val buf = ByteArray(36)
        download().random().use { reader ->
            assertEquals(plain.size.toLong(), reader.length())
            for (pos in listOf(plain.size - 22, 131079, 131102, 15, 1025, 0)) {
                val length = minOf(22, plain.size - pos)
                assertEquals(length, reader.readAt(pos.toLong(), buf, 5, length))
                assertArrayEquals(plain.copyOfRange(pos, pos + length), buf.copyOfRange(5, 5 + length))
            }
            assertEquals(-1, reader.readAt(reader.length(), buf, 0, 1))
            assertEquals(0, reader.readAt(0, buf, 0, 0))
        }
        assertEquals(1, links)
        assertEquals(3, ranges.size)
        assertEquals(5999968L..6000002L, ranges.first())
        assertEquals(131072L..196607L, ranges[1])
        assertEquals(0L..65535L, ranges.last())
    }

    @Test fun fullTraversalStillRejectsCorruptBytes() {
        val buf = ByteArray(30000)
        fun read() = download().random().use { reader ->
            var pos = 0L
            while (pos < reader.length()) {
                val n = reader.readAt(pos, buf, 0, buf.size)
                assertTrue(n > 0)
                assertArrayEquals(plain.copyOfRange(pos.toInt(), pos.toInt() + n), buf.copyOf(n))
                pos += n
            }
        }
        read()
        assertEquals(plain.size.toLong(), ranges.sumOf { it.last - it.first + 1 })
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        assertThrows(IOException::class.java) { read() }
        assertThrows(IOException::class.java) { download().input().use { it.readBytes() } }
    }

    @Test fun largeOffsetsUseTheFullBlockCounterAndRenewExpiredLinks() {
        val start = (1L shl 37) + 32
        val iv = ByteBuffer.allocate(16).putLong(0).putLong(1L shl 33 or 2L).array()
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(16), "AES"), IvParameterSpec(iv))
        val bytes = cipher.doFinal("0123456789".toByteArray())
        val http = fakeCloud { req, res ->
            if (req.url.encodedPath == "/1/16-65551") {
                res.body(ByteArray(65536).toResponseBody())
                return@fakeCloud
            }
            assertEquals("/$links/$start-${start + 9}", req.url.encodedPath)
            if (links == 1) res.code(403) else res.body(bytes.toResponseBody())
        }
        val source = MegaDownload(start + 10, ByteArray(32), http) { "https://download.test/${++links}" }.random()
        source.use {
            val buf = ByteArray(5)
            assertEquals(1, it.readAt(17, buf, 0, 1))
            assertEquals(5, it.readAt(start + 5, buf, 0, 5))
            assertEquals("56789", buf.decodeToString())
        }
        assertEquals(2, links)
        assertThrows(IOException::class.java) { source.readAt(0, ByteArray(1), 0, 1) }
    }

    @Test fun emptyFilesDoNotRequestLinksAndShortResponsesFail() {
        val http = fakeCloud { _, res -> res.body("bad".toResponseBody()) }
        MegaDownload(0, key, http) { error("unexpected link") }.random().use {
            assertEquals(-1, it.readAt(0, ByteArray(1), 0, 1))
        }
        MegaDownload(1000, key, http) { "https://download.test/file" }.random().use {
            assertThrows(IOException::class.java) { it.readAt(25, ByteArray(1), 0, 1) }
        }
    }
}
