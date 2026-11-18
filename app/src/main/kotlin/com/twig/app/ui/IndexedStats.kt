package com.twig.app.ui

import android.content.Context
import com.twig.app.index.FileIndexes
import com.twig.app.index.IndexAccessException
import com.twig.app.index.IndexSelection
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

/** Reuse finished scans; missing sizes and skipped unreadable descendants contribute zero. */
internal fun directoryStats(ctx: Context, root: XFile, io: CoroutineDispatcher = Dispatchers.IO,
    forceLive: Boolean = false, selection: IndexSelection? = null,
    requestScan: com.twig.app.index.IndexScanRequest? = null,
): Flow<DirStat> = flow {
    val cached = try {
        if (Secrets.locked(ctx)) throw IndexAccessException()
        if (forceLive) null else FileIndexes.runtime(ctx).openRead(root, selection, exactSizes = true)?.use { read ->
            val totals = read.totals()
            currentCoroutineContext().ensureActive()
            DirStat(totals.files.toInt(), totals.directories.toInt(), totals.knownBytes,
                incomplete = !totals.exact,
                indexes = listOf(read.selection), skippedDirectories = totals.skippedDirectories.toInt())
        }
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (e: SecurityException) { DirStat(failed = true, incomplete = true)
    } catch (_: Exception) { null /* Optional storage failure: retain live statistics. */ }
    if (cached != null) { emit(cached); return@flow }
    val options = try {
        requestScan?.invoke(listOf(root)) ?: com.twig.app.index.IndexScanOptions.FULL
    } catch (e: java.util.concurrent.CancellationException) { throw e
    } catch (_: Exception) {
        emit(DirStat(failed = true, incomplete = true))
        return@flow
    }
    scanDirStat(root, io, FileIndexes.observations(ctx, "properties", options)).map {
        currentCoroutineContext().ensureActive()
        if (Secrets.locked(ctx)) throw IndexAccessException()
        it.copy(liveDirectories = 1)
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
    forceLive: Boolean = false, requestScan: com.twig.app.index.IndexScanRequest? = null,
): Flow<DirStat> = flow {
    if (Secrets.locked(ctx)) { emit(DirStat(failed = true, incomplete = true)); return@flow }
    val unique = targets.distinctBy { it.scheme to it.path.trimEnd('/') }
    val roots = unique.filter { file -> unique.none { parent ->
        parent !== file && parent.isDir && parent.scheme == file.scheme && file.path.startsWith(parent.path.trimEnd('/') + "/")
    } }
    var total = DirStat(files = roots.count { !it.isDir }, dirs = roots.count { it.isDir },
        bytes = roots.filter { !it.isDir }.sumOf { it.size.coerceAtLeast(0) })
    emit(total)
    var options: com.twig.app.index.IndexScanOptions? = null
    val choose: com.twig.app.index.IndexScanRequest = {
        options ?: (requestScan?.invoke(roots.filter { it.isDir }) ?: com.twig.app.index.IndexScanOptions.FULL).also { options = it }
    }
    for (root in roots.filter { it.isDir }) {
        var current = DirStat()
        directoryStats(ctx, root, io, forceLive, requestScan = choose).collect {
            current = it
            emit(total + it)
        }
        total += current
    }
}.flowOn(io)
