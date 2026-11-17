package com.twig.app.ui

import android.content.Context
import com.twig.app.R
import com.twig.app.index.IndexAttempt
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexSelection
import java.text.DateFormat
import java.util.Date

internal fun IndexSelection.label(ctx: Context): String = buildList {
    candidate.coveredMs?.let { add(ctx.getString(R.string.index_recorded,
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, ctx.resources.configuration.locales[0]).format(Date(it)))) }
    add(ctx.getString(if (candidate.scanState == IndexScanState.COMPLETE) R.string.index_complete else R.string.index_partial))
    if (candidate.knownChanged) add(ctx.getString(R.string.index_changed))
    if (candidate.lastAttempt == IndexAttempt.RUNNING) add(ctx.getString(R.string.index_updating))
    else if (candidate.lastAttempt != IndexAttempt.COMPLETE) add(ctx.getString(R.string.index_update_incomplete))
}.joinToString(" · ")

internal fun com.twig.app.index.IndexFilter.label(ctx: Context) = buildList {
    sizeInput().takeIf { it.isNotEmpty() }?.let { add(ctx.getString(R.string.info_size) + ": " + it + " B") }
    dateInput().takeIf { it.isNotEmpty() }?.let { add(ctx.getString(R.string.info_modified) + ": " + it) }
}.joinToString(" · ")

internal fun DirStat.label(ctx: Context): String = buildList {
    if (failed) { add(ctx.getString(R.string.index_read_failed)); return@buildList }
    if (indexes.size == 1 && liveDirectories == 0) add(indexes.single().label(ctx))
    else if (indexes.isNotEmpty()) add(ctx.getString(R.string.index_mixed, indexes.size, liveDirectories))
    else add(ctx.getString(R.string.index_scanned))
    if (incomplete) add(ctx.getString(R.string.index_partial))
    if (unknownSizes > 0) add(ctx.getString(R.string.index_unknown_sizes, unknownSizes))
}.joinToString(" · ")
