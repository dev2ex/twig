package com.twig.app

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ui.CodeColorTheme
import com.twig.app.ui.CodeHighlighter
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CodeColorThemeTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        app.getSharedPreferences("twig_prefs", 0).edit().clear().commit()
    }

    private fun context(dark: Boolean): Context {
        val config = Configuration(app.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return app.createConfigurationContext(config)
    }

    @Test fun `unset choice follows the effective app configuration rather than system mode`() {
        assertEquals(CodeColorTheme.FOLLOW_APP, Prefs.codeTheme(app))
        assertEquals("GitHub Light", CodeColorTheme.resolve(context(false)).name)
        assertEquals("Monokai", CodeColorTheme.resolve(context(true)).name)
    }

    @Test fun `every saved fixed theme survives app mode changes and can return to following`() {
        for ((index, theme) in CodeHighlighter.THEMES.withIndex()) {
            Prefs.setCodeTheme(app, index)
            assertEquals(theme, CodeColorTheme.resolve(context(false)))
            assertEquals(theme, CodeColorTheme.resolve(context(true)))
        }
        Prefs.setCodeTheme(app, CodeColorTheme.FOLLOW_APP)
        assertEquals("GitHub Light", CodeColorTheme.resolve(context(false)).name)
        assertEquals("Monokai", CodeColorTheme.resolve(context(true)).name)
    }
}
