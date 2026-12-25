package com.twig.core.edit

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveCostTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `IO boundary counts staging target and history with ties kept in place`() {
        val plan = SavePlan(SaveKind.REWRITE, 900, 900, listOf(WriteRange(600, 300)))
        assertFalse(plan.prefersReplacement()) // 2 * 300 + 300 == 900
        assertTrue(plan.prefersReplacement(301))
        val larger = plan.copy(ranges = listOf(WriteRange(500, 400)))
        assertTrue(larger.prefersReplacement())
        assertFalse(larger.prefersReplacement(0)) // Previously preserved or detached original.
        assertFalse(SavePlan(SaveKind.UNCHANGED, 0, 0, emptyList()).prefersReplacement())
    }

    @Test fun `small insertion switches near two thirds while sparse patches ignore position`() {
        val source = object : ByteReader {
            override val size = 900L
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = error("No source IO expected")
        }
        EditSpool(temp.root).use { spool ->
            fun plan(at: Long, remove: Long, add: ByteArray): SavePlan {
                val doc = ByteDocument(source, spool)
                doc.replace(at, remove, add)
                return SavePlan.between(doc.savedSnapshot(), doc.snapshot())
            }
            assertTrue(plan(450, 0, byteArrayOf(1)).prefersReplacement())
            assertTrue(plan(600, 0, byteArrayOf(1)).prefersReplacement())
            assertFalse(plan(601, 0, byteArrayOf(1)).prefersReplacement())
            assertFalse(plan(0, 16, ByteArray(16)).prefersReplacement())
            assertFalse(plan(900, 0, ByteArray(64)).prefersReplacement())
            assertFalse(plan(899, 1, byteArrayOf()).prefersReplacement())
            assertTrue(plan(100, 800, byteArrayOf()).prefersReplacement())
        }
    }

    @Test fun `cost comparison handles values near Long maximum without overflow`() {
        val max = Long.MAX_VALUE
        val half = max / 2
        assertFalse(SavePlan(SaveKind.APPEND, 0, max, listOf(WriteRange(0, half))).prefersReplacement(0))
        assertTrue(SavePlan(SaveKind.APPEND, 0, max, listOf(WriteRange(0, half + 1))).prefersReplacement(0))
        assertTrue(SavePlan(SaveKind.TRUNCATE, max, 1, emptyList()).prefersReplacement())
    }

    @Test fun `history estimate skips retained ranges clips original and never reads source`() {
        var reads = 0
        val source = object : ByteReader {
            override val size = 100L
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                reads++; buffer.fill(42, offset, offset + length); return length
            }
        }
        EditSpool(temp.root).use { history ->
            val original = PreservedReader(source, history)
            original.preserve(10, 20)
            val before = reads
            assertEquals(10L, original.bytesToPreserve(SavePlan(SaveKind.OVERWRITE, 100, 100, listOf(WriteRange(5, 30)))))
            assertEquals(70L, original.bytesToPreserve(SavePlan(SaveKind.TRUNCATE, 100, 25, emptyList())))
            val append = SavePlan(SaveKind.APPEND, 100, 200, listOf(WriteRange(100, 100)))
            assertEquals(0L, original.bytesToPreserve(append))
            val crossing = SavePlan(SaveKind.REWRITE, 150, 160, listOf(WriteRange(90, 70)))
            assertEquals(10L, original.bytesToPreserve(crossing))
            assertEquals(before, reads)
            original.detach()
            assertEquals(0L, original.bytesToPreserve(crossing))
            assertEquals(before, reads)
        }
    }
}
