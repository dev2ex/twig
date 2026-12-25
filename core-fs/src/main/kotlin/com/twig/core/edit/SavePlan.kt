package com.twig.core.edit

/** All offsets are encoded bytes, not UTF-16 positions. */
data class WriteRange(val start: Long, val length: Long)

enum class SaveKind { UNCHANGED, OVERWRITE, APPEND, TRUNCATE, REWRITE }

data class SavePlan(val kind: SaveKind, val oldSize: Long, val newSize: Long, val ranges: List<WriteRange>) {
    init {
        require(oldSize >= 0 && newSize >= 0)
        var previousEnd = 0L
        for (range in ranges) {
            require(range.start >= previousEnd && range.start <= newSize && range.length > 0 && range.length <= newSize - range.start)
            previousEnd = range.start + range.length
        }
    }
    val writeBytes: Long get() = ranges.sumOf { it.length }
    val destructiveBytes: Long get() = ranges.sumOf { minOf(it.length, (oldSize - it.start).coerceAtLeast(0)) } +
        (oldSize - newSize).coerceAtLeast(0)

    /** Current saver writes new bytes to staging and target, plus any old bytes needed for undo.
     * Full replacement writes the result once. This is an IO-volume heuristic, not a time estimate.
     * Compare without multiplying Long values, which can overflow for virtual/very large sources.
     */
    fun prefersReplacement(historyBytes: Long = destructiveBytes): Boolean {
        require(historyBytes >= 0)
        if (kind == SaveKind.UNCHANGED) return false
        return historyBytes > newSize || writeBytes > (newSize - historyBytes) / 2
    }

    companion object {
        /** Compare source identities at equal destination offsets, without reading any file bytes.
         * Re-aligned unchanged islands are retained even after insertion/deletion elsewhere.
         */
        fun between(before: ByteSnapshot, after: ByteSnapshot): SavePlan {
            val a = before.pieces().iterator(); val b = after.pieces().iterator()
            var old = if (a.hasNext()) a.next() else null
            var oldUsed = 0L
            var at = 0L
            var shifted = false
            val ranges = ArrayList<WriteRange>()
            fun changed(start: Long, length: Long) {
                if (length == 0L) return
                val last = ranges.lastOrNull()
                if (last != null && last.start + last.length == start)
                    ranges[ranges.lastIndex] = last.copy(length = last.length + length)
                else ranges.add(WriteRange(start, length))
            }
            while (b.hasNext()) {
                val next = b.next()
                var used = 0L
                while (used < next.length) {
                    val previous = old
                    val count = if (previous == null) next.length - used
                        else minOf(next.length - used, previous.length - oldUsed)
                    if (previous == null || previous.source !== next.source || previous.offset + oldUsed != next.offset + used) {
                        changed(at, count)
                        // Reusing original data at a different position indicates a structural edit.
                        if (previous != null && previous.source === next.source) shifted = true
                    }
                    used += count; at += count
                    if (previous != null) {
                        oldUsed += count
                        if (oldUsed == previous.length) { old = if (a.hasNext()) a.next() else null; oldUsed = 0 }
                    }
                }
            }
            val kind = when {
                ranges.isEmpty() && before.size == after.size -> SaveKind.UNCHANGED
                ranges.isEmpty() -> SaveKind.TRUNCATE
                before.size < after.size && ranges.size == 1 && ranges[0].start == before.size -> SaveKind.APPEND
                before.size == after.size && !shifted -> SaveKind.OVERWRITE
                else -> SaveKind.REWRITE
            }
            return SavePlan(kind, before.size, after.size, ranges)
        }
    }
}

/** A live file handle. Opening it must never truncate the target. */
interface EditTarget : ByteReader, java.io.Closeable {
    /** Best-effort external-change detection, checked before preparation and before mutation. */
    fun stamp(): String
    fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int
    fun truncate(length: Long)
    fun sync()
}

/** Immutable original-byte view despite later in-place saves. Preserved bytes are disk-backed.
 * Capturing destructive ranges also keeps undo valid after saving. This costs IO for large tail deletions.
 */
