package com.twig.app.ui.largeeditor

import android.app.Application
import android.content.Context
import android.system.Os
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.twig.app.R
import com.twig.app.TextCodec
import com.twig.core.edit.*
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/** Native local files only: SAF and remote backends must never inherit capabilities from a scheme name. */
internal class LocalEditTarget(val file: File, val writable: Boolean, private val context: Context) : EditTarget {
    private val handle = RandomAccessFile(file, if (writable) "rw" else "r")
    override val size: Long get() = handle.length()
    override fun stamp(): String {
        val path = Os.stat(file.path)
        val opened = Os.fstat(handle.fd)
        check(path.st_dev == opened.st_dev && path.st_ino == opened.st_ino) { context.getString(R.string.large_editor_changed) }
        return "${path.st_dev}:${path.st_ino}:${path.st_size}:${file.lastModified()}:${path.st_ctime}"
    }
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        handle.seek(position); return handle.read(buffer, offset, length)
    }
    override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
        check(writable); handle.seek(position); handle.write(bytes, offset, length); return length
    }
    override fun truncate(length: Long) { check(writable); handle.setLength(length) }
    override fun sync() { handle.fd.sync() }
    override fun close() = handle.close()
}

/** Survives Activity recreation. All document/source work is serialized on IO, including queued IME commits. */
class LargeEditorSession(application: Application) : AndroidViewModel(application) {
    private val mutex = Mutex()
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    init {
        viewModelScope.launch(Dispatchers.IO) { for (operation in queue) mutex.withLock { operation() } }
    }
    private val scratch = File(application.cacheDir, "large-editor").apply { mkdirs() }
    private val resources = ArrayList<java.io.Closeable>()
    private val batchSpools = ArrayList<EditSpool>()
    private val exportSources = HashSet<ByteReader>()
    private fun collectBatchSpools() {
        if (batchSpools.isEmpty()) return
        val retained = document.retainedSources() + exportSources
        val iterator = batchSpools.iterator()
        while (iterator.hasNext()) {
            val spool = iterator.next()
            if (retained.none(spool::owns)) { runCatching { spool.close() }; resources.remove(spool); iterator.remove() }
        }
    }
    internal lateinit var target: EditTarget
    private lateinit var firstTarget: EditTarget
    private lateinit var original: PreservedReader
    lateinit var document: ByteDocument
        private set
    var charset: Charset = Charsets.UTF_8
        private set
    var bom = 0
        private set
    var lineEnding = "\n"
        private set
    var expectedStamp = ""
        private set
    var failedInPlace = false
        private set
    var cursor = 0L
    var initialized = false
        private set
    val writable: Boolean get() = initialized && when (val t = target) {
        is LocalEditTarget -> t.writable
        is RemoteEditFile -> t.writable
        else -> false
    }
    val remote: Boolean get() = initialized && target is RemoteEditFile
    val selectiveRemote: Boolean get() = (target as? RemoteEditFile)?.supportsSelectiveSave == true
    var saveWarning: String? = null
        private set
    private var editFailure: Throwable? = null
    private var highlighter: WindowHighlighter? = null
    private lateinit var lineIndex: LineIndex
    private val lineChanges = MutableStateFlow(0L)
    val lineIndexChanges = lineChanges.asStateFlow()
    private val scanningLines = MutableStateFlow(false)
    val lineScanRunning = scanningLines.asStateFlow()
    private var lineScanJob: Job? = null
    private var lineScanVersion = 0L
    fun lineLocation(at: Long): LineIndex.Location = lineIndex.locate(document.snapshot(), at, bom)

