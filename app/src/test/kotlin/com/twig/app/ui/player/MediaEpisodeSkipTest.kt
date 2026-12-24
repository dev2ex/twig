package com.twig.app.ui.player

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.twig.app.EpisodeSkip
import com.twig.app.PlaybackStore
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.databinding.ActivityMediaPlayerBinding
import com.twig.core.XFile
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "mdpi")
class MediaEpisodeSkipTest {
    private val activity = Robolectric.buildActivity(MediaPlayerActivity::class.java).get()
    private val files = listOf(
        XFile("file", "/shows/Example.S01E01.mp4", false, size = 1000),
        XFile("file", "/shows/Example.S01E02.mp4", false, size = 2000),
    )
    private var position = 0L
    private var playing = true
    private var playWhenReady = true
    private var playbackState = androidx.media3.common.Player.STATE_READY
    private var repeatMode = Player.REPEAT_MODE_OFF
    private val seeks = mutableListOf<Long>()
    private val fakePlayer = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader,
        arrayOf(ExoPlayer::class.java)) { _, method, args ->
        when (method.name) {
            "getPlaybackState" -> playbackState
            "setRepeatMode" -> { repeatMode = args!![0] as Int; null }
            "getPlayWhenReady" -> playWhenReady
            "pause" -> { playing = false; playWhenReady = false; null }
            "play" -> { playing = true; playWhenReady = true; null }
            "getDuration" -> 1_800_000L
            "getCurrentPosition" -> position
            "isPlaying", "isCurrentMediaItemSeekable" -> playing
            "seekTo" -> { position = args!![0] as Long; seeks.add(position); null }
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as ExoPlayer

    private fun setup(index: Int = 0) {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val binding = ActivityMediaPlayerBinding.inflate(LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_Twig)))
        ReflectionHelpers.setField(activity, "b", binding)
        Prefs.setAutoNextEpisode(ctx, false)
        ReflectionHelpers.setField(activity, "file", files[index])
        ReflectionHelpers.setField(activity, "queue", files)
        ReflectionHelpers.setField(activity, "queueIndex", index)
        ReflectionHelpers.setField(activity, "player", fakePlayer)
        ReflectionHelpers.setField(activity, "prepared", true)
        ReflectionHelpers.setField(activity, "isVideo", true)
        ReflectionHelpers.setField(activity, "skipMarks", EpisodeSkip(90_000, 120_000))
    }

    private fun apply(): Boolean = ReflectionHelpers.callInstanceMethod(activity, "applyEpisodeSkip")

    @Test fun `opening skips once and deliberate rewind remains watchable`() {
        setup()
        assertFalse(apply())
        assertEquals(listOf(90_000L), seeks)
        position = 10_000
        assertFalse(apply())
        assertEquals(listOf(90_000L), seeks)
    }

    @Test fun `resume after opening does not rewind and scrubbing defers automatic skip`() {
        setup()
        position = 300_000
        apply()
        assertTrue(seeks.isEmpty())
        setup()
        ReflectionHelpers.setField(activity, "headApplied", false)
        ReflectionHelpers.setField(activity, "scrubbing", true)
        position = 0
        apply()
        assertTrue(seeks.isEmpty())
        ReflectionHelpers.setField(activity, "scrubbing", false)
        apply()
        assertEquals(listOf(90_000L), seeks)
    }

    @Test fun `last episode pauses at tail mark and removes stale resume even after a recent seek`() {
        setup(index = 1)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        Prefs.setResumePlayback(ctx, true)
        PlaybackStore.clear(ctx)
        PlaybackStore.save(ctx, files[1], 600_000, 1_800_000)
        assertEquals(600_000L, PlaybackStore.positionFor(ctx, files[1]))
        position = 1_680_000
        assertFalse(apply())
        assertFalse(activity.isFinishing)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "saveProgress",
            ReflectionHelpers.ClassParameter.from(com.twig.core.PlayState::class.java, com.twig.core.PlayState.STOP))
        assertEquals(0L, PlaybackStore.positionFor(ctx, files[1]))
        assertTrue(seeks.isEmpty()) // Completing must not fetch credits over the network.
    }

    @Test fun `looping at the ending repeats this episode and reapplies the opening skip`() {
        setup()
        ReflectionHelpers.setField(activity, "loopVideo", true)
        position = 1_680_000
        assertFalse(apply())
        assertFalse(activity.isFinishing)
        assertEquals(listOf(90_000L), seeks)
        assertTrue(playing)
        assertFalse(apply())
        assertEquals(listOf(90_000L), seeks)
        assertEquals(0, ReflectionHelpers.getField<Int>(activity, "queueIndex"))
    }

    @Test fun `natural ending stays open and play restarts even with playWhenReady still true`() {
        setup(index = 1)
        playbackState = androidx.media3.common.Player.STATE_ENDED
        playing = false
        position = 1_800_000
        ReflectionHelpers.callInstanceMethod<Boolean>(activity, "completePlayback")
        assertFalse(activity.isFinishing)
        assertTrue(seeks.isEmpty())
        val binding = ReflectionHelpers.getField<ActivityMediaPlayerBinding>(activity, "b")
        assertEquals(View.VISIBLE, binding.controls.visibility)
        assertEquals(View.VISIBLE, binding.btnLoop.visibility)
        playWhenReady = true // ExoPlayer may retain this flag at natural EOF.
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "toggle")
        assertEquals(listOf(0L), seeks)
        assertTrue(playing)
    }

    @Test fun `single video uses native repeat only while looping without skip marks`() {
        setup()
        ReflectionHelpers.setField(activity, "loopVideo", true)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "syncVideoRepeat")
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)

        ReflectionHelpers.setField(activity, "skipMarks", EpisodeSkip())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "syncVideoRepeat")
        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)

        ReflectionHelpers.setField(activity, "loopVideo", false)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "syncVideoRepeat")
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)
    }

    @Test fun `short video loop uses the full duration and respects an explicit off override`() {
        setup()
        ReflectionHelpers.setField(activity, "skipMarks", EpisodeSkip())
        val binding = ReflectionHelpers.getField<ActivityMediaPlayerBinding>(activity, "b")
        fun update(durationMs: Long) {
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "updateVideoLoop",
                ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, durationMs))
        }
        update(60_000)
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)

        ReflectionHelpers.setField(activity, "autoLoopVideoLimitMs", 60_000L)
        update(C.TIME_UNSET)
        assertFalse(binding.btnLoop.isSelected)
        update(60_000)
        assertTrue(binding.btnLoop.isSelected)
        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)
        update(60_001)
        assertFalse(binding.btnLoop.isSelected)
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)

        ReflectionHelpers.setField(activity, "autoLoopVideoLimitMs", 120_000L)
        update(120_000)
        assertEquals(Player.REPEAT_MODE_ONE, repeatMode)
        update(120_001)
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)

        update(20_000)
        ReflectionHelpers.setField(activity, "manualLoopOverride", false)
        update(20_000)
        update(30_000)
        assertFalse(binding.btnLoop.isSelected)
        assertEquals(Player.REPEAT_MODE_OFF, repeatMode)
    }

    @Test fun `natural ending loops before automatic next episode`() {
        setup()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        Prefs.setAutoNextEpisode(ctx, true)
        ReflectionHelpers.setField(activity, "loopVideo", true)
        playbackState = androidx.media3.common.Player.STATE_ENDED
        position = 1_800_000
        assertFalse(ReflectionHelpers.callInstanceMethod<Boolean>(activity, "completePlayback"))
        assertEquals(listOf(90_000L), seeks)
        assertEquals(0, ReflectionHelpers.getField<Int>(activity, "queueIndex"))
        assertFalse(activity.isFinishing)
    }

    private fun save() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "saveProgress",
        ReflectionHelpers.ClassParameter.from(com.twig.core.PlayState::class.java, com.twig.core.PlayState.STOP))

    @Test fun `confirmed natural completion records next episode before it starts and survives early exit`() {
        setup()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        Prefs.setResumePlayback(ctx, true)
        PlaybackStore.clear(ctx)
        val gate = ReflectionHelpers.getField<PlaybackSaveGate>(activity, "saveGate")
        gate.onPlayingChanged(true, android.os.SystemClock.elapsedRealtime() - 10000)
        playbackState = androidx.media3.common.Player.STATE_ENDED
        position = 1_800_000
        save()
        assertEquals(files[1].path, PlaybackStore.recent(ctx).single().path)
        assertTrue(PlaybackStore.recent(ctx).single().pendingNext)
        // Repeated lifecycle saves must not create a second record.
        save()
        assertEquals(1, PlaybackStore.recent(ctx).size)
        setup(index = 1)
        ReflectionHelpers.setField(activity, "episodeCompleted", false)
        playbackState = androidx.media3.common.Player.STATE_READY
        gate.reset()
        position = 0
        playing = false
        save()
        assertTrue(PlaybackStore.recent(ctx).single().pendingNext)
        // Even after ten seconds of playback, a position below 15s preserves it.
        playing = true
        gate.onPlayingChanged(true, android.os.SystemClock.elapsedRealtime() - 10000)
        position = 12000
        save()
        assertTrue(PlaybackStore.recent(ctx).single().pendingNext)
        position = 20000
        save()
        assertFalse(PlaybackStore.recent(ctx).single().pendingNext)
        assertEquals(20000L, PlaybackStore.positionFor(ctx, files[1]))
        PlaybackStore.clear(ctx)
    }

    @Test fun `manual episode change and immediate seek to end do not create next destination`() {
        setup()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        Prefs.setResumePlayback(ctx, true)
        PlaybackStore.clear(ctx)
        val gate = ReflectionHelpers.getField<PlaybackSaveGate>(activity, "saveGate")
        gate.onPlayingChanged(true, android.os.SystemClock.elapsedRealtime() - 10000)
        position = 600000
        save() // The same STOP path used by a manual episode change.
        assertFalse(PlaybackStore.recent(ctx).single().pendingNext)
        assertEquals(files[0].path, PlaybackStore.recent(ctx).single().path)
        gate.seek(android.os.SystemClock.elapsedRealtime(), true)
        position = 1_800_000
        playbackState = androidx.media3.common.Player.STATE_ENDED
        save()
        assertEquals(files[0].path, PlaybackStore.recent(ctx).single().path)
        PlaybackStore.clear(ctx)
    }

    @Test fun `ending skip records next destination even after a recent seek`() {
        setup()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        Prefs.setResumePlayback(ctx, true)
        PlaybackStore.clear(ctx)
        ReflectionHelpers.setField(activity, "skippedEnding", true)
        position = 1_680_000
        save()
        assertTrue(PlaybackStore.recent(ctx).single().pendingNext)
        assertEquals(files[1].path, PlaybackStore.recent(ctx).single().path)
        PlaybackStore.clear(ctx)
    }

    @Test fun `narrow controls keep every playback button visible and rejoin on wide screens`() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val themed = ContextThemeWrapper(ctx, R.style.Theme_Twig)
        val binding = ActivityMediaPlayerBinding.inflate(LayoutInflater.from(themed))
        ReflectionHelpers.setField(activity, "b", binding)
        listOf(binding.btnPrev, binding.btnNext, binding.btnSkipHead, binding.btnSkipTail)
            .forEach { it.visibility = View.VISIBLE }
        fun layout(width: Int) {
            binding.root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            binding.root.layout(0, 0, width, 640)
        }
        layout(360)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "arrangePlaybackButtons")
        layout(360)
        assertSame(binding.controls, binding.playbackButtons.parent)
        assertEquals(240, binding.playbackButtons.width)
        assertTrue(binding.playbackButtons.left >= 0)
        assertTrue(binding.playbackButtons.right <= binding.controls.width)
        layout(800)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "arrangePlaybackButtons")
        layout(800)
        assertSame(binding.actionButtons, binding.playbackButtons.parent)
        assertTrue(binding.btnOrientation.right <= binding.actionButtons.width)
    }
    @Test fun `click toggles marks and reports them in the centered playback hint`() {
        setup()
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val binding = ActivityMediaPlayerBinding.inflate(LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_Twig)))
        ReflectionHelpers.setField(activity, "b", binding)
        fun clickHead() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "markEpisodeSkip",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
        // First click clears the existing mark, without changing the ending.
        clickHead()
        assertEquals(com.twig.app.EpisodeSkip(tailMs = 120_000), binding.seek.marks)
        assertEquals(View.VISIBLE, binding.tvGesture.visibility)
        position = 120_000
        clickHead()
        assertEquals(com.twig.app.EpisodeSkip(120_000, 120_000), binding.seek.marks)
        assertTrue(binding.tvGesture.text.contains("02:00"))
        assertFalse(binding.tvGesture.text.contains("long press"))
        clickHead()
        assertEquals(com.twig.app.EpisodeSkip(tailMs = 120_000), binding.seek.marks)
    }
    private fun markEnding(): ActivityMediaPlayerBinding {
        setup(index = 1)
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val binding = ActivityMediaPlayerBinding.inflate(LayoutInflater.from(ContextThemeWrapper(ctx, R.style.Theme_Twig)))
        ReflectionHelpers.setField(activity, "b", binding)
        ReflectionHelpers.setField(activity, "skipMarks", EpisodeSkip(headMs = 90_000))
        position = 1_680_000
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "markEpisodeSkip",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, false))
        return binding
    }

    @Test fun `setting ending keeps playback in this episode until a later crossing`() {
        val binding = markEnding()
        assertEquals(EpisodeSkip(90_000, 120_000), binding.seek.marks)
        assertFalse(apply())
        position += 30_000
        assertFalse(apply())
        playing = false
        assertFalse(apply())
        playing = true
        assertFalse(apply())
        assertFalse(activity.isFinishing)
        assertTrue(seeks.isEmpty())
        // Seeking back into the body arms the ending for the next crossing.
        position = 1_600_000
        assertFalse(apply())
        position = 1_680_000
        assertFalse(apply())
        assertFalse(activity.isFinishing)
        assertFalse(playing)
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "skippedEnding"))
    }

    @Test fun `saved ending becomes active when loading another playback`() {
        markEnding()
        assertFalse(apply())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "loadSkipMarks")
        assertFalse(apply())
        assertFalse(activity.isFinishing)
        assertFalse(playing)
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "skippedEnding"))
    }
}
