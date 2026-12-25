package com.twig.app.ui.pane

import android.content.Context
import com.twig.app.Format
import com.twig.app.index.IndexFilter
import com.twig.core.XFile
import java.math.RoundingMode
import java.text.DateFormat
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

private val sizePattern = Regex("(\\d+(?:\\.\\d+)?)\\s*([kmg]?)b?", RegexOption.IGNORE_CASE)
private val sizeUnits = mapOf("g" to (1L shl 30), "m" to (1L shl 20), "k" to (1L shl 10))

internal fun parseSearchSize(text: String): Long? {
    val value = text.trim()
    if (value.isEmpty()) return null
    val (amount, unit) = requireNotNull(sizePattern.matchEntire(value)).destructured
    val multiplier = sizeUnits[unit.lowercase()] ?: 1L
    val bytes = (amount.toBigDecimal() * multiplier.toBigDecimal()).setScale(0, RoundingMode.HALF_UP)
    require(bytes <= Long.MAX_VALUE.toBigDecimal())
    return bytes.toLong()
}

internal fun searchDateFormat(ctx: Context? = null): DateFormat {
    val locale = Format.regionalDateLocale(ctx)
    val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "yMd")
    // A missing locale pattern can leave the skeleton unexpanded.
    return SimpleDateFormat(if (pattern == "yMd") "yyyy-MM-dd" else pattern, locale).apply {
        isLenient = false
    }
}

internal fun parseSearchDate(text: String, utcFormat: DateFormat): LocalDate? {
    val value = text.trim()
    if (value.isEmpty()) return null
    val position = ParsePosition(0)
    val date = requireNotNull(utcFormat.parse(value, position))
    require(position.index == value.length)
    return Instant.ofEpochMilli(date.time).atOffset(ZoneOffset.UTC).toLocalDate()
}

/** Inclusive bounds. Date upper bounds include the whole local calendar day, including DST. */
internal fun searchFilters(
    minBytes: Long? = null,
    maxBytes: Long? = null,
    from: LocalDate? = null,
    to: LocalDate? = null,
    zone: ZoneId = ZoneId.systemDefault(),
): IndexFilter {
    fun startOfDay(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()

    return IndexFilter(
        minBytes, maxBytes,
        from?.let(::startOfDay), to?.let { startOfDay(it.plusDays(1)) - 1 },
    ).also {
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

internal fun XFile.observedSize(): Long? = size.takeIf { it >= 0 }