    /** Local indexing is automatic; remote indexing requires an explicit UI request. */
    fun startLineScan() {
        if (!initialized || lineScanJob?.isActive == true) return
        val version = ++lineScanVersion
        scanningLines.value = true
        lineScanJob = viewModelScope.launch {
            try {
                while (isActive) {
                    val complete = work {
                        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
                        lineIndex.scanStep(if (remote) LineIndex.BLOCK_BYTES else 256 * 1024)
                    }.await()
                    lineChanges.update { it + 1 }
                    if (complete) break
                    delay(16)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("LargeEditor", "Line indexing stopped", e) }
            finally { if (version == lineScanVersion) scanningLines.value = false }
        }
    }
    fun stopLineScan() { lineScanJob?.cancel() }
    fun highlight(start: Long, text: String, name: String): List<com.twig.app.ui.CodeHighlighter.Token>? {
        val engine = highlighter ?: WindowHighlighter(charset, bom).also { highlighter = it }
        return engine.step(document.snapshot(), document.revision, start, text, name)
    }
    private fun message(id: Int) = getApplication<Application>().getString(id)

    fun <T> work(block: LargeEditorSession.() -> T): CompletableDeferred<T> {
        val result = CompletableDeferred<T>(viewModelScope.coroutineContext[Job])
        val sent = queue.trySend {
            try { result.complete(block()) } catch (e: Exception) { result.completeExceptionally(e) }
        }
        if (sent.isFailure) result.completeExceptionally(IllegalStateException(message(R.string.large_editor_closed)))
        return result
    }

    fun open(path: String, preferred: Charset?) {
        open(XFile("file", path, false), preferred)
    }

    fun open(entry: XFile, preferred: Charset?) {
        if (initialized) return
        if (entry.scheme == "file") {
            val file = File(entry.path).canonicalFile
            require(file.isFile && file.canRead()) { message(R.string.large_editor_local_only) }
            target = LocalEditTarget(file, file.canWrite(), getApplication()).also { resources.add(it) }
        } else {
            require(entry.scheme != "saf") { message(R.string.large_editor_local_only) }
            target = RemoteEditFile(FsRegistry.of(entry), entry, scratch).also { resources.add(it) }
        }
        firstTarget = target
        expectedStamp = target.stamp()
        val sample = ByteArray(minOf(target.size, 64 * 1024L).toInt()).also { target.readFully(0, it) }
        var decoded: TextCodec.Decoded? = null
        for (cut in 0..if (target.size > sample.size) 3 else 0) {
            if (sample.size < cut) break
            val candidate = if (preferred != null) TextCodec.decodeAs(sample, 0, sample.size - cut, preferred)
                else TextCodec.decode(sample, 0, sample.size - cut)
            if (candidate?.charset != null && TextWindow.supports(candidate.charset!!)) { decoded = candidate; break }
        }
        val encoding = decoded ?: error(message(R.string.large_editor_encoding))
        charset = encoding.charset!!; bom = encoding.bom?.size ?: 0
        lineEnding = if (encoding.text.contains("\r\n")) "\r\n" else "\n"
        val add = EditSpool(scratch).also { resources.add(it) }
        val history = EditSpool(scratch).also { resources.add(it) }
        original = PreservedReader(target, history)
        document = ByteDocument(original, add)
        lineIndex = LineIndex(charset, original)
        lineIndex.observe(original, 0, sample)
        (target as? RemoteEditFile)?.onOriginalPage = { at, bytes ->
            lineIndex.observe(original, at, bytes)
            lineChanges.update { it + 1 }
        }
        cursor = bom.toLong(); initialized = true
        if (!remote) startLineScan()
    }

    fun window(at: Long): TextWindow {
        editFailure?.let { throw IllegalStateException(message(R.string.large_editor_edit_failed), it) }
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        return TextWindow.load(document.snapshot(), at, charset, bom, TextCodec::strict)
    }

    fun edit(start: Long, end: Long, text: String) {
        check(writable && start >= bom && end >= start)
        check(editFailure == null) { message(R.string.large_editor_edit_failed) }
        try {
            check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
            val bytes = TextCodec.encode(text, charset) ?: error(message(R.string.large_editor_encoding))
            document.replace(start, end - start, bytes)
            highlighter?.invalidate(start, document.revision)
            cursor = start + bytes.size
        } catch (e: Exception) { editFailure = e; throw e }
    }

    data class PreparedReplacement(val revision: Long, val result: ReplaceResult, internal val spool: EditSpool)
    private var preparedReplacement: PreparedReplacement? = null

    fun discardReplacement() {
        preparedReplacement?.spool?.close(); preparedReplacement = null
    }
    fun prepareReplacement(request: ReplaceRequest, runner: RegexRunner, active: () -> Boolean,
        progress: (Long, Long) -> Unit = { _, _ -> }): PreparedReplacement {
        check(writable && editFailure == null)
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        discardReplacement(); collectBatchSpools()
        val spool = EditSpool(scratch)
        try {
            val snapshot = document.snapshot()
            val revision = document.revision
            val result = BatchReplace.prepare(snapshot, document.batchBuilder(snapshot, spool), charset, bom,
                request, runner, active, progress)
            check(active()) { "Replacement cancelled" }
            check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
            return PreparedReplacement(revision, result, spool).also { preparedReplacement = it }
        } catch (e: Throwable) { spool.close(); throw e }
    }
    fun applyReplacement(prepared: PreparedReplacement) {
        check(preparedReplacement === prepared) { "Replacement preview expired" }
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        prepared.spool.seal()
        if (document.commitBatch(prepared.revision, prepared.result.snapshot)) {
            resources.add(prepared.spool); batchSpools.add(prepared.spool)
            highlighter = null
        } else prepared.spool.close()
        preparedReplacement = null
        collectBatchSpools()
        cursor = cursor.coerceIn(bom.toLong(), document.size)
    }

    data class FoundMatch(val revision: Long, val match: TextMatch)
    fun find(request: ReplaceRequest, from: Long, backwards: Boolean, runner: RegexRunner,
        active: () -> Boolean, progress: (Long, Long) -> Unit = { _, _ -> }, excludeZeroAt: Long? = null): FoundMatch? {
        check(editFailure == null)
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        val snapshot = document.snapshot(); val revision = document.revision
        val match = TextSearch.find(snapshot, charset, bom, request, from, backwards, runner, active, progress, excludeZeroAt)
        check(active()) { "Search cancelled" }
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        return match?.let { FoundMatch(revision, it) }
    }
    fun replaceFound(found: FoundMatch) {
        check(document.revision == found.revision) { message(R.string.large_editor_search_stale) }
        edit(found.match.start, found.match.end, found.match.replacement)
    }

    fun plan(): SavePlan {
        editFailure?.let { throw it }
        return SavePlan.between(document.savedSnapshot(), document.snapshot())
    }

    fun exportSnapshot(): ByteSnapshot {
        editFailure?.let { throw it }
        (target as? RemoteEditFile)?.retainOriginal(expectedStamp)
        return document.snapshot().also { exportSources.addAll(it.sources()) }
    }

    fun prefersReplacement(plan: SavePlan): Boolean = (target as? RemoteEditFile)?.prefersReplacement(plan)
        ?: plan.prefersReplacement(original.bytesToPreserve(plan))

    fun saveOptimized(): SavePlan {
        check(!failedInPlace) { message(R.string.large_editor_recover) }
        val snapshot = document.snapshot(); val plan = plan()
        if (prefersReplacement(plan)) {
            saveReplacement()
            return plan
        }
        saveWarning = null
        try {
            val remoteTarget = target as? RemoteEditFile
            if (remoteTarget != null) {
                val result = remoteTarget.saveInPlace(original, snapshot, plan, expectedStamp, scratch)
                expectedStamp = result.stamp
                if (!result.stableStorage) saveWarning = message(R.string.large_editor_server_acknowledged)
            } else expectedStamp = InPlaceSave.save(target, original, snapshot, plan, expectedStamp, scratch)
        } catch (e: InPlaceSave.PartialSave) {
            failedInPlace = true
            expectedStamp = runCatching { target.stamp() }.getOrDefault("unavailable")
            throw e
        }
        document.markSaved(snapshot)
        return plan
    }

    /** Atomic rename on native storage; no delete-then-rename and no fallback to direct overwrite. */
    fun saveReplacement() {
        check(writable)
        editFailure?.let { throw it }
        saveWarning = null
        val remoteTarget = target as? RemoteEditFile
        if (remoteTarget != null) {
            val snapshot = document.snapshot()
            saveWarning = remoteTarget.replace(snapshot, expectedStamp)
            expectedStamp = remoteTarget.stamp()
            original.detach()
            document.markSaved(snapshot); failedInPlace = false
            return
        }
        check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
        val snapshot = document.snapshot()
        val file = (target as LocalEditTarget).file
        val attributes = Os.stat(file.path)
        // Keep all old descriptors open: undo can still reference the old inode after replacement.
        val temp = File.createTempFile(".${file.name.take(40)}-", ".twigpart", file.parentFile)
        var replaced = false
        try {
            java.io.FileOutputStream(temp).use { out -> snapshot.copyTo(out); out.fd.sync() }
            Os.chmod(temp.path, attributes.st_mode and 0xFFF)
            check(target.stamp() == expectedStamp) { message(R.string.large_editor_changed) }
            // Android's File.renameTo calls rename(2); both paths are siblings on the same filesystem.
            // Unlike FileSystem.rename, this explicitly replaces the existing target without deleting it first.
            check(temp.renameTo(file)) { message(R.string.large_editor_replace_failed) }
            replaced = true
            original.detach()
            val previous = target
            target = LocalEditTarget(file, true, getApplication()).also { resources.add(it) }
            if (previous !== firstTarget) { previous.close(); resources.remove(previous) }
            expectedStamp = target.stamp()
            document.markSaved(snapshot); failedInPlace = false
        } finally { if (!replaced) temp.delete() }
    }

    override fun onCleared() {
        queue.close()
        // Work has been cancelled by ViewModel; acquire its IO lock before closing live readers.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).async {
            mutex.withLock { discardReplacement(); resources.asReversed().forEach { runCatching { it.close() } }; resources.clear() }
        }
    }
}
