package com.twig.app.ui.largeeditor

import android.app.Application
import android.content.Context
import android.net.Uri
import android.system.Os
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.twig.app.R
import com.twig.app.ShareSourceFileSystem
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
import com.twig.app.ui.CodeHighlighter

/** Native local files only: SAF and remote backends must never inherit capabilities from a scheme name. */
internal class LocalEditTarget(val file: File, val writable: Boolean, private val context: Context,
    private val pathStat: (String) -> android.system.StructStat = Os::stat,
    private val descriptorStat: (java.io.FileDescriptor) -> android.system.StructStat = Os::fstat) : EditTarget {
    private val handle = RandomAccessFile(file, "r")
    private var writer: RandomAccessFile? = null
    private var previousStamp: String? = null
    private fun descriptorVersion(): String = descriptorStat(handle.fd).let {
        "${identity(it)}:${it.st_size}:" + if (android.os.Build.VERSION.SDK_INT >= 27) "${it.st_mtim.tv_sec}:${it.st_mtim.tv_nsec}" else "${it.st_mtime}"
    }
    private var retainedVersion = descriptorVersion()
    private var retainedModified = file.lastModified()
    fun rememberVersion() { retainedVersion = descriptorVersion(); retainedModified = file.lastModified() }
    fun originalStable(): Boolean = runCatching {
        descriptorVersion() == retainedVersion &&
            (runCatching { identity(pathStat(file.path)) != identity(descriptorStat(handle.fd)) }.getOrDefault(true) ||
                file.lastModified() == retainedModified)
    }.getOrDefault(false)
    fun pathVersion(): String = pathStat(file.path).let { "${identity(it)}:${it.st_size}:${file.lastModified()}" }
    private fun identity(s: android.system.StructStat) = "${s.st_dev}:${s.st_ino}"
    override val size: Long get() = handle.length()
    override fun stamp(): String {
        val path = try { pathStat(file.path) } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.ENOENT) throw LargeEditorSession.SourceChanged()
            throw e
        }
        val opened = descriptorStat(handle.fd)
        if (identity(path) != identity(opened)) {
            android.util.Log.w("LargeEditor", "Local file identity mismatch: path ${identity(path)}, descriptor ${identity(opened)}")
            throw LargeEditorSession.SourceChanged()
        }
        // ctime tracks inode status (permissions/ownership too), not content. It can change
        // during the first read on shared storage without any bytes or mtime changing.
        val value = "${identity(path)}:${path.st_size}:${file.lastModified()}"
        previousStamp?.takeIf { it != value }?.let {
            android.util.Log.w("LargeEditor", "Local file metadata changed: $it -> $value")
        }
        previousStamp = value
        return value
    }
    override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        handle.seek(position); return handle.read(buffer, offset, length)
    }
    private fun output(): RandomAccessFile {
        check(writable)
        writer?.let { return it }
        val expected = previousStamp
        val before = stamp()
        check(expected == null || expected == before) { context.getString(R.string.editor_changed) }
        val opened = RandomAccessFile(file, "rw")
        try {
            check(identity(descriptorStat(opened.fd)) == identity(descriptorStat(handle.fd)) && stamp() == before) {
                context.getString(R.string.editor_changed)
            }
        } catch (e: Throwable) { opened.close(); throw e }
        writer = opened
        return opened
    }
    override fun write(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
        output().let { it.seek(position); it.write(bytes, offset, length) }; return length
    }
    override fun truncate(length: Long) { output().setLength(length) }
    override fun sync() { writer?.fd?.sync() }
    override fun close() { try { writer?.close() } finally { handle.close() } }
}