class PreservedReader(private val target: ByteReader, private val history: EditSpool) : ByteReader {
    val backing: ByteReader get() = target
    override val size = target.size
    private data class Saved(val end: Long, val spoolOffset: Long)
    private val saved = java.util.TreeMap<Long, Saved>()
    private var detached = false
    private var verified = java.util.TreeMap<Long, Saved>()
    private var changedSinceCheckpoint = false
    @Synchronized fun checkpoint() {
        if (changedSinceCheckpoint) { verified = java.util.TreeMap(saved); changedSinceCheckpoint = false }
    }
    @Synchronized fun invalidateUnverified() { saved.clear(); saved.putAll(verified); changedSinceCheckpoint = false }
    /** Once conflicted, fallback reads must come from a demonstrably retained old version. */
    var fallbackAvailable: ((Long, Long) -> Boolean)? = null
    @Synchronized fun available(start: Long, length: Long, fallback: (Long, Long) -> Boolean): Boolean {
        var at = start
        val end = Math.addExact(start, length)
        while (at < end) {
            val old = saved.floorEntry(at)?.value
            if (old != null && old.end > at) at = minOf(end, old.end)
            else {
                val next = minOf(end, saved.ceilingKey(at) ?: end)
                if (!fallback(at, next - at)) return false
                at = next
            }
        }
        return true
    }

    @Synchronized fun retainedRanges(start: Long, length: Long,
        fallback: (Long, Long) -> List<WriteRange>): List<WriteRange> {
        val end = Math.addExact(start, length)
        val ranges = fallback(start, length) + saved.entries.asSequence()
            .filter { it.key < end && it.value.end > start }
            .map { WriteRange(maxOf(start, it.key), minOf(end, it.value.end) - maxOf(start, it.key)) }.toList()
        val result = ArrayList<WriteRange>()
        for (range in ranges.sortedBy { it.start }) {
            val last = result.lastOrNull()
            if (last != null && range.start <= last.start + last.length)
                result[result.lastIndex] = WriteRange(last.start, maxOf(last.start + last.length, range.start + range.length) - last.start)
            else result.add(range)
        }
        return result
    }

    /** The backing reader is immutable from now on: an old inode, or a remote cache whose
     * future mutations always retain affected original pages first.
     */
    @Synchronized fun detach() { detached = true }

    /** Count only old bytes not already retained, without reading the target or materializing ranges. */
    @Synchronized fun bytesToPreserve(plan: SavePlan): Long {
        if (detached) return 0
        fun missing(start: Long, length: Long): Long {
            val end = minOf(size, start + length)
            var at = minOf(start, end)
            var count = 0L
            while (at < end) {
                val previous = saved.floorEntry(at)
                if (previous != null && previous.value.end > at) {
                    at = minOf(end, previous.value.end)
                } else {
                    val next = minOf(end, saved.ceilingKey(at) ?: end)
                    count += next - at; at = next
                }
            }
            return count
        }
        var total = plan.ranges.sumOf { missing(it.start, it.length) }
        if (plan.newSize < plan.oldSize) total += missing(plan.newSize, plan.oldSize - plan.newSize)
        return total
    }

    /** Retain already validated original bytes without rereading a live file. Existing old bytes win. */
    @Synchronized fun remember(start: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(start >= 0 && length >= 0 && start <= size - length && offset >= 0 && length <= bytes.size - offset)
        val end = start + length
        var at = start
        while (at < end) {
            val previous = saved.floorEntry(at)
            if (previous != null && previous.value.end > at) { at = minOf(end, previous.value.end); continue }
            val until = minOf(end, saved.ceilingKey(at) ?: end)
            val index = offset + (at - start).toInt()
            val location = history.append(bytes.copyOfRange(index, index + (until - at).toInt()))
            val before = saved.lowerEntry(at)
            if (before != null && before.value.end == at && before.value.spoolOffset + at - before.key == location)
                saved[before.key] = before.value.copy(end = until)
            else saved[at] = Saved(until, location)
            changedSinceCheckpoint = true; at = until
        }
    }

