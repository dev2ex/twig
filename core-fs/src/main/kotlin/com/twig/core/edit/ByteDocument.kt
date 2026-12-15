package com.twig.core.edit

import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.io.OutputStream
import java.util.ArrayDeque

/** Positional, bounded reads. Implementations must not report a short read as a complete range. */
interface ByteReader {
    val size: Long
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

fun ByteReader.readFully(position: Long, buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset) {
    require(position >= 0 && offset >= 0 && length >= 0 && offset <= buffer.size - length)
    require(position <= size && length.toLong() <= size - position)
    var n = 0
    while (n < length) {
        val got = read(position + n, buffer, offset + n, length - n)
        if (got <= 0) throw EOFException("Incomplete document range at ${position + n}")
        check(got <= length - n)
        n += got
    }
}

/** Append-only scratch data; edits and undo payloads never accumulate as heap-sized strings. */
class EditSpool(private val directory: File) : ByteReader, Closeable {
    private val file = File.createTempFile("twig-edit-", ".tmp", directory)
    private var data: RandomAccessFile? = RandomAccessFile(file, "rw")
    private val children = ArrayList<EditSpool>()
    internal fun child(): EditSpool = EditSpool(directory).also { children.add(it) }
    fun owns(source: ByteReader): Boolean = source === this || children.any { it.owns(source) }
    override var size: Long = 0
        private set
    @Synchronized fun append(bytes: ByteArray): Long {
        val at = size
        val end = Math.addExact(size, bytes.size.toLong())
        val handle = checkNotNull(data) { "Spool is sealed" }
        handle.seek(at)
        handle.write(bytes)
        size = end
        return at
    }
    @Synchronized override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position in 0..size && offset >= 0 && length >= 0 && offset <= buffer.size - length)
        if (position == size) return -1
        fun readFrom(handle: RandomAccessFile): Int {
            handle.seek(position)
            return handle.read(buffer, offset, minOf(length.toLong(), size - position).toInt())
        }
        return data?.let(::readFrom) ?: RandomAccessFile(file, "r").use(::readFrom)
    }
    /** Immutable batch sources do not keep one or two descriptors open per historical operation. */
    @Synchronized fun seal() {
        children.forEach { it.seal() }
        data?.close(); data = null
    }
    override fun close() {
        try { children.forEach { it.close() } } finally {
            try { data?.close(); data = null } finally { file.delete() }
        }
    }
}

internal data class Piece(val source: ByteReader, val offset: Long, val length: Long)

/** Persistent AVL rope. Internal nodes contain only aggregate lengths, never absolute document offsets. */
internal class PieceNode private constructor(
    val piece: Piece?, val left: PieceNode?, val right: PieceNode?, val size: Long, val height: Int,
) {
    companion object {
        fun leaf(piece: Piece): PieceNode? = if (piece.length == 0L) null
            else PieceNode(piece, null, null, piece.length, 1)
        private fun branch(a: PieceNode, b: PieceNode) =
            PieceNode(null, a, b, Math.addExact(a.size, b.size), maxOf(a.height, b.height) + 1)
        fun join(a: PieceNode?, b: PieceNode?): PieceNode? {
            if (a == null) return b
            if (b == null) return a
            var end = a; while (end!!.piece == null) end = end.right
            var start = b; while (start!!.piece == null) start = start.left
            val ap = end.piece!!; val bp = start.piece!!
            if (ap.source === bp.source && ap.offset + ap.length == bp.offset) {
                val (before, _) = split(a, a.size - ap.length)
                val (_, after) = split(b, bp.length)
                return joinUnmerged(joinUnmerged(before, leaf(ap.copy(length = Math.addExact(ap.length, bp.length)))), after)
            }
            return joinUnmerged(a, b)
        }
        private fun joinUnmerged(a: PieceNode?, b: PieceNode?): PieceNode? {
            if (a == null) return b
            if (b == null) return a
            if (a.height > b.height + 1) return balance(a.left!!, joinUnmerged(a.right, b)!!)
            if (b.height > a.height + 1) return balance(joinUnmerged(a, b.left)!!, b.right!!)
            return branch(a, b)
        }
        private fun balance(a: PieceNode, b: PieceNode): PieceNode {
            if (a.height > b.height + 1) {
                val l = a.left!!; val r = a.right!!
                return if (l.height >= r.height) branch(l, branch(r, b))
                    else branch(branch(l, r.left!!), branch(r.right!!, b))
            }
            if (b.height > a.height + 1) {
                val l = b.left!!; val r = b.right!!
                return if (r.height >= l.height) branch(branch(a, l), r)
                    else branch(branch(a, l.left!!), branch(l.right!!, r))
            }
            return branch(a, b)
        }
        fun split(node: PieceNode?, at: Long): Pair<PieceNode?, PieceNode?> {
            if (node == null) return null to null
            require(at in 0..node.size)
            if (at == 0L) return null to node
            if (at == node.size) return node to null
            node.piece?.let { return leaf(it.copy(length = at)) to
                leaf(it.copy(offset = it.offset + at, length = it.length - at)) }
            val left = node.left!!; val right = node.right!!
            return if (at < left.size) {
                val (a, b) = split(left, at); a to join(b, right)
            } else {
                val (a, b) = split(right, at - left.size); join(left, a) to b
            }
        }
    }
}

