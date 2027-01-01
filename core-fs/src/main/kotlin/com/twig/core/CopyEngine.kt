package com.twig.core

/**
 * Cross-file-system copy / move engine.
 *
 * The essence: copying from any source to any destination = source.openInput() ->
 * destination.openOutput() streamed. So combinations like "copy a file from FTP
 * into a local archive" come for free, no NxN specialised code needed.
 *
 * All operations are blocking IO; the caller must run them on a worker thread,
 * and can receive progress via [ProgressListener], cancel via [Cancelled], and
 * decide same-name conflicts via [ConflictResolver] (overwrite / skip / rename).
 */
object CopyEngine {

    fun interface Cancelled {
        fun isCancelled(): Boolean
    }

    /** How to resolve a same-name conflict. */
    enum class Decision { OVERWRITE, SKIP, RENAME }

    fun interface ConflictResolver {
        /**
         * Called when the destination directory already contains an entry with
         * the same name as [src]; may block (UI dialog waiting on the user).
         * Returning null cancels the whole task. Same-name directories are not
         * asked about — they are merged directly.
         */
        fun resolve(src: XFile, existing: XFile): Decision?
    }

    /** Statistics for a batch of entries (total bytes / file count / dir count), for confirmation and progress display. */
    data class Plan(val bytes: Long, val files: Int, val dirs: Int)

    interface ProgressListener {
        /** Started processing a file. */
        fun onFile(file: XFile) {}
        /** The current file is being transferred without measurable byte progress. */
        fun onFileProgressUnknown() {}
        /** Preparing a deferred body. These bytes have not reached the destination yet. */
        fun onStaging(copied: Long, size: Long) {}
        /** Bytes already transferred for the current file. */
        fun onFileBytes(copied: Long, size: Long) {}
        /** Cumulative bytes transferred (across the whole task). */
        fun onBytes(copiedTotal: Long, totalBytes: Long) {}
        /** Finished (or skipped) one file / finished one directory; used for the remaining-count. */
        fun onItemDone(isDir: Boolean) {}
        /** This entry was refused because its name cannot be written into a directory (see [isSafeName]). */
        fun onRefused(file: XFile) {}
        /** Content is complete but some supported source attributes could not be preserved. */
        fun onMetadataNotPreserved(file: XFile) {}
        /** Whole task finished. */
        fun onDone() {}
    }

    /** Recursively tallies entries; cancellation stops between backend calls without returning partial totals. */
    fun plan(items: List<XFile>, cancelled: Cancelled = Cancelled { false }): Plan = plan(items, false, cancelled)

    fun plan(items: List<XFile>, followLinks: Boolean, cancelled: Cancelled = Cancelled { false }): Plan {
        var bytes = 0L
        var files = 0
        var dirs = 0
        val readers = HashMap<String, ReadBatch>()
        fun checkCancelled() {
            if (cancelled.isCancelled()) throw java.util.concurrent.CancellationException("Size planning cancelled")
        }
        fun walk(f: XFile) {
            checkCancelled()
            if (!followLinks && f.isSymbolicLink) { files++ } else if (f.isDir) {
                dirs++
                val fs = FsRegistry.of(f)
                val reader = if (fs is ReadBatchSource) readers.getOrPut(f.scheme) { fs.openReadBatch() } else fs
                val children = (reader as? CopyListingSource)?.listForCopyPlan(f) ?: reader.list(f)
                for (c in children) walk(c)
            } else {
                files++
                bytes += f.size
            }
        }
        try {
            items.forEach { walk(it) }
            checkCancelled()
            return Plan(bytes, files, dirs)
        } finally {
            for (reader in readers.values) runCatching { reader.close() }
        }
    }

    /** Estimate total bytes for a batch (used by the progress bar); directories are accumulated recursively. */
    fun totalSize(items: List<XFile>): Long = plan(items).bytes

    /** Mutable task state shared during recursion. */
    private class Task(
        val listener: ProgressListener?,
        val cancelled: Cancelled,
        val resolver: ConflictResolver,
        val total: Long,
        val move: Boolean,
        val checkpoint: TransferCheckpoint?,
        val preservePermissions: Boolean,
        val sequential: SequentialSource? = null,
    ) {
        var bytes = 0L
        var aborted = false // user picked "Cancel" in the conflict dialog
        /** Cache of destination directory listings (dir uri -> name -> entry), to avoid re-listing remote dirs per file. */
        val listed = HashMap<String, MutableMap<String, XFile>>()
        val readers = HashMap<String, ReadBatch>()
        val directoryAttributes = LinkedHashMap<String, Pair<XFile, TransferAttributes>>()
        val moveListings = mutableListOf<Pair<XFile, List<XFile>>>()
        val metadataWarnings = HashSet<String>()

        fun restore(fs: FileSystem, file: XFile, attributes: TransferAttributes): MetadataResult {
            val result = TransferMetadata.apply(fs, file, attributes)
            // Timestamp-only failures keep the historical best-effort behavior.
            if (!preservePermissions) return result.copy(complete = true)
            if (result.complete) checkpoint?.metadataFailures?.remove(file.toUri())
            else {
                checkpoint?.metadataFailures?.add(file.toUri())
                if (metadataWarnings.add(file.toUri())) listener?.onMetadataNotPreserved(file)
            }
            return result
        }

        fun source(file: XFile, destination: XFile): FileSystem {
            sequential?.let { if (it.scheme == file.scheme) return it }
            val fs = FsRegistry.of(file)
            // Mutating an archive while reading it must keep the ordinary fresh-reader path.
            return if (!move && file.scheme != destination.scheme && fs is ReadBatchSource)
                readers.getOrPut(file.scheme) { fs.openReadBatch() } else fs
        }

        fun order(files: List<XFile>, destination: XFile): List<XFile> {
            if (files.isEmpty() || cancelled.isCancelled()) return files
            val batch = source(files.first(), destination) as? ReadBatch ?: return files
            if (files.map { it.scheme }.distinct().size != 1 ||
                files.map { it.parentPath }.distinct().size != 1 || files.map { it.name }.distinct().size != files.size) return files
            // Ordering is optional. Report a failed archive open inside the normal
            // per-item attempt so its checkpoint can still be retried or skipped.
            return try { batch.order(files) } catch (_: Exception) { files }
        }
    }

