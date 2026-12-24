package com.twig.app.ui.pane

import androidx.recyclerview.widget.BatchingListUpdateCallback
import androidx.recyclerview.widget.ListUpdateCallback

/** Linear tree updates when the surviving rows keep their relative order. */
internal class OrderedRowUpdates private constructor(
    private val retainedOld: BooleanArray,
    private val inserted: BooleanArray,
    private val changed: BooleanArray,
) {
    fun dispatchTo(callback: ListUpdateCallback) {
        val batch = BatchingListUpdateCallback(callback)
        // Remove from the end so the remaining old positions stay valid.
        for (index in retainedOld.indices.reversed()) {
            if (!retainedOld[index]) batch.onRemoved(index, 1)
        }
        for (index in inserted.indices) {
            if (inserted[index]) batch.onInserted(index, 1)
        }
        for (index in changed.indices) {
            if (changed[index]) batch.onChanged(index, 1, null)
        }
        batch.dispatchLastEvent()
    }

    companion object {
        fun calculate(old: List<PaneViewModel.Node>, next: List<PaneViewModel.Node>): OrderedRowUpdates? {
            val positions = HashMap<String, Int>(old.size)
            old.forEachIndexed { index, row ->
                if (positions.put(row.key, index) != null) return null
            }
            val retainedOld = BooleanArray(old.size)
            val inserted = BooleanArray(next.size)
            val changed = BooleanArray(next.size)
            var lastRetained = -1
            next.forEachIndexed { index, row ->
                val previous = positions[row.key]
                if (previous == null) {
                    inserted[index] = true
                    return@forEachIndexed
                }
                // Reordered or repeated identities need the regular diff.
                if (previous <= lastRetained) return null
                lastRetained = previous
                retainedOld[previous] = true
                changed[index] = old[previous] != row
            }
            return OrderedRowUpdates(retainedOld, inserted, changed)
        }
    }
}
