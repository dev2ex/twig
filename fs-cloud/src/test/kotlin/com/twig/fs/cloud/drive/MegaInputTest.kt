package com.twig.fs.cloud.drive

import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class MegaInputTest {
    @Test fun preservesEncodedUploadHandle() {
        val token = "0123456789abcdefghijklmnopqrstuvwxyz"
        val output = MegaOutput(1) { _, _, _ -> token.toByteArray() }
        output.write(42)
        assertEquals(token, output.finish().first)
    }

    @Test fun encodesBinaryUploadHandleOnce() {
        val output = MegaOutput(0) { _, _, _ -> ByteArray(36) }
        assertEquals("A".repeat(48), output.finish().first)
    }

    @Test fun uploadRoundTrip() {
        for (size in listOf(0, 1, 131072, 131073, 6_000_003)) {
            val original = ByteArray(size) { (it * 31).toByte() }
            val encrypted = java.io.ByteArrayOutputStream()
            val output = MegaOutput(size.toLong()) { offset, bytes, count ->
                assertEquals(encrypted.size().toLong(), offset)
                encrypted.write(bytes, 0, count)
                if (encrypted.size() == size) ByteArray(36) else byteArrayOf()
            }
            original.inputStream().copyTo(output, 7777)
            val key = output.finish().second
            val secret = ByteArray(16) { (key[it].toInt() xor key[it + 16].toInt()).toByte() }
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"),
                IvParameterSpec(key.copyOfRange(16, 24).copyOf(16)))
            val plain = cipher.doFinal(encrypted.toByteArray())
            assertArrayEquals(original, MegaInput(plain.inputStream(), key, size.toLong()).readBytes())
        }
    }

    @Test fun batchesRespectNativeBoundariesAndRoundTripAcrossRequests() {
        val mib = 1024 * 1024
        val size = 16 * mib + 37
        val source = ByteArray(size) { (it * 73 + it / 4093).toByte() }
        val ciphertext = ByteArray(size)
        val requests = mutableListOf<Int>()
        var sent = 0
        val output = MegaOutput(size.toLong()) { offset, bytes, count ->
            assertEquals(sent.toLong(), offset)
            assertTrue(count in 1..8 * mib)
            requests += count
            bytes.copyInto(ciphertext, sent, 0, count)
            sent += count
            if (sent == size) ByteArray(36) else byteArrayOf()
        }
        output.write(source[0].toInt())
        output.write(source, 1, 131071)
        assertTrue(requests.isEmpty())
        source.inputStream(131072, size - 131072).copyTo(output, 7733)
        val key = output.finish().second
        assertEquals(listOf(7 * mib + mib / 2, 8 * mib, mib / 2 + 37), requests)
        val secret = ByteArray(16) { (key[it].toInt() xor key[it + 16].toInt()).toByte() }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"),
            IvParameterSpec(key.copyOfRange(16, 24).copyOf(16)))
        val decoded = javax.crypto.CipherInputStream(ciphertext.inputStream(), cipher)
        MegaInput(decoded, key, size.toLong()).use { input ->
            val buffer = ByteArray(32768)
            var pos = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                assertArrayEquals(source.copyOfRange(pos, pos + n), buffer.copyOf(n))
                pos += n
            }
            assertEquals(size, pos)
        }
    }

    @Test fun exactBatchAndSmallTailFitOneRequest() {
        for (size in listOf(131073, 8 * 1024 * 1024)) {
            val calls = mutableListOf<Int>()
            val output = MegaOutput(size.toLong()) { offset, _, count ->
                assertEquals(0L, offset)
                calls += count
                ByteArray(36)
            }
            output.write(ByteArray(size))
            assertThrows(IOException::class.java) { output.write(1) }
            output.finish()
            assertEquals(listOf(size), calls)
        }
    }

    @Test fun failedBatchCannotPublishOrBeFlushedAgain() {
        val size = 9 * 1024 * 1024
        var calls = 0
        val output = MegaOutput(size.toLong()) { _, _, _ ->
            calls++
            throw IOException("interrupted")
        }
        assertThrows(IOException::class.java) { output.write(ByteArray(size)) }
        assertThrows(IOException::class.java) { output.finish() }
        assertEquals(1, calls)
    }

    @Test fun incompleteUploadCannotPublish() {
        val output = MegaOutput(16) { _, _, _ -> error("unexpected request") }
        output.write(1)
        assertThrows(IOException::class.java) { output.finish() }
    }

    @Test fun verifiesAcrossChunkBoundaryAndRejectsCorruption() {
        val data = ByteArray(131089) { it.toByte() }
        val nonce = ByteArray(8) { it.toByte() }
        val secret = ByteArray(16) { (it + 1).toByte() }
        fun lastBlock(iv: ByteArray, bytes: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret, "AES"), IvParameterSpec(iv))
            return cipher.doFinal(bytes).takeLast(16).toByteArray()
        }
        val first = lastBlock(nonce + nonce, data.copyOf(131072))
        val second = lastBlock(nonce + nonce, data.copyOfRange(131072, data.size).copyOf(32))
        val mac = java.nio.ByteBuffer.wrap(lastBlock(ByteArray(16), first + second))
        val tail = nonce + java.nio.ByteBuffer.allocate(8)
            .putInt(mac.int xor mac.int).putInt(mac.int xor mac.int).array()
        val key = ByteArray(16) { (secret[it].toInt() xor tail[it].toInt()).toByte() } + tail
        fun read() = MegaInput(data.inputStream(), key, data.size.toLong()).use { it.readBytes() }
        assertArrayEquals(data, read())
        data[0] = 1
        assertThrows(IOException::class.java) { read() }
    }
}