    /** Copy entries in physical order without indexing or materializing the source. Owns [source]. */
    fun transferSequential(
        source: SequentialSource,
        destDir: XFile,
        listener: ProgressListener? = null,
        cancelled: Cancelled = Cancelled { false },
        resolver: ConflictResolver = ConflictResolver { _, _ -> Decision.OVERWRITE },
        checkpoint: TransferCheckpoint? = null,
        preservePermissions: Boolean = true,
    ) {
        source.use {
            checkpoint?.failure = null
            val task = Task(listener, cancelled, resolver, 0, false, checkpoint, preservePermissions, source)
            val destFs = FsRegistry.of(destDir)
            while (!cancelled.isCancelled() && !task.aborted) {
                val entry = source.next() ?: break
                val file = entry.file
                val parts = entry.components
                if (checkpoint?.isSourceSkipped(file) == true) { skipItem(file, task); continue }
                if (parts.isEmpty() || parts.any { !isSafeName(it) || it == "." }) {
                    listener?.onRefused(file)
                    continue
                }
                var directory = destDir
                try {
                    for (segment in parts.dropLast(1)) {
                        if (cancelled.isCancelled()) return
                        val children = childrenOf(task, destFs, directory)
                        val existing = children[segment]
                        if (existing != null && (!existing.isDir || existing.isSymbolicLink)) throw FsException("Destination is not a directory: $segment")
                        directory = existing ?: destFs.mkdir(directory, segment).also { children[segment] = it }
                    }
                    val rootKey = checkpoint?.let { "root:" + it.key(file, directory) }
                    if (rootKey != null && !file.isDir && checkpoint.completed.contains(rootKey) || checkpoint?.isSkipped(file, directory) == true) {
                        skipItem(file, task)
                        continue
                    }
                    if (copyRecursive(file, directory, task, parts.last())) {
                        if (rootKey != null) checkpoint.complete(rootKey)
                    }
                } catch (t: Throwable) {
                    val failure = TransferCheckpoint.Failure(file, directory, parts.last())
                    if (skipFailedEntry(task, failure, t)) continue
                    checkpoint?.let { if (it.failure == null) it.failure = failure }
                    throw t
                }
            }
            if (!cancelled.isCancelled() && !task.aborted) {
                // TAR directories can precede their children; restore deepest directories only after EOF.
                task.directoryAttributes.values.sortedByDescending { it.first.path.count { c -> c == '/' } }.forEach { (file, attributes) ->
                    task.restore(destFs, file, attributes)
                }
            }
            listener?.onDone()
        }
    }

    private fun FileSystem.sameName(left: String, right: String) =
        left.equals(right, ignoreCase = this is CaseInsensitiveNames)

    /** Existing entries of a destination directory (cached; newly created entries are added for later conflict / same-name checks). */
    private fun childrenOf(task: Task, destFs: FileSystem, destDir: XFile): MutableMap<String, XFile> =
        task.listed.getOrPut(destDir.toUri()) {
            val entries = if (destFs is CaseInsensitiveNames) java.util.TreeMap<String, XFile>(String.CASE_INSENSITIVE_ORDER)
                else linkedMapOf<String, XFile>()
            destFs.list(destDir).associateByTo(entries) { it.name }
        }