class ByteSnapshot internal constructor(internal val root: PieceNode?) : ByteReader {
    override val size: Long get() = root?.size ?: 0
    /** Ordered source ranges; inspecting the edit recipe never reads the original file. */
    fun ranges(): Sequence<SourceRange> = pieces().map { SourceRange(it.source, it.offset, it.length) }
    fun ranges(start: Long, length: Long): Sequence<SourceRange> {
        require(start in 0..size && length >= 0 && length <= size - start)
        val (_, tail) = PieceNode.split(root, start)
        return ByteSnapshot(PieceNode.split(tail, length).first).ranges()
    }
    data class SourceRange(val source: ByteReader, val offset: Long, val length: Long)
    fun sources(): Set<ByteReader> = pieces().map { it.source }.toSet()
    internal fun pieces(): Sequence<Piece> = sequence {
        val stack = ArrayDeque<PieceNode>()
        root?.let(stack::push)
        while (stack.isNotEmpty()) {
            val n = stack.pop()
            if (n.piece != null) yield(n.piece)
            else { stack.push(n.right!!); stack.push(n.left!!) }
        }
    }
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        require(position in 0..size && offset >= 0 && length >= 0 && offset <= buffer.size - length)
        if (position == size) return -1
        val count = minOf(length.toLong(), size - position).toInt()
        fun visit(n: PieceNode, at: Long, dest: Int, want: Int) {
            n.piece?.let { it.source.readFully(it.offset + at, buffer, dest, want); return }
            val left = n.left!!
            if (at >= left.size) visit(n.right!!, at - left.size, dest, want)
            else {
                val first = minOf(want.toLong(), left.size - at).toInt()
                visit(left, at, dest, first)
                if (first < want) visit(n.right!!, 0, dest + first, want - first)
            }
        }
        if (count > 0) visit(root!!, position, offset, count)
        return count
    }
    fun copyTo(out: OutputStream, start: Long = 0, length: Long = size - start, active: () -> Boolean = { true }) {
        require(start in 0..size && length >= 0 && length <= size - start)
        val buffer = ByteArray(64 * 1024)
        var at = start
        val end = start + length
        while (at < end) {
            if (!active()) throw java.io.InterruptedIOException("Save cancelled before completion")
            val count = minOf(buffer.size.toLong(), end - at).toInt()
            readFully(at, buffer, 0, count)
            out.write(buffer, 0, count)
            at += count
        }
    }
}

/** A single-worker document. Snapshots share immutable tree nodes; sources outlive all snapshots. */
class ByteDocument(source: ByteReader, private val additions: EditSpool, private val historyLimit: Int = 128) {
    init { require(source.size >= 0 && historyLimit >= 0) }
    private var root = PieceNode.leaf(Piece(source, 0, source.size))
    private var saved = root
    private data class HistoryEntry(val snapshot: ByteSnapshot, val changedFrom: Long)
    private val undo = ArrayDeque<HistoryEntry>()
    private val redo = ArrayDeque<HistoryEntry>()
    var revision = 0L
        private set
    val size: Long get() = root?.size ?: 0
    val dirty: Boolean get() = root !== saved
    val canUndo: Boolean get() = undo.isNotEmpty()
    val canRedo: Boolean get() = redo.isNotEmpty()
    fun snapshot() = ByteSnapshot(root)
    fun savedSnapshot() = ByteSnapshot(saved)
    fun retainedSources(): Set<ByteReader> = buildSet {
        addAll(snapshot().sources()); addAll(savedSnapshot().sources())
        undo.forEach { addAll(it.snapshot.sources()) }; redo.forEach { addAll(it.snapshot.sources()) }
    }
    fun replace(start: Long, delete: Long, bytes: ByteArray) {
        require(start in 0..size && delete >= 0 && delete <= size - start)
        Math.addExact(size - delete, bytes.size.toLong())
        if (delete == 0L && bytes.isEmpty()) return
        val added = if (bytes.isEmpty()) null else PieceNode.leaf(Piece(additions, additions.append(bytes), bytes.size.toLong()))
        rememberChange(start)
        val (before, remaining) = PieceNode.split(root, start)
        val (_, after) = PieceNode.split(remaining, delete)
        root = PieceNode.join(PieceNode.join(before, added), after)
        revision++
    }
    /** Publish a prepared batch only against the exact revision it was built from. */
    fun commitBatch(expectedRevision: Long, snapshot: ByteSnapshot, changedFrom: Long = 0): Boolean {
        check(revision == expectedRevision) { "Document changed during replacement" }
        if (snapshot.root === root) return false
        rememberChange(changedFrom)
        root = snapshot.root; revision++
        return true
    }
    fun batchBuilder(snapshot: ByteSnapshot = snapshot(), spool: EditSpool = additions, maxBytes: Long = Long.MAX_VALUE) = BatchBuilder(snapshot, spool, maxBytes)

    private fun rememberChange(changedFrom: Long) {
        if (historyLimit > 0) {
            undo.addLast(HistoryEntry(snapshot(), changedFrom))
            if (undo.size > historyLimit) undo.removeFirst()
        }
        redo.clear()
    }
    fun undo(): Boolean = undoChange() != null
    fun redo(): Boolean = redoChange() != null
    fun undoChange(): Long? = restoreChange(undo, redo)
    fun redoChange(): Long? = restoreChange(redo, undo)

    private fun restoreChange(from: ArrayDeque<HistoryEntry>, to: ArrayDeque<HistoryEntry>): Long? {
        val entry = from.pollLast() ?: return null
        to.addLast(HistoryEntry(snapshot(), entry.changedFrom))
        root = entry.snapshot.root
        revision++
        return entry.changedFrom
    }
    fun discardChanges() { root = saved; undo.clear(); redo.clear(); revision++ }
    fun markSaved(snapshot: ByteSnapshot) { saved = snapshot.root }
}
