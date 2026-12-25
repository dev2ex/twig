package com.twig.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.twig.app.R
import com.twig.app.TwigActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SystemBarsTest {
    @Test fun `visible bars follow theme and navigation tint without stacking padding`() {
        val controller = Robolectric.buildActivity(TwigActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.Theme_Twig)
        controller.setup().visible()
        try {
            val content = activity.findViewById<View>(android.R.id.content)
            content.setBackgroundColor(Color.MAGENTA)
            content.layout(0, 0, 200, 300)
            val bars = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 16))
                .build()
            repeat(2) { ViewCompat.dispatchApplyWindowInsets(content, bars) }
            assertEquals(24, content.paddingTop)
            assertEquals(16, content.paddingBottom)
            NavBarTint.apply(activity, Color.BLUE)
            val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
            content.draw(Canvas(bitmap))
            assertEquals(ContextCompat.getColor(activity, R.color.toolbar), bitmap.getPixel(100, 12))
            assertEquals(Color.MAGENTA, bitmap.getPixel(100, 25))
            assertEquals(Color.BLUE, bitmap.getPixel(100, 299))
            ViewCompat.dispatchApplyWindowInsets(content, WindowInsetsCompat.Builder().build())
            content.draw(Canvas(bitmap))
            assertEquals(Color.MAGENTA, bitmap.getPixel(100, 12))
            assertEquals(0, content.paddingTop)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