    /**
     * Copy a batch of entries into a destination directory.
     * @param move when true, delete the source after a successful copy (or, if the
     *             same FileSystem supports moveWithin, move in place); skipped /
     *             cancelled entries are not deleted.
     * @param resolver same-name file conflict decision; default is overwrite (matches legacy behaviour).
     */
    fun transfer(
        items: List<XFile>,
        destDir: XFile,
        move: Boolean,
        listener: ProgressListener? = null,
        cancelled: Cancelled = Cancelled { false },
        resolver: ConflictResolver = ConflictResolver { _, _ -> Decision.OVERWRITE },
        plannedBytes: Long = -1, // when the caller has already called plan(), pass it in to avoid a second recursive scan
        checkpoint: TransferCheckpoint? = null,
        targetNames: Map<String, String> = emptyMap(), // Optional names for top-level entries, keyed by source URI.
        targetPaths: Map<String, String> = emptyMap(), // Frozen relative paths, keyed by source URI.
        preservePermissions: Boolean = true,
    ) {
        checkpoint?.failure = null
        val pending = items.filterNot { checkpoint?.completed?.contains("root:" + checkpoint.key(it, destDir)) == true }
        val task = Task(listener, cancelled, resolver, if (plannedBytes >= 0) plannedBytes else totalSize(pending), move, checkpoint, preservePermissions)
        require(targetNames.values.all(::isSafeName)) { "Invalid destination name" }
        require(targetPaths.values.all(SourceLayout::isSafePath)) { "Invalid destination path" }
        val destFs = FsRegistry.of(destDir)
        try {
            val canOrder = targetNames.isEmpty() && targetPaths.isEmpty() && pending.size == items.size &&
                pending.none { checkpoint?.isSkipped(it, destDir) == true }
            val ordered = if (canOrder) task.order(items, destDir) else items
            for (item in ordered) {
                if (task.cancelled.isCancelled() || task.aborted) break
                // Refused, not fatal: the rest of the batch still copies (see [isSafeName])
                if (!isSafeName(item.name)) { listener?.onRefused(item); continue }
                if (checkpoint?.completed?.contains("root:" + checkpoint.key(item, destDir)) == true) continue
                if (checkpoint?.isSkipped(item, destDir) == true) {
                    skipItem(item, task)
                    continue
                }
                try {
                    // Same file system and no same-name conflict at the destination: prefer
                    // in-place move, saving a full copy.
                    val parts = targetPaths[item.toUri()]?.split('/') ?: listOf(targetNames[item.toUri()] ?: item.name)
                    var directory = destDir
                    for (segment in parts.dropLast(1)) {
                        if (task.cancelled.isCancelled()) return
                        val entries = childrenOf(task, destFs, directory)
                        val existing = entries[segment]
                        if (existing != null && (!existing.isDir || existing.isSymbolicLink)) throw FsException("Destination is not a directory: $segment")
                        directory = existing ?: destFs.mkdir(directory, segment).also { entries[segment] = it }
                    }
                    if (item.isDir && item.scheme == directory.scheme && item.path.startsWith("/") &&
                        (directory.path.trimEnd('/').equals(item.path.trimEnd('/'), ignoreCase = destFs is CaseInsensitiveNames) ||
                            directory.path.startsWith(item.path.trimEnd('/') + "/", ignoreCase = destFs is CaseInsensitiveNames)))
                        throw FsException("Cannot copy a directory into itself: ${item.name}")
                    val targetName = parts.last()
                    val entries = childrenOf(task, destFs, directory)
                    val existing = entries[targetName]
                    if (existing != null && item.scheme == existing.scheme && destFs.sameName(existing.path, item.path))
                        throw FsException("Source and destination are the same: ${item.name}")
                    if (move && item.scheme == directory.scheme && existing == null) {
                        val moved = (destFs as? CancellableMove)?.moveWithin(item, directory, targetName) {
                            if (task.cancelled.isCancelled()) throw CopyCancelled()
                        } ?: destFs.moveWithin(item, directory, targetName)
                        val lookup = (destFs as? ResumableWrite)?.takeIf { it.supportsDirectWriteLookup(directory) }
                        if (moved) {
                            // The move is already committed: a failed refresh must not make a retry repeat it.
                            val landed = runCatching { lookup?.findWriteEntries(directory, setOf(targetName))?.singleOrNull() }.getOrNull()
                            if (landed == null) task.listed.remove(directory.toUri())
                            else entries[targetName] = landed
                            val sourceParent = item.copy(path = item.parentPath).toUri()
                            task.listed[sourceParent]?.let { siblings ->
                                if (siblings[item.name]?.let { destFs.sameName(it.path, item.path) } == true) siblings.remove(item.name)
                            }
                            if (item.isDir) {
                                val source = item.toUri().trimEnd('/')
                                task.listed.keys.removeAll { it == source || it.startsWith("$source/") }
                            }
                            checkpoint?.let { it.complete("root:" + it.key(item, destDir)) }
                            listener?.onItemDone(item.isDir && !item.isSymbolicLink)
                            continue
                        }
                        // A native move can refuse an entry created after the directory snapshot.
                        lookup?.findWriteEntries(directory, setOf(targetName))?.singleOrNull()?.let {
                            entries[targetName] = it
                        }
                    }
                    val priorKey = checkpoint?.key(item, directory)
                    val needsRefresh = checkpoint != null &&
                        (priorKey in checkpoint.partials || priorKey in checkpoint.outputs)
                    val sourceFs = FsRegistry.of(item)
                    task.moveListings.clear()
                    val source = when {
                        move && sourceFs is RevisionCheckedMove -> sourceFs.prepareMove(item)
                        needsRefresh && !item.isDir -> sourceFs.stat(item.path) ?: throw FsException("Source unavailable: ${item.name}")
                        else -> item
                    }
                    val complete = copyRecursive(source, directory, task, targetName)
                    if (move && complete) {
                        // A recursive delete would also remove children added or replaced during the copy.
                        if (sourceFs is RevisionCheckedMove && source.isDir) sourceFs.prepareMove(source)
                        for ((folder, original) in task.moveListings.asReversed()) {
                            if (task.cancelled.isCancelled()) return
                            val current = sourceFs.list(folder)
                            if (original.associateBy { it.path } != current.associateBy { it.path })
                                throw FsException("Source directory changed: ${folder.path}")
                        }
                        if (task.moveListings.isNotEmpty() && task.cancelled.isCancelled()) return
                        sourceFs.delete(source)
                    }
                    if (complete) checkpoint?.let { it.complete("root:" + it.key(item, destDir)) }
                } catch (_: CopyCancelled) {
                    break
                } catch (t: Throwable) {
                    if (checkpoint != null && checkpoint.failure == null) {
                        val key = checkpoint.key(item, destDir)
                        val name = checkpoint.partials[key]?.name ?: checkpoint.outputs[key]?.name ?: item.name
                        val failure = TransferCheckpoint.Failure(item, destDir, name)
                        if (skipFailedEntry(task, failure, t)) continue
                        checkpoint.failure = failure
                    }
                    throw t
                }
            }
        } finally {
            for (reader in task.readers.values) runCatching { reader.close() }
        }
        listener?.onDone()
    }

