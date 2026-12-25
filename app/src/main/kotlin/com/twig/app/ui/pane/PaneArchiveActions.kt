package com.twig.app.ui.pane

import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.Format
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.isMovableSource
import com.twig.core.CopyEngine
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isWritableDir
import com.twig.fs.archive.ArchiveWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.DestinationState
import com.twig.app.ui.EncryptedFilePasswordDialog
import com.twig.app.ui.Session
import com.twig.app.ui.Transfers

internal class PaneArchiveActions(private val pane: PaneFragment) {
    // ---- Compress (pack into the other pane's current directory) ----

    /** Action bar "Compress": pack the checked items (or the green-highlighted current node when nothing is checked) into the other pane's current directory. */
    fun actionCompress(immediate: Boolean = false) {
        val sel = pane.selectionOrCurrent(readOnly = true)
        if (sel.isEmpty()) {
            pane.toast(pane.getString(R.string.msg_no_selection)); return
        }
        pane.noteSourceDirs(sel)
        val allowMove = pane.selectionOrCurrent().toHashSet().containsAll(sel)
        pane.transfer.withLiveSources(sel) { performCompress(sel, allowMove = allowMove, immediate = immediate) }
    }

    /** Compression shares destination selection with copy/move, retaining its own form fields. */
    fun performCompress(selected: List<XFile>, allowMove: Boolean = true, immediate: Boolean = false) =
        prepareCompression(selected, allowMove, immediate)

    fun performCompressFromMenu(selected: List<XFile>, anchor: XFile) =
        prepareCompression(selected, allowMove = true, immediate = false, nameFrom = anchor)

