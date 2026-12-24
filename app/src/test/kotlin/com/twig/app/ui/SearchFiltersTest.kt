package com.twig.app.ui

import com.twig.app.index.IndexFilter
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import com.twig.app.ui.pane.accepts
import com.twig.app.ui.pane.parseSearchSize
import com.twig.app.ui.pane.searchFilters

class SearchFiltersTest {
    @Test fun sizeBoundsAcceptBytesAndSuffixes() {
        assertEquals(IndexFilter(), searchFilters())
        assertNull(parseSearchSize(" "))
        assertEquals(0L, parseSearchSize("0"))
        assertEquals(512L, parseSearchSize("512"))
        assertEquals(1024L, parseSearchSize("1 k"))
        assertEquals(1536L, parseSearchSize("1.5KB"))
        assertEquals(2L shl 20, parseSearchSize("2m"))
        assertEquals(3L shl 30, parseSearchSize("3G"))
        assertEquals(Long.MAX_VALUE, parseSearchSize(Long.MAX_VALUE.toString()))
        assertEquals(IndexFilter(minBytes = 12), searchFilters(minBytes = parseSearchSize("12b")))
        assertEquals(IndexFilter(maxBytes = 50), searchFilters(maxBytes = parseSearchSize("50")))
        assertThrows(IllegalArgumentException::class.java) { searchFilters(2, 1) }
        for (input in listOf("-1", "1..2", "2t", "9223372036854775808", "9223372036854775807k")) {
            assertThrows(input, IllegalArgumentException::class.java) { parseSearchSize(input) }
        }
    }

    @Test fun calendarUpperBoundsIncludeWholeDaysAcrossDaylightSavingChanges() {
        val zone = ZoneId.of("America/New_York")
        for ((value, hours) in listOf("2026-03-08" to 23L, "2026-11-01" to 25L, "2024-02-29" to 24L)) {
            val day = LocalDate.parse(value)
            val bounds = searchFilters(from = day, to = day, zone = zone)
            assertEquals(hours * 60 * 60 * 1000, bounds.maxMtimeMs!! - bounds.minMtimeMs!! + 1)
        }

        // When DST starts at midnight, the first valid time is 01:00.
        val day = LocalDate.of(2018, 11, 4)
        val bounds = searchFilters(from = day, to = day, zone = ZoneId.of("America/Sao_Paulo"))
        assertEquals(23 * 60 * 60 * 1000L, bounds.maxMtimeMs!! - bounds.minMtimeMs!! + 1)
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

    @Test fun dateBoundsCanBeOpenAndMustBeInOrder() {
        val zone = ZoneId.of("UTC")
        val start = LocalDate.of(1900, 12, 31)
        val end = LocalDate.of(2026, 1, 2)
        val range = searchFilters(from = start, to = end, zone = zone)
        assertEquals(IndexFilter(minMtimeMs = range.minMtimeMs), searchFilters(from = start, zone = zone))
        assertEquals(IndexFilter(maxMtimeMs = range.maxMtimeMs), searchFilters(to = end, zone = zone))
        assertThrows(IllegalArgumentException::class.java) { searchFilters(from = end, to = start, zone = zone) }
    }
}