    /** @return whether the copy completed cleanly (no skips / cancels); `move` uses this to decide whether to delete the source. */
    private fun copyRecursive(src: XFile, destDir: XFile, task: Task, targetName: String = src.name): Boolean {
        if (task.checkpoint?.isSkipped(src, destDir) == true) {
            skipItem(src, task)
            return false // A move must keep the source directory containing this entry.
        }
        val checkpoint = task.checkpoint
        val key = checkpoint?.key(src, destDir)
        val name = checkpoint?.partials?.get(key)?.name ?: checkpoint?.outputs?.get(key)?.name ?: targetName
        val attempt = TransferCheckpoint.Failure(src, destDir, name)
        return try {
            TransferWait.withCancellation({
                if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled()
            }) { copyEntry(src, destDir, task, attempt) }
        } catch (t: Throwable) {
            if (skipFailedEntry(task, attempt, t)) return false
            task.checkpoint?.let { if (it.failure == null) it.failure = attempt }
            throw t
        }
    }

    private fun skipFailedEntry(task: Task, failure: TransferCheckpoint.Failure, error: Throwable): Boolean {
        val checkpoint = task.checkpoint ?: return false
        if (!checkpoint.skipFutureFailures || task.cancelled.isCancelled() || task.aborted ||
            error !is Exception || error is CopyCancelled || error is java.util.concurrent.CancellationException ||
            error is InterruptedException) return false
        checkpoint.skip(failure)
        skipItem(failure.source, task)
        return true
    }

    private fun skipItem(src: XFile, task: Task) {
        task.bytes += if (src.isSymbolicLink) 0 else src.size.coerceAtLeast(0)
        task.listener?.onBytes(task.bytes, task.total)
        task.listener?.onItemDone(src.isDir && !src.isSymbolicLink)
    }

