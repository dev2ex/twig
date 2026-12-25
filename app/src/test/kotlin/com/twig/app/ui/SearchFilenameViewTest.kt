package com.twig.app.ui

import android.content.Context
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.View.MeasureSpec
import android.view.ViewGroup.LayoutParams
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.twig.app.ui.pane.SearchFilenameView

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SearchFilenameViewTest {
    private val view = SearchFilenameView(ApplicationProvider.getApplicationContext<Context>()).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }

    @Test fun preservesNearbyMatchesAndRestoresFullNameWhenWider() {
        val name = "prefix-".repeat(12) + "Quarterly Report" + "-suffix".repeat(12) + ".pdf"
        view.bindName(name, listOf("quarterly", "report"))
        measureFor("…xxQuarterly Reportxx…")

        val excerpt = view.text as Spanned
        assertTrue(excerpt.startsWith("…"))
        assertTrue(excerpt.endsWith("…"))
        assertEquals(listOf("Quarterly", "Report"),
            excerpt.getSpans(0, excerpt.length, BackgroundColorSpan::class.java)
                .map { excerpt.subSequence(excerpt.getSpanStart(it), excerpt.getSpanEnd(it)).toString() })

        measureFor(name + "x")
        assertEquals(name, view.text.toString())
    }

    @Test fun fallsBackToEarliestMatchAndClearsItOnRebind() {
        val name = "prefix-".repeat(12) + "FIRST" + "-gap-".repeat(12) + "LAST.txt"
        view.bindName(name, listOf("LAST", "FIRST"))
        measureFor("…xxFIRSTxx…")
        assertTrue(view.text.contains("FIRST"))
        assertFalse(view.text.contains("LAST"))

        view.bindName(name, emptyList())
        measureFor("…xxFIRSTxx…")
        assertEquals(name, view.text.toString())
        assertEquals(Int.MAX_VALUE, view.maxLines)
    }

    private fun measureFor(sample: String) {
        val width = kotlin.math.ceil(view.paint.measureText(sample)).toInt()
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
    }
}
