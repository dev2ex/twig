package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Test
import java.io.InterruptedIOException

class ByteSearchTest {
    @Test fun `binary matches overlap and cross IO boundaries`() {
        val bytes = ByteArray(65540)
        bytes[65535] = -1; bytes[65536] = 7; bytes[65537] = -1; bytes[65538] = 7; bytes[65539] = -1
        assertEquals(listOf(65535L, 65537L), ByteSearch.find(MemoryBytes(bytes), byteArrayOf(-1, 7, -1), false, 10))
        assertEquals(listOf(65535L), ByteSearch.find(MemoryBytes(bytes), byteArrayOf(-1, 7, -1), false, 1))
    }
    @Test fun `fold is ASCII only and cancellation is explicit`() {
        assertEquals(listOf(0L, 2L), ByteSearch.find(MemoryBytes("aBAba".toByteArray()), "AbA".toByteArray(), true, 10))
        assertTrue(ByteSearch.find(MemoryBytes("aBAba".toByteArray()), "AbA".toByteArray(), false, 10).isEmpty())
        try { ByteSearch.find(MemoryBytes(ByteArray(65536)), byteArrayOf(1), false, 1) { false }; fail() }
        catch (_: InterruptedIOException) { }
    }
}