    private fun copyEntry(src: XFile, destDir: XFile, task: Task, attempt: TransferCheckpoint.Failure): Boolean {
        if (task.cancelled.isCancelled() || task.aborted) return false
        if (!isSafeName(src.name)) {
            // Skipped, and the directory holding it counts as incomplete — so a move keeps it
            task.listener?.onRefused(src)
            return false
        }
        val srcFs = task.source(src, destDir)
        val destFs = FsRegistry.of(destDir)
        val siblings = childrenOf(task, destFs, destDir)
        val existing = siblings[attempt.targetName]

        val attributes = if (task.preservePermissions) TransferMetadata.read(srcFs, src).forDestination(destFs)
            else TransferAttributes(modified = src.lastModified.takeIf { it > 0 })
        if (src.isSymbolicLink) return copyLink(src, destDir, srcFs, destFs, siblings, attributes, task, attempt)
        if (src.isDir) {
            if (existing?.isSymbolicLink == true) throw FsException("Destination directory is a symbolic link: ${existing.name}")
            // Same-name directory: merge into the existing directory directly.
            val newDir = if (existing?.isDir == true) existing
            else destFs.mkdir(destDir, attempt.targetName).also { siblings[it.name] = it }
            attempt.targetName = newDir.name
            var complete = true
            val sourceChildren = (srcFs as? CopyListingSource)?.listForCopy(src) ?: srcFs.list(src)
            if (task.move && srcFs is RevisionCheckedMove) task.moveListings.add(src to sourceChildren)
            for (child in task.order(sourceChildren, newDir)) {
                if (!copyRecursive(child, newDir, task)) complete = false
                if (task.cancelled.isCancelled() || task.aborted) return false
            }
            if (complete) {
                if (task.sequential != null) task.directoryAttributes[newDir.toUri()] = newDir to attributes
                else if (src.name != "." && src.name != "/") {
                    val restored = task.restore(destFs, newDir, attributes)
                    if (task.move && !restored.complete) complete = false
                }
            }
            task.listener?.onItemDone(isDir = true)
            return complete
        }

        val checkpoint = task.checkpoint
        val key = checkpoint?.key(src, destDir)
        val savedOutput = checkpoint?.outputs?.get(key)
        val savedEntry = savedOutput?.let { saved -> siblings[saved.name]?.takeIf { destFs.sameName(it.path, saved.path) } }
        if (key != null && src.size > 0 && src.lastModified > 0 &&
            key in checkpoint.completed && savedOutput != null && savedEntry != null &&
            !savedEntry.isDir && (src.size <= 0 || savedEntry.size == src.size) &&
            (savedOutput.lastModified <= 0 || savedEntry.lastModified == savedOutput.lastModified)
        ) {
            task.bytes += src.size.coerceAtLeast(0)
            task.listener?.onBytes(task.bytes, task.total)
            val restored = task.restore(destFs, savedEntry, attributes)
            task.listener?.onItemDone(false)
            return !task.move || restored.complete
        }
        if (key != null) checkpoint.completed.remove(key)
        val rememberedPartial = checkpoint?.partials?.get(key)
        var name = rememberedPartial?.name ?: savedOutput?.name ?: attempt.targetName
        attempt.targetName = name
        val collision = siblings[name]
        val approved = rememberedPartial?.replacing
        val unchangedConflict = approved != null && collision != null && destFs.sameName(approved.path, collision.path) &&
            approved.size == collision.size && approved.lastModified == collision.lastModified &&
            approved.isDir == collision.isDir && approved.revision == collision.revision
        if (collision != null && !unchangedConflict) {
            when (task.resolver.resolve(src, collision)) {
                Decision.OVERWRITE -> Unit
                Decision.SKIP -> {
                    task.bytes += src.size // advance the total progress even on skip, to keep the bar consistent
                    task.listener?.onBytes(task.bytes, task.total)
                    task.listener?.onItemDone(isDir = false)
                    return false
                }
                Decision.RENAME -> name = freeName(siblings.keys, src.name)
                null -> { task.aborted = true; return false }
            }
        }

        attempt.targetName = name
        task.listener?.onFile(src)
        // RENAME picked a free name, so only OVERWRITE still has something to protect.
        val replacing = siblings[name]
        val restore = if (task.preservePermissions && replacing != null && !replacing.isSymbolicLink &&
            (attributes.mode == null || attributes.uid == null || attributes.gid == null))
            attributes.withFallback(TransferMetadata.read(destFs, replacing, refresh = true)) else attributes
        // Replacing ends with delete(existing), which is recursive — a file must never
        // "overwrite" a folder of the same name that way.
        if (replacing?.isDir == true && !replacing.isSymbolicLink) throw FsException("A folder named ${src.name} is in the way")
        val target = try {
            val direct = if (!task.move && task.sequential == null && replacing == null &&
                rememberedPartial == null && checkpoint != null && src.scheme == destDir.scheme &&
                src.size in 1..DIRECT_NEW_FILE_MAX_SIZE && src.lastModified > 0
            ) {
                (destFs as? DirectNewFileWrite)?.writeNewFile(destDir, name) { output ->
                    openCopyInput(srcFs, src).use { input ->
                        val copied = pump(input, output, task, src.size)
                        if (copied < 0) throw CopyCancelled()
                        if (copied != src.size) throw FsException("Short copy of ${src.name}: $copied of ${src.size} bytes")
                    }
                }
            } else null
            direct ?: if (checkpoint != null && key != null && destFs is ResumableWrite && destFs.canResumeWrites(destDir) && src.size > 0 && src.lastModified > 0) {
                val previous = checkpoint.partials[key]
                val partial = if (previous == null) {
                    val tmp = destFs.createFile(destDir, SafeWrite.uniquePartialName())
                    TransferCheckpoint.Partial(tmp, name, replacing)
                } else previous.copy(name = name, replacing = replacing)
                checkpoint.partial(key, partial)
                // This lookup propagates failures; the general stat default hides them.
                val current = destFs.findWriteEntries(destDir, setOf(partial.file.name)).firstOrNull { destFs.sameName(it.path, partial.file.path) }
                val stagedSize = current?.size ?: 0L
                if (stagedSize < 0 || stagedSize > src.size) throw FsException("Invalid partial size for ${src.name}")
                val offset = minOf(stagedSize, partial.confirmedSize ?: stagedSize)
                task.bytes += offset
                task.listener?.onFileBytes(offset, src.size)
                task.listener?.onBytes(task.bytes, task.total)
                var serverCopied = offset
                var serverProgressUnknown = false
                val copiedOnServer = srcFs === destFs && task.sequential == null &&
                    (destFs as? ServerSideCopy)?.copyToPartial(src, partial.file, offset, {
                        if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled()
                    }, {
                        serverProgressUnknown = true
                        task.listener?.onFileProgressUnknown()
                    }, { count ->
                        task.bytes += count
                        serverCopied += count
                        task.listener?.onFileBytes(serverCopied, src.size)
                        task.listener?.onBytes(task.bytes, task.total)
                    }) == true
                if (!copiedOnServer) {
                    if (serverProgressUnknown) task.listener?.onFileBytes(offset, src.size)
                    openCopyInput(srcFs, src, offset).use { input ->
                        val positioned = destFs as? PositionedPartialWrite
                        val output = when {
                            positioned != null -> positioned.openPartialAt(partial.file, offset)
                            offset > 0 -> destFs.appendPartial(partial.file)
                            else -> destFs.openOutput(partial.file, false)
                        }
                        output.use {
                            if (positioned != null) {
                                checkpoint.partial(key, partial.copy(confirmedSize = offset))
                            }
                            val copied = pump(input, it, task, src.size, offset) { confirmed ->
                                if (positioned != null) {
                                    it.flush()
                                    checkpoint.partial(key, partial.copy(confirmedSize = confirmed))
                                }
                            }
                            if (copied < 0) throw CopyCancelled()
                            if (copied != src.size) throw FsException("Short copy of ${src.name}: $copied of ${src.size} bytes")
                        }
                    }
                }
                val after = destFs.findWriteEntries(destDir, setOf(partial.file.name, name))
                val staged = after.firstOrNull { destFs.sameName(it.path, partial.file.path) }
                if (staged == null || staged.isDir || staged.size != src.size) {
                    throw FsException("Incomplete destination for ${src.name}")
                }
                val old = after.firstOrNull { destFs.sameName(it.name, name) }
                if (old?.isDir == true && !old.isSymbolicLink) throw FsException("A folder named $name is in the way")
                if (old != null) destFs.delete(old)
                destFs.rename(partial.file, name).also {
                    checkpoint.partial(key, null)
                }
            } else {
                val sameConnection = srcFs === destFs && task.sequential == null
                val atomicCopy = (destFs as? AtomicServerSideCopy)?.takeIf { sameConnection }
                val serverCopy = (destFs as? ServerSideCopy)?.takeIf { sameConnection && destFs !is ResumableWrite }
                atomicCopy?.let { copyAtomicFile(it, src, destFs, destDir, name, replacing, task) }
                    ?: serverCopy?.let { copyStagedFile(it, src, destFs, destDir, name, replacing, task) }
                    ?: (destFs as? FixedLengthUpload)?.takeIf {
                        task.sequential == null && (
                            src.scheme == "file" && src.size >= 0 ||
                                !sameConnection && srcFs is SizedCopySource && src.size > 0
                        )
                    }?.let { uploadStagedFile(it, src, srcFs, destFs, destDir, name, replacing, task) }
                    ?: openCopyInput(srcFs, src).use { input ->
                        if (serverCopy != null) task.listener?.onFileBytes(0, src.size)
                        val upload = if (destFs is ExclusiveCreate && checkpoint != null && key != null)
                            checkpoint.uploads.getOrPut(key) { UploadSession() } else null
                        SafeWrite.replace(destFs, destDir, name, replacing, preserveMetadata = false, upload = upload) { output ->
                            if (output is StagedUpload && checkpoint != null && key != null)
                                output.session = upload ?: checkpoint.uploads.getOrPut(key) { UploadSession() }
                            copyToOutput(input, output, task, src)
                        }
                    }
            }
        } catch (c: CopyCancelled) {
            return false
        }
        siblings[target.name] = target
        val restored = task.restore(destFs, target, restore)
        checkpoint?.let { it.complete(key!!, target.copy(size = src.size,
            lastModified = if (restored.modified) restored.modifiedTime ?: src.lastModified else 0)) }
        task.listener?.onItemDone(isDir = false)
        return !task.move || restored.complete
    }