    @Synchronized fun preserve(start: Long, length: Long, active: () -> Boolean = { true }) {
        require(start >= 0 && length >= 0)
        if (detached) return
        val end = minOf(size, Math.addExact(start, length))
        var at = minOf(start, end)
        val buffer = ByteArray(64 * 1024)
        while (at < end) {
            if (!active()) throw java.io.InterruptedIOException("Save cancelled before mutation")
            val existing = saved.floorEntry(at)
            if (existing != null && existing.value.end > at) { at = minOf(end, existing.value.end); continue }
            val until = minOf(end, saved.ceilingKey(at) ?: end, at + buffer.size)
            val count = (until - at).toInt()
            target.readFully(at, buffer, 0, count)
            val location = history.append(if (count == buffer.size) buffer else buffer.copyOf(count))
            val previous = saved.lowerEntry(at)
            if (previous != null && previous.value.end == at &&
                previous.value.spoolOffset + at - previous.key == location)
                saved[previous.key] = previous.value.copy(end = until)
            else saved[at] = Saved(until, location)
            changedSinceCheckpoint = true
            at = until
        }
    }

    @Synchronized override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position in 0..size)
        if (position == size) return -1
        val count = minOf(length.toLong(), size - position).toInt()
        var at = position; var copied = 0
        while (copied < count) {
            val entry = saved.floorEntry(at)
            val retained = entry?.takeIf { it.value.end > at }
            val end = minOf(position + count, retained?.value?.end ?: (saved.ceilingKey(at) ?: (position + count)))
            val n = (end - at).toInt()
            if (retained != null) history.readFully(retained.value.spoolOffset + at - retained.key, buffer, offset + copied, n)
            else {
                check(fallbackAvailable?.invoke(at, n.toLong()) != false) { "Original bytes are no longer available" }
                target.readFully(at, buffer, offset + copied, n)
                check(fallbackAvailable?.invoke(at, n.toLong()) != false) { "Original changed during recovery" }
            }
            at += n; copied += n
        }
        return count
    }
}

/** Prepares *all* new bytes and retains old source bytes before the first destructive write.
 * Cancellation is accepted during preparation; once mutation starts it runs to completion or reports failure.
 * No automatic retry: an interrupted target is not assumed to contain either complete version.
 */
object InPlaceSave {
    class PartialSave(cause: Throwable) : java.io.IOException("In-place save failed; the file may be partially changed. Edits remain available.", cause)

    fun save(target: EditTarget, original: PreservedReader, snapshot: ByteSnapshot, plan: SavePlan,
        expectedStamp: String, scratch: java.io.File, active: () -> Boolean = { true }): String {
        require(snapshot.size == plan.newSize)
        check(target.stamp() == expectedStamp && target.size == plan.oldSize) { "File changed outside the editor" }
        if (plan.kind == SaveKind.UNCHANGED) return expectedStamp
        EditSpool(scratch).use { prepared ->
            val buffer = ByteArray(64 * 1024)
            for (range in plan.ranges) {
                var at = range.start
                while (at < range.start + range.length) {
                    if (!active()) throw java.io.InterruptedIOException("Save cancelled before mutation")
                    val n = minOf(buffer.size.toLong(), range.start + range.length - at).toInt()
                    snapshot.readFully(at, buffer, 0, n)
                    prepared.append(if (n == buffer.size) buffer else buffer.copyOf(n))
                    at += n
                }
            }
            for (range in plan.ranges) original.preserve(range.start, range.length, active)
            if (plan.newSize < plan.oldSize) original.preserve(plan.newSize, plan.oldSize - plan.newSize, active)
            check(target.stamp() == expectedStamp && target.size == plan.oldSize) { "File changed outside the editor" }
            if (!active()) throw java.io.InterruptedIOException("Save cancelled before mutation")
            var staged = 0L
            try {
                for (range in plan.ranges) {
                    var at = range.start
                    while (at < range.start + range.length) {
                        val n = minOf(buffer.size.toLong(), range.start + range.length - at).toInt()
                        prepared.readFully(staged, buffer, 0, n)
                        var written = 0
                        while (written < n) {
                            val got = target.write(at + written, buffer, written, n - written)
                            if (got <= 0 || got > n - written) throw java.io.IOException("Incomplete positional write")
                            written += got
                        }
                        at += n; staged += n
                    }
                }
                // Truncate last: no unread source bytes are discarded during preparation.
                if (plan.newSize != plan.oldSize) target.truncate(plan.newSize)
                target.sync()
                return target.stamp()
            } catch (e: Exception) { throw PartialSave(e) }
        }
    }
}
