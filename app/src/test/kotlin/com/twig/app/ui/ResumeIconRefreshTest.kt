package com.twig.app.ui

import android.app.Application
import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.ContextThemeWrapper
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.core.XFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ResumeIconRefreshTest {
    @Test fun `icon refresh leaves file access checks deferred`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var probes = 0
        val probe = XFile.AccessProbe {
            probes++
            XFile.Access(read = true, write = true)
        }
        val configured = XFile("file", "/sdcard/example.pdf", false, accessProbe = probe)
        val automatic = XFile("file", "/sdcard/picture.png", false, accessProbe = probe)
        val key = DefaultApps.key(configured)!!
        val prefs = Prefs.defaultAppPreferences(app)
        prefs.edit().putString(key, "reader.test/.Viewer").apply()
        try {
            val adapter = FileAdapter(1, {}, {}, {}, { _, _ -> }, {}, thumbs = true)
            adapter.submitList(listOf(configured, automatic).map {
                PaneViewModel.FileNode(it, 1, false, false)
            })
            adapter.refreshDefaultAppIcons(app)
            adapter.refreshDefaultAppIcons(app, key)
            assertNull(DefaultApps.saved(app, automatic))
            assertEquals(0, probes)
            assertNotNull(DefaultApps.saved(app, configured))
            assertEquals(1, probes)
        } finally {
            prefs.edit().remove(key).apply()
        }
    }

    @Test fun `resume refreshes default app icons without rebinding rows or thumbnails`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val adapter = FileAdapter(1, {}, {}, {}, { _, _ -> }, {}, thumbs = true)
        adapter.submitList(listOf("picture.png", "file.unknown").map {
            PaneViewModel.FileNode(XFile("file", "/sdcard/$it", false), 1, false, false)
        })
        val parent = FrameLayout(ContextThemeWrapper(app, R.style.Theme_Twig))
        val holder = adapter.createViewHolder(parent, adapter.getItemViewType(1))
        adapter.bindViewHolder(holder, 1)
        val icon = holder.itemView.findViewById<ImageView>(R.id.icon)
        val name = holder.itemView.findViewById<TextView>(R.id.name)
        icon.layoutParams = icon.layoutParams.apply { height = 71 }
        name.text = "existing row"
        val changed = mutableListOf<Int>()
        val payloads = mutableListOf<Any>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() { fail("resume must not invalidate the whole list") }
            override fun onItemRangeChanged(start: Int, count: Int, payload: Any?) {
                assertNotNull(payload)
                changed += start
                payloads += payload!!
            }
        })
        adapter.refreshDefaultAppIcons(app)
        assertEquals("thumbnail rows must not be rebound", listOf(1), changed)
        adapter.onBindViewHolder(holder, 1, payloads)
        assertEquals(71, icon.layoutParams.height)
        assertEquals("existing row", name.text.toString())
    }

    @Test fun `saved opener refreshes the thumbnail placeholder and preserves a completed thumbnail`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val file = XFile("webdav:test", "/document.pdf", false)
        val component = ComponentName("reader.test", "reader.test.Viewer")
        val externalIcon = ColorDrawable(Color.MAGENTA)
        val pm = shadowOf(app.packageManager)
        pm.addDrawableResolution(component.packageName, 1, externalIcon)
        pm.addResolveInfoForIntent(OpenFiles.defaultAppIntent(app, file, wildcard = false), ResolveInfo().apply {
            resolvePackageName = component.packageName
            icon = 1
            activityInfo = ActivityInfo().apply {
                packageName = component.packageName
                name = component.className
            }
        })
        val adapter = FileAdapter(1, {}, {}, {}, { _, _ -> }, {}, thumbs = true)
        adapter.submitList(listOf(file, file.copy(path = "/sdcard/picture.png")).map {
            PaneViewModel.FileNode(it, 1, false, false)
        })
        val parent = FrameLayout(ContextThemeWrapper(app, R.style.Theme_Twig))
        val holder = adapter.createViewHolder(parent, adapter.getItemViewType(0))
        adapter.bindViewHolder(holder, 0)
        val icon = holder.itemView.findViewById<ThumbnailImageView>(R.id.icon)
        assertTrue(Thumbs.canThumb(file))
        assertFalse(icon.thumbnailReady)
        val changes = mutableListOf<Int>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(start: Int, count: Int, payload: Any?) {
                changes += start
                assertNotNull(payload)
                adapter.onBindViewHolder(holder, start, mutableListOf(payload!!))
            }
        })
        val key = DefaultApps.key(file)!!
        val prefs = Prefs.defaultAppPreferences(app)
        prefs.edit().putString(key, component.flattenToString()).apply()
        val pendingThumbnail = Any()
        icon.tag = pendingThumbnail
        adapter.refreshDefaultAppIcons(app, key)
        val executor = FileIcons::class.java.getDeclaredField("executor")
            .apply { isAccessible = true }.get(FileIcons) as ExecutorService
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotEquals(R.drawable.ic_file_pdf, shadowOf(icon.drawable).createdFromResId)
        assertSame(pendingThumbnail, icon.tag)

        prefs.edit().remove(key).apply()
        adapter.refreshDefaultAppIcons(app, key)
        assertEquals(R.drawable.ic_file_pdf, shadowOf(icon.drawable).createdFromResId)

        prefs.edit().putString(key, component.flattenToString()).apply()
        adapter.refreshDefaultAppIcons(app, key)
        icon.setThumbnailBitmap(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        val thumbnail = icon.drawable
        executor.submit {}.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(thumbnail, icon.drawable)

        prefs.edit().remove(key).apply()
        adapter.refreshDefaultAppIcons(app, key)
        assertSame(thumbnail, icon.drawable)
        assertEquals(listOf(0, 0, 0, 0), changes)
    }
}