    private fun copyAtomicFile(
        backend: AtomicServerSideCopy, source: XFile, fs: FileSystem, directory: XFile,
        name: String, replacing: XFile?, task: Task,
    ): XFile {
        val target = fs.createFile(directory, name)
        var copied = 0L
        backend.copyAtomically(
            source, target, replacing != null,
            checkCancelled = { if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled() },
            onIndeterminate = { task.listener?.onFileProgressUnknown() },
            onBytes = { count ->
                copied += count
                task.bytes += count
                task.listener?.onFileBytes(copied, source.size)
                task.listener?.onBytes(task.bytes, task.total)
            },
        )
        return target.copy(size = copied)
    }

    private fun copyStagedFile(
        serverCopy: ServerSideCopy,
        source: XFile,
        fs: FileSystem,
        directory: XFile,
        name: String,
        replacing: XFile?,
        task: Task,
    ): XFile? {
        val partial = fs.createFile(directory, SafeWrite.uniquePartialName())
        fun checkCancelled() {
            if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled()
        }
        if (!serverCopy.copyToPartial(source, partial, 0, ::checkCancelled, {
                task.listener?.onFileProgressUnknown()
            }, {})
        ) return null

        val result = publishStagedFile(source, fs, directory, name, replacing, partial,
            source.size.takeIf { it > 0 }, ::checkCancelled)
            ?: return null
        task.bytes += result.size.coerceAtLeast(0)
        task.listener?.onFileBytes(result.size, source.size)
        task.listener?.onBytes(task.bytes, task.total)
        return result
    }

    private fun uploadStagedFile(
        backend: FixedLengthUpload, source: XFile, srcFs: FileSystem, fs: FileSystem,
        directory: XFile, name: String, replacing: XFile?, task: Task,
    ): XFile? {
        val partial = fs.createFile(directory, SafeWrite.uniquePartialName())
        fun checkCancelled() {
            if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled()
        }
        try {
            checkCancelled()
            openCopyInput(srcFs, source).use { input ->
                backend.upload(partial, source.size) { output ->
                    val copied = pump(input, output, task, source.size)
                    if (copied < 0) throw CopyCancelled()
                    if (copied != source.size) throw FsException("Size changed while copying ${source.name}: $copied of ${source.size} bytes")
                }
            }
        } catch (t: Throwable) {
            runCatching { fs.delete(partial) }
            throw t
        }
        val result = publishStagedFile(source, fs, directory, name, replacing, partial, source.size, ::checkCancelled)
        if (result == null) {
            task.bytes -= source.size
            task.listener?.onFileBytes(0, source.size)
            task.listener?.onBytes(task.bytes, task.total)
        }
        return result
    }

    private fun publishStagedFile(
        source: XFile, fs: FileSystem, directory: XFile, name: String,
        replacing: XFile?, partial: XFile, expectedSize: Long?, checkCancelled: () -> Unit,
    ): XFile? {
        val staged = try {
            checkCancelled()
            val entries = (fs as? WriteEntryLookup)?.findWriteEntries(directory, setOf(partial.name, name))
                ?: fs.list(directory)
            val output = entries.firstOrNull { fs.sameName(it.path, partial.path) }
            if (output == null || output.isDir || output.isSymbolicLink ||
                expectedSize != null && output.size != expectedSize
            ) throw FsException("Incomplete destination for ${source.name}")
            val current = entries.firstOrNull { fs.sameName(it.name, name) }
            if (current != replacing) throw FsException("Destination changed while copying: $name")
            checkCancelled()
            output
        } catch (t: Throwable) {
            runCatching { fs.delete(partial) }
            throw t
        }
        return if (replacing != null) {
            SafeWrite.commitStaged(fs, staged, name, replacing)
        } else {
            val target = fs.createFile(directory, name)
            if (!fs.moveWithin(staged, directory, name)) {
                runCatching { fs.delete(staged) }
                return null
            }
            staged.copy(path = target.path, displayName = target.displayName)
        }
    }

