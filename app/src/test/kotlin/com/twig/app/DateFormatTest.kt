package com.twig.app

import android.app.Application
import android.content.res.Configuration
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.twig.app.index.FileIndexSource
import com.twig.app.index.IndexAttempt
import com.twig.app.index.IndexCandidate
import com.twig.app.index.IndexScanState
import com.twig.app.index.IndexSelection
import com.twig.app.ui.index.label
import com.twig.app.ui.pane.parseSearchDate
import com.twig.app.ui.pane.searchDateFormat
import com.twig.app.ui.pane.searchFilters
import java.time.LocalDate
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DateFormatTest {
    private val ctx: Application get() = ApplicationProvider.getApplicationContext()
    private val originalConfig = Configuration(Resources.getSystem().configuration)
    private val originalZone = TimeZone.getDefault()
    // 2026-10-04 12:34 UTC, with unequal day/month to catch reversed ordering.
    private val timestamp = 1791117240000L

    @Before
    fun setup() {
        ctx.getSharedPreferences("twig_prefs", 0).edit().clear().apply()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun cleanup() {
        Resources.getSystem().updateConfiguration(originalConfig, null)
        TimeZone.setDefault(originalZone)
    }

    private fun region(locale: Locale) {
        val config = Configuration(Resources.getSystem().configuration)
        config.setLocale(locale)
        Resources.getSystem().updateConfiguration(config, null)
    }

    @Test
    fun `system region controls dates even when app language differs`() {
        val appConfig = Configuration(ctx.resources.configuration).apply { setLocale(Locale.CHINESE) }
        val chineseUi = ctx.createConfigurationContext(appConfig)
        region(Locale.GERMANY)
        assertEquals("04.10.26 12:34", Format.time(timestamp, chineseUi))
        region(Locale.US)
        assertEquals("10/4/26 12:34", Format.time(timestamp, chineseUi))
    }

    @Test
    fun `changing explicit format takes effect without restarting`() {
        region(Locale.US)
        Prefs.setDateFormat(ctx, 1)
        assertEquals("26-10-04 12:34", Format.time(timestamp, ctx))
        Prefs.setDateFormat(ctx, 2)
        assertEquals("04.10.26 12:34", Format.time(timestamp, ctx))
        Prefs.setDateFormat(ctx, 3)
        assertEquals("10/04/26 12:34", Format.time(timestamp, ctx))
        Prefs.setDateFormat(ctx, 0)
        assertEquals("10/4/26 12:34", Format.time(timestamp, ctx))
    }

    @Test
    fun `Arabic dates use Latin digits and keep the system date order`() {
        val arabic = Locale.forLanguageTag("ar-EG")
        val arabicUi = ctx.createConfigurationContext(
            Configuration(ctx.resources.configuration).apply { setLocale(arabic) },
        )
        region(Locale.GERMANY)
        assertEquals("04.10.26 12:34", Format.time(timestamp, arabicUi))
        region(arabic)
        Prefs.setDateFormat(ctx, 1)
        assertEquals("26-10-04 12:34", Format.time(timestamp, arabicUi))
        val searchFormat = searchDateFormat(arabicUi)
        val displayed = searchFormat.format(Date(timestamp))
        assertFalse(displayed.any { it.isDigit() && it !in '0'..'9' })
        assertEquals(LocalDate.of(2026, 10, 4), parseSearchDate(displayed, searchFormat))
    }

    @Test
    fun `search bounds follow the system region independently of the date preference`() {
        region(Locale.US)
        val selection = IndexSelection(
            FileIndexSource.of("test", "dates", "/", "test"),
            IndexCandidate("/", "/", 1, timestamp, IndexScanState.COMPLETE, IndexAttempt.COMPLETE),
        )
        val day = LocalDate.of(2026, 10, 4)
        val filter = searchFilters(from = day, to = day)
        for ((mode, date) in listOf(0 to "10/4/26", 1 to "26-10-04", 2 to "04.10.26", 3 to "10/04/26")) {
            Prefs.setDateFormat(ctx, mode)
            assertEquals(ctx.getString(R.string.index_recorded, "$date 12:34"), selection.label(ctx))
            assertEquals("", selection.label(ctx, showTime = false))
            assertEquals("${ctx.getString(R.string.info_modified)}: 10/4/2026 .. 10/4/2026", filter.label(ctx))
        }
        region(Locale.GERMANY)
        assertEquals("${ctx.getString(R.string.info_modified)}: 4.10.2026 .. 4.10.2026", filter.label(ctx))
        assertEquals(day, parseSearchDate("4.10.2026", searchDateFormat()))
        assertThrows(IllegalArgumentException::class.java) { parseSearchDate("31.2.2026", searchDateFormat()) }
        val size = searchFilters(1536, 2L shl 20)
        assertEquals("${ctx.getString(R.string.common_size)}: 1.50K .. 2m", size.label(ctx, "1.50K" to "2m"))
    }

    @Test
    fun `timezone changes refresh cached formatter and unknown dates stay empty`() {
        Prefs.setDateFormat(ctx, 2)
        assertEquals("04.10.26 12:34", Format.time(timestamp, ctx))
        TimeZone.setDefault(TimeZone.getTimeZone("GMT+08:00"))
        assertEquals("04.10.26 20:34", Format.time(timestamp, ctx))
        assertEquals("", Format.time(0, ctx))
        assertEquals("", Format.time(-1, ctx))
    }
}
