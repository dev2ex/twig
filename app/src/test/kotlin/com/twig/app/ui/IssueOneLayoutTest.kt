package com.twig.app.ui

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import com.twig.app.MainActivity
import com.twig.app.Prefs
import com.twig.app.StripItems
import com.twig.app.R
import com.twig.app.databinding.ActionStripBinding
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IssueOneLayoutTest {
    @Test
    fun `all visible actions share the saved strip order when the title bar is hidden`() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val ctx = ContextThemeWrapper(activity, R.style.Theme_Twig)
        val strip = ActionStripBinding.inflate(LayoutInflater.from(ctx))
        val prefs = activity.getSharedPreferences("twig_prefs", 0)
        prefs.edit().clear().commit()
        try {
            val visible = StripItems.all.filter { it.visibleByDefault }.map { it.id }.toSet()
            Prefs.setStripItems(activity, listOf("menu", "refresh", "terminal"), visible - setOf("swap", "menu"),
                setOf("refresh", "terminal", "swap", "music"))
            fun apply(hideTitleBar: Boolean) = ReflectionHelpers.callInstanceMethod<Void>(activity, "applyStripState",
                ReflectionHelpers.ClassParameter.from(ActionStripBinding::class.java, strip),
                ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, hideTitleBar))

            apply(false)
            assertSame(strip.asMenu, strip.asGrid.getChildAt(0))
            assertEquals(View.VISIBLE, strip.asMenu.visibility)
            assertEquals(View.GONE, strip.asRefresh.visibility)
            assertEquals(View.GONE, strip.asTerm.visibility)

            apply(true)
            assertEquals(View.VISIBLE, strip.asRefresh.visibility)
            assertEquals(View.VISIBLE, strip.asTerm.visibility)
            assertEquals(listOf(strip.asMenu, strip.asRefresh, strip.asTerm),
                (0..2).map { strip.asGrid.getChildAt(it) })
            assertEquals(View.GONE, strip.asSwap.visibility)

            apply(false)
            assertEquals(View.GONE, strip.asTerm.visibility)
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
