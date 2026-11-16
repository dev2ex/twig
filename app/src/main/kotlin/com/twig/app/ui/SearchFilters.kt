package com.twig.app.ui

import com.twig.app.Connections
import com.twig.app.index.IndexFilter
import com.twig.core.XFile
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** Inclusive bounds. Date upper bounds include the whole local calendar day, including DST. */
internal fun searchFilters(size: String, modified: String): IndexFilter {
    fun parts(text: String): Pair<String, String> {
        if (text.isBlank()) return "" to ""
        val pair = text.trim().split("..", limit = 2)
        return pair[0].trim() to pair.getOrElse(1) { pair[0] }.trim()
    }
    fun bytes(value: String) = value.takeIf { it.isNotEmpty() }?.let { text ->
        text.toLong().also { require(it >= 0) }
    }
    fun day(value: String, upper: Boolean): Long? {
        if (value.isEmpty()) return null
        require(value.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { isLenient = false }
        val position = ParsePosition(0)
        val date = requireNotNull(format.parse(value, position))
        require(position.index == value.length)
        if (!upper) return date.time
        return Calendar.getInstance().apply { time = date; add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis - 1
    }
    val (small, large) = parts(size)
    val (from, to) = parts(modified)
    return IndexFilter(bytes(small), bytes(large), day(from, false), day(to, true)).also {
        require(it.minBytes == null || it.maxBytes == null || it.minBytes <= it.maxBytes)
        require(it.minMtimeMs == null || it.maxMtimeMs == null || it.minMtimeMs <= it.maxMtimeMs)
    }
}

internal fun IndexFilter.accepts(file: XFile): Boolean {
    // Match the observation adapter's availability policy; zero from most remote
    // listings cannot distinguish an empty file from unavailable metadata.
    val size = file.observedSize()
    val time = file.lastModified.takeIf { it > 0 }
    return (minBytes == null || (size != null && size >= minBytes)) &&
        (maxBytes == null || (size != null && size <= maxBytes)) &&
        (minMtimeMs == null || (time != null && time >= minMtimeMs)) &&
        (maxMtimeMs == null || (time != null && time <= maxMtimeMs))
}

internal fun IndexFilter.sizeInput() = if (minBytes == null && maxBytes == null) "" else "${minBytes ?: ""}..${maxBytes ?: ""}"
internal fun IndexFilter.dateInput(): String {
    if (minMtimeMs == null && maxMtimeMs == null) return ""
    val format = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
    return "${minMtimeMs?.let { format.format(java.util.Date(it)) } ?: ""}..${maxMtimeMs?.let { format.format(java.util.Date(it)) } ?: ""}"
}

internal fun XFile.observedSize(): Long? = size.takeIf { it > 0 || (it == 0L &&
    ((scheme == "file" && unixMode != null) || Connections.ofScheme(scheme)?.type == "smb")) }