    private fun copyLink(src: XFile, destDir: XFile, srcFs: FileSystem, destFs: FileSystem,
                         siblings: MutableMap<String, XFile>, attributes: TransferAttributes,
                         task: Task, attempt: TransferCheckpoint.Failure): Boolean {
        val writer = destFs as? UnixMetadataWrite ?: throw FsException("Destination cannot create symbolic links")
        val target = (srcFs as? UnixMetadataSource)?.linkTarget(src) ?: src.linkTarget
            ?: throw FsException("Cannot read symbolic link: ${src.name}")
        var name = attempt.targetName
        val existing = siblings[name]
        if (existing != null) when (task.resolver.resolve(src, existing)) {
            Decision.SKIP -> { skipItem(src, task); return false }
            Decision.RENAME -> name = freeName(siblings.keys, src.name)
            Decision.OVERWRITE -> if (existing.isDir && !existing.isSymbolicLink)
                throw FsException("A folder named $name is in the way")
            null -> { task.aborted = true; return false }
        }
        attempt.targetName = name
        task.listener?.onFile(src)
        val temporary = writer.createSymbolicLink(destDir, SafeWrite.uniquePartialName(), target)
        val output = try {
            if (task.cancelled.isCancelled()) { destFs.delete(temporary); return false }
            siblings[name]?.let { destFs.delete(it) }
            destFs.rename(temporary, name)
        } catch (t: Throwable) {
            // Keep the new link if the final rename failed after deleting the old entry.
            throw SafeWrite.RenameFailed(temporary.name, name, t)
        }
        val link = output.copy(isSymbolicLink = true, isDir = false, size = 0, linkTarget = target)
        siblings[name] = link
        val restored = task.restore(destFs, link, attributes)
        task.checkpoint?.let { it.complete(it.key(src, destDir), link) }
        task.listener?.onItemDone(false)
        return !task.move || restored.complete
    }

    /** Unwinds a cancelled write; resumable writes keep their owned partial file. */
    private class CopyCancelled : RuntimeException()

    /** @return bytes written, or -1 when cancelled. */
    private fun openCopyInput(fs: FileSystem, file: XFile, offset: Long? = null): java.io.InputStream {
        if (fs is CopyReadSource) return fs.openCopyInput(file, offset ?: 0L)
        if (offset == null) return fs.openInput(file)
        val random = fs.openStreaming(file)
        return object : java.io.InputStream() {
            private var position: Long = offset

            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 255
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                random.readAt(position, b, off, len).also { if (it > 0) position += it }

            override fun close() = random.close()
        }
    }

    /** One incoming download, including a destination that stages and uploads on close. */
    fun download(input: java.io.InputStream, output: java.io.OutputStream, source: XFile,
        listener: ProgressListener, cancelled: Cancelled) {
        val task = Task(listener, cancelled, ConflictResolver { _, _ -> Decision.OVERWRITE },
            source.size, move = false, checkpoint = null, preservePermissions = false)
        try {
            copyToOutput(input, output, task, source, strictLength = true)
        } catch (_: CopyCancelled) {
            throw java.io.InterruptedIOException("Download cancelled")
        }
    }

    private fun copyToOutput(input: java.io.InputStream, output: java.io.OutputStream, task: Task,
        source: XFile, strictLength: Boolean = false) {
        try {
            val copied = pump(input, output, task, source.size)
            if (copied < 0) throw CopyCancelled()
            // ★ A move deletes the source next, so "the stream ended" is not good
            // enough proof that the copy is whole: a backend that reports a failed
            // read as EOF (the privileged `cat` did, see PrivilegedShell.openInput)
            // would hand us a short file and we would delete the only complete
            // copy. Checked inside the write so a short copy never replaces an
            // existing file either. Plain copies are not held to this — some
            // sources (third-party content providers) report sizes that are simply
            // wrong, and there the source survives anyway.
            if (strictLength && source.size > 0 && copied != source.size) throw java.io.EOFException()
            if (task.move && source.size > 0 && copied < source.size) {
                throw FsException("Short copy of ${source.name}: $copied of ${source.size} bytes")
            }
            if (output is DeferredUpload && output !is UploadProgress) task.listener?.onFileProgressUnknown()
        } catch (failure: Throwable) {
            (output as? StagedUpload)?.abort()
            throw failure
        }
    }

    private fun pump(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        task: Task,
        srcSize: Long,
        initial: Long = 0,
        onWritten: (Long) -> Unit = {},
    ): Long {
        var fileCopied = initial
        val metered = output as? UploadProgress
        val staged = output as? StagedUpload
        if (metered != null) {
            var reported = initial
            metered.onUpload = { sent, total ->
                if (task.cancelled.isCancelled() || task.aborted) throw CopyCancelled()
                // Replaying a part must never count it twice.
                if (sent > reported || sent == 0L && reported == 0L) {
                    task.bytes += sent - reported
                    reported = sent
                    task.listener?.onFileBytes(sent, total.takeIf { it > 0 } ?: srcSize)
                    task.listener?.onBytes(task.bytes, task.total)
                }
            }
            if (staged != null) task.listener?.onStaging(0, srcSize)
        }
        val onChunk: (Int) -> Unit = { n ->
            fileCopied += n
            onWritten(fileCopied)
            when {
                staged != null -> task.listener?.onStaging(fileCopied, srcSize)
                metered == null -> {
                    task.bytes += n
                    task.listener?.onFileBytes(fileCopied, srcSize)
                    task.listener?.onBytes(task.bytes, task.total)
                }
            }
        }
        // Starting a thread and allocating 3 MiB per tiny entry costs more than its IO.
        val cancelled = Cancelled { task.cancelled.isCancelled() || task.aborted }
        val done = if (srcSize in 0..SMALL_FILE_SIZE) {
            val buffer = ByteArray(srcSize.coerceIn(8192, SMALL_FILE_SIZE).toInt())
            var complete = true
            while (true) {
                var readError: Throwable? = null
                val n = readBlock(input, buffer, cancelled) { readError = it }
                if (cancelled.isCancelled()) { complete = false; break }
                if (n > 0) {
                    output.write(buffer, 0, n)
                    onChunk(n)
                }
                readError?.let { throw it as? RuntimeException ?: FsException("Read failed: ${it.message}", it) }
                if (n < 0) break
            }
            complete
        } else pipe(input, output, cancelled, onChunk)
        return if (done) fileCopied else -1
    }