    private fun prepareCompression(selected: List<XFile>, allowMove: Boolean, immediate: Boolean, nameFrom: XFile? = null) {
        val sel = pane.transfer.normalizedSources(selected)
        if (pane.childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) != null) return
        val dest = pane.host?.siblingOf(pane)?.operationDirectory()
        val format = Prefs.compressFormat(pane.requireContext())
        val level = Prefs.compressLevel(pane.requireContext())
        val parentOf = pane.transfer.sourceParentLookup()
        val paths = pane.transfer.sourcePaths(sel, parentOf)
        // Only a shared top-level directory can become the archive's enclosing name.
        // Independent roots keep their distinguishing prefixes inside the archive.
        val structureRoot = paths?.values?.firstOrNull()?.substringBefore('/')?.takeIf { root ->
            sel.all { file ->
                val path = paths[file.toUri()]
                path?.startsWith("$root/") == true || (file.isDir && path == root)
            }
        }
        val name = "${nameFrom?.let(::archiveStem) ?: structureRoot ?: defaultArchiveName(sel)}.${format.extensionFor(level)}"
        val parents = sel.map { file ->
            pane.viewModel.renameParent(file) ?: file.takeIf { it.path.startsWith("/") && it.path != "/" }
                ?.let { XFile(it.scheme, it.parentPath, isDir = true) }
        }
        val sourceDirectory = parents.firstOrNull()?.takeIf { first ->
            first.isWritableDir() && parents.all { it?.scheme == first.scheme && it.path == first.path }
        }
        val draft = DestinationState.Draft(sel.toList(), dest, move = false,
            movable = allowMove && sel.all { it.isMovableSource() },
            compression = DestinationState.Compression(name, format, level = level, sourceDirectory = sourceDirectory,
                structureRoot = structureRoot),
            relativePaths = paths, canKeepStructure = pane.transfer.spansSourceDirectories(sel, parentOf))
        draft.compression?.saveToSource = dest?.let { draft.blockReason(it) == null } != true &&
            sourceDirectory?.let { draft.blockReason(it) == null } == true
        if (immediate && dest != null && draft.blockReason(dest) == null) {
            startCompress(sel, dest, name, format, false, null, "", level)
            return
        }
        pane.destinationState.prepare(draft)
        pane.showDestinationConfirmation()
    }

    private fun archiveStem(file: XFile): String =
        if (file.isDir) file.name else file.name.substringBeforeLast('.', file.name).ifEmpty { file.name }

    /** Single item → that item's name (file strips extension); multiple items → containing directory name. */
    private fun defaultArchiveName(sel: List<XFile>): String {
        if (sel.size == 1) {
            return archiveStem(sel[0])
        }
        val parent = sel[0].parentPath.trimEnd('/').substringAfterLast('/')
        return parent.ifEmpty { pane.viewModel.currentDir?.name?.trimEnd('/') ?: "" }.ifEmpty { "archive" }
    }

    /** If the destination name already exists, ask about overwriting first, then go to [runCompress]. */
    internal fun startCompress(
        sel: List<XFile>,
        dest: XFile,
        name: String,
        format: ArchiveWriter.Format,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        password: String,
        level: ArchiveWriter.Level = ArchiveWriter.Level.STANDARD,
        hideNames: Boolean = true,
        targetPaths: Map<String, String> = emptyMap(),
    ) {
        pane.viewLifecycleOwner.lifecycleScope.launch {
            val destFs = FsRegistry.of(dest)
            val target = runCatching { withContext(Dispatchers.IO) { destFs.createFile(dest, name) } }
                .getOrElse { pane.toast(it.message?.takeIf { message -> message.isNotBlank() } ?: pane.getString(R.string.err_failed)); return@launch }
            val exists = withContext(Dispatchers.IO) {
                runCatching { destFs.exists(target) }.getOrDefault(false)
            }
            if (!pane.hasBinding) return@launch
            if (exists) {
                AlertDialog.Builder(pane.requireContext())
                    .setMessage(pane.getString(R.string.compress_overwrite, name))
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.dialog_ok) { _, _ ->
                        runCompress(sel, dest, target, format, move, plan0, password, level, hideNames, targetPaths)
                    }
                    .show()
            } else {
                runCompress(sel, dest, target, format, move, plan0, password, level, hideNames, targetPaths)
            }
        }
    }

    /** Packing also goes through the background session (copy / compress share one progress dialog and one foreground service). */
    private fun runCompress(
        sel: List<XFile>,
        dest: XFile,
        target: XFile,
        format: ArchiveWriter.Format,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        password: String,
        level: ArchiveWriter.Level,
        hideNames: Boolean,
        targetPaths: Map<String, String>,
    ) {
        pane.transfer.launchSession(
            Transfers.Session(
                Transfers.Work.Compress(sel, dest, target, format, move, password.ifEmpty { null }, level, hideNames, targetPaths),
                R.string.progress_compress,
                pane.pathLabel(target), pane.pathIcon(target), plan0,
            ),
        )
    }

    /**
     * Password dialog for encrypted archives. Triggered by [PaneViewModel.State.passwordFor] when expanding an encrypted archive,
     * interaction mirrors the restic unlock (optional save). Wrong password just prompts again in place — no need to re-open the archive.
     *
     * Only one dialog for the same archive: state is a StateFlow, every render during the dialog's lifetime sees the same passwordFor again.
     */
    private var pwDialogFor: String? = null

    fun askArchivePassword(archive: XFile, afterUnlock: (() -> Unit)? = null) {
        val key = "${archive.scheme}:${archive.path}"
        if (pwDialogFor == key) return
        val ctx = pane.context ?: return
        pwDialogFor = key
        EncryptedFilePasswordDialog.show(
            ctx, archive.name,
            onDismiss = { pwDialogFor = null },
        ) { text, save ->
            pane.viewModel.unlockArchive(archive, text, save, expand = afterUnlock == null) { ok ->
                if (!pane.hasBinding) return@unlockArchive
                if (ok) { afterUnlock?.invoke(); return@unlockArchive }
                pane.toast(pane.getString(R.string.archive_wrong_pw))
                askArchivePassword(archive, afterUnlock)
            }
        }
    }

    /** Extract archive contents with the same destination draft and picker as copying. */
    fun performExtract(archive: XFile, original: XFile = archive, materializeConfirmed: Boolean = false) {
        if (pane.destinationState.draft != null) return
        pane.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val streaming = com.twig.fs.archive.StreamingTar.supports(archive)
                if (!streaming && !materializeConfirmed && pane.viewModel.extractionNeedsMaterialization(archive)) {
                    val message = if (archive.size > 0)
                        pane.getString(R.string.archive_confirm_materialize, archive.name, Format.size(archive.size))
                    else pane.getString(R.string.archive_confirm_materialize_unknown, archive.name)
                    AlertDialog.Builder(pane.requireContext()).setMessage(message)
                        .setNegativeButton(R.string.dialog_cancel, null)
                        .setPositiveButton(R.string.dialog_ok) { _, _ -> performExtract(archive, original, true) }
                        .show()
                    return@launch
                }
                val probe = if (streaming) {
                    val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    val loading = AlertDialog.Builder(pane.requireContext())
                        .setTitle(R.string.extract_to)
                        .setMessage(R.string.info_loading)
                        .setNegativeButton(R.string.dialog_cancel) { _, _ -> job?.cancel() }
                        .setOnCancelListener { job?.cancel() }
                        .show()
                    try {
                        withContext(Dispatchers.IO) {
                            com.twig.fs.archive.StreamingTar.probe(archive) { job?.isActive == false }
                        }
                    } finally { loading.dismiss() }
                } else null
                val sources = if (streaming) listOf(archive) else pane.viewModel.extractionSources(archive)
                // tar.gz and its shorthand forms extract the tar's contents in one action.
                if (!streaming && FsRegistry.of(com.twig.fs.archive.Archives.schemeFor(archive)!!) is com.twig.fs.archive.SingleFileSystem &&
                    sources.size == 1 && sources.single().extension == "tar") {
                    performExtract(sources.single(), original)
                    return@launch
                }
                val dest = pane.host?.siblingOf(pane)?.operationDirectory()
                val sourceDirectory = (pane.viewModel.renameParent(original) ?: withContext(Dispatchers.IO) {
                    FsRegistry.of(original).parentOf(original)
                })?.takeIf { it.isWritableDir() }
                if (pane.destinationState.draft != null) return@launch
                pane.noteSourceDirs(listOf(original))
                val draft = DestinationState.Draft(sources, dest, move = false, movable = false,
                    relativePaths = emptyMap(), extraction = DestinationState.Extraction(original, sourceDirectory,
                        folderName = DestinationState.Extraction.folderName(original, probe?.roots?.size ?: sources.size),
                        streamingTar = archive.takeIf { streaming }, streamingProbe = probe))
                draft.extraction?.saveToSource = dest?.let { draft.blockReason(it) == null } != true &&
                    sourceDirectory?.let { draft.blockReason(it) == null } == true
                pane.destinationState.prepare(draft)
                pane.showDestinationConfirmation()
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: com.twig.fs.archive.ArchivePasswordException) {
                askArchivePassword(archive) { performExtract(archive, original, materializeConfirmed) }
            } catch (t: Exception) {
                pane.toast(t.message ?: pane.getString(R.string.err_failed))
            }
        }
    }

    /**
     * "This needs downloading, continue?" dialog. Triggered by [PaneViewModel.State.confirmMaterialize]
     * when a tap would materialize a large (or unknown-size) nested archive to local
     * cache before it can be browsed (see [PaneViewModel.materializeConfirmNeeded]).
     */
    private var materializeDialogFor: String? = null

    fun askMaterializeConfirm(file: XFile) {
        val key = "${file.scheme}:${file.path}"
        if (materializeDialogFor == key) return
        val ctx = pane.context ?: return
        materializeDialogFor = key
        val rowKey = pane.viewModel.state.value.currentKey ?: PaneViewModel.fileKey(file)
        val msg = if (pane.viewModel.isSqlite(file, rowKey)) {
            pane.getString(R.string.sqlite_snapshot_confirm, file.name)
        } else if (file.size > 0) {
            pane.getString(R.string.archive_confirm_materialize, file.name, Format.size(file.size))
        } else {
            pane.getString(R.string.archive_confirm_materialize_unknown, file.name)
        }
        AlertDialog.Builder(ctx)
            .setMessage(msg)
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> pane.viewModel.answerMaterializeConfirm(file, false) }
            .setPositiveButton(R.string.dialog_ok) { _, _ -> pane.viewModel.answerMaterializeConfirm(file, true) }
            .setOnCancelListener { pane.viewModel.answerMaterializeConfirm(file, false) }
            .setOnDismissListener { materializeDialogFor = null }
            .show()
    }
}
