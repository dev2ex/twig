package com.twig.app.ui

import androidx.recyclerview.widget.ListUpdateCallback
import com.twig.core.XFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import com.twig.app.ui.pane.OrderedRowUpdates
import com.twig.app.ui.pane.PaneViewModel

class OrderedRowUpdatesTest {
    private fun folder(path: String, expanded: Boolean) =
        PaneViewModel.FileNode(XFile("file", path, true), 0, true, expanded)

    private fun children(path: String) = List(5000) {
        PaneViewModel.FileNode(XFile("file", "$path/$it", false), 1, false, false)
    }

    @Test fun `switching large branches dispatches two ranges and updates both parent rows`() {
        val a = folder("/a", true)
        val b = folder("/b", false)
        val old = listOf(a) + children("/a") + b
        val next = listOf(a.copy(expanded = false), b.copy(expanded = true)) + children("/b")
        val updates = OrderedRowUpdates.calculate(old, next)
        assertNotNull(updates)
        val events = mutableListOf<String>()
        updates!!.dispatchTo(object : ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) { events += "insert $position $count" }
            override fun onRemoved(position: Int, count: Int) { events += "remove $position $count" }
            override fun onMoved(fromPosition: Int, toPosition: Int) { events += "move $fromPosition $toPosition" }
            override fun onChanged(position: Int, count: Int, payload: Any?) { events += "change $position $count" }
        })
        assertEquals(listOf("remove 1 5000", "insert 2 5000", "change 0 2"), events)
    }

    @Test fun `reordered rows use the move-aware diff`() {
        val a = folder("/a", false)
        val b = folder("/b", false)
        assertNull(OrderedRowUpdates.calculate(listOf(a, b), listOf(b, a)))
    }
}