    /**
     * Whether [name] can be written into a destination directory at all.
     *
     * Every backend joins `parent + "/" + name`, so a `..` (or a name carrying a separator)
     * walks out of the directory the user chose — archive entries are the classic case (zip
     * slip), but a hostile WebDAV / FTP server can list such names just as well. This is the
     * one place every copy passes through, so the check lives here rather than in each
     * backend.
     *
     * ★ Only the **name being written** is judged, never where the entry came from: an entry
     * that merely *lives* under a `..` path in an archive has a perfectly ordinary name of
     * its own and copies out normally — into the directory the user picked, as they expect.
     * A refused entry is **skipped, not fatal**: the rest of the batch still copies, the
     * containing directory counts as incomplete so a move keeps it, and the UI reports how
     * many were refused.
     *
     * `.` is allowed: it resolves to the directory itself and tar's `./a.txt` layout depends
     * on it. So is a bare `/` — [XFile.name] of a source root — which joins onto the
     * destination as the destination itself.
     */
    internal fun isSafeName(name: String): Boolean =
        name == "/" || (name.isNotEmpty() && name != ".." && '/' !in name && '\u0000' !in name)

    /** Coalesce short reads from decoders and providers before paying for a destination write. */
    private fun readBlock(
        input: java.io.InputStream,
        buffer: ByteArray,
        cancelled: Cancelled,
        onReadError: (Throwable) -> Unit,
    ): Int {
        var filled = 0
        val started = System.nanoTime()
        while (filled < buffer.size && !cancelled.isCancelled()) {
            val count = try {
                input.read(buffer, filled, buffer.size - filled)
            } catch (t: Throwable) {
                // Keep bytes already read so an owned partial can resume from them.
                onReadError(t)
                -1
            }
            if (count < 0) return if (filled == 0) -1 else filled
            filled += count
            // Keep fast short reads coalesced, but do not hide a slow download for a full MiB.
            if (filled > 0 && System.nanoTime() - started >= 150_000_000L) break
        }
        return filled
    }

    /**
     * Read / write pipeline: a background thread continuously reads from the
     * source to fill a buffer pool, while the current thread consumes and writes
     * to the destination — reads (network round trips) overlap with writes;
     * serial "read one block, write one block" throughput gets killed by latency
     * on remote sources. Does not close the two streams. Compression
     * ([com.twig.fs.archive.ArchiveWriter]) reuses this as well.
     * @param onChunk called on the caller thread for each chunk written, with
     *                its byte count (used to advance progress).
     * @return false means cancelled.
     */
    fun pipe(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        cancelled: Cancelled,
        onChunk: (Int) -> Unit = {},
    ): Boolean {
        val pool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(PIPE_DEPTH)
        repeat(PIPE_DEPTH) { pool.put(ByteArray(DEFAULT_BUFFER_SIZE)) }
        // (buffer, length); length < 0 means EOF or read error (the error is in `err`)
        val filled = java.util.concurrent.ArrayBlockingQueue<Pair<ByteArray, Int>>(PIPE_DEPTH + 1)
        val err = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val reader = Thread({
            try {
                while (true) {
                    val buf = pool.take()
                    val n = if (err.get() == null) readBlock(input, buf, cancelled, err::set) else -1
                    // Consumer exited (cancelled) and nothing is taking; let the offer time out and exit on its own
                    if (cancelled.isCancelled() ||
                        !filled.offer(buf to n, 30, java.util.concurrent.TimeUnit.SECONDS)) return@Thread
                    if (n < 0) return@Thread
                }
            } catch (ignored: InterruptedException) {
            }
        }, "twig-copy-read").apply { isDaemon = true; start() }

        try {
            while (true) {
                if (cancelled.isCancelled()) return false
                val (buf, n) = filled.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                if (cancelled.isCancelled()) return false
                if (n < 0) break
                output.write(buf, 0, n)
                pool.put(buf)
                onChunk(n)
            }
            err.get()?.let { throw it as? RuntimeException ?: FsException("Read failed: ${it.message}", it) }
            return true
        } finally {
            reader.interrupt()
        }
    }

    /** Generate a non-conflicting rename: "name (1).ext", "name (2).ext" ... */
    fun freeName(taken: Set<String>, name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while ("$base ($i)$ext" in taken) i++
        return "$base ($i)$ext"
    }

    private const val DEFAULT_BUFFER_SIZE = 1 shl 20 // 1 MB: SMB3 single-read ceiling is usually >= 1 MB; large blocks amortise round trips
    private const val PIPE_DEPTH = 3               // pipeline buffer chunk count (peak memory ~3 MB)
    // Keep resumable staging for larger files, where restarting after an interruption is costly.
    private const val DIRECT_NEW_FILE_MAX_SIZE = 8L * 1024 * 1024
    private const val SMALL_FILE_SIZE = 64L * 1024
}
