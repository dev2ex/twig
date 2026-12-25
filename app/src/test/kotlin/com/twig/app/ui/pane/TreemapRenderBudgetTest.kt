package com.twig.app.ui.pane

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TreemapRenderBudgetTest {
    @Test fun thousandsOfPositiveChildrenKeepAllBytesWithinABoundedTileList() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = TreemapEntry(XFile("file", "/photos", true), true, 5020, ArrayList(), null)
        repeat(5020) { index ->
            root.children!!.add(TreemapEntry(XFile("file", "/photos/$index.jpg", false, 1), false, 1, null, root))
        }
        val view = TreemapView(ctx)
        view.show(root)
        view.layout(0, 0, 1080, 1920)
        val field = TreemapView::class.java.getDeclaredField("tiles").apply { isAccessible = true }
        val tiles = field.get(view) as List<*>
        assertEquals(2001, tiles.size)
        val entries = tiles.map { tile ->
            tile!!.javaClass.getDeclaredField("entry").apply { isAccessible = true }.get(tile) as TreemapEntry
        }
        assertEquals(root.size, entries.sumOf { it.size })
        val summary = entries.single { it.aggregated > 0 }
        assertEquals(3020, summary.aggregated)
        assertFalse(summary.file.canWrite)
        assertEquals(5020, root.children!!.size)
    }
}
