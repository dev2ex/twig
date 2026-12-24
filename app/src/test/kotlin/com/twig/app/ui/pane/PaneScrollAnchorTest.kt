package com.twig.app.ui.pane

import com.twig.core.XFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PaneScrollAnchorTest {
    private fun row(path: String, depth: Int = 0) =
        PaneViewModel.FileNode(XFile("file", path, false), depth, false, false)

    @Test fun `removing the first visible row preserves the next row offset`() {
        val previous = listOf(row("/a"), row("/b"), row("/c"))
        val visible = listOf(PaneScrollAnchor(1, -12), PaneScrollAnchor(2, 24))
        assertEquals(PaneScrollAnchor(1, 24), PaneScrollAnchor.afterUpdate(previous, previous - previous[1], visible))
        assertNull(PaneScrollAnchor.afterUpdate(previous, previous, visible))
    }

    @Test fun `removing every visible row uses the nearest surviving neighbor`() {
        val previous = listOf(row("/a"), row("/b"), row("/c"))
        val visible = listOf(PaneScrollAnchor(1, -12), PaneScrollAnchor(2, 24))
        assertEquals(PaneScrollAnchor(0, -12), PaneScrollAnchor.afterUpdate(previous, previous.take(1), visible))
    }

    @Test fun `reordered branches keep the same occurrence of a repeated file`() {
        val firstBranch = listOf(row("/first"), row("/shared", 1))
        val secondBranch = listOf(row("/second"), row("/shared", 1))
        val visible = listOf(PaneScrollAnchor(3, -12))
        assertEquals(
            PaneScrollAnchor(1, -12),
            PaneScrollAnchor.afterUpdate(firstBranch + secondBranch, secondBranch + firstBranch, visible),
        )
    }
}
