package com.twig.app.index

import org.junit.Assert.*
import org.junit.Test

class DirectoryIdsTest {
    @Test fun sparseAndLargeIdsKeepExactMembershipWithoutDenseAllocation() {
        val ids = DirectoryIds()
        val values = setOf(0L, 1L, 4095L, 4096L, 1L shl 40, Long.MAX_VALUE)
        values.forEach { assertTrue(ids.add(it)); assertFalse(ids.add(it)) }
        assertEquals(values, ids.toSet())
        assertFalse(8192L in ids)
        ids.remove(4096L); ids.remove(Long.MAX_VALUE)
        assertEquals(values - setOf(4096L, Long.MAX_VALUE), ids.toSet())
    }
}
