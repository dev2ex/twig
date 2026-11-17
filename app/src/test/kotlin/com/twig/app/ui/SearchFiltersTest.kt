package com.twig.app.ui

import com.twig.app.index.IndexFilter
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import java.util.TimeZone

class SearchFiltersTest {
    @Test fun sizeBoundsAcceptEmptyExactOpenAndInclusiveRanges() {
        assertEquals(IndexFilter(), searchFilters("", ""))
        assertEquals(IndexFilter(0, 0), searchFilters("0", ""))
        assertEquals(IndexFilter(1, 9), searchFilters(" 1 .. 9 ", ""))
        assertEquals(IndexFilter(maxBytes = Long.MAX_VALUE), searchFilters("..${Long.MAX_VALUE}", ""))
        assertEquals(IndexFilter(minBytes = 12), searchFilters("12..", ""))
        for (input in listOf("-1", "9..1", "1..2..3", "9223372036854775808", "12KB")) {
            try { searchFilters(input, ""); fail("Invalid size bounds: $input") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun calendarUpperBoundsIncludeWholeDaysAcrossDaylightSavingChanges() {
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            for ((date, hours) in listOf("2026-03-08" to 23L, "2026-11-01" to 25L, "2024-02-29" to 24L)) {
                val bounds = searchFilters("", date)
                assertEquals(hours * 60 * 60 * 1000, bounds.maxMtimeMs!! - bounds.minMtimeMs!! + 1)
                assertEquals("$date..$date", bounds.dateInput())
            }
            for (date in listOf("2026-02-30", "2026-1-01", "2026-01-01x", "2026-02-01..2026-01-01")) {
                try { searchFilters("", date); fail("Invalid date bounds: $date") }
                catch (_: IllegalArgumentException) { }
            }
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun unknownMetadataIsExcludedOnlyWhenTheCorrespondingBoundIsPresent() {
        val unknown = XFile("file", "/unknown", false, size = -1)
        assertTrue(IndexFilter().accepts(unknown))
        assertFalse(IndexFilter(maxBytes = 0).accepts(unknown))
        assertFalse(IndexFilter(minMtimeMs = 0).accepts(unknown))
        val known = unknown.copy(size = 12, lastModified = 100, unixMode = 0x81a4)
        assertTrue(IndexFilter(12, 12, 100, 100).accepts(known))
        assertFalse(IndexFilter(minBytes = 13).accepts(known))
        assertTrue(IndexFilter(maxBytes = 0).accepts(known.copy(size = 0)))
    }
}
