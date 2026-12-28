package com.twig.app

import android.content.Context
import android.content.res.Resources
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.text.DateFormat
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Date
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Lightweight formatting utilities, avoiding extra dependencies. */
object Format {
    private data class DateFormats(
        val locale: Locale, val mode: Int, val zone: TimeZone,
        val date: DateFormat, val time: DateFormat, val timeWithSeconds: DateFormat,
    )
    // File properties can be fetched concurrently; DateFormat is not thread-safe.
    private val dates = ThreadLocal<DateFormats>()
    private val sizeUnits = arrayOf("KB", "MB", "GB", "TB")
    private val sizePrecision = MathContext(3, RoundingMode.HALF_UP)
    private val sizeFormats = ThreadLocal<DecimalFormat>()

    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < sizeUnits.lastIndex) {
            v /= 1024.0
            i++
        }
        val format = sizeFormats.get() ?: DecimalFormat(
            "0.##", DecimalFormatSymbols.getInstance().apply { zeroDigit = '0' },
        ).also { sizeFormats.set(it) }
        // Keep all four integer digits just below the next unit boundary.
        val displayValue = if (v >= 1000 && v < 1024) v.toLong()
            else BigDecimal(v, sizePrecision)
        return "${format.format(displayValue)} ${sizeUnits[i]}"
    }

    /**
     * Display text for size; returns null when **unknown**, callers use that to hide the
     * whole field.
     *
     * Media servers (Jellyfin/Emby) simply don't expose byte counts for entries like
     * photos — `Photo` has no `MediaSources`, and `Size` isn't in `ItemFields`, so we
     * can only probe via `Range` (see `JellyfinFileSystem.withSizes`; that step has
     * count and time gates, and stays at 0 once exceeded). Showing 0 as "0 B" is **wrong**:
     * it's not an empty file, just one we didn't ask about.
     *
     * The single entry inside single-file compression ([com.twig.fs.archive.SingleFileSystem])
     * is the second case: bz2 has no "original size" field at all, zst has one but it lives in
     * the **frame header**, so `tar --zstd -cf` (the common way to make .tar.zst) leaves it
     * empty via piped compression — at header-write time the size is still unknown. gz/xz
     * are not in this category: their length is written at the **end** of the stream and
     * back-filled after compression, so the pipe case still has it.
     *
     * ★ Criterion accepts only these two cases plus size == 0: zero-byte files really
     * exist on local / SMB, hiding those would be the other kind of wrong — at which
     * point "0 B" is exactly what should be shown.
     */
    fun sizeOrNull(file: com.twig.core.XFile): String? {
        if (file.size > 0) return size(file.size)
        if (com.twig.fs.archive.SingleFileSystem.sizeMayBeUnknown(file.scheme)) return null
        val fromMediaServer = runCatching {
            Connections.ofScheme(file.scheme)?.isMediaServer() == true
        }.getOrDefault(false)
        return if (fromMediaServer) null else size(file.size)
    }

    fun time(millis: Long, ctx: Context): String {
        return if (millis > 0) dateTime(millis, ctx) else ""
    }

    fun dateTime(millis: Long, ctx: Context, seconds: Boolean = false): String {
        val formats = dateFormats(ctx)
        val date = Date(millis)
        val time = if (seconds) formats.timeWithSeconds else formats.time
        return "${formats.date.format(date)} ${time.format(date)}"
    }

    private fun dateFormats(ctx: Context): DateFormats {
        // AppCompat's app language must not override the user's regional date order.
        val locale = regionalDateLocale(ctx)
        val mode = Prefs.dateFormat(ctx)
        val zone = TimeZone.getDefault()
        return dates.get()?.takeIf { it.locale == locale && it.mode == mode && it.zone == zone }
            ?: DateFormats(
                locale, mode, zone,
                when (mode) {
                    1 -> SimpleDateFormat("yy-MM-dd", locale)
                    2 -> SimpleDateFormat("dd.MM.yy", locale)
                    3 -> SimpleDateFormat("MM/dd/yy", locale)
                    else -> DateFormat.getDateInstance(DateFormat.SHORT, locale)
                }.apply { timeZone = zone },
                SimpleDateFormat("HH:mm", locale).apply { timeZone = zone },
                SimpleDateFormat("HH:mm:ss", locale).apply { timeZone = zone },
            ).also { dates.set(it) }
    }

    internal fun regionalDateLocale(ctx: Context? = null): Locale {
        val region = Resources.getSystem().configuration.locales[0]
        return if (region.language == "ar" || ctx?.resources?.configuration?.locales?.get(0)?.language == "ar") {
            Locale.Builder().setLocale(region).setUnicodeLocaleKeyword("nu", "latn").build()
        } else {
            region
        }
    }

    /** Each server / repository has a unique scheme = type + hash (see PaneViewModel.schemeForConn) */
    private val SCHEME_TYPES =
        listOf("nfs", "webdav", "restic", "git", "sftp", "smb", "ftp", "dav", "cloud", "s3", "jellyfin", "emby")

    /**
     * Display name for a scheme: strip the hash part of "type + hash".
     * Can't simply "take until the first non-letter" — hashes are hex and when starting
     * with a-f they'd be treated as part of the type (`sftp` + `a3f2…` would show as
     * `sftpa`). Types not in the table (file / zip / 7z / apps…) never had the hash
     * suffix to begin with, return as-is.
     */
    fun schemeLabel(scheme: String): String =
        SCHEME_TYPES.firstOrNull { scheme.startsWith(it) } ?: scheme

    /** Shared path display; callers with a pane can supply its connection lookup. */
    fun pathLabel(
        f: com.twig.core.XFile,
        conn: SavedConnection? = Connections.ofScheme(f.scheme),
    ): String {
        resticLocation(f)?.let { return it.compact() }
        return when {
            f.scheme == "file" -> f.path
            f.scheme == "saf" -> f.name
            conn != null -> formatLocationPath(conn.label(), f.path, conn)
            else -> {
                // Virtual sources have a path but no server authority.
                val path = if (f.path.startsWith("/")) f.path else "/${f.path}"
                "${schemeLabel(f.scheme)}:$path"
            }
        }
    }
}
