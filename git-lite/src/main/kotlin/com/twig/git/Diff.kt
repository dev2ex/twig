package com.twig.git

/**
 * Line-level diff (patience algorithm): unique lines on both sides are used as anchors
 * combined with LIS, recursively dividing and conquering; produces a left/right-aligned
 * sequence of rows, ready for the two-column diff view to render.
 */
object Diff {

    /**
     * An aligned row: when [left]/[right] is null it is a placeholder on that side
     * (add/delete on the other side); when [changed] is false, both sides match (context line).
     * Line numbers start at 1; placeholders are 0.
     */
    class Row(
        val leftNo: Int,
        val left: String?,
        val rightNo: Int,
        val right: String?,
        val changed: Boolean,
    )

    data class LineStats(val added: Long = 0, val removed: Long = 0) {
        operator fun plus(other: LineStats) =
            LineStats(added + other.added, removed + other.removed)
    }

    const val LINE_STATS_LIMIT = 4 * 1024 * 1024

    fun lineStats(old: ByteArray?, new: ByteArray?): LineStats {
        fun lines(bytes: ByteArray?): List<String> {
            if (bytes == null || bytes.isEmpty()) return emptyList()
            val lines = bytes.decodeToString().splitToSequence('\n').toMutableList()
            if (lines.last().isEmpty()) {
                lines.removeAt(lines.lastIndex)
            } else {
                // An unterminated final line must differ from the same line with a newline.
                lines[lines.lastIndex] = "\n" + lines.last()
            }
            return lines
        }

        fun binary(bytes: ByteArray?) =
            bytes != null && (0 until minOf(bytes.size, 8192)).any { bytes[it] == 0.toByte() }

        if (binary(old) || binary(new)) return LineStats()
        fun countLines(bytes: ByteArray?): Long {
            if (bytes == null || bytes.isEmpty()) return 0
            val newlines = bytes.count { it == 10.toByte() }.toLong()
            return newlines + if (bytes.last() == 10.toByte()) 0 else 1
        }

        if (old == null || old.isEmpty()) return LineStats(added = countLines(new))
        if (new == null || new.isEmpty()) return LineStats(removed = countLines(old))
        val before = lines(old)
        val after = lines(new)
        var added = 0L
        var removed = 0L
        solve(before, after, 0, before.size, 0, after.size) { kind, _, _ ->
            when (kind) {
                1 -> removed++
                2 -> added++
            }
        }
        return LineStats(added, removed)
    }

    fun rows(old: List<String>, new: List<String>): List<Row> {
        val ops = ArrayList<IntArray>(old.size + new.size) // [kind(0 same / 1 delete / 2 add), aIdx, bIdx]
        solve(old, new, 0, old.size, 0, new.size) { kind, a, b -> ops.add(intArrayOf(kind, a, b)) }

        // adjacent del/add segments are paired into "modified" rows; padding with placeholders for length differences
        val rows = ArrayList<Row>(ops.size)
        var i = 0
        while (i < ops.size) {
            if (ops[i][0] == 0) {
                val op = ops[i]
                rows.add(Row(op[1] + 1, old[op[1]], op[2] + 1, new[op[2]], changed = false))
                i++
            } else {
                val dels = ArrayList<Int>()
                val adds = ArrayList<Int>()
                while (i < ops.size && ops[i][0] != 0) {
                    if (ops[i][0] == 1) dels.add(ops[i][1]) else adds.add(ops[i][2])
                    i++
                }
                for (k in 0 until maxOf(dels.size, adds.size)) {
                    val d = dels.getOrNull(k)
                    val a = adds.getOrNull(k)
                    rows.add(
                        Row(
                            d?.plus(1) ?: 0, d?.let { old[it] },
                            a?.plus(1) ?: 0, a?.let { new[it] },
                            changed = true,
                        ),
                    )
                }
            }
        }
        return rows
    }

    private fun solve(
        a: List<String>, b: List<String>,
        aLo0: Int, aHi0: Int, bLo0: Int, bHi0: Int,
        emit: (Int, Int, Int) -> Unit,
    ) {
        var aLo = aLo0; var aHi = aHi0
        var bLo = bLo0; var bHi = bHi0
        while (aLo < aHi && bLo < bHi && a[aLo] == b[bLo]) { // common prefix
            emit(0, aLo, bLo); aLo++; bLo++
        }
        var suffix = 0
        while (aLo < aHi && bLo < bHi && a[aHi - 1] == b[bHi - 1]) { // common suffix; appended last
            aHi--; bHi--; suffix++
        }
        when {
            aLo == aHi -> for (j in bLo until bHi) emit(2, 0, j)
            bLo == bHi -> for (j in aLo until aHi) emit(1, j, 0)
            else -> {
                val anchors = anchors(a, b, aLo, aHi, bLo, bHi)
                if (anchors.isEmpty()) { // no anchors: treat the whole segment as a replacement
                    for (j in aLo until aHi) emit(1, j, 0)
                    for (j in bLo until bHi) emit(2, 0, j)
                } else {
                    var pa = aLo; var pb = bLo
                    for (p in anchors) {
                        solve(a, b, pa, p[0], pb, p[1], emit)
                        emit(0, p[0], p[1])
                        pa = p[0] + 1; pb = p[1] + 1
                    }
                    solve(a, b, pa, aHi, pb, bHi, emit)
                }
            }
        }
        for (k in 0 until suffix) emit(0, aHi + k, bHi + k)
    }

    /** Position pairs of lines unique on both sides, picking a consistent anchor chain by longest increasing subsequence. */
    private fun anchors(
        a: List<String>, b: List<String>,
        aLo: Int, aHi: Int, bLo: Int, bHi: Int,
    ): List<IntArray> {
        val countA = HashMap<String, Int>()
        for (i in aLo until aHi) countA.merge(a[i], 1, Int::plus)
        val countB = HashMap<String, Int>()
        val posB = HashMap<String, Int>()
        for (i in bLo until bHi) {
            countB.merge(b[i], 1, Int::plus)
            posB[b[i]] = i
        }
        val pairs = ArrayList<IntArray>() // ordered by aIdx ascending
        for (i in aLo until aHi) {
            val line = a[i]
            if (countA[line] == 1 && countB[line] == 1) pairs.add(intArrayOf(i, posB[line]!!))
        }
        if (pairs.isEmpty()) return emptyList()

        // LIS (by bIdx), with backtracking
        val tails = ArrayList<Int>() // pair indices
        val prev = IntArray(pairs.size) { -1 }
        for (i in pairs.indices) {
            val x = pairs[i][1]
            var lo = 0; var hi = tails.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (pairs[tails[mid]][1] < x) lo = mid + 1 else hi = mid
            }
            if (lo > 0) prev[i] = tails[lo - 1]
            if (lo == tails.size) tails.add(i) else tails[lo] = i
        }
        var cur = tails.last()
        val res = ArrayList<IntArray>()
        while (cur != -1) {
            res.add(pairs[cur]); cur = prev[cur]
        }
        res.reverse()
        return res
    }
}
