package com.twig.app.ui

import android.app.Application
import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerSeekBarTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scheme = "seek-bar-test"
    private lateinit var controller: ActivityController<MediaPlayerActivity>
    private val activity get() = controller.get()
    private val seek get() = activity.findViewById<SeekBar>(R.id.seek)
    private val time get() = activity.findViewById<TextView>(R.id.tv_pos).text.toString()
    private val seeks = mutableListOf<Long>()
    private val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
        when (method.name) {
            "getCurrentPosition" -> PLAYING_AT
            "getDuration" -> DURATION
            "seekTo" -> { seeks += args!!.last() as Long; null }
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as ExoPlayer

    @Before fun setup() {
        FsRegistry.register(object : com.twig.core.FileSystem by LocalFileSystem() {
            override val scheme = this@PlayerSeekBarTest.scheme
            override fun list(dir: XFile) = emptyList<XFile>()
        })
        controller = Robolectric.buildActivity(MediaPlayerActivity::class.java,
            Intent(app, MediaPlayerActivity::class.java)
                .putExtra("scheme", scheme).putExtra("path", "/movie.mp4").putExtra("name", "movie.mp4")
        ).create()
        ReflectionHelpers.setField(activity, "player", player)
        ReflectionHelpers.setField(activity, "prepared", true)
        seek.max = DURATION.toInt()
        seek.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
        seek.layout(0, 0, 1000, 100)
    }

    @After fun cleanup() {
        controller.destroy()
        FsRegistry.unregister(scheme)
    }

    private fun tick() = ReflectionHelpers.getField<Runnable>(activity, "ticker").run()

    private fun touch(action: Int, x: Float) {
        val event = MotionEvent.obtain(0L, 0L, action, x, 50f, 0)
        assertTrue(seek.onTouchEvent(event))
        event.recycle()
    }

    @Test fun `playback does not move the seek bar while a finger holds it`() {
        tick()
        assertEquals(PLAYING_AT.toInt(), seek.progress)

        touch(MotionEvent.ACTION_DOWN, 500f)
        touch(MotionEvent.ACTION_MOVE, 750f)
        val held = seek.progress
        val heldTime = time
        assertTrue("the drag moved the thumb", held > DURATION / 2)

        tick()
        assertEquals(held, seek.progress)
        assertEquals(heldTime, time)

        touch(MotionEvent.ACTION_UP, 750f)
        assertEquals(listOf(held.toLong()), seeks)
    }

    @Test fun `the seek bar follows playback again after release`() {
        touch(MotionEvent.ACTION_DOWN, 500f)
        touch(MotionEvent.ACTION_UP, 750f)
        assertNotEquals(PLAYING_AT.toInt(), seek.progress)

        tick()
        assertEquals(PLAYING_AT.toInt(), seek.progress)
    }

    private companion object {
        const val PLAYING_AT = 10_000L
        const val DURATION = 180_000L
    }
}
