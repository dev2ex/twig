package com.twig.app.ui.index

import android.content.Context
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.index.IndexAttempt
import com.twig.app.index.IndexLibrary
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexSelection
import java.util.Date
import com.twig.app.ui.pane.DirStat
import com.twig.app.ui.pane.searchDateFormat

internal fun indexLibraryLabels(context: Context, libraries: List<IndexLibrary>): List<String> {
    var local = 0
    return libraries.map { library ->
        library.connection?.displayLabel() ?: (context.getString(R.string.index_local_source) +
            if (++local > 1) " ($local)" else "")
    }
}

internal fun IndexSelection.label(
    ctx: Context,
    compact: Boolean = false,
    showTime: Boolean = true,
): String = buildList {
    if (showTime) candidate.coveredMs?.let {
        val time = Format.dateTime(it, ctx)
        add(if (compact) "${ctx.getString(R.string.index_title)} $time" else ctx.getString(R.string.index_recorded, time))
    }
    if (candidate.scanState != IndexScanState.COMPLETE) add(ctx.getString(R.string.index_partial))
    if (candidate.lastAttempt == IndexAttempt.RUNNING) add(ctx.getString(R.string.index_updating))
    else if (candidate.lastAttempt != IndexAttempt.COMPLETE) add(ctx.getString(R.string.index_update_incomplete))
}.joinToString(" · ")

internal fun com.twig.app.index.IndexFilter.label(ctx: Context, sizeInput: Pair<String, String>? = null) = buildList {
    if (minBytes != null || maxBytes != null) {
        val from = sizeInput?.first ?: minBytes?.toString().orEmpty()
        val to = sizeInput?.second ?: maxBytes?.toString().orEmpty()
        add("${ctx.getString(R.string.common_size)}: ${"$from .. $to".trim()}")
    }
    if (minMtimeMs != null || maxMtimeMs != null) {
        val format = searchDateFormat(ctx)
        val from = minMtimeMs?.let { format.format(Date(it)) }.orEmpty()
        val to = maxMtimeMs?.let { format.format(Date(it)) }.orEmpty()
        add("${ctx.getString(R.string.info_modified)}: ${"$from .. $to".trim()}")
    }
}.joinToString(" · ")

internal fun DirStat.label(ctx: Context): String = buildList {
    if (failed) { add(ctx.getString(R.string.index_read_failed)); return@buildList }
    val count = indexes.size
    if (count == 1 && liveDirectories == 0) add(indexes.single().label(ctx))
    else if (count > 0) add(ctx.getString(R.string.index_mixed, count, liveDirectories))
    if (incomplete) add(ctx.getString(R.string.index_partial))
}.joinToString(" · ")