/** Survives Activity recreation. All document/source work is serialized on IO, including queued IME commits. */
open class LargeEditorSession(application: Application) : AndroidViewModel(application) {
    val identity: String = java.util.UUID.randomUUID().toString()
    data class PendingTextAction(val range: Pair<Long, Long>, val revision: Long)
    var pendingTextAction: PendingTextAction? = null
    private val mutex = Mutex()
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    init {
        viewModelScope.launch(Dispatchers.IO) { for (operation in queue) mutex.withLock { operation() } }
    }
    private val scratch = File(application.cacheDir, "large-editor").apply { mkdirs() }
    private val resources = ArrayList<java.io.Closeable>()
    private val batchSpools = ArrayList<EditSpool>()
    // The dialog releases its snapshot explicitly. A cancelled Activity may never receive it.
    private val exports = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ByteSnapshot, Boolean>())
    internal fun releaseExport(snapshot: ByteSnapshot) {
        exports.remove(snapshot)
        collectBatchSpools()
    }
    private fun collectBatchSpools() {
        if (batchSpools.isEmpty()) return
        val retained = document.retainedSources() + exports.flatMap { it.sources() }
        val iterator = batchSpools.iterator()
        while (iterator.hasNext()) {
            val spool = iterator.next()
            if (retained.none(spool::owns)) { runCatching { spool.close() }; resources.remove(spool); iterator.remove() }
        }
    }
    internal lateinit var target: EditTarget
    private fun collectTargets() {
        // Undo and encoded snapshots can still read the initial backing, never intermediate targets.
        resources.filterIsInstance<EditTarget>().filter { it !== target && it !== original.backing }.forEach {
            resources.remove(it)
            runCatching { it.close() }
        }
    }
    var fullText = false
        private set
    val documentCharset: Charset get() = if (fullText) UnicodeDocument.charset else charset
    val documentBom: Int get() = if (fullText) 0 else bom
    private var originalBom = byteArrayOf()
    private var unified = false
    private var prefetched: ByteArray? = null
    private var knownSourceSize: Long? = null
    private var encodedSaved: ByteSnapshot? = null
    private var savedCharset: Charset? = null
    private var savedBom = byteArrayOf()
    private var encodedRevision = -1L
    private var encodedPrepared: ByteSnapshot? = null
    private val encodedSpools = ArrayList<EditSpool>()
    private var detachedHistory: EditSpool? = null
    var sourceSize = 0L
        private set
    private fun collectEncodedSpools() {
        val retained = encodedSaved?.sources().orEmpty() + encodedPrepared?.sources().orEmpty()
        val iterator = encodedSpools.iterator()
        while (iterator.hasNext()) {
            val spool = iterator.next()
            if (retained.none(spool::owns)) { spool.close(); resources.remove(spool); iterator.remove() }
        }
    }

    fun openUnified(entry: XFile, preferred: Charset?) = openRouted(entry, preferred, preloadSmall = true)

    private fun openRouted(entry: XFile, preferred: Charset?, preloadSmall: Boolean) {
        if (sourceReady) { encodingIssue?.let { throw EncodingProblem(it) }; return }
        // A failed length probe must not seed a later lazy open with stale bytes.
        prefetched = null; knownSourceSize = null; unknownSource = null
        unified = preloadSmall
        if (entry.scheme == "file") {
            val routed = runCatching { FsRegistry.of(entry).stat(entry.path) }.getOrNull()
            if (routed != null && routed.scheme != "file") { openRouted(routed, preferred, preloadSmall); return }
        }
        var openingMetadata: XFile? = null
        if (entry.scheme != "file") {
            val fs = FsRegistry.of(entry)
            fun version(file: XFile?) = file?.let { "${it.path}:${it.size}:${it.lastModified}" }
            val before = fs.stat(entry.path)
            openingMetadata = before
            val size = before?.size ?: entry.size
            if (size <= 0 || (preloadSmall && size <= EditorLimits.SMALL_FILE_BYTES)) {
                fs.openInput(entry).use { input ->
                    val bytes = input.readNBytesCompat((EditorLimits.SMALL_FILE_BYTES + 1).toInt())
                    if (bytes.size < size) {
                        throw java.io.EOFException(getApplication<Application>().getString(R.string.err_read_failed, entry.name))
                    }
                    if (bytes.size <= EditorLimits.SMALL_FILE_BYTES) {
                        prefetched = bytes; knownSourceSize = bytes.size.toLong()
                    } else {
                        val spool = EditSpool(scratch).also { resources.add(it) }
                        spool.append(bytes)
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            check(viewModelScope.coroutineContext[Job]?.isActive == true)
                            val n = input.read(buffer); if (n < 0) break
                            if (n > 0) spool.append(buffer.copyOf(n))
                        }
                        knownSourceSize = spool.size; unknownSource = spool
                    }
                }
                val after = fs.stat(entry.path)
                if (version(before) != version(after)) throw SourceChanged()
                openingMetadata = after
            }
        }
        openDocument(entry, preferred, openingMetadata)
    }
    private var unknownSource: ByteReader? = null
    private var sourceEntry: XFile? = null
    private var sourceParent: XFile? = null
    fun currentFile(): XFile = (target as? RemoteEditFile)?.sourceFile ?: checkNotNull(sourceEntry)

    fun adoptSaved(file: XFile, parent: XFile?, snapshot: ByteSnapshot, encoding: Charset? = null, content: ByteSnapshot = document.snapshot()) {
        if (encoding != null) { charset = encoding; bom = 0; originalBom = byteArrayOf() }
        sourceEntry = file; sourceParent = parent
        target = if (file.scheme == "file") LocalEditTarget(File(file.path), true, getApplication())
            else RemoteEditFile(FsRegistry.of(file), file, scratch, knownSize = snapshot.size, initialSource = snapshot, parent = parent)
        resources.add(target)
        expectedStamp = target.stamp()
        original.detach()
        markSaved(snapshot, content)
        encodedPrepared = snapshot; encodedRevision = if (document.dirty) -1 else document.revision
        highlighter = null
        if (fullText) {
            // Save-as owns standalone encoded bytes; no undo root refers to previous source handles.
            val history = detachedHistory ?: EditSpool(scratch).also {
                it.seal(); resources.add(it); detachedHistory = it
            }
            original = PreservedReader(snapshot, history).also { it.detach() }
            collectEncodedSpools()
        }
        collectTargets()
        failedInPlace = false; sourceConflict = false; conflictWindow = null; editFailure = null
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (out.size() < limit) {
            check(viewModelScope.coroutineContext[Job]?.isActive == true)
            val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            if (n > 0) out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
    class UnmappableOutput(val encoding: Charset, val characters: String, cause: Throwable) : Exception(cause)
    private fun encodeOutput(encoding: Charset, outputBom: ByteArray): ByteArray = try {
        UnicodeDocument.encode(document.snapshot(), encoding, outputBom)
    } catch (e: java.nio.charset.CharacterCodingException) { throw UnmappableOutput(encoding, unmappableCharacters(encoding), e) }
    private fun unmappableCharacters(encoding: Charset): String {
        val reader = TextStreamReader(document.snapshot(), documentCharset)
        val encoder = encoding.newEncoder()
        val failures = ArrayList<String>()
        while (failures.size < 6) {
            val page = reader.next()
            if (!encoder.canEncode(page.text)) {
                var at = 0
                while (at < page.text.length && failures.size < 6) {
                    val cp = Character.codePointAt(page.text, at)
                    val value = String(Character.toChars(cp))
                    if (!encoder.canEncode(value) && value !in failures) failures.add(value)
                    at += Character.charCount(cp)
                }
            }
            if (page.end) break
        }
        return failures.joinToString(" ")
    }
    private fun outputSnapshot(): ByteSnapshot {
        if (!fullText) return document.snapshot()
        if (!document.dirty && charset == savedCharset && originalBom.contentEquals(savedBom)) return checkNotNull(encodedSaved)
        if (encodedRevision == document.revision) return checkNotNull(encodedPrepared)
        val bytes = encodeOutput(charset, originalBom)
        val spool = EditSpool(scratch).also { resources.add(it) }
        val result = UnicodeDocument.encodedSnapshot(checkNotNull(encodedSaved), bytes, spool)
        spool.seal()
        encodedSpools.add(spool); encodedPrepared = result; encodedRevision = document.revision
        collectEncodedSpools()
        return result
    }
    private fun markSaved(snapshot: ByteSnapshot, content: ByteSnapshot = document.snapshot()) {
        original.checkpoint()
        (target as? RemoteEditFile)?.checkpoint()
        (target as? LocalEditTarget)?.rememberVersion()
        sourceSize = snapshot.size
        if (fullText) {
            encodedSaved = snapshot; savedCharset = charset; savedBom = originalBom
            document.markSaved(content)
        } else document.markSaved(content)
    }
    fun displayText(): String {
        check(fullText && document.size <= EditorLimits.SMALL_FILE_BYTES * 2)
        val reader = TextStreamReader(document.snapshot(), documentCharset)
        return buildString {
            while (true) {
                val page = reader.next(); page.invalidAt?.let { throw TextStreamReader.InvalidBytes(it) }
                append(page.text); if (page.end) break
            }
        }
    }
    fun selectedText(start: Long, end: Long): String =
        UnicodeDocument.selectedText(document.snapshot(), start, end, documentCharset)

    fun clipboardLine(at: Long, cut: Boolean): Pair<Pair<Long, Long>, String> {
        val line = horizontalLine(at)
        val snapshot = document.snapshot()
        val cr = "\r".toByteArray(documentCharset)
        val width = cr.size
        fun hasCr(position: Long): Boolean =
            position >= documentBom && ByteArray(width).also { snapshot.readFully(position, it) }.contentEquals(cr)

        var start = line.start
        var end = line.end
        if (end < snapshot.size) {
            end += if (hasCr(end)) 2 * width else width
        } else if (cut && start > documentBom) {
            // An unterminated final line has only the preceding separator to remove.
            start -= if (hasCr(start - 2L * width)) 2 * width else width
        }
        val text = UnicodeDocument.selectedText(snapshot, line.start, end, documentCharset)
        checkDocumentSource()
        return (start to end) to text
    }

    private lateinit var original: PreservedReader
    lateinit var document: ByteDocument
        private set
    @Volatile var historyAvailability = false to false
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
    enum class EncodingIssue { UNKNOWN, UNSUPPORTED, INVALID }
    class EncodingProblem(val issue: EncodingIssue) : Exception(issue.name)
    data class EncodingInspection(val charset: Charset?, val bom: Int, val issue: EncodingIssue?,
        val page: TextStreamReader.Page)
    var sourceReady = false
        private set
    var encodingIssue: EncodingIssue? = null
        private set
    private var readOnlyReader: TextStreamReader? = null
    private var readOnlyCharset: Charset? = null
    val writable: Boolean get() = initialized && encodingIssue == null && when (val t = target) {
        is LocalEditTarget -> t.writable
        is RemoteEditFile -> t.writable && when (val fs = t.fileSystem) {
            is com.twig.app.SafFileSystem -> fs.supportsEditing(t.file)
            is ShareSourceFileSystem -> !binary && fs.hasWriteGrant(Uri.parse(t.file.path))
            else -> true
        }
        else -> false
    }
    val externalContent: Boolean get() = initialized && (target as? RemoteEditFile)?.fileSystem is ShareSourceFileSystem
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
    var lineNumberWidthHint = 1L
        private set
    var totalLineCount: Long? = null
        private set
    fun lineLocation(at: Long, through: Long = at): LineIndex.Location {
        if (sourceConflict && !fullText) throw SourceChanged()
        val snapshot = document.snapshot()
        val location = lineIndex.locate(snapshot, at, documentBom)
        val last = lineIndex.locate(snapshot, if (fullText) snapshot.size else through, documentBom)
        lineNumberWidthHint = maxOf(lineNumberWidthHint, location.number ?: 1, last.number ?: 1)
        // Reuse indexed source blocks. Do not read the final byte just to test whether EOF
        // starts a line: remote counts may outlive their downloaded page cache.
        val total = if (fullText) last else
            lineIndex.locate(snapshot, snapshot.size, documentBom, readBudget = 0, readLineStart = false)
        totalLineCount = total.number
        return location.copy(pending = location.pending || last.pending || total.pending)
    }

    fun jumpToLine(line: Long, allowScan: Boolean, proceed: (Long) -> Boolean): LineIndex.Jump {
        checkDocumentSource()
        val result = lineIndex.lineStart(document.snapshot(), documentBom, line, allowScan, proceed)
        checkDocumentSource()
        lineChanges.update { it + 1 }
        return result
    }

    fun startLineScan() {
        if (!initialized || binary || fullText || lineScanJob?.isActive == true) return
        val version = ++lineScanVersion
        scanningLines.value = true
        lineScanJob = viewModelScope.launch {
            try {
                while (isActive) {
                    val complete = work {
                        verifySource()
                        lineIndex.scanStep(if (remote) LineIndex.BLOCK_BYTES else 256 * 1024).also { verifySource() }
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
        val engine = highlighter ?: WindowHighlighter(documentCharset, documentBom).also { highlighter = it }
        val snapshot = document.snapshot()
        return engine.step(snapshot, document.revision, start, text, name) { at, count ->
            !remote || fullText || snapshot.ranges(at, count).all(::rangeAvailable)
        }
    }
    private fun message(id: Int) = getApplication<Application>().getString(id)

    fun <T> work(block: LargeEditorSession.() -> T): CompletableDeferred<T> {
        val result = CompletableDeferred<T>(viewModelScope.coroutineContext[Job])
        val sent = queue.trySend {
            val outcome = runCatching { block() }
            if (::document.isInitialized) {
                val canUndo = document.canUndo
                val canRedo = document.canRedo
                if (historyAvailability.second && !canRedo) collectBatchSpools()
                if (historyAvailability.first != canUndo || historyAvailability.second != canRedo)
                    historyAvailability = canUndo to canRedo
            }
            outcome.fold(result::complete, result::completeExceptionally)
        }
        if (sent.isFailure) result.completeExceptionally(IllegalStateException(message(R.string.editor_closed)))
        return result
    }

    private var binary = false
    /** Raw bytes share the document, source validation and saving engine without text decoding. */
    fun openBytes(entry: XFile) {
        if (sourceReady) return
        binary = true
        openRouted(entry, null, preloadSmall = false)
    }
    fun replaceBytes(start: Long, delete: Long, bytes: ByteArray) {
        check(binary && writable && editFailure == null)
        // The confirmed edit addresses the displayed document, not the external version.
        // Stage its payload before discovering a conflict, just like accepted text input.
        document.replace(start, delete, bytes)
        cursor = start + bytes.size
        verifySource()
    }
    fun readBytes(snapshot: ByteSnapshot, start: Long, count: Int): ByteArray {
        check(binary)
        verifySource()
        return ByteArray(count).also { bytes ->
            snapshot.readFully(start, bytes); verifySource()
            // Keep viewed local originals on disk, not in an unbounded RAM cache. These are
            // the bytes just validated, so no second source read or speculative full copy.
            var at = start
            for (range in snapshot.ranges(start, count.toLong())) {
                val source = range.source as? PreservedReader
                if (source?.backing is LocalEditTarget) {
                    source.remember(range.offset, bytes, (at - start).toInt(), range.length.toInt())
                    source.checkpoint()
                }
                at += range.length
            }
        }
    }
    fun searchBytes(pattern: ByteArray, fold: Boolean, limit: Int, active: () -> Boolean): List<Long> {
        check(binary)
        verifySource()
        return ByteSearch.find(document.snapshot(), pattern, fold, limit, active).also { verifySource() }
    }

    fun open(path: String, preferred: Charset?) {
        open(XFile("file", path, false), preferred)
    }

    fun open(entry: XFile, preferred: Charset?) = openDocument(entry, preferred, null)

    private fun openDocument(entry: XFile, preferred: Charset?, openingMetadata: XFile?) {
        if (sourceReady) { encodingIssue?.let { throw EncodingProblem(it) }; return }
        val localFile = if (entry.scheme == "file") File(entry.path).canonicalFile else null
        val sampleLimit = when {
            binary -> 0L
            !unified || (openingMetadata?.size ?: 0L) > EditorLimits.SMALL_FILE_BYTES -> 64 * 1024L
            else -> EditorLimits.SMALL_FILE_BYTES
        }
        val sample = if (localFile != null && localFile.isFile && localFile.canRead()) {
            val writable = localFile.canWrite()
            try {
                readOpeningSample(LocalEditTarget(localFile, writable, getApplication()), sampleLimit)
            } catch (_: SourceChanged) {
                // Reopen once before publishing a document when a local file changes during sampling.
                readOpeningSample(LocalEditTarget(localFile, writable, getApplication()), sampleLimit)
            }
        } else {
            readOpeningSample(RemoteEditFile(FsRegistry.of(entry), entry, scratch, prefetched,
                knownSourceSize, unknownSource, openingMetadata = openingMetadata), sampleLimit)
        }
        sourceEntry = entry; sourceSize = target.size
        val add = EditSpool(scratch).also { resources.add(it) }
        val history = EditSpool(scratch).also { resources.add(it) }
        original = PreservedReader(unknownSource ?: target, history)
        document = ByteDocument(original, add)
        sourceReady = true
        if (binary) {
            charset = Charsets.ISO_8859_1; bom = 0
            (target as? RemoteEditFile)?.checkpoint()
            initialized = true; cursor = 0
            return
        }
        val encodingSample = if (target.size > EditorLimits.SMALL_FILE_BYTES && sample.size > 64 * 1024)
            sample.copyOf(64 * 1024) else sample
        val decoded = TextCodec.decodeSample(encodingSample, target.size > encodingSample.size, preferred)
        val declared = preferred ?: TextCodec.bomOf(sample, 0, sample.size)?.second
        val selected = decoded?.charset ?: declared
        encodingIssue = when {
            selected == null -> EncodingIssue.UNKNOWN
            decoded == null -> EncodingIssue.INVALID
            !TextWindow.supports(selected) && !(unified && target.size <= EditorLimits.SMALL_FILE_BYTES && selected.canEncode()) -> EncodingIssue.UNSUPPORTED
            else -> null
        }
        charset = selected ?: Charsets.UTF_8
        bom = TextCodec.bomOf(sample, 0, sample.size)?.takeIf { it.second == charset }?.first?.size ?: 0
        encodingIssue?.let { throw EncodingProblem(it) }
        lineEnding = if (decoded!!.text.contains("\r\n")) "\r\n" else "\n"
        originalBom = sample.copyOfRange(0, bom)
        if (unified && target.size <= EditorLimits.SMALL_FILE_BYTES) {
            fullText = true
            encodedSaved = document.snapshot(); savedCharset = charset; savedBom = originalBom
            val decodedSource = UnicodeDocument.source(decoded.text)
            document = ByteDocument(decodedSource, add)
            lineIndex = LineIndex(documentCharset, decodedSource)
            lineIndex.scanStep(EditorLimits.FULL_TEXT_BYTES.toInt())
        } else {
            lineIndex = LineIndex(documentCharset, original)
            lineIndex.observe(original, 0, sample)
        }
        lineNumberWidthHint = lineIndex.locate(document.snapshot(),
            if (fullText) document.size else sample.size.toLong(), documentBom).number ?: 1
        if (!fullText) (target as? RemoteEditFile)?.onOriginalPage = { at, bytes ->
            lineIndex.observe(original, at, bytes)
            lineChanges.update { it + 1 }
        }
        (target as? RemoteEditFile)?.checkpoint()
        cursor = documentBom.toLong(); initialized = true
    }

    private fun readOpeningSample(opened: EditTarget, limit: Long): ByteArray {
        try {
            val stamp = if (opened is RemoteEditFile) opened.openingStamp else opened.stamp()
            val sample = ByteArray(minOf(opened.size, limit).toInt())
            try {
                (unknownSource ?: opened).readFully(0, sample)
            } catch (e: java.io.EOFException) {
                if (opened is LocalEditTarget && opened.stamp() != stamp) throw SourceChanged()
                throw e
            }
            if (opened.stamp() != stamp) throw SourceChanged()
            target = opened
            expectedStamp = stamp
            resources.add(opened)
            return sample
        } catch (e: Throwable) {
            try { opened.close() } catch (close: Throwable) { e.addSuppressed(close) }
            throw e
        }
    }

    class SourceChanged : IllegalStateException("File changed outside the editor")
    var conflictWindow: TextWindow? = null
    var sourceConflict = false
        private set
    private fun oldRangeAvailable(source: ByteReader, start: Long, length: Long): Boolean = when (source) {
        is LocalEditTarget -> source.originalStable()
        is RemoteEditFile -> source.retained(start, length)
        is PreservedReader -> source.available(start, length) { at, count -> oldRangeAvailable(source.backing, at, count) }
        else -> true // Memory, edit spools and already detached exported snapshots.
    }
    private fun freezeConflict() {
        if (sourceConflict) return
        sourceConflict = true; stopLineScan()
        (target as? RemoteEditFile)?.sealCached()
        original.invalidateUnverified()
        val backing = original.backing
        original.fallbackAvailable = { start, length -> oldRangeAvailable(backing, start, length) }
    }
    fun verifySource() {
        if (sourceConflict) throw SourceChanged()
        val same = try { target.stamp() == expectedStamp } catch (_: SourceChanged) { false }
        if (!same) { freezeConflict(); throw SourceChanged() }
        (target as? RemoteEditFile)?.checkpoint()
        original.checkpoint()
    }
    private fun checkDocumentSource() { if (!fullText) verifySource() }
    private fun rangeAvailable(range: ByteSnapshot.SourceRange): Boolean = when (val source = range.source) {
        is PreservedReader -> source.available(range.offset, range.length) { start, length ->
            oldRangeAvailable(source.backing, start, length)
        }
        else -> oldRangeAvailable(source, range.offset, range.length)
    }
    fun completeVersionAvailable(): Boolean = fullText || document.snapshot().ranges().all(::rangeAvailable)

    /** Materialize only ranges used by this result, never a deleted original tail. */
    private fun ownedSnapshot(): ByteSnapshot {
        if (fullText) return MemoryBytes(encodeOutput(charset, originalBom)).snapshot()
        check(completeVersionAvailable()) { message(R.string.editor_conflict_incomplete) }
        val spool = EditSpool(scratch).also { resources.add(it) }
        val snapshot = document.snapshot()
        val buffer = ByteArray(64 * 1024)
        var at = 0L
        while (at < snapshot.size) {
            val count = minOf(buffer.size.toLong(), snapshot.size - at).toInt()
            snapshot.readFully(at, buffer, 0, count)
            spool.append(buffer.copyOf(count)); at += count
        }
        spool.seal()
        check(completeVersionAvailable()) { message(R.string.editor_conflict_incomplete) }
        return ByteDocument(spool, spool).snapshot()
    }

    /** Explicit full backup also makes the current version independent of future source writes. */
    fun backupSnapshot(): ByteSnapshot {
        verifySource()
        if (fullText) return ownedSnapshot().also { verifySource() }
        (target as? RemoteEditFile)?.retainOriginal(expectedStamp)
        if (target is LocalEditTarget) original.preserve(0, original.size)
        verifySource()
        return document.snapshot().also { exports.add(it) }
    }

    private fun retainedRanges(source: ByteReader, start: Long, length: Long): List<WriteRange> = when (source) {
        is RemoteEditFile -> source.retainedRanges(start, length)
        is PreservedReader -> source.retainedRanges(start, length) { at, count -> retainedRanges(source.backing, at, count) }
        else -> if (oldRangeAvailable(source, start, length)) listOf(WriteRange(start, length)) else emptyList()
    }

    /** A ZIP recipe with real payloads. Missing base spans are references, never fabricated text. */
    fun writeRecovery(output: java.io.OutputStream, active: () -> Boolean = { true }) {
        check(sourceConflict)
        val snapshot = document.snapshot()
        val sources = java.util.IdentityHashMap<ByteReader, Int>()
        val zip = java.util.zip.ZipOutputStream(object : java.io.FilterOutputStream(output) {
            override fun close() { flush() } // The export flow owns the destination stream.
        })
        try { with(zip) {
            val manifest = StringBuilder("Twig edit recovery v1\nNot a complete file. Do not apply to another base automatically.\n")
            manifest.append("source=").append(currentFile().path.replace('\n', ' ')).append('\n')
            manifest.append("baseVersion=").append(expectedStamp).append("\nformat=").append(if (binary) "binary" else "text")
                .append("\ncharset=").append(if (binary) "none" else documentCharset.name())
                .append("\nsize=").append(snapshot.size).append("\nbaseSize=").append(original.size)
                .append("\noutputEncoding=").append(charset.name()).append('\n')
            var at = 0L
            var payloadIndex = 0
            for (range in snapshot.ranges()) {
                val id = sources[range.source] ?: sources.size.also {
                    sources[range.source] = it
                    manifest.append("sourceId ").append(it).append(" type=").append(range.source.javaClass.simpleName)
                        .append(" size=").append(range.source.size).append('\n')
                }
                val retained = retainedRanges(range.source, range.offset, range.length)
                var sourceAt = range.offset
                fun emit(start: Long, length: Long, available: Boolean) {
                    if (length == 0L) return
                    if (!active()) throw java.io.InterruptedIOException("Recovery export cancelled")
                    val payload = if (available) "payload/${payloadIndex++}.bin" else "MISSING"
                    manifest.append("range ").append(at).append(' ').append(length).append(" source=").append(id)
                        .append(" offset=").append(start).append(" payload=").append(payload).append('\n')
                    if (available) {
                        putNextEntry(java.util.zip.ZipEntry(payload))
                        snapshot.copyTo(this, at, length, active); closeEntry()
                    }
                    at += length
                }
                for (part in retained) {
                    emit(sourceAt, part.start - sourceAt, false)
                    emit(part.start, part.length, true)
                    sourceAt = part.start + part.length
                }
                emit(sourceAt, range.offset + range.length - sourceAt, false)
            }
            putNextEntry(java.util.zip.ZipEntry("manifest.txt")); write(manifest.toString().toByteArray(Charsets.UTF_8)); closeEntry()
            finish()
        } } finally { zip.close() }
    }

    /** Pin user consent to the external generation; recheck after complete temporary output. */
    fun externalVersion(): String = (target as? LocalEditTarget)?.pathVersion() ?: target.stamp()
    private fun writeDirectly(fs: com.twig.core.FileSystem, entry: XFile, snapshot: ByteSnapshot) {
        try {
            fs.openOutput(entry, false).use { snapshot.copyTo(it) }
            if (fs is com.twig.app.SafFileSystem) fs.verifyWrittenSize(entry, snapshot.size)
        } catch (e: Exception) {
            failedInPlace = true
            throw InPlaceSave.PartialSave(e)
        }
    }

    fun overwriteExternal(confirmedVersion: String) {
        check(sourceConflict && writable && !failedInPlace)
        val snapshot = ownedSnapshot()
        if (externalVersion() != confirmedVersion) throw SourceChanged()
        val content = document.snapshot()
        var entry = currentFile()
        if (entry.scheme == "file") {
            val file = File(entry.path)
            val attributes = Os.stat(file.path)
            val temp = File.createTempFile(".${file.name.take(40)}-", ".twigpart", file.parentFile)
            try {
                writeLocalReplacement(temp, snapshot, attributes.st_mode)
                if (externalVersion() != confirmedVersion) throw SourceChanged()
                commitLocalReplacement(temp, file)
            } finally { temp.delete() }
        } else {
            val fs = FsRegistry.of(entry)
            val replacement = RemoteEditFile(fs, entry, scratch, parent = sourceParent)
            try {
                if (fs.atomicOverwrite() || (sourceParent ?: fs.parentOf(entry)) == null) {
                    if (externalVersion() != confirmedVersion) throw SourceChanged()
                    writeDirectly(fs, entry, snapshot)
                } else {
                    saveWarning = replacement.replace(snapshot, confirmedVersion, retainBase = false)
                    entry = replacement.sourceFile
                }
            } finally { replacement.close() }
        }
        adoptSaved(entry, sourceParent ?: FsRegistry.of(entry).parentOf(entry), snapshot, content = content)
    }

    private var horizontalDocument: ByteDocument? = null
    private var horizontalRevision = -1L
    private var horizontalRange: com.twig.core.edit.TextLineRange? = null
    fun horizontalLine(at: Long,
        active: () -> Boolean = { viewModelScope.coroutineContext[Job]?.isActive == true }): com.twig.core.edit.TextLineRange {
        checkDocumentSource()
        val cached = horizontalRange
        if (horizontalDocument === document && horizontalRevision == document.revision && cached != null && at in cached.start..cached.end)
            return cached
        val snapshot = document.snapshot()
        val total = lineIndex.locate(snapshot, snapshot.size, documentBom, readBudget = 0, readLineStart = false)
        val range = if (total.number == 1L) com.twig.core.edit.TextLineRange(documentBom.toLong(), snapshot.size)
            else com.twig.core.edit.TextLineRange.find(snapshot, at, documentCharset, documentBom, active)
        checkDocumentSource()
        horizontalDocument = document; horizontalRevision = document.revision; horizontalRange = range
        return range
    }

    private var followingDocument: ByteDocument? = null
    private var followingRevision = -1L
    private var followingCache: FollowingRows? = null
    internal fun followingRows(at: Long, rowCount: Int, active: () -> Boolean): FollowingRows {
        checkDocumentSource()
        val owner = horizontalLine(at, active)
        val column = at - owner.start
        val cached = followingCache
        if (followingDocument === document && followingRevision == document.revision && cached?.owner == owner &&
            cached.column == column && (cached.rows.size >= rowCount || cached.reachesEnd)) return cached
        val snapshot = document.snapshot()
        val width = com.twig.core.edit.TextEncoding.unitBytes(documentCharset)
        var range = owner
        val rows = ArrayList<FollowingRow>()
        var last = range.end >= snapshot.size
        repeat(rowCount.coerceIn(1, 128)) {
            if (last) return@repeat
            if (!active()) throw kotlinx.coroutines.CancellationException()
            // The line range excludes CRLF. Advance over its actual delimiter, not over a
            // clipped sample's end, so an arbitrarily long row still occupies just one row.
            var next = range.end
            val delimiter = ByteArray(minOf((2 * width).toLong(), snapshot.size - next).toInt())
            snapshot.readFully(next, delimiter)
            val cr = if (width == 1) delimiter[0].toInt() and 255
                else if (documentCharset == Charsets.UTF_16LE) (delimiter[0].toInt() and 255) or ((delimiter[1].toInt() and 255) shl 8)
                else ((delimiter[0].toInt() and 255) shl 8) or (delimiter[1].toInt() and 255)
            next += if (cr == 13) width * 2 else width
            range = com.twig.core.edit.TextLineRange.find(snapshot, next, documentCharset, documentBom, active)
            val requested = if (range.end - range.start <= TextWindow.WINDOW_BYTES) range.start
                else (range.start + column).coerceAtMost(range.end)
            val sample = TextWindow.load(snapshot, requested, documentCharset, documentBom, TextCodec::strict,
                limit = range.end, active = active)
            rows.add(FollowingRow(range, sample))
            last = range.end >= snapshot.size
        }
        val number = lineLocation(owner.start, owner.start).number
        val prefix = if (column > 0) TextWindow.load(snapshot, owner.start, documentCharset, documentBom,
            TextCodec::strict, limit = owner.end, active = active) else null
        checkDocumentSource()
        return FollowingRows(owner, number, rows, last, column, prefix).also {
            followingDocument = document; followingRevision = document.revision; followingCache = it
        }
    }

    fun window(at: Long, opening: Boolean = false): TextWindow {
        editFailure?.let { throw IllegalStateException(message(R.string.editor_edit_failed), it) }
        // The sample just passed the post-read version check and contains the first window.
        val sampled = opening && remote && !fullText && at == documentBom.toLong() &&
            !sourceConflict && document.revision == 0L && (target as RemoteEditFile).retained(
                0, minOf(target.size, documentBom + TextWindow.WINDOW_BYTES + 4L))
        if (!sampled) checkDocumentSource()
        try {
            return TextWindow.load(document.snapshot(), at, documentCharset, documentBom, TextCodec::strict,
                active = { viewModelScope.coroutineContext[Job]?.isActive == true }).also { if (!sampled) checkDocumentSource() }
        } catch (e: java.nio.charset.CharacterCodingException) {
            // The UI blocks further input, then queues the mode change after already accepted edits.
            throw EncodingProblem(EncodingIssue.INVALID)
        }
    }

    /** Preview always describes original bytes, since changing the encoding reopens the file. */
    fun inspectEncoding(preferred: Charset?): EncodingInspection {
        check(sourceReady && target.stamp() == expectedStamp) { message(R.string.editor_changed) }
        val sample = ByteArray(minOf(target.size, if (unified && target.size <= EditorLimits.SMALL_FILE_BYTES) EditorLimits.SMALL_FILE_BYTES else 64 * 1024L).toInt()).also { target.readFully(0, it) }
        val decoded = TextCodec.decodeSample(sample, target.size > sample.size, preferred)
        val declared = preferred ?: TextCodec.bomOf(sample, 0, sample.size)?.second
        val selected = decoded?.charset ?: declared
        val skip = TextCodec.bomOf(sample, 0, sample.size)?.takeIf { it.second == selected }?.first?.size ?: 0
        val issue = when {
            selected == null -> EncodingIssue.UNKNOWN
            decoded == null -> EncodingIssue.INVALID
            !TextWindow.supports(selected) && !(unified && target.size <= EditorLimits.SMALL_FILE_BYTES && selected.canEncode()) -> EncodingIssue.UNSUPPORTED
            else -> null
        }
        val page = TextStreamReader(target, selected ?: Charsets.UTF_8, skip).next()
        check(target.stamp() == expectedStamp) { message(R.string.editor_changed) }
        return EncodingInspection(selected, skip, issue, page)
    }

    fun blockInvalidEncoding() {
        encodingIssue = EncodingIssue.INVALID
        stopLineScan()
    }

    /** Sequential read-only pages retain decoder state, including ISO-2022 escape sequences. */
    fun readOnlyPage(restart: Boolean): Pair<Charset?, TextStreamReader.Page> {
        check(sourceReady && target.stamp() == expectedStamp) { message(R.string.editor_changed) }
        if (restart || readOnlyReader == null) {
            readOnlyCharset = if (encodingIssue == EncodingIssue.UNKNOWN) null else charset
            readOnlyReader = TextStreamReader(document.snapshot(), documentCharset, documentBom)
        }
        val page = readOnlyReader!!.next()
        if (page.invalidAt != null && readOnlyCharset != null) encodingIssue = EncodingIssue.INVALID
        check(target.stamp() == expectedStamp) { message(R.string.editor_changed) }
        return readOnlyCharset to page
    }

    /** A cancelled Activity must not close the output while a blocking source operation still uses it. */
    suspend fun writeUtf8(output: java.io.OutputStream, progress: (Long) -> Unit) =
        writeQueued { active -> convertUtf8(output, active, progress) }
    suspend fun exportRecovery(output: java.io.OutputStream) = writeQueued { active -> writeRecovery(output, active) }
    private suspend fun writeQueued(producer: LargeEditorSession.(() -> Boolean) -> Unit) {
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]!!
        val gate = java.util.concurrent.atomic.AtomicInteger(0) // pending, running, cancelled before start
        val finished = CompletableDeferred<Unit>() // deliberately independent of the ViewModel lifetime
        val conversion = work {
            if (gate.compareAndSet(0, 1)) {
                try { producer { job.isActive } }
                finally { finished.complete(Unit) }
            }
        }
        try { conversion.await() }
        catch (e: kotlinx.coroutines.CancellationException) {
            if (!gate.compareAndSet(0, 2))
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { finished.await() }
            throw e
        }
    }

    /** Runs on the serialized source queue. No original pages are pinned solely for conversion. */
    fun convertUtf8(output: java.io.OutputStream, active: () -> Boolean, progress: (Long) -> Unit) {
        editFailure?.let { throw it }
        check(sourceReady && encodingIssue != EncodingIssue.UNKNOWN)
        checkDocumentSource()
        val snapshot = document.snapshot()
        var lastProgress = 0L
        try {
            TextStreamReader.convert(snapshot, documentCharset, documentBom, output, active) { at ->
                val now = System.nanoTime()
                if (lastProgress == 0L || now - lastProgress >= 100_000_000L || at == snapshot.size) {
                    lastProgress = now; progress(at)
                }
            }
        } catch (e: TextStreamReader.InvalidBytes) {
            throw IllegalArgumentException(getApplication<Application>().getString(R.string.editor_invalid_at, e.offset), e)
        }
        checkDocumentSource()
    }

    fun editLine(at: Long, duplicate: Boolean, down: Boolean): Long {
        check(writable && editFailure == null) { message(R.string.editor_edit_failed) }
        val revision = document.revision
        val (result, caret, changedFrom) = document.snapshot().editLine(at, documentCharset, documentBom,
            lineEnding, duplicate, down) ?: return at
        require(!fullText || result.size <= EditorLimits.FULL_TEXT_BYTES) { message(R.string.editor_text_limit) }
        checkDocumentSource()
        document.commitBatch(revision, result, changedFrom)
        highlighter?.invalidate(changedFrom, document.revision)
        cursor = caret
        return caret
    }

    fun edit(start: Long, end: Long, text: String) {
        check(writable && start >= documentBom && end >= start)
        check(editFailure == null) { message(R.string.editor_edit_failed) }
        val bytes = TextCodec.encode(text, documentCharset) ?: error(getApplication<Application>()
            .getString(R.string.editor_unmappable, charset.name()))
        require(!fullText || document.size - (end - start) + bytes.size <= EditorLimits.FULL_TEXT_BYTES) {
            message(R.string.editor_text_limit)
        }
        try {
            document.replace(start, end - start, bytes)
            highlighter?.invalidate(start, document.revision)
            cursor = start + bytes.size
            checkDocumentSource()
        } catch (e: Exception) { if (e !is SourceChanged) editFailure = e; throw e }
    }

    data class PreparedReplacement(val revision: Long, val result: ReplaceResult, internal val spool: EditSpool)
    private var preparedReplacement: PreparedReplacement? = null

    fun discardReplacement() {
        preparedReplacement?.spool?.close(); preparedReplacement = null
    }
    fun prepareReplacement(request: ReplaceRequest, runner: RegexRunner, active: () -> Boolean,
        progress: (Long, Long) -> Unit = { _, _ -> }): PreparedReplacement {
        return prepareBatch(active) { snapshot, builder ->
            BatchReplace.prepare(snapshot, builder, documentCharset, documentBom, request, runner, active, progress)
        }
    }
    fun prepareByteReplacement(pattern: ByteArray, replacement: ByteArray, start: Long = 0,
        end: Long = document.size, active: () -> Boolean = { true },
        progress: (Long, Long) -> Unit = { _, _ -> }, fold: Boolean = false): PreparedReplacement {
        check(binary)
        return prepareBatch(active) { snapshot, builder ->
            ByteReplace.prepare(snapshot, builder, pattern, replacement, start, end, active, progress, fold)
        }
    }
    private fun prepareBatch(active: () -> Boolean,
        build: (ByteSnapshot, BatchBuilder) -> ReplaceResult): PreparedReplacement {
        check(writable && editFailure == null)
        checkDocumentSource()
        discardReplacement(); collectBatchSpools()
        val spool = EditSpool(scratch)
        try {
            val snapshot = document.snapshot()
            val revision = document.revision
            val result = build(snapshot, document.batchBuilder(snapshot, spool,
                if (fullText) EditorLimits.FULL_TEXT_BYTES else Long.MAX_VALUE))
            check(active()) { "Replacement cancelled" }
            checkDocumentSource()
            return PreparedReplacement(revision, result, spool).also { preparedReplacement = it }
        } catch (e: Throwable) { spool.close(); throw e }
    }
    fun applyReplacement(prepared: PreparedReplacement) {
        check(preparedReplacement === prepared) { "Replacement preview expired" }
        checkDocumentSource()
        require(!fullText || prepared.result.snapshot.size <= EditorLimits.FULL_TEXT_BYTES) { message(R.string.editor_text_limit) }
        prepared.spool.seal()
        if (document.commitBatch(prepared.revision, prepared.result.snapshot,
                prepared.result.previews.firstOrNull()?.start ?: 0L)) {
            resources.add(prepared.spool); batchSpools.add(prepared.spool)
            highlighter = null
        } else prepared.spool.close()
        preparedReplacement = null
        collectBatchSpools()
        cursor = cursor.coerceIn(documentBom.toLong(), document.size)
    }

    data class FoundMatch(val revision: Long, val match: TextMatch)
    fun find(request: ReplaceRequest, from: Long, backwards: Boolean, runner: RegexRunner,
        active: () -> Boolean, progress: (Long, Long) -> Unit = { _, _ -> }, excludeZeroAt: Long? = null): FoundMatch? {
        check(editFailure == null)
        checkDocumentSource()
        val snapshot = document.snapshot(); val revision = document.revision
        val match = TextSearch.find(snapshot, documentCharset, documentBom, request, from, backwards, runner, active, progress, excludeZeroAt)
        check(active()) { "Search cancelled" }
        checkDocumentSource()
        return match?.let { FoundMatch(revision, it) }
    }
    data class SearchIndex(val revision: Long, val matches: List<TextMatch>) {
        fun navigate(caret: Long, current: TextMatch?, backwards: Boolean, limit: Int): Pair<TextMatch?, Boolean>? {
            val from = if (current == null) caret else if (backwards) current.start else current.end
            val index = if (backwards) matches.indexOfLast { it.end <= from && it != current }
                else matches.indexOfFirst { it.start >= from && it != current }
            if (matches.size > limit && (index < 0 || backwards && from >= matches.last().end)) return null
            if (index >= 0) return matches[index] to false
            return (if (backwards) matches.lastOrNull() else matches.firstOrNull()) to true
        }
    }

    fun validateSearchIndex(index: SearchIndex) {
        check(editFailure == null)
        checkDocumentSource()
        check(index.revision == document.revision) { "Search results changed" }
    }

    fun buildSearchIndex(request: ReplaceRequest, limit: Int, runner: RegexRunner,
        active: () -> Boolean): SearchIndex {
        check(editFailure == null)
        checkDocumentSource()
        val matches = ArrayList<TextMatch>()
        BatchReplace.scan(document.snapshot(), documentCharset, documentBom, request, runner, active) { start, end, _, _, _ ->
            matches.add(TextMatch(start, end, ""))
            matches.size < limit
        }
        checkDocumentSource()
        return SearchIndex(document.revision, matches)
    }

    fun searchHighlights(request: ReplaceRequest, start: Long, end: Long, runner: RegexRunner,
        active: () -> Boolean): List<Pair<Long, Long>> {
        checkDocumentSource()
        return TextSearch.highlights(document.snapshot(), documentCharset, documentBom, request, start, end, runner, active)
            .also { checkDocumentSource() }
    }
    fun replaceFound(found: FoundMatch) {
        check(document.revision == found.revision) { message(R.string.editor_search_stale) }
        edit(found.match.start, found.match.end, found.match.replacement)
    }

    /** A manual edit back to identical bytes can have a different undo root. */
    fun beginSave(): SavePlan = plan().also {
        if (it.kind == SaveKind.UNCHANGED && !failedInPlace) document.markSaved(document.snapshot())
    }

    fun plan(): SavePlan {
        verifySource()
        editFailure?.let { throw it }
        return SavePlan.between(encodedSaved ?: document.savedSnapshot(), outputSnapshot())
    }

    fun exportSnapshot(encoding: Charset? = null): ByteSnapshot {
        if (fullText) return MemoryBytes(encodeOutput(encoding ?: charset,
            if (encoding == null) originalBom else byteArrayOf())).snapshot()
        editFailure?.let { throw it }
        if (sourceConflict) return ownedSnapshot()
        verifySource()
        (target as? RemoteEditFile)?.retainOriginal(expectedStamp)
        if (target is LocalEditTarget) original.preserve(0, original.size)
        verifySource()
        return document.snapshot().also { exports.add(it) }
    }

    fun prefersReplacement(plan: SavePlan): Boolean =
        (fullText && !TextWindow.supports(charset)) || ((target as? RemoteEditFile)?.prefersReplacement(plan)
            ?: plan.prefersReplacement(original.bytesToPreserve(plan)))

    fun saveAsUtf8() {
        check(fullText)
        val previous = charset; val previousBom = originalBom; val previousBomSize = bom
        charset = Charsets.UTF_8; bom = 0; originalBom = byteArrayOf(); encodedRevision = -1
        try { saveReplacement() }
        catch (e: Exception) {
            charset = previous; bom = previousBomSize; originalBom = previousBom; encodedRevision = -1
            throw e
        }
    }

    fun saveOptimized(): SavePlan {
        check(writable)
        verifySource()
        check(!failedInPlace) { message(R.string.editor_recover) }
        val snapshot = outputSnapshot(); val plan = plan()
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
                if (!result.stableStorage) saveWarning = message(R.string.editor_server_acknowledged)
            } else expectedStamp = InPlaceSave.save(target, original, snapshot, plan, expectedStamp, scratch)
        } catch (e: RemoteEditFile.OverwriteUnavailable) {
            // Large and binary documents need the usual whole-file confirmation.
            if (!fullText) throw e
            saveReplacement()
            return plan
        } catch (e: InPlaceSave.PartialSave) {
            failedInPlace = true
            expectedStamp = runCatching { target.stamp() }.getOrDefault("unavailable")
            throw e
        } catch (e: Exception) {
            verifySource(); throw e
        }
        markSaved(snapshot)
        return plan
    }

    private fun writeLocalReplacement(temp: File, snapshot: ByteSnapshot, mode: Int) {
        java.io.FileOutputStream(temp).use { out ->
            snapshot.copyTo(out)
            Os.chmod(temp.path, mode and 0xFFF)
            out.fd.sync()
        }
    }

    private fun commitLocalReplacement(temp: File, file: File) {
        val staged = Os.stat(temp.path)
        // Rename replaces the directory entry atomically and preserves open old descriptors.
        check(temp.renameTo(file)) { message(R.string.editor_replace_failed) }
        try {
            // Shared storage can carry the destination's old mtime over the rename.
            val committed = Os.stat(file.path)
            if (committed.st_dev == staged.st_dev && committed.st_ino == staged.st_ino &&
                !file.setLastModified(System.currentTimeMillis())) {
                android.util.Log.w("LargeEditor", "Replacement saved but its modification time could not be updated")
            }
        } catch (e: Exception) {
            // The rename already committed. A metadata failure must not report a failed save.
            android.util.Log.w("LargeEditor", "Could not update the replacement modification time", e)
        }
    }

    /** Atomic rename on native storage; no delete-then-rename and no fallback to direct overwrite. */
    fun saveReplacement() {
        try { saveReplacementChecked() }
        catch (e: Exception) {
            if (e !is InPlaceSave.PartialSave && e !is SourceChanged) {
                try { verifySource() } catch (conflict: SourceChanged) { throw conflict }
                catch (_: Exception) { /* Keep the original transport/permission failure. */ }
            }
            throw e
        }
    }
    private fun saveReplacementChecked() {
        check(writable)
        verifySource()
        editFailure?.let { throw it }
        saveWarning = null
        val remoteTarget = target as? RemoteEditFile
        if (remoteTarget != null) {
            val snapshot = outputSnapshot()
            val entry = remoteTarget.file
            val fs = remoteTarget.fileSystem
            if (fs.atomicOverwrite() || (sourceParent ?: fs.parentOf(entry)) == null) {
                remoteTarget.retainOriginal(expectedStamp)
                check(target.stamp() == expectedStamp) { message(R.string.editor_changed) }
                writeDirectly(fs, entry, snapshot)
                val next = RemoteEditFile(fs, entry, scratch, knownSize = snapshot.size, initialSource = snapshot, parent = sourceParent)
                resources.add(next)
                expectedStamp = next.stamp()
                target = next
                collectTargets()
            } else {
                saveWarning = remoteTarget.replace(snapshot, expectedStamp)
                expectedStamp = remoteTarget.stamp()
            }
            original.detach()
            markSaved(snapshot); failedInPlace = false
            return
        }
        verifySource()
        val snapshot = outputSnapshot()
        val file = (target as LocalEditTarget).file
        val attributes = Os.stat(file.path)
        // Keep all old descriptors open: undo can still reference the old inode after replacement.
        val temp = File.createTempFile(".${file.name.take(40)}-", ".twigpart", file.parentFile)
        var replaced = false
        try {
            writeLocalReplacement(temp, snapshot, attributes.st_mode)
            verifySource()
            commitLocalReplacement(temp, file)
            replaced = true
            original.detach()
            target = LocalEditTarget(file, true, getApplication()).also { resources.add(it) }
            collectTargets()
            expectedStamp = target.stamp()
            markSaved(snapshot); failedInPlace = false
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
