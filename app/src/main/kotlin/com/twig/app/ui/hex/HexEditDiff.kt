package com.twig.app.ui.hex

/** Bounded byte alignment for the editor's at-most-64-KiB buffers. */
internal object HexEditDiff {
    const val SAME: Byte = 0
    const val ADDED: Byte = 1
    const val DELETED: Byte = 2
    const val MODIFIED: Byte = 3
    const val ADD_BG = 0x7366BB6A
    const val DELETE_BG = 0x44EF5350
    const val MODIFY_BG = 0x73FFC107
    private const val MAX_DISTANCE = 1024
    private const val MAX_WORK = 4_000_000

    data class Result(val original: ByteArray, val edited: ByteArray) {
        val added get() = edited.count { it == ADDED }
        val deleted get() = original.count { it == DELETED }
        val modified get() = edited.count { it == MODIFIED }

        /** Built only for dialog navigation; file-wide highlighting needs just the flags. */
        fun alignment(checkActive: () -> Unit = {}): Alignment {
            val toEdited = IntArray(original.size + 1)
            val toOriginal = IntArray(edited.size + 1)
            var a = 0
            var b = 0
            var work = 0
            while (a < original.size || b < edited.size) {
                if (work++ % 256 == 0) checkActive()
                when {
                    a < original.size && original[a] == DELETED -> toEdited[a++] = b
                    b < edited.size && edited[b] == ADDED -> toOriginal[b++] = a
                    else -> { toEdited[a] = b; toOriginal[b] = a; a++; b++ }
                }
            }
            toEdited[a] = b
            toOriginal[b] = a
            return Alignment(toEdited, toOriginal)
        }
    }

    class Alignment(private val toEdited: IntArray, private val toOriginal: IntArray) {
        fun editedOffset(originalOffset: Double): Double = map(toEdited, originalOffset)
        fun originalOffset(editedOffset: Double): Double = map(toOriginal, editedOffset)

        private fun map(offsets: IntArray, offset: Double): Double {
            val at = offset.coerceIn(0.0, offsets.lastIndex.toDouble())
            val index = at.toInt()
            if (index == offsets.lastIndex) return offsets[index].toDouble()
            return offsets[index] + (offsets[index + 1] - offsets[index]) * (at - index)
        }
    }
    fun background(kind: Byte): Int = when (kind) {
        ADDED -> ADD_BG
        DELETED -> DELETE_BG
        MODIFIED -> MODIFY_BG
        else -> 0
    }
    /** A multibyte character can contain both unchanged and changed bytes. */
    fun kind(kinds: ByteArray, start: Int, end: Int): Byte {
        var kind = SAME
        for (i in start.coerceAtLeast(0) until end.coerceAtMost(kinds.size)) {
            if (kinds[i] == MODIFIED) return MODIFIED
            if (kinds[i] != SAME) kind = kinds[i]
        }
        return kind
    }

    fun compare(old: ByteArray, new: ByteArray, checkActive: () -> Unit = {}): Result {
        checkActive()
        val result = Result(ByteArray(old.size), ByteArray(new.size))
        var prefix = 0
        while (prefix < minOf(old.size, new.size) && old[prefix] == new[prefix]) {
            if (prefix % 256 == 0) checkActive()
            prefix++
        }
        var oldEnd = old.size
        var newEnd = new.size
        while (oldEnd > prefix && newEnd > prefix && old[oldEnd - 1] == new[newEnd - 1]) {
            if (oldEnd % 256 == 0) checkActive()
            oldEnd--; newEnd--
        }
        fun block(a: Int, aEnd: Int, b: Int, bEnd: Int) {
            val paired = minOf(aEnd - a, bEnd - b)
            for (i in 0 until paired) {
                if (i % 256 == 0) checkActive()
                if (old[a + i] != new[b + i]) {
                    result.original[a + i] = MODIFIED
                    result.edited[b + i] = MODIFIED
                }
            }
            result.original.fill(DELETED, a + paired, aEnd)
            result.edited.fill(ADDED, b + paired, bEnd)
        }
        val n = oldEnd - prefix
        val m = newEnd - prefix
        if (n == 0 || m == 0) { block(prefix, oldEnd, prefix, newEnd); return result }

        // Myers alignment: trace memory stays below 9 MiB. Very dissimilar buffers fall back
        // to a replacement block after trimming common ends, rather than unbounded O(ND) work.
        val distance = minOf(n + m, MAX_DISTANCE)
        val offset = distance + 1
        val frontier = IntArray(distance * 2 + 3)
        val trace = ArrayList<IntArray>()
        var work = 0
        var found = -1
        search@ for (d in 0..distance) {
            checkActive()
            for (k in -d..d step 2) {
                if (++work > MAX_WORK) break@search
                var x = if (k == -d || k != d && frontier[offset + k - 1] < frontier[offset + k + 1])
                    frontier[offset + k + 1] else frontier[offset + k - 1] + 1
                var y = x - k
                while (x < n && y < m && old[prefix + x] == new[prefix + y]) {
                    if (++work % 256 == 0) checkActive()
                    if (work > MAX_WORK) break@search
                    x++; y++
                }
                frontier[offset + k] = x
                if (x >= n && y >= m) { found = d; break }
            }
            trace.add(frontier.copyOf())
            if (found >= 0) break
        }
        if (found < 0) { block(prefix, oldEnd, prefix, newEnd); return result }

        val matches = LongArray(minOf(n, m))
        var count = 0
        var x = n
        var y = m
        for (d in found downTo 1) {
            checkActive()
            val previous = trace[d - 1]
            val k = x - y
            val previousK = if (k == -d || k != d && previous[offset + k - 1] < previous[offset + k + 1]) k + 1 else k - 1
            val px = previous[offset + previousK]
            val py = px - previousK
            while (x > px && y > py) {
                if (count % 256 == 0) checkActive()
                x--; y--
                matches[count++] = (x.toLong() shl 32) or y.toLong()
            }
            x = px; y = py
        }
        while (x > 0 && y > 0) { x--; y--; matches[count++] = (x.toLong() shl 32) or y.toLong() }
        var a = prefix
        var b = prefix
        for (i in count - 1 downTo 0) {
            if (i % 256 == 0) checkActive()
            val ax = prefix + (matches[i] ushr 32).toInt()
            val by = prefix + matches[i].toInt()
            block(a, ax, b, by)
            a = ax + 1; b = by + 1
        }
        block(a, oldEnd, b, newEnd)
        return result
    }
}
