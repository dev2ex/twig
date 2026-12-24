package com.twig.app.ui.index

import android.content.Context
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexSelection
import com.twig.app.index.ScanExclusionSettings
import com.twig.app.secure.Secrets
import com.twig.core.XFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import com.twig.app.ui.pane.DirStat
import com.twig.app.ui.pane.scanDirStat

/** Reuse finished scans; missing sizes and skipped unreadable descendants contribute zero. */
internal fun directoryStats(ctx: Context, root: XFile, io: CoroutineDispatcher = Dispatchers.IO,
    forceLive: Boolean = false, selection: IndexSelection? = null,
): Flow<DirStat> = flow {
    val useIndex = !forceLive && ScanExclusionSettings.propertiesUseIndex(ctx)
    suspend fun readIndex(selected: IndexSelection?): DirStat? = try {
        FileIndexes.runtime(ctx).openRead(root, selected)?.use { read ->
            val totals = read.totals()
            currentCoroutineContext().ensureActive()
            DirStat(totals.files.toInt(), totals.directories.toInt(), totals.knownBytes,
                incomplete = !totals.exact,
                indexes = listOf(read.selection), skippedDirectories = totals.skippedDirectories.toInt())
        }
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (e: SecurityException) { DirStat(failed = true, incomplete = true)
    } catch (_: Exception) { null /* Optional storage failure: retain live statistics. */ }
    if (Secrets.locked(ctx)) { emit(DirStat(failed = true, incomplete = true)); return@flow }
    if (useIndex) readIndex(selection)?.let { emit(it); return@flow }
    val generate = useIndex && FileIndexes.supports(root)
    var published = false
    val observations = if (generate) FileIndexes.observations(ctx, "generate", onPublished = { published = true })
        else FileIndexes.observations(ctx, "properties")
    scanDirStat(root, io, observations) { scanned ->
        if (published) readIndex(null) ?: scanned else scanned
    }.map {
        currentCoroutineContext().ensureActive()
        if (Secrets.locked(ctx)) throw IndexAccessException()
        if (it.indexes.isEmpty()) it.copy(liveDirectories = 1) else it
    }.catch { error ->
        if (error is java.util.concurrent.CancellationException) throw error
        emit(DirStat(failed = true, incomplete = true))
    }.collect { emit(it) }
}.flowOn(io)

internal operator fun DirStat.plus(other: DirStat) = DirStat(files + other.files, dirs + other.dirs, bytes + other.bytes,
    incomplete || other.incomplete, failed || other.failed,
    indexes + other.indexes, liveDirectories + other.liveDirectories, skippedDirectories + other.skippedDirectories)

/** Keep overlapping selected roots disjoint and report the provenance of each directory. */
internal fun selectionStats(ctx: Context, targets: List<XFile>, io: CoroutineDispatcher = Dispatchers.IO,
    forceLive: Boolean = false,
): Flow<DirStat> = flow {
    if (Secrets.locked(ctx)) { emit(DirStat(failed = true, incomplete = true)); return@flow }
    val unique = targets.distinctBy { it.scheme to it.path.trimEnd('/') }
    val roots = unique.filter { file -> unique.none { parent ->
        parent !== file && parent.isDir && parent.scheme == file.scheme && file.path.startsWith(parent.path.trimEnd('/') + "/")
    } }
    var total = DirStat(files = roots.count { !it.isDir }, dirs = roots.count { it.isDir },
        bytes = roots.filter { !it.isDir }.sumOf { it.size.coerceAtLeast(0) })
    emit(total)
    for (root in roots.filter { it.isDir }) {
        var current = DirStat()
        directoryStats(ctx, root, io, forceLive).collect {
            current = it
            emit(total + it)
        }
        total += current
    }
}.flowOn(io)
