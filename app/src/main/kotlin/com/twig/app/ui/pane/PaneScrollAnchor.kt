package com.twig.app.ui.pane

/** Resolve the same visible tree occurrence after rows have been removed or reordered. */
internal data class PaneScrollAnchor(val position: Int, val offset: Int) {
    companion object {
        fun afterUpdate(
            previous: List<PaneViewModel.Node>,
            next: List<PaneViewModel.Node>,
            visible: List<PaneScrollAnchor>,
        ): PaneScrollAnchor? {
            val first = visible.firstOrNull() ?: return null
            if (next.isEmpty() || first.position !in previous.indices) return null
            val firstBranch = branchAt(previous, first.position)
            if (first.position in next.indices && next[first.position].key == firstBranch.first() &&
                branchAt(next, first.position) == firstBranch
            ) return null

            val positions = next.indices.groupBy { next[it].key }
            fun destination(position: Int): Int? {
                val candidates = positions[previous[position].key] ?: return null
                val branch = branchAt(previous, position)
                return candidates.firstOrNull { branchAt(next, it) == branch }
            }
            for (row in visible) {
                destination(row.position)?.let { return PaneScrollAnchor(it, row.offset) }
            }
            // If the visible rows all disappeared, use the closest surviving row outside the viewport.
            val last = visible.last().position
            for (distance in 1..maxOf(first.position, previous.lastIndex - last)) {
                val after = last + distance
                if (after <= previous.lastIndex) {
                    destination(after)?.let { return PaneScrollAnchor(it, first.offset) }
                }
                val before = first.position - distance
                if (before >= 0) {
                    destination(before)?.let { return PaneScrollAnchor(it, first.offset) }
                }
            }
            return null
        }

        private fun branchAt(rows: List<PaneViewModel.Node>, position: Int): List<String> = buildList {
            val row = rows[position]
            add(row.key)
            var depth = row.depth
            for (index in position - 1 downTo 0) {
                if (depth == 0) break
                val parent = rows[index]
                if (parent.depth >= depth) continue
                add(parent.key)
                depth = parent.depth
            }
        }
    }
}
