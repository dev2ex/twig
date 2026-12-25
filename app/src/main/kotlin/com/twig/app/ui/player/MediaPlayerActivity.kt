package com.twig.app.ui.player

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.graphics.Insets
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import com.twig.app.TwigActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.twig.app.Connections
import com.twig.app.HistoryEntry
import com.twig.app.HistoryStore
import com.twig.app.secure.Secrets
import com.twig.app.PlaybackMark
import com.twig.app.EpisodeSkip
import com.twig.app.FileInfo
import com.twig.app.OpenFiles
import com.twig.app.PlaybackStore
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.SubMemo
import com.twig.app.TrackDesc
import com.twig.app.TrackMatch
import com.twig.app.MediaMemo
import com.twig.app.MediaPrefStore
import com.twig.app.databinding.ActivityMediaPlayerBinding
import com.twig.core.FsRegistry
import com.twig.core.RandomSource
import com.twig.core.PlayState
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.RemoteProgress
import com.twig.app.ui.StatusBarFullscreen
import com.twig.app.ui.isHdrVideo
import com.twig.app.ui.index.loadOpenTarget
import com.twig.app.ui.index.resolveIndexedTarget

/**
 * Built-in audio/video player, based on media3 ExoPlayer:
 * - Self demuxer (MKV/MP4 etc.), not limited to system MediaPlayer's container support;
 * - ffmpeg audio software-decoding extension as fallback (AC3/EAC3/DTS/TrueHD and other decoders
 *   that devices don't have);
 * - Non-local sources go through [RandomSourceDataSource] for direct positioned reads from
 *   [RandomSource] (SMB native pread).
 */
@UnstableApi
class MediaPlayerActivity : TwigActivity(), SurfaceHolder.Callback {
    override val insetMode get() = if (isVideo) InsetMode.MEDIA else InsetMode.CONTENT

    private lateinit var b: ActivityMediaPlayerBinding
    private lateinit var file: XFile
    private var isVideo = false
    private var loopVideo = false
    private var manualLoopOverride: Boolean? = null
    private var autoLoopVideoLimitMs = 0L

    private var player: ExoPlayer? = null
    private var fsSrc: RandomSource? = null // share a single SMB-dedicated connection, seek that reopens DataSource costs zero
    private var sourceJob: Job? = null
    private var sourceGeneration = 0
    private val retryPolicy = PlaybackRetryPolicy()
    private var retryPending = false
    private var playbackWanted = true
    private var sourceReady = false
    private var sourceFailed = false
    private var retryPositionMs = 0L
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val reconnect = Runnable { retryPlayback() }
    private val connectTimeout = Runnable {
        player?.let { sourceFailure(it, java.net.SocketTimeoutException("Connection timed out")) }
    }
    private var prepared = false
    // Two-stage fallback for runtime decode crashes: 0=system preferred, 1=already tried ffmpeg-first retry, 2=audio track turned off entirely (play video silently)
    private var fallbackStage = 0
    private var videoW = 0
    private var videoH = 0
    private var rootW = 0 // last computed available area, used to recognize size changes from rotation / split-screen
    private var rootH = 0
    private var scaleMode = SCALE_BEST_FIT
    // last position (looked up once in onCreate; the actual seek happens during player prepare)
    private var resumeFrom = 0L
    private var lastSaveAt = 0L
    private val saveGate = PlaybackSaveGate()
    private var lastRemotePosition = 0L

    /**
     * When progress is kept by the source itself (Jellyfin / Emby) take this path and don't write
     * to the local `PlaybackStore` — if both sides record it, the same movie gets one position
     * on the server and another on the device, and neither side can tell which is right.
     */
    private var remote: RemoteProgress? = null

    /** Series queue (episodes of the same show, in order); empty when not computable, in which case the two buttons are not shown. */
    private var queue: List<XFile> = emptyList()
    private var queueIndex = -1
    private var skipMarks = EpisodeSkip()
    private var headApplied = false
    private var skippedEnding = false
    private var episodeCompleted = false
    private var tailArmed = true
    private var scrubbing = false
    private var playbackOnSeparateRow = false

    /**
     * Whether the resume position is ready. Remote progress requires a network round-trip to
     * know, while [surfaceCreated] usually arrives first — at that point **don't prepare yet**;
     * wait for the position to come back before starting. Going the other way — "start from the
     * beginning, then seek when the position arrives" — produces a visible jump on screen, while
     * the extra two or three hundred milliseconds of waiting are lost in buffering and invisible.
     */
    private var resumeReady = true
    private var pendingHolder: SurfaceHolder? = null
    private var startedReported = false

    // Gestures: horizontal swipe to seek / left-side vertical swipe for brightness / right-side vertical swipe for volume
    private enum class Gesture { NONE, SEEK, BRIGHT, VOL }
    private var gesture = Gesture.NONE
    private var gestureSeekTo = -1
    private var gestureStartPos = 0
    private var gestureStartBright = 0.5f
    private var gestureStartVol = 0
    private var orientationLocked = false
    private var speedBoosted = false // long-press to speed up; release to restore original speed
    private var speedBeforeBoost = 1f
    private val playbackAudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).setUsage(C.USAGE_MEDIA).build()
    private var audioDisabled = false
    private var previousAudioTrack: Tracks.Group? = null
    private lateinit var audio: AudioManager

    private var hdrVideo = false
    // Subtitles: external (self-parsed) preferred; embedded text tracks (SRT/ASS in MKV etc.) are decoded by ExoPlayer and shown via onCues
    private var cues: List<SubCue> = emptyList()
    private var subEnabled = true
    private var subFiles: List<XFile> = emptyList()
    private var textGroups: List<Tracks.Group> = emptyList()
    private var audioGroups: List<Tracks.Group> = emptyList()
    private var subChoice = 0 // 0=off; 1..subFiles.size=external; afterwards=embedded text track
    private var subtitleLoadGeneration = 0
    private var previousSubFile: XFile? = null
    private var previousSubTrack: Tracks.Group? = null
    private var subUserChosen = false // once the user has manually picked subtitles, no longer auto-enable embedded tracks

    /**
     * The remembered audio / subtitle choice that applies to this playback (see [MediaPrefStore]),
     * and the bookkeeping for applying it exactly once.
     *
     * [seriesKey] is what makes the next episode inherit the choice. It is derived from the file
     * name up front, which covers every backend whose names *are* file names; a media server hands
     * out titles instead, so there it stays null until the episode queue arrives — see
     * [adoptSeriesKey].
     */
    private var memo = MediaMemo()
    private var seriesKey: String? = null
    private var audioRestored = false // the audio memory has had its one chance on this file
    private var subMemoApplied = false // ditto for OFF / embedded subtitle memories
    private var extScanned = false // scanSubtitles has finished and decided about external subtitles
    private var audioUserChosen = false // the user picked an audio track during this sitting

    /**
     * Pause dimming: the window holds FLAG_KEEP_SCREEN_ON for the whole session, so a video left
     * paused used to sit at full brightness forever. Once playback is paused it goes in two steps:
     * after the system's own screen-off timeout the window drops to [DIM_BRIGHTNESS] (still awake,
     * just dark), and after [SCREEN_OFF_DELAY] FLAG_KEEP_SCREEN_ON is dropped as well, so a video
     * paused and forgotten lets the screen go off like any other app. Any touch or key press
     * restores both, along with [userBrightness] — BRIGHTNESS_OVERRIDE_NONE (follow the system)
     * until the brightness gesture sets a value.
     */
    private var dimmed = false
    private var keepOn = true
    private var userBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var swallowTouch = false // the touch that wakes the screen must not also toggle playback
    private var subtitleDialogShowing = false

    private val handler = Handler(Looper.getMainLooper())
    private var touchingControls = false
    private val hideControls = Runnable {
        if (isVideo && player?.isPlaying == true && !touchingControls && !scrubbing) {
            setControlsVisible(false)
        }
    }
    private val dimRunnable = Runnable {
        dimmed = true
        setWindowBrightness(DIM_BRIGHTNESS)
    }
    private val screenOffRunnable = Runnable {
        keepOn = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private val ticker = object : Runnable {
        override fun run() {
            retryPolicy.update(SystemClock.elapsedRealtime())
            player?.let {
                if (prepared) {
                    if (applyEpisodeSkip()) return
                    val pos = it.currentPosition.toInt()
                    if (gesture != Gesture.SEEK && !scrubbing) { b.seek.progress = pos; b.tvPos.text = fmt(pos) }
                    updateSubtitle(pos)
                    // Periodically persist progress: onPause covers normal exit, this covers "process killed directly by the system"
                    if (it.isPlaying && SystemClock.elapsedRealtime() - lastSaveAt > 10_000) saveProgress()
                }
            }
            handler.postDelayed(this, 300)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMediaPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)
        applySubtitleAppearance()

        val scheme = intent.getStringExtra(EXTRA_SCHEME) ?: return finish()
        val path = intent.getStringExtra(EXTRA_PATH) ?: return finish()
        val name = intent.getStringExtra(EXTRA_NAME) ?: path
        val size = intent.getLongExtra(EXTRA_SIZE, 0L)
        // ★ displayName must be carried along: for sources like content:// where "the path has no
        // file name", the extension can only come from the display name. Lose it → isVideo is
        // judged false (no surface bound, only sound remains), and MediaSources's `twig:///media.<ext>`
        // also loses its extension (container recognition degrades to sniff order)
        file = XFile(scheme, path, isDir = false, size = size, displayName = name)
        isVideo = when (intent.getStringExtra(EXTRA_FALLBACK_MIME)) {
            "audio/*" -> false
            "video/*" -> true
            else -> intent.getBooleanExtra(EXTRA_AS_VIDEO, false) || OpenFiles.isVideo(file)
        }

        if (isVideo && Build.VERSION.SDK_INT >= 35) {
            ViewCompat.setOnApplyWindowInsetsListener(b.root) { root, insets ->
                val cutout = if (com.twig.app.Prefs.fillCutout(this)) Insets.NONE
                    else insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                root.setPadding(cutout.left, cutout.top, cutout.right, cutout.bottom)
                resizeSurface()
                WindowInsetsCompat.CONSUMED
            }
        }

        manualLoopOverride = savedInstanceState?.takeIf { it.containsKey("loop_video") }?.getBoolean("loop_video")
        if (isVideo) autoLoopVideoLimitMs = Prefs.autoLoopVideoSeconds(this) * 1_000L
        updateVideoLoop()
        syncLoopButton()
        b.btnLoop.setOnClickListener {
            manualLoopOverride = !loopVideo
            updateVideoLoop()
        }
        b.toolbar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            (b.btnLoop.layoutParams as android.widget.FrameLayout.LayoutParams).also {
                val top = b.toolbar.bottom + (8 * resources.displayMetrics.density).toInt()
                if (it.topMargin != top) { it.topMargin = top; b.btnLoop.layoutParams = it }
            }
        }
        b.toolbar.title = name
        b.toolbar.setNavigationOnClickListener { finish() }
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(name))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        b.btnPlay.setOnClickListener { toggle() }
        b.btnSubtitle.setOnClickListener { showSubtitleDialog() }
        b.btnAudioTrack.setOnClickListener { showAudioTrackDialog() }
        b.btnAudioTrack.setOnLongClickListener { toggleMute(); true }
        b.btnSubtitle.setOnLongClickListener { toggleSubtitles(); true }
        b.btnScale.setOnClickListener { cycleScaleMode() }
        b.btnOrientation.setOnClickListener { toggleOrientationLock() }
        if (!isVideo) {
            b.btnSubtitle.visibility = View.GONE
            b.btnScale.visibility = View.GONE
            b.btnOrientation.visibility = View.GONE
        }
        if (isVideo) {
            setupGestures()
            applyOrientation()
            b.tvSpeed.setCompoundDrawablesRelativeWithIntrinsicBounds(null, null, fastForwardIcon(), null)
        }
        b.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) b.tvPos.text = fmt(p)
            }
            override fun onStartTrackingTouch(s: SeekBar) { scrubbing = true }
            override fun onStopTrackingTouch(s: SeekBar) {
                android.util.Log.d("twig", "player: seekTo requested ${s.progress}")
                scrubbing = false
                player?.seekTo(s.progress.toLong())
            }
        })

        b.btnPrev.setOnClickListener { playAt(queueIndex - 1) }
        b.btnNext.setOnClickListener { playAt(queueIndex + 1) }
        b.btnSkipHead.setOnClickListener { markEpisodeSkip(head = true) }
        b.btnSkipTail.setOnClickListener { markEpisodeSkip(head = false) }
        b.controls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> arrangePlaybackButtons() }

        if (isVideo) {
            // Keep the surface behind the resume gate while resolving a history or index entry.
            resumeReady = false
            b.surface.holder.addCallback(this)
            watchRootSize()
            b.controls.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncSubtitleInset() }
            if (intent.hasExtra(EXTRA_HISTORY_CONNECTION) || intent.hasExtra(EXTRA_INDEX_SOURCE)) {
                // Choices must not be saved against the temporary file descriptor.
                listOf(b.btnPlay, b.btnSubtitle, b.btnAudioTrack, b.btnScale).forEach { it.isEnabled = false }
                loadPendingVideo()
            } else beginVideo()
        } else {
            loadMemo()
            b.audioInfo.visibility = View.VISIBLE
            b.audioName.text = name
            preparePlayer(null)
        }
    }

    private fun loadPendingVideo() {
        val label = intent.getStringExtra(EXTRA_HISTORY_CONNECTION).orEmpty()
        val indexSource = intent.getStringExtra(EXTRA_INDEX_SOURCE)
        val pending = file
        lifecycleScope.launch {
            val result = loadOpenTarget {
                if (indexSource != null) {
                    val resolved = resolveIndexedTarget(this@MediaPlayerActivity, pending, indexSource.ifEmpty { null })
                    check(!resolved.isDir) { getString(R.string.err_read_failed, pending.path) }
                    resolved
                } else {
                    val scheme = if (label.isEmpty()) "file" else {
                        val conn = Connections.find(this@MediaPlayerActivity, label)
                            ?: error(getString(R.string.history_conn_missing))
                        Connections.ensure(this@MediaPlayerActivity, conn)
                    }
                    val resolved = FsRegistry.of(scheme).stat(pending.path)
                    require(resolved != null && !resolved.isDir) { getString(R.string.history_video_missing) }
                    resolved
                }
            }
            if (isFinishing || isDestroyed) return@launch
            if (indexSource != null && Secrets.locked(this@MediaPlayerActivity)) {
                finish()
                return@launch
            }
            result.fold(onSuccess = {
                file = it
                if (indexSource != null) {
                    val connection = Connections.ofScheme(file.scheme)?.label().orEmpty()
                    HistoryStore.add(this@MediaPlayerActivity, HistoryEntry("dir", file.parentPath, connection))
                }
                b.toolbar.title = file.name
                beginVideo()
            }, onFailure = {
                b.loading.visibility = View.GONE
                AlertDialog.Builder(this@MediaPlayerActivity)
                    .setMessage(it.message ?: getString(R.string.err_failed))
                    .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                    .setOnCancelListener { finish() }
                    .show()
            })
        }
    }

    private fun beginVideo() {
        listOf(b.btnPlay, b.btnSubtitle, b.btnAudioTrack, b.btnScale).forEach { it.isEnabled = true }
        loadMemo()
        loadQueue()
        // Progress owned by the backend must be loaded before the first frame.
        remote = RemoteProgress.of(this, file)
        if (intent.getBooleanExtra(EXTRA_FROM_START, false)) {
            resumeFrom = 0L
            releaseResumeGate()
        } else if (remote != null) {
            fetchRemoteResume()
        } else {
            resumeFrom = PlaybackStore.positionFor(this, file)
            releaseResumeGate()
        }
        scanSubtitles()
    }

    // ---- Player ----

    /**
     * Cap how much demuxed data the player is allowed to hold. **Without this the process
     * dies on high-bitrate 4K over the network**, and because the master password's DEK
     * only lives in memory, the crash shows up to the user as "the player quit and now it
     * asks for my password again".
     *
     * media3's own defaults are far too generous for a 256MB heap
     * (`dalvik.vm.heapgrowthlimit` on a normal phone): `DEFAULT_VIDEO_BUFFER_SIZE` is
     * 125MB and the muxed variant 137MB. media3 1.9 does have a much smaller local-playback
     * tier (`DEFAULT_VIDEO_BUFFER_SIZE_FOR_LOCAL_PLAYBACK`, 18.7MB), but it picks it by URI
     * scheme against `LOCAL_PLAYBACK_SCHEMES` = file/content/data/android.resource/
     * rawresource/asset — **our network playback URI is `twig:///media.$ext`, so it never
     * qualifies** and always lands in the largest tier. Add [BufferedRandomSource]'s own
     * 24MB block cache on top and a 60fps HDR10 remux fills the heap in under a minute;
     * the OOM then lands on whatever allocates next, typically inside MediaCodec.
     *
     * 48MB is still several seconds of headroom even at 80Mbps, and the duration bounds
     * below are what actually governs low-bitrate files (where the byte cap is never hit).
     */
    private fun loadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 30_000,
                /* bufferForPlaybackMs = */ 1_500,
                /* bufferForPlaybackAfterRebufferMs = */ 3_000,
            )
            .build()

    private fun preparePlayer(
        holder: SurfaceHolder?,
        preferExtensionDecoders: Boolean = false,
        disableAudio: Boolean = false,
        resumePositionMs: Long = 0L,
    ) {
        if (player != null) return
        saveGate.reset()
        b.loading.visibility = View.VISIBLE
        // EXTENSION_RENDERER_MODE_ON: prefer the system MediaCodec (power saving); fall back to
        // ffmpeg software decoding when no matching decoder is available.
        // Some devices' system decoders crash directly on certain streams (instead of reporting
        // "unsupported") — for such runtime crashes there's no way to read "no decoder" as a hint;
        // we can only wait for onPlayerError and downgrade the whole thing to PREFER for a retry.
        // Custom AudioSink: downmix >2-channel PCM to stereo first (some devices' 6-channel
        // AudioTrack repeatedly dies → playback stalls)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink =
                androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(StereoDownmixProcessor()))
                    .build()
        }.setExtensionRendererMode(
            if (preferExtensionDecoders) {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            } else {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            },
        )
        // Local files use setMediaItem, with container parsing handled by the player's default
        // MediaSource factory — attach [MediaSources.extractors] (which includes
        // [TwigSubtitleParserFactory]); otherwise PGS subtitles in local MKV still fall back to
        // the official PgsParser and only show one segment per screen.
        // Only audible playback requests focus; starting a silent video must not pause other music.
        // becomingNoisy is also on — auto-pause without speaker output when headphones unplug
        // or Bluetooth disconnects.
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, MediaSources.extractors()))
            .setLoadControl(loadControl())
            .setAudioAttributes(
                playbackAudioAttributes,
                /* handleAudioFocus = */ !audioDisabled,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = p
        syncVideoRepeat()
        // Metadata tracks (SCTE-35 ad insertion signaling, etc.) are never consumed by this player,
        // yet have crashed in practice: SCTE-35 data in some m2ts remuxes is non-conforming, and
        // media3's SpliceInfoDecoder throws IllegalStateException directly on out-of-bounds,
        // bringing down the whole player. Since we don't use it, disable it directly.
        val requestedMime = intent.getStringExtra(EXTRA_FALLBACK_MIME)
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, requestedMime == "audio/*")
            .build()

        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?,
            ) {
                if (player !== p) return
                hdrVideo = isHdrVideo(format)
                applySubtitleColor()
            }
        })

        p.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (player === p) updateVideoLoop(p.duration)
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                videoW = size.width; videoH = size.height; resizeSurface()
            }
            override fun onRenderedFirstFrame() {
                android.util.Log.d("twig", "player: onRenderedFirstFrame pos=${p.currentPosition}")
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (player !== p) return
                android.util.Log.d(
                    "twig",
                    "player: state=$state pos=${p.currentPosition} bufferedPos=${p.bufferedPosition}",
                )
                when (state) {
                    Player.STATE_BUFFERING -> b.loading.visibility = View.VISIBLE
                    Player.STATE_READY -> {
                        val requestedTrack = when (requestedMime) {
                            "audio/*" -> C.TRACK_TYPE_AUDIO
                            "video/*" -> C.TRACK_TYPE_VIDEO
                            else -> null
                        }
                        if (requestedTrack != null && !p.currentTracks.isTypeSupported(requestedTrack) &&
                            tryExternalMedia(requestedMime)
                        ) return
                        handler.removeCallbacks(connectTimeout)
                        sourceReady = true
                        sourceFailed = false
                        retryPending = false
                        b.toolbar.subtitle = if (fallbackStage >= 2) getString(R.string.player_audio_disabled) else null
                        b.loading.visibility = View.GONE
                        if (!prepared) {
                            prepared = true
                            val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                            if (remote == null) PlaybackStore.updatePendingDuration(this@MediaPlayerActivity, file, dur)
                            b.seek.max = dur.toInt().coerceAtLeast(0)
                            b.tvDur.text = fmt(dur.toInt())
                            syncSkipMarks()
                            handler.removeCallbacks(ticker)
                            handler.post(ticker)
                        }
                    }
                    Player.STATE_ENDED -> {
                        android.util.Log.d("twig", "player: ended pos=${p.currentPosition} dur=${p.duration}")
                        completePlayback()
                    }
                    else -> {}
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== p) return
                retryPolicy.onPlayingChanged(isPlaying, SystemClock.elapsedRealtime())
                saveGate.onPlayingChanged(isPlaying, SystemClock.elapsedRealtime())
                val waiting = playbackWanted && (retryPending || (!sourceReady && !sourceFailed))
                b.btnPlay.setImageResource(if (isPlaying || waiting) R.drawable.ic_pause else R.drawable.ic_play)
                if (isPlaying || subtitleDialogShowing) wakeScreen() else scheduleDim()
                scheduleControlsHide()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) stopRetries()
            }
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (player === p && p.repeatMode == Player.REPEAT_MODE_ONE &&
                    reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                ) {
                    val now = SystemClock.elapsedRealtime()
                    if (saveGate.canSave(now)) {
                        skippedEnding = true
                        saveProgress()
                        skippedEnding = false
                        episodeCompleted = false
                    }
                    saveGate.seek(now, p.isPlaying)
                }
                if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
                    saveGate.seek(SystemClock.elapsedRealtime(), p.isPlaying)
                }
                android.util.Log.d(
                    "twig",
                    "player: onPositionDiscontinuity reason=$reason old=${oldPosition.positionMs} " +
                        "new=${newPosition.positionMs}",
                )
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player !== p) return
                android.util.Log.e("twig", "player: error ${error.errorCodeName}", error)
                handler.removeCallbacks(connectTimeout)
                if (isNetworkFile() && isRetryableNetworkError(error)) {
                    sourceFailure(p, error)
                    return
                }
                if (sourceReady) retryPositionMs = p.currentPosition
                sourceFailed = true
                // ERROR_CODE_UNSPECIFIED counts too: in practice, jellyfin's ffmpeg extension NPEs
                // directly in the constructor for some DTS variants (not bad input feeding decode
                // failure, but the decoder itself failing to build); ExoPlayer reports all such
                // uncategorized runtime exceptions as UNSPECIFIED.
                val recoverable = error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_UNSPECIFIED
                if (fallbackStage < 2 && recoverable) {
                    // Runtime decode crash (not "no decoder" but "claims support but explodes on
                    // first decode / bad input feeding in") — or no crash but every packet fails
                    // and playback stalls, triggering TIMEOUT.
                    // First level: switch the whole thing to ffmpeg-first and retry (some devices'
                    // system decoders are themselves buggy).
                    // Second level: ffmpeg can't handle it either (e.g. the source audio track is
                    // locally corrupted / padded with garbage bytes) — just turn off the audio
                    // track and play video silently, better than freezing outright. Swapping
                    // renderer in place won't work: the player is already in error state, all
                    // renderers are disabled; we have to rebuild the whole thing.
                    val resumeAt = p.currentPosition
                    fallbackStage++
                    if (fallbackStage >= 2) {
                        b.toolbar.subtitle = getString(R.string.player_audio_disabled)
                    }
                    cancelSourceLoad()
                    PlaybackConnection.closeLater(fsSrc)
                    fsSrc = null
                    p.release()
                    player = null
                    prepared = false
                    preparePlayer(
                        if (isVideo) b.surface.holder else null,
                        preferExtensionDecoders = true,
                        disableAudio = fallbackStage >= 2,
                        resumePositionMs = resumeAt,
                    )
                    return
                }
                retryPending = false
                handler.removeCallbacks(reconnect)
                b.loading.visibility = View.GONE
                b.toolbar.subtitle = getString(R.string.viewer_load_failed, error.errorCodeName)
                if (error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
                ) tryExternalMedia(requestedMime)
            }
            override fun onCues(cueGroup: CueGroup) {
                if (cues.isNotEmpty() || !subEnabled) {
                    b.pgsView.setCues(emptyList())
                    return
                }
                // Bitmap subtitles (PGS, etc.) drawn onto the overlay layer; text subtitles go through TextView
                b.pgsView.setCues(cueGroup.cues.filter { it.bitmap != null })
                showSubtitleText(cueGroup.cues.mapNotNull { it.text }.joinToString("\n").trim())
            }
            override fun onTracksChanged(tracks: Tracks) {
                for (g in tracks.groups) for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    android.util.Log.d(
                        "twig",
                        "player: track type=${g.type} mime=${f.sampleMimeType} " +
                            "codecs=${f.codecs} w=${f.width} h=${f.height} " +
                            "sr=${f.sampleRate} ch=${f.channelCount} supported=${g.isTrackSupported(i)}",
                    )
                }
                // Unsupported audio tracks (e.g. DTS-HD LBR extension sub-stream, no matching decoder
                // on the device) are also kept visible — previously they were filtered from the list
                // and the user would think "one audio track is missing" (when actually extraction
                // is fine, the device just can't decode it); trackName() marks them so the selection
                // blocks applying an unplayable track.
                audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                restoreAudio()
                // A remembered subtitle choice takes precedence over both the container's
                // default flags and the "enable the first track" rule below.
                if (restoreSub()) return
                if (cues.isNotEmpty() || (subEnabled && subChoice in 1..subFiles.size)) return // includes pending external loads
                autoSelectSub()
            }
        })

        loadSource(p, holder, disableAudio, resumePositionMs)
    }

    private fun tryExternalMedia(mime: String?): Boolean {
        if (mime == null || isFinishing || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            return false
        }
        if (!OpenFiles.openWith(this, file, forceChooser = true, mime = mime)) return false
        finish()
        return true
    }

    private fun cancelSourceLoad() {
        sourceGeneration++
        sourceJob?.cancel()
        sourceJob = null
        handler.removeCallbacks(connectTimeout)
    }

    private fun loadSource(p: ExoPlayer, holder: SurfaceHolder?, disableAudio: Boolean, positionMs: Long) {
        cancelSourceLoad()
        val generation = sourceGeneration
        val target = file
        sourceReady = false
        sourceFailed = false
        retryPositionMs = positionMs
        b.loading.visibility = View.VISIBLE
        if (isNetworkFile()) handler.postDelayed(connectTimeout, PlaybackRetryPolicy.CONNECT_TIMEOUT_MS)
        sourceJob = lifecycleScope.launch {
            try {
                if (OpenFiles.directlyReadable(target) && OpenFiles.typeExt(target) != "m2ts") {
                    p.setMediaItem(MediaItem.fromUri(Uri.fromFile(java.io.File(target.path))))
                } else {
                    val opened = PlaybackConnection.open {
                        MediaSources.forPlayer(target) {
                            // Connection succeeded: container probing and a long seek may legitimately
                            // take more than ten seconds, especially with large M2TS files.
                            handler.post {
                                if (generation == sourceGeneration && player === p) {
                                    handler.removeCallbacks(connectTimeout)
                                }
                            }
                        }
                    }
                    if (generation != sourceGeneration || player !== p) {
                        PlaybackConnection.closeLater(opened)
                        return@launch
                    }
                    fsSrc = opened.random
                    p.setMediaSource(opened.media)
                }
                holder?.let { p.setVideoSurfaceHolder(it) }
                if (disableAudio || audioDisabled) {
                    p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
                }
                p.setAudioAttributes(playbackAudioAttributes, !(disableAudio || audioDisabled))
                if (positionMs > 0L) p.seekTo(positionMs)
                p.playWhenReady = playbackWanted
                p.prepare()
            } catch (e: TimeoutCancellationException) {
                if (generation == sourceGeneration) sourceFailure(p, java.net.SocketTimeoutException("Connection timed out"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == sourceGeneration) sourceFailure(p, e)
            }
        }
    }

    private fun isNetworkFile(): Boolean = Connections.ofScheme(file.scheme) != null

    private fun networkAvailable(): Boolean = connectivity.allNetworks.any {
        // LAN servers must work without Android's public-Internet validation probe succeeding.
        connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun watchNetwork() {
        if (networkCallback != null) return
        var wasAvailable = networkAvailable()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLost(network: Network) = changed()
            private fun changed() {
                handler.post {
                    if (isFinishing || isDestroyed) return@post
                    val available = networkAvailable()
                    val recovered = !wasAvailable && available
                    wasAvailable = available
                    if (!retryPending || !playbackWanted) return@post
                    if (!available) {
                        handler.removeCallbacks(reconnect)
                        showWaitingForNetwork()
                    } else if (recovered) retryPlayback()
                }
            }
        }
        networkCallback = callback
        connectivity.registerNetworkCallback(NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
    }

    private fun sourceFailure(p: ExoPlayer, error: Exception) {
        if (player !== p) return
        // A failed preparation can still report position 0: keep the requested resume position.
        if (sourceReady && !sourceFailed) retryPositionMs = p.currentPosition
        sourceFailed = true
        retryPolicy.onPlayingChanged(false, SystemClock.elapsedRealtime())
        cancelSourceLoad()
        p.stop()
        PlaybackConnection.closeLater(fsSrc)
        fsSrc = null
        b.loading.visibility = View.GONE
        val retryable = if (error is PlaybackException) isRetryableNetworkError(error)
            else isRetryableConnectionError(error)
        if (!isNetworkFile() || !retryable || !playbackWanted) {
            retryPending = false
            b.toolbar.subtitle = getString(R.string.viewer_load_failed, error.message ?: "")
            return
        }
        retryPending = true
        watchNetwork()
        scheduleRetry()
    }

    private fun showWaitingForNetwork() {
        b.loading.visibility = View.GONE
        b.toolbar.subtitle = getString(R.string.player_waiting_network)
        b.btnPlay.setImageResource(R.drawable.ic_pause)
    }

    private fun scheduleRetry() {
        handler.removeCallbacks(reconnect)
        val delay = retryPolicy.nextDelayMs
        if (delay == null) {
            retryPending = false
            b.btnPlay.setImageResource(R.drawable.ic_play)
            b.toolbar.subtitle = getString(R.string.player_retry_failed)
        } else if (!networkAvailable()) showWaitingForNetwork()
        else {
            b.btnPlay.setImageResource(R.drawable.ic_pause)
            b.toolbar.subtitle = getString(R.string.player_retry_wait, retryPolicy.attempts + 1, delay / 1000)
            handler.postDelayed(reconnect, delay)
        }
    }

    private fun retryPlayback() {
        if (!retryPending || !playbackWanted || isFinishing || isDestroyed) return
        handler.removeCallbacks(reconnect)
        if (!networkAvailable()) { showWaitingForNetwork(); return }
        if (!retryPolicy.beginAttempt()) { scheduleRetry(); return }
        retryPending = false
        val p = player ?: return
        b.toolbar.subtitle = getString(R.string.player_retry_connecting, retryPolicy.attempts)
        loadSource(p, if (isVideo) b.surface.holder else null, fallbackStage >= 2, retryPositionMs)
    }

    private fun stopRetries() {
        playbackWanted = false
        retryPending = false
        handler.removeCallbacks(reconnect)
        cancelSourceLoad()
        player?.pause()
        retryPolicy.onPlayingChanged(false, SystemClock.elapsedRealtime())
        b.btnPlay.setImageResource(R.drawable.ic_play)
    }

    private fun toggle() {
        val p = player ?: return
        if (retryPending || (sourceJob?.isActive == true && playbackWanted)) {
            stopRetries()
            sourceFailed = true
            b.loading.visibility = View.GONE
            b.toolbar.subtitle = null
        } else if (sourceFailed || p.playerError != null) {
            retryPolicy.reset()
            playbackWanted = true
            p.stop()
            PlaybackConnection.closeLater(fsSrc)
            fsSrc = null
            loadSource(p, if (isVideo) b.surface.holder else null, fallbackStage >= 2, retryPositionMs)
        } else if (p.playbackState == Player.STATE_ENDED || skippedEnding) {
            restartVideo()
        } else if (p.playWhenReady) {
            stopRetries()
        } else {
            playbackWanted = true
            if (p.playbackState == Player.STATE_IDLE) {
                loadSource(p, if (isVideo) b.surface.holder else null, fallbackStage >= 2, p.currentPosition)
            } else p.play()
        }
    }

    // ---- Gestures ----

    /** The left and right edges are reserved for the system's edge-back gesture; touches inside
     *  this width aren't processed at all (not fed to the gesture detector) to avoid fighting
     *  the system gesture — not just fast-forward/rewind, but also single/double taps on these
     *  edges are let through. */
    private val edgeGuardPx by lazy { 24f * resources.displayMetrics.density }

    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { toggleControls(); return true }

            // Double-tap anywhere on the screen is play/pause: splitting left/right into three-step
            // seek is too easy to trigger by accident (horizontal swipe seek works better anyway)
            override fun onDoubleTap(e: MotionEvent): Boolean { toggle(); return true }

            /** Holding ≈0.5s: temporarily speed up playback; on release ([endGesture]) restore original speed. */
            override fun onLongPress(e: MotionEvent) {
                if (gesture != Gesture.NONE || speedBoosted) return // already seeking/adjusting brightness, don't steal
                val p = player?.takeIf { prepared && it.isPlaying } ?: return
                speedBoosted = true
                speedBeforeBoost = p.playbackParameters.speed
                val speed = com.twig.app.Prefs.longPressSpeed(this@MediaPlayerActivity)
                p.setPlaybackSpeed(speed)
                b.tvSpeed.text = getString(R.string.player_speed, fmtSpeed(speed))
                b.tvSpeed.visibility = View.VISIBLE
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (speedBoosted) return true // micro-movements while speeding up shouldn't turn into seek/brightness gestures
                val start = e1 ?: return false
                val totalDx = e2.x - start.x
                val totalDy = e2.y - start.y
                if (gesture == Gesture.NONE) {
                    if (kotlin.math.abs(totalDx) < 24 && kotlin.math.abs(totalDy) < 24) return false
                    gesture = when {
                        kotlin.math.abs(totalDx) > kotlin.math.abs(totalDy) -> Gesture.SEEK
                        start.x < b.root.width / 2f -> Gesture.BRIGHT
                        else -> Gesture.VOL
                    }
                    gestureStartPos = player?.takeIf { prepared }?.currentPosition?.toInt() ?: 0
                    gestureStartBright = window.attributes.screenBrightness.takeIf { it >= 0f }
                        ?: runCatching {
                            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
                        }.getOrDefault(0.5f)
                    gestureStartVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                }
                when (gesture) {
                    Gesture.SEEK -> {
                        val dur = player?.takeIf { prepared }?.duration?.toInt() ?: return true
                        // full screen width = ±90 seconds
                        val target = (gestureStartPos + (totalDx / b.root.width * 90_000).toInt())
                            .coerceIn(0, dur)
                        gestureSeekTo = target
                        val delta = (target - gestureStartPos) / 1000
                        showGestureHint("${fmt(target)}  [${if (delta >= 0) "+" else ""}${delta}s]")
                        b.seek.progress = target
                        b.tvPos.text = fmt(target)
                    }
                    Gesture.BRIGHT -> {
                        val v = (gestureStartBright - totalDy / b.root.height).coerceIn(0.01f, 1f)
                        userBrightness = v
                        setWindowBrightness(v)
                        showGestureHint(getString(R.string.player_brightness, (v * 100).toInt()))
                    }
                    Gesture.VOL -> {
                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        val v = (gestureStartVol + (-totalDy / b.root.height * max * 1.2f).toInt())
                            .coerceIn(0, max)
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                        showGestureHint(getString(R.string.player_volume, v * 100 / max))
                    }
                    else -> {}
                }
                return true
            }
        })
        b.root.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN &&
                (ev.x < edgeGuardPx || ev.x > b.root.width - edgeGuardPx)
            ) {
                return@setOnTouchListener false
            }
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) endGesture()
            true
        }
    }

    private fun endGesture() {
        if (gesture == Gesture.SEEK && gestureSeekTo >= 0) player?.takeIf { prepared }?.seekTo(gestureSeekTo.toLong())
        if (speedBoosted) {
            speedBoosted = false
            player?.setPlaybackSpeed(speedBeforeBoost)
            b.tvSpeed.visibility = View.GONE
        }
        gesture = Gesture.NONE
        gestureSeekTo = -1
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, 300)
    }

    /** 2.0f → "2", 1.5f → "1.5" (integers don't carry a useless .0). */
    private fun fmtSpeed(s: Float): String =
        if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()

    /** The fast-forward glyph shown after "2x" in [tv_speed]. A compound drawable never picks up
     *  the host TextView's shadowColor/Dx/Dy/Radius — those only paint the text layout — so a
     *  static drawableEnd icon stayed flat while the digits got a shadow. This bakes the glyph
     *  into a bitmap using the exact same [Paint.setShadowLayer] call, with the exact same
     *  radius/dx/dy/color as tv_speed's own shadow* attrs (raw pixels, unscaled by density —
     *  matching them, not "close to" them, is the point), so the two shadows read as one style.
     *
     *  The vertical bias is measured from [tv_speed]'s own live [android.text.TextPaint], not a
     *  hand-tuned dp constant: TextView centers a compound drawable against the view's content
     *  box, but "×" — the character actually adjacent to the icon, not the variable digit before
     *  it — has its own ink sitting off that box's center. A constant calibrated by eye on one
     *  phone would drift on another device/OEM font with different metrics; deriving it from
     *  [getTextBounds] on the actual paint at the actual text size self-corrects instead.
     *  ★ This box is `fontMetrics.ascent..descent` ONLY because tv_speed has
     *  `includeFontPadding="false"` — the default (true) sizes wrap_content against the font's
     *  wider top/bottom metrics instead (extra headroom for accents/CJK that this run of ASCII
     *  digits never uses), which on a CJK-fallback font pushed the box's true center well above
     *  what this ascent/descent math accounted for — the actual cause of the icon reading
     *  "too high" through two rounds of tuning this value directly, both against the wrong box. */
    private fun fastForwardIcon(iconSizeDp: Float = 16f): BitmapDrawable {
        val density = resources.displayMetrics.density
        val iconPx = iconSizeDp * density
        val shadowRadius = 4f; val shadowDx = 1f; val shadowDy = 1f // matches tv_speed's shadow* attrs verbatim
        val bleed = shadowRadius + kotlin.math.max(shadowDx, shadowDy) + 1f

        val textPaint = b.tvSpeed.paint
        val fm = textPaint.fontMetrics
        val lineBoxCenter = (fm.ascent + fm.descent) / 2f
        val glyphBounds = Rect()
        textPaint.getTextBounds("×", 0, 1, glyphBounds)
        val glyphCenter = (glyphBounds.top + glyphBounds.bottom) / 2f
        val risePx = lineBoxCenter - glyphCenter // >0: box center sits below "×"'s ink center

        val topPad = (bleed - risePx).coerceAtLeast(0f)
        val bottomPad = (bleed + risePx).coerceAtLeast(0f)
        val w = (iconPx + bleed * 2).toInt()
        val h = (iconPx + topPad + bottomPad).toInt()
        val path = Path().apply {
            moveTo(2f, 6f); lineTo(2f, 18f); lineTo(10.5f, 12f); close()
            moveTo(12f, 6f); lineTo(12f, 18f); lineTo(20.5f, 12f); close()
        }
        path.transform(Matrix().apply {
            setScale(iconPx / 24f, iconPx / 24f)
            postTranslate(bleed, topPad)
        })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            setShadowLayer(shadowRadius, shadowDx, shadowDy, 0xCC000000.toInt())
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawPath(path, paint)
        return BitmapDrawable(resources, bmp)
    }

    /** One shared runnable, so a second hint replaces the first one's countdown instead of
     *  inheriting it — otherwise tapping twice in a row makes the second hint vanish early. */
    private val hideHint = Runnable { b.tvGesture.visibility = View.GONE }

    private fun showGestureHint(text: String, autoHide: Boolean = false, holdMs: Long = 600) {
        b.tvGesture.text = text
        b.tvGesture.visibility = View.VISIBLE
        handler.removeCallbacks(hideHint)
        if (autoHide) handler.postDelayed(hideHint, holdMs)
    }

    // ---- Subtitles ----

    /** Background scan the same directory for .srt/.ass/.ssa (same-name ones first); same-name files auto-load. */
    private fun scanSubtitles() {
        val target = file
        Thread {
            runCatching {
                val fs = FsRegistry.of(target)
                // External subtitles from the source itself (media servers expose them as subtitle
                // streams, with nothing in the same directory to scan); they come back as ordinary
                // XFile, and the read/parse/select path below is the same
                val remote = runCatching {
                    (fs as? com.twig.core.MediaInfoSource)?.subtitlesOf(target).orEmpty()
                }.getOrDefault(emptyList())
                val base = target.name.substringBeforeLast('.').lowercase()
                // Don't list the parent directory again when the source already provided some:
                // those sources don't have subtitle files in their directories, just a wasted
                // network round-trip
                val sidecars = if (remote.isNotEmpty()) {
                    emptyList()
                } else {
                    val parent = XFile(target.scheme, target.parentPath, isDir = true)
                    fs.list(parent)
                        .filter {
                            !it.isDir &&
                                it.name.substringAfterLast('.', "").lowercase() in SubtitleParser.EXTENSIONS
                        }
                        .sortedByDescending { it.name.substringBeforeLast('.').lowercase() == base }
                }
                val subs = remote + sidecars
                // Auto-attach: take the first one given by the source (usually the default track),
                // otherwise take the same-named file
                val fallback = remote.firstOrNull()
                    ?: sidecars.firstOrNull { it.name.substringBeforeLast('.').lowercase() == base }
                runOnUiThread {
                    if (file != target || isFinishing || isDestroyed) return@runOnUiThread
                    // Embedded dialog indices move when the sidecar list arrives.
                    if (subChoice > subFiles.size) subChoice += subs.size - subFiles.size
                    subFiles = subs
                    extScanned = true
                    if (subUserChosen) return@runOnUiThread
                    // A remembered sidecar wins; when this episode doesn't have its counterpart we
                    // fall back to the usual pick, and with neither, hand back to the embedded-track
                    // rule — which by now has already run and been held off by [restoreSub].
                    val remembered = rememberedExternalSub(subs)
                    if (remembered != null) subMemoApplied = true
                    // Without a memory the old default applies; a remembered sidecar that this
                    // episode lacks still prefers a subtitle *file* over jumping to an embedded
                    // track. An OFF or embedded memory must never have a sidecar attached on top.
                    val pick = remembered
                        ?: fallback.takeIf { memo.sub == null || memo.sub?.kind == SubMemo.EXTERNAL }
                    if (pick != null) loadSubtitleFile(pick) else if (!subMemoApplied) autoSelectSub()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /** Background read and parse an external subtitle file (reads bytes via openInput from any source). */
    private fun loadSubtitleFile(f: XFile) {
        val generation = ++subtitleLoadGeneration
        val target = file
        subChoice = subFiles.indexOf(f) + 1
        subEnabled = true
        player?.let { p ->
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        }
        Thread {
            runCatching {
                if (f.size > 4L shl 20) return@runCatching // >4MB doesn't look like subtitles
                val parsed = SubtitleParser.parse(FsRegistry.of(f).openInput(f).use { OpenFiles.readAllBytes(it) })
                if (parsed.isNotEmpty()) runOnUiThread {
                    if (generation != subtitleLoadGeneration || file != target || isFinishing || isDestroyed) return@runOnUiThread
                    cues = parsed
                    subChoice = subFiles.indexOf(f) + 1
                    subEnabled = true
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun updateSubtitle(pos: Int) {
        if (cues.isEmpty()) return
        showSubtitleText(if (subEnabled) activeCueText(pos) else null)
    }

    /** The text that should be shown at the current moment; ASS often has multiple overlapping
     *  lines (dialogue + commentary); scan backward and merge, up to 3. */
    private fun activeCueText(pos: Int): String? {
        var lo = 0; var hi = cues.size - 1; var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].start <= pos) { idx = mid; lo = mid + 1 } else hi = mid - 1
        }
        if (idx < 0) return null
        val parts = ArrayList<String>(2)
        var i = idx
        while (i >= 0 && idx - i < 30 && parts.size < 3) {
            val c = cues[i]
            if (pos <= c.end && c.text !in parts) parts.add(c.text)
            i--
        }
        return if (parts.isEmpty()) null else parts.asReversed().joinToString("\n")
    }

    private fun showSubtitleText(text: String?) {
        if (text.isNullOrEmpty()) {
            b.tvSubtitle.visibility = View.GONE
        } else {
            if (b.tvSubtitle.text?.toString() != text) b.tvSubtitle.text = text
            b.tvSubtitle.visibility = View.VISIBLE
        }
    }

    // ---- Subtitle / audio track selection ----

    /**
     * Step to the next scale mode. There are only three of them and each one is visible the
     * instant it applies, so a dialog asking which to pick was a worse way to answer "does this
     * one look better?" than simply tapping again; the centre hint names the mode that just took
     * effect, the way the orientation lock does.
     */
    private fun cycleScaleMode() {
        scaleMode = (scaleMode.coerceIn(0, 2) + 1) % 3
        resizeSurface()
        b.pgsView.invalidate()
        saveScaleMemo()
        showGestureHint(
            getString(
                when (scaleMode) {
                    SCALE_CROP -> R.string.scale_crop
                    SCALE_FILL -> R.string.scale_fill
                    else -> R.string.scale_best_fit
                },
            ),
            autoHide = true,
            holdMs = 1000,
        )
    }

    private fun trackName(g: Tracks.Group, i: Int, prefix: String): String {
        val f = g.getTrackFormat(0)
        val lang = f.language?.takeIf { it.isNotEmpty() && it != "und" }
        val label = f.label?.takeIf { it.isNotEmpty() }
        val format = if (g.type == C.TRACK_TYPE_AUDIO) audioFormatLabel(f).takeIf { it.isNotEmpty() } else null
        // Mark tracks the device can't decode (e.g. some DTS-HD extension sub-streams) — previously
        // such tracks were hidden from the list and the user thought extraction missed one; in fact
        // they're recognized, the device just can't decode them.
        val unsupported = if (!g.isTrackSupported(0)) getString(R.string.player_track_unsupported) else null
        return "$prefix ${i + 1}" + (format?.let { " · $it" } ?: "") + (label?.let { " · $it" } ?: "") +
            (lang?.let { " ($it)" } ?: "") + (unsupported?.let { " $it" } ?: "")
    }

    /**
     * Audio format short name + channel count, e.g. "DTS-HD 5.1", "AC-3 Stereo" — uses the same
     * mapping as the "Media" tab in the properties card ([FileInfo.codecName]/[FileInfo.channels]),
     * keeping the two displays consistent.
     */
    private fun audioFormatLabel(f: Format): String {
        val mime = f.sampleMimeType ?: return ""
        val codec = FileInfo.codecName(mime)
        val ch = if (f.channelCount > 0) FileInfo.channels(this, f.channelCount) else null
        return listOfNotNull(codec.takeIf { it.isNotEmpty() }, ch).joinToString(" ")
    }

    // ---- Remembered track choices ----

    /**
     * Load the audio / subtitle choice remembered for [file] and reset the per-file bookkeeping.
     * Called once in `onCreate` and again on every episode change.
     *
     * The series key is `scheme|prefix` from [Episodes] — the same grouping the episode queue
     * uses, so "the next episode" means the same thing to both.
     */
    private fun loadMemo() {
        if (isVideo && com.twig.app.Prefs.startVideosWithoutAudio(this)) audioDisabled = true
        seriesKey = seriesKeyFor(file)
        memo = MediaPrefStore.memoFor(this, MediaPrefStore.fileKey(file), seriesKey?.let { MediaPrefStore.seriesKey(it) })
        audioRestored = false
        subtitleLoadGeneration++
        previousSubFile = null
        previousSubTrack = null
        subMemoApplied = false
        extScanned = false
        audioUserChosen = false
        previousAudioTrack = null
        // ★ A new episode starts with a clean slate **only when the memory can take over**: the
        // manual choice has been recorded, so "subtitles off" carries over as a memory instead of
        // as a leftover flag. With the feature switched off, a manual choice keeps sticking for
        // the rest of the sitting, which is what those users already expect.
        if (com.twig.app.Prefs.rememberMediaPrefs(this)) subUserChosen = false
        // Scaling needs no matching — the mode is the whole record — so it applies right here
        // rather than waiting for tracks. `resizeSurface` is a no-op until a video size is known,
        // and the size callback runs it again for the new episode anyway.
        if (isVideo) memo.scale?.let { scaleMode = it.coerceIn(0, 2); resizeSurface() }
    }

    /**
     * The key that makes the next episode inherit a choice: the show's name-based prefix when the
     * name is a file name, otherwise the queue's first episode.
     *
     * ★ The queue half is not only for the first play. On an episode change [loadMemo] runs again,
     * and for a media server the name is still a title that [Episodes] cannot parse — without
     * falling back to the queue the series key would be lost the moment the user pressed "next",
     * which is precisely the case the whole feature exists for.
     */
    private fun seriesKeyFor(f: XFile): String? =
        com.twig.app.Episodes.parse(f.name)?.let {
            // Number-only files have no show prefix; scope their choices to the directory.
            "${f.scheme}|${if (it.prefix.isEmpty()) "@${f.parentPath}" else it.prefix}"
        }
            ?: queue.firstOrNull()?.let { "${it.scheme}|${it.path}" }

    private fun memoKeys() = MediaPrefStore.fileKey(file) to seriesKey?.let { MediaPrefStore.seriesKey(it) }

    /** Project a track group into the plain description the memory is keyed on (see [TrackDesc]). */
    private fun descOf(g: Tracks.Group, index: Int): TrackDesc {
        val f = g.getTrackFormat(0)
        return TrackDesc(
            lang = f.language,
            label = f.label,
            mime = f.sampleMimeType,
            channels = if (g.type == C.TRACK_TYPE_AUDIO) f.channelCount.coerceAtLeast(0) else 0,
            forced = f.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
            isDefault = f.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
            index = index,
        )
    }

    /**
     * Apply the remembered audio track, at most once per file.
     *
     * Three deliberate refusals: a file with a single audio track has nothing to choose (and
     * "remembering" it would only mean re-applying a no-op), a track the device cannot decode is
     * never forced on the user, and [TrackMatch] returning -1 means this episode has no
     * counterpart to the remembered one — in which case the player's own choice stands.
     */
    private fun restoreAudio() {
        if (audioDisabled || audioRestored || audioUserChosen) return
        val want = memo.audio ?: return
        if (audioGroups.size < 2) return
        audioRestored = true
        val idx = TrackMatch.pick(want, audioGroups.mapIndexed { i, g -> descOf(g, i) })
        val g = audioGroups.getOrNull(idx) ?: return
        if (!g.isTrackSupported(0) || g.isSelected) return
        val p = player ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
            .build()
    }

    /**
     * Apply the remembered subtitle choice. Returns true when the memory has taken charge, so the
     * caller leaves [autoSelectSub] alone.
     *
     * ★ An **external** memory returns true while [scanSubtitles] is still running: the file list
     * arrives later than the tracks callback, and without this the "enable the first embedded
     * track" rule fires in the meantime — the remembered sidecar would then load on top of
     * subtitles that are already on.
     */
    private fun restoreSub(): Boolean {
        if (subMemoApplied || subUserChosen) return false
        val want = memo.sub ?: return false
        when (want.kind) {
            SubMemo.OFF -> {
                subMemoApplied = true
                subChoice = 0
                subEnabled = false
                cues = emptyList()
                b.tvSubtitle.visibility = View.GONE
                b.pgsView.setCues(emptyList())
                val p = player ?: return true
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                return true
            }
            SubMemo.EXTERNAL -> return !extScanned
            else -> {
                val track = want.track ?: return false
                if (textGroups.isEmpty()) return false
                subMemoApplied = true
                val idx = TrackMatch.pick(track, textGroups.mapIndexed { i, g -> descOf(g, i) })
                if (idx < 0) return false // no counterpart here — let the default behaviour run
                selectTextTrack(idx)
                subChoice = subFiles.size + 1 + idx
                subEnabled = true
                return true
            }
        }
    }

    /**
     * The external subtitle this episode should get from an [SubMemo.EXTERNAL] memory, or null
     * when the memory doesn't apply or nothing matches ([TrackMatch.pickExternal] explains how a
     * per-episode file name is matched by its tail).
     */
    private fun rememberedExternalSub(subs: List<XFile>): XFile? {
        if (subUserChosen || subMemoApplied) return null
        val want = memo.sub?.takeIf { it.kind == SubMemo.EXTERNAL } ?: return null
        val idx = TrackMatch.pickExternal(file.name, subs.map { it.name }, want.suffix.orEmpty())
        return subs.getOrNull(idx)
    }

    /** Record an audio choice the **user** made (never one the player made for them). */
    private fun saveAudioMemo(index: Int) {
        audioUserChosen = true
        // One audio track is not a choice; storing it would put a record in the way of the
        // series-level one without ever changing what gets played.
        if (audioGroups.size < 2) return
        val g = audioGroups.getOrNull(index) ?: return
        val desc = descOf(g, index)
        memo = memo.copy(audio = desc)
        val (fk, sk) = memoKeys()
        MediaPrefStore.putAudio(this, fk, sk, desc)
    }

    /** Record a subtitle choice the user made; [which] is the index in the subtitle dialog. */
    private fun saveSubMemo(which: Int) {
        val sub = when {
            which == 0 -> SubMemo(SubMemo.OFF)
            which <= subFiles.size -> subFiles.getOrNull(which - 1)?.let {
                SubMemo(SubMemo.EXTERNAL, suffix = TrackMatch.subSuffix(file.name, it.name))
            }
            else -> {
                val i = which - subFiles.size - 1
                textGroups.getOrNull(i)?.let { SubMemo(SubMemo.EMBEDDED, track = descOf(it, i)) }
            }
        } ?: return
        memo = memo.copy(sub = sub)
        val (fk, sk) = memoKeys()
        MediaPrefStore.putSub(this, fk, sk, sub)
    }

    /**
     * Record the scaling mode the user just cycled to. Every mode is stored, the default
     * included: tapping back to best fit is as deliberate a choice as tapping away from it, and
     * dropping the record would let a series-level crop override the user's own decision on
     * this file.
     */
    private fun saveScaleMemo() {
        memo = memo.copy(scale = scaleMode)
        val (fk, sk) = memoKeys()
        MediaPrefStore.putScale(this, fk, sk, scaleMode)
    }

    /**
     * Adopt a series key from the episode queue, for sources whose names are titles rather than
     * file names (media servers): **the queue's first episode identifies the show**, and it is the
     * same entry no matter which episode is playing.
     *
     * The queue costs a network round-trip, so this can land after playback has already started —
     * hence the late restore, which only touches what the user hasn't decided in the meantime.
     */
    private fun adoptSeriesKey(q: List<XFile>) {
        if (seriesKey != null || q.isEmpty()) return
        seriesKey = seriesKeyFor(file) ?: return
        val (fk, sk) = memoKeys()
        val fresh = MediaPrefStore.memoFor(this, fk, sk)
        if (fresh.isEmpty) return
        memo = fresh
        if (isVideo) fresh.scale?.let { scaleMode = it.coerceIn(0, 2); resizeSurface() }
        if (!audioUserChosen) { audioRestored = false; restoreAudio() }
        if (!subUserChosen && memo.sub?.kind == SubMemo.EXTERNAL && extScanned) {
            rememberedExternalSub(subFiles)?.let { subMemoApplied = true; loadSubtitleFile(it) }
        } else {
            restoreSub()
        }
    }

    /**
     * The player's own subtitle behaviour, used whenever no memory applies: follow the track
     * ExoPlayer auto-selected from the default/forced flags, otherwise enable the first embedded
     * track. Extracted from `onTracksChanged` because [scanSubtitles] has to be able to fall back
     * into it — a remembered sidecar that this episode doesn't have must still end up with
     * subtitles, and by then the tracks callback has long passed.
     */
    private fun autoSelectSub() {
        // ExoPlayer may auto-select a text track by its default/forced flag; sync that to subChoice (so the radio lines up)
        val sel = textGroups.indexOfFirst { it.isSelected }
        when {
            sel >= 0 -> { subChoice = subFiles.size + 1 + sel; subEnabled = true }
            // No auto-selection and the user hasn't manually chosen (after tapping "off" it must not
            // auto-enable) → enable the first embedded track.
            // ★ A remembered "off" blocks this too, and has to be checked separately: applying it
            // disables the text renderer, which fires `onTracksChanged` again — arriving here with
            // nothing selected and `subChoice == 0`, i.e. looking exactly like a fresh file, and
            // the memory would be undone one callback after being applied.
            !subUserChosen && subChoice == 0 && textGroups.isNotEmpty() && memo.sub?.kind != SubMemo.OFF -> {
                selectTextTrack(0)
                subChoice = subFiles.size + 1
                subEnabled = true
            }
        }
    }

    private fun applySubtitleAppearance() {
        b.tvSubtitle.textSize = com.twig.app.Prefs.subtitleSize(this).toFloat()
        applySubtitleColor()
        b.tvSubtitle.setShadowLayer(4f, 1f, 1f, Color.BLACK)
        syncSubtitleInset()
    }

    private fun applySubtitleColor() {
        val color = com.twig.app.Prefs.subtitleTextColor(this)
        val red = Color.red(color)
        val green = Color.green(color)
        val blue = Color.blue(color)
        val peak = maxOf(red, green, blue)
        // Mid-gray is about 22% of SDR white in linear sRGB. Scale bright custom colors
        // proportionally to keep their hue.
        val limit = 128
        val textColor = if (hdrVideo && peak > limit) {
            Color.argb(Color.alpha(color), red * limit / peak, green * limit / peak, blue * limit / peak)
        } else color
        b.tvSubtitle.setTextColor(textColor)
    }

    private fun showSubtitleDialog() {
        val names = ArrayList<String>()
        names.add(getString(R.string.player_subtitle_close))
        subFiles.forEach { names.add(it.name) }
        textGroups.forEachIndexed { i, g -> names.add(trackName(g, i, getString(R.string.player_subtitle))) }
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(SubtitleSizeUi.create(this, includeTitle = true) {
                applySubtitleAppearance()
            })
            .setSingleChoiceItems(names.toTypedArray(), subChoice.coerceIn(0, names.size - 1)) { d, which ->
                applySubChoice(which)
                d.dismiss()
            }
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnDismissListener {
            subtitleDialogShowing = false
            if (!isFinishing && !isDestroyed) wakeScreen()
        }
        subtitleDialogShowing = true
        wakeScreen()
        dialog.show()
        dialog.window?.clearFlags(
            WindowManager.LayoutParams.FLAG_DIM_BEHIND or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
    }

    private fun toggleMute() {
        val p = player ?: return
        val disabled = C.TRACK_TYPE_AUDIO in p.trackSelectionParameters.disabledTrackTypes
        val which = if (disabled) {
            val previous = previousAudioTrack?.let { saved ->
                audioGroups.indexOfFirst { it.mediaTrackGroup == saved.mediaTrackGroup }
            } ?: -1
            val index = if (previous >= 0) previous else audioGroups.indexOfFirst { it.isTrackSupported(0) }
            if (index < 0) return
            index + 1
        } else 0
        if (applyAudioChoice(which)) {
            showGestureHint(getString(if (which == 0) R.string.player_audio_off else R.string.player_audio_on), autoHide = true)
        }
    }

    private fun activeAudioTrack(): Tracks.Group? =
        audioGroups.firstOrNull { it.mediaTrackGroup in player?.trackSelectionParameters?.overrides.orEmpty() }
            ?: audioGroups.firstOrNull { it.isSelected }

    /** The dialog and long press share one path: zero is off, followed by audio tracks. */
    private fun applyAudioChoice(which: Int): Boolean {
        val p = player ?: return false
        val builder = p.trackSelectionParameters.buildUpon()
        if (which == 0) {
            if (!audioDisabled) previousAudioTrack = activeAudioTrack()
            audioDisabled = true
            audioUserChosen = true
            builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
        } else {
            val index = which - 1
            val group = audioGroups.getOrNull(index) ?: return false
            if (!group.isTrackSupported(0)) {
                showGestureHint(getString(R.string.player_track_unsupported_hint), autoHide = true)
                return false
            }
            audioDisabled = false
            previousAudioTrack = group
            builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            saveAudioMemo(index)
        }
        p.trackSelectionParameters = builder.build()
        p.setAudioAttributes(playbackAudioAttributes, !audioDisabled)
        return true
    }

    private fun toggleSubtitles() {
        if (player == null) return
        if (subEnabled && subChoice > 0) {
            applySubChoice(0)
        } else {
            val external = previousSubFile?.let { subFiles.indexOf(it) } ?: -1
            val embedded = previousSubTrack?.let { previous ->
                textGroups.indexOfFirst { it.mediaTrackGroup == previous.mediaTrackGroup }
            } ?: -1
            val which = when {
                external >= 0 -> external + 1
                embedded >= 0 -> subFiles.size + 1 + embedded
                else -> return // Nothing has been turned off in this file yet.
            }
            applySubChoice(which)
        }
        showGestureHint(getString(if (subEnabled) R.string.player_subtitles_on else R.string.player_subtitles_off), autoHide = true)
    }

    private fun rememberSubChoice(which: Int) {
        if (which <= 0) return
        previousSubFile = subFiles.getOrNull(which - 1)
        previousSubTrack = if (previousSubFile == null) textGroups.getOrNull(which - subFiles.size - 1) else null
    }

    private fun applySubChoice(which: Int) {
        // Keep the actual source, since asynchronous discovery can change dialog indices.
        rememberSubChoice(if (which == 0) subChoice else which)
        subtitleLoadGeneration++
        subUserChosen = true
        saveSubMemo(which)
        subChoice = which
        cues = emptyList()
        b.tvSubtitle.visibility = View.GONE
        b.pgsView.setCues(emptyList())
        val p = player ?: return
        when {
            which == 0 -> {
                subEnabled = false
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            which <= subFiles.size -> {
                subEnabled = true
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                loadSubtitleFile(subFiles[which - 1])
            }
            else -> {
                subEnabled = true
                selectTextTrack(which - subFiles.size - 1)
            }
        }
    }

    private fun selectTextTrack(i: Int) {
        val p = player ?: return
        val g = textGroups.getOrNull(i) ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0))
            .build()
    }

    private fun showAudioTrackDialog() {
        val p = player?.takeIf { prepared } ?: return
        if (audioGroups.isEmpty()) {
            showGestureHint(getString(R.string.player_no_tracks), autoHide = true)
            return
        }
        val names = listOf(getString(R.string.player_subtitle_close)) +
            audioGroups.mapIndexed { i, g -> trackName(g, i, getString(R.string.player_audio_track)) }
        val cur = if (C.TRACK_TYPE_AUDIO in p.trackSelectionParameters.disabledTrackTypes) 0
            else audioGroups.indexOf(activeAudioTrack()).let { if (it < 0) -1 else it + 1 }
        AlertDialog.Builder(this)
            .setTitle(R.string.player_audio_track)
            .setSingleChoiceItems(names.toTypedArray(), cur) { d, which ->
                if (applyAudioChoice(which)) d.dismiss()
            }
            .show()
    }

    // ---- Controls / video ----

    /**
     * Lock/unlock the screen orientation. `SCREEN_ORIENTATION_LOCKED` locks to the **current**
     * orientation, so if watching lying down, rotate to the desired direction first then press.
     * Only takes effect for this playback, doesn't go into Prefs — landscape/portrait preference
     * depends on the video and posture.
     */
    private fun toggleOrientationLock() {
        orientationLocked = !orientationLocked
        applyOrientation()
        showGestureHint(
            getString(
                if (orientationLocked) R.string.player_orientation_locked else R.string.player_orientation_auto,
            ),
            autoHide = true,
        )
    }

    /**
     * ★ Video follows the sensor even when the system's auto-rotate is off.
     * `SCREEN_ORIENTATION_SENSOR` is the one value that overrides the user's rotation lock, and a
     * locked phone is exactly the case this matters for: people keep auto-rotate off all day and
     * still want a 16:9 video to turn landscape when they tilt the phone. Nothing about the system
     * setting is written — this is only what *this* Activity asks for — so whatever is underneath
     * goes back to obeying the lock (and to the orientation it was in) the moment the player
     * closes. Audio playback keeps UNSPECIFIED: there is nothing to turn for.
     */
    private fun applyOrientation() {
        requestedOrientation = when {
            orientationLocked -> ActivityInfo.SCREEN_ORIENTATION_LOCKED
            isVideo -> ActivityInfo.SCREEN_ORIENTATION_SENSOR
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        b.btnOrientation.setImageResource(
            if (orientationLocked) R.drawable.ic_rotate_lock else R.drawable.ic_rotate_unlock,
        )
        b.btnOrientation.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (orientationLocked) R.color.accent else R.color.white),
        )
    }

    // ---- Screen dimming while paused ----

    private fun setWindowBrightness(v: Float) {
        window.attributes = window.attributes.apply { screenBrightness = v }
    }

    /** How long to stay bright after pausing: the system's own screen-off timeout, clamped so that
     *  "never sleep" (Int.MAX_VALUE) still dims eventually — and always well before
     *  [SCREEN_OFF_DELAY], so the two steps never collapse into one. */
    private fun dimDelay(): Long = runCatching {
        Settings.System.getInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT).toLong()
    }.getOrDefault(30_000L).coerceIn(15_000L, 5 * 60_000L)

    /** Arm both timers, but only while paused — playing keeps the screen bright and awake. */
    private fun scheduleDim() {
        handler.removeCallbacks(dimRunnable)
        handler.removeCallbacks(screenOffRunnable)
        if (!subtitleDialogShowing && hasWindowFocus() && player?.isPlaying != true) {
            handler.postDelayed(dimRunnable, dimDelay())
            handler.postDelayed(screenOffRunnable, SCREEN_OFF_DELAY)
        }
    }

    /** Restore brightness and the keep-awake flag, then start the wait over. */
    private fun wakeScreen() {
        if (dimmed) {
            dimmed = false
            setWindowBrightness(userBrightness)
        }
        if (subtitleDialogShowing && player?.isPlaying != true) {
            // Only idle playback follows system dimming and screen-off while this dialog is open.
            keepOn = false
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            handler.removeCallbacks(dimRunnable)
            handler.removeCallbacks(screenOffRunnable)
            return
        }
        if (!keepOn) {
            keepOn = true
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        scheduleDim()
    }

    /** Any interaction wakes a dimmed screen, and the waking touch itself is swallowed — the whole
     *  gesture, not just the DOWN, since a half-delivered gesture confuses the detector — so that a
     *  tap meant only to see the picture doesn't also toggle playback. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            touchingControls = true
            handler.removeCallbacks(hideControls)
            swallowTouch = dimmed
            wakeScreen()
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            touchingControls = false
            scheduleControlsHide()
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                swallowTouch = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            wakeScreen()
            scheduleControlsHide()
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toggleControls() {
        setControlsVisible(b.toolbar.visibility != View.VISIBLE)
    }

    private fun setControlsVisible(show: Boolean) {
        val v = if (show) View.VISIBLE else View.GONE
        b.toolbar.visibility = v
        b.btnLoop.visibility = if (show && isVideo) View.VISIBLE else View.GONE
        b.controls.visibility = v
        syncSubtitleInset() // a hidden bar gets no layout pass, so the restore has to happen here
        scheduleControlsHide()
    }

    private fun scheduleControlsHide() {
        handler.removeCallbacks(hideControls)
        if (isVideo && player?.isPlaying == true && hasWindowFocus() &&
            b.controls.visibility == View.VISIBLE && !touchingControls && !scrubbing
        ) {
            handler.postDelayed(hideControls, CONTROLS_HIDE_DELAY)
        }
    }

    private fun syncSubtitleInset() {
        val lp = b.tvSubtitle.layoutParams as? android.widget.FrameLayout.LayoutParams ?: return
        val d = resources.displayMetrics.density
        val gap = (8 * d).toInt()
        val controlsInset = if (b.controls.visibility == View.VISIBLE) b.controls.height else 0
        val surfaceHeight = b.surface.layoutParams.height
        val viewportHeight = b.root.height - b.root.paddingTop - b.root.paddingBottom
        // The centered surface can leave a black bar below the picture in best-fit mode.
        val letterbox = if (surfaceHeight in 1 until viewportHeight) (viewportHeight - surfaceHeight + 1) / 2 else 0
        val maxBelowPicture = (b.tvSubtitle.lineHeight * 1.2f).toInt()
        val want = maxOf(controlsInset + gap, letterbox - maxBelowPicture)
        if (lp.bottomMargin != want) { lp.bottomMargin = want; b.tvSubtitle.layoutParams = lp }
    }

    /**
     * Recompute the picture size whenever the available area changes (rotation, split-screen drag, multi-window).
     *
     * ★ Can't rely on `surfaceChanged`: [resizeSurface] writes the SurfaceView's layoutParams as
     * **fixed pixel** width/height; after rotation this value doesn't change → the SurfaceView's
     * own size doesn't change → no callback arrives, and the picture stays laid out at the old
     * direction's aspect ratio. (Previously a screen tap would "fix" it because showing/hiding
     * the controls triggered a full-tree relayout that incidentally made the surface redo its
     * callback — pure coincidence.) configChanges includes orientation|screenSize so the Activity
     * doesn't get recreated, and there's no onCreate fallback.
     */
    private fun watchRootSize() {
        b.root.addOnLayoutChangeListener { _, l, t, r, bo, _, _, _, _ ->
            val w = r - l
            val h = bo - t
            if (w == rootW && h == rootH) return@addOnLayoutChangeListener
            rootW = w; rootH = h
            // Changing layoutParams inside the layout callback gets pushed to the next frame; just post once ourselves
            b.root.post { resizeSurface() }
        }
    }

    private fun resizeSurface() {
        if (videoW == 0 || videoH == 0) return
        val vw = (b.root.width - b.root.paddingLeft - b.root.paddingRight).toFloat()
        val vh = (b.root.height - b.root.paddingTop - b.root.paddingBottom).toFloat()
        if (vw <= 0 || vh <= 0) return
        val (w, h) = when (scaleMode) {
            SCALE_CROP -> { // preserve aspect ratio to fill the screen, crop the excess (centered, FrameLayout clipping)
                val s = maxOf(vw / videoW, vh / videoH)
                (videoW * s).toInt() to (videoH * s).toInt()
            }
            SCALE_FILL -> vw.toInt() to vh.toInt() // stretch to fill, doesn't preserve aspect
            else -> { // best fit: show fully
                val s = minOf(vw / videoW, vh / videoH)
                (videoW * s).toInt() to (videoH * s).toInt()
            }
        }
        b.surface.layoutParams = b.surface.layoutParams.apply { width = w; height = h }
        b.surface.requestLayout()
        syncSubtitleInset()
        // Bitmap subtitles are mapped to the video display rectangle (centered)
        b.pgsView.setVideoRect((vw - w) / 2f, (vh - h) / 2f, w.toFloat(), h.toFloat())
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        immersive()
        // The remote resume position is still in flight: remember the holder, wait for it (or
        // timeout) before starting; see [resumeReady]
        if (!resumeReady) { pendingHolder = holder; return }
        startPlayback(holder)
    }

    private fun startPlayback(holder: SurfaceHolder) {
        if (isFinishing || isDestroyed) return
        preparePlayer(holder, resumePositionMs = resumeFrom)
        player?.setVideoSurfaceHolder(holder)
    }

    // ---- Series queue ----

    /**
     * Compute this episode's series queue (background thread: both paths need network I/O).
     *
     * Two paths, **ask the source first, then guess from filenames**:
     * - The source knows its own series structure ([EpisodeSeries], currently Jellyfin/Emby):
     *   one request returns the whole show, ordered across seasons. ★ An episode in "Continue
     *   Watching" **only has this path** — its sibling on the tree is another show.
     * - Other sources: list video files in the same directory and group them by season/episode
     *   numbers in the filename (see [Episodes]).
     *
     * If it can't be computed, keep an empty queue and don't show the two buttons — better
     * no button than a button that does something random when tapped.
     */
    private fun loadQueue() {
        Thread {
            val q = runCatching { computeQueue() }.getOrElse { e ->
                android.util.Log.w("twig", "player: queue failed: ${e.message}")
                emptyList()
            }
            val idx = q.indexOfFirst { it.scheme == file.scheme && it.path == file.path }
            runOnUiThread {
                // The user may have manually skipped an episode before we finished computing;
                // in that case don't overwrite with this stale result
                if (isFinishing || isDestroyed || queue.isNotEmpty()) return@runOnUiThread
                if (idx < 0) return@runOnUiThread // current episode not in the queue = bad computation, treat as none
                queue = q
                queueIndex = idx
                syncQueueButtons()
                adoptSeriesKey(q)
                loadSkipMarks()
            }
        }.apply { isDaemon = true; name = "twig-queue" }.start()
    }

    private fun computeQueue(): List<XFile> {
        val fs = runCatching { FsRegistry.of(file) }.getOrNull() ?: return emptyList()
        (fs as? com.twig.core.EpisodeSeries)?.episodesOf(file)?.let { return it }
        val parent = runCatching { fs.resolve(file.parentPath) }.getOrNull() ?: return emptyList()
        val sibs = runCatching { fs.list(parent) }.getOrNull()
            ?.filter { !it.isDir && OpenFiles.isVideo(it) } ?: return emptyList()
        return com.twig.app.Episodes.queueOf(file, sibs)
    }

    /** When there's no previous/next episode in the queue, hide the corresponding button to avoid dead taps. */
    private fun syncQueueButtons() {
        val has = queueIndex >= 0 && queue.size > 1
        b.btnPrev.visibility = if (has && queueIndex > 0) View.VISIBLE else View.INVISIBLE
        b.btnNext.visibility = if (has && queueIndex < queue.size - 1) View.VISIBLE else View.INVISIBLE
        b.btnSkipHead.visibility = if (has) View.VISIBLE else View.GONE
        b.btnSkipTail.visibility = if (has) View.VISIBLE else View.GONE
        b.controls.post { arrangePlaybackButtons() }
    }

    /** Preserve the five playback buttons as a group when portrait width needs two rows. */
    private fun arrangePlaybackButtons() {
        val density = resources.displayMetrics.density
        val playbackWidth = 64 + 44 + 44 +
            (if (b.btnSkipHead.visibility == View.VISIBLE) 88 else 0)
        val sideWidth = listOf(b.btnSubtitle, b.btnAudioTrack, b.btnScale, b.btnOrientation)
            .count { it.visibility == View.VISIBLE } * 44
        val separate = b.controls.width > 0 &&
            (playbackWidth + sideWidth) * density > b.controls.width - b.controls.paddingLeft - b.controls.paddingRight
        if (separate == playbackOnSeparateRow) return
        playbackOnSeparateRow = separate
        (b.playbackButtons.parent as android.view.ViewGroup).removeView(b.playbackButtons)
        if (separate) {
            b.controls.addView(b.playbackButtons, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL })
        } else {
            b.actionButtons.addView(b.playbackButtons, 3)
        }
    }

    private fun skipScope(): String? {
        if (queue.size < 2 || queueIndex < 0) return null
        return seriesKeyFor(file)?.let { MediaPrefStore.seriesKey(it) }
    }

    private fun loadSkipMarks() {
        skipMarks = skipScope()?.let { MediaPrefStore.skipFor(this, it) } ?: EpisodeSkip()
        syncVideoRepeat()
        headApplied = false
        skippedEnding = false
        tailArmed = true
        syncSkipMarks()
    }

    private fun syncSkipMarks() {
        b.seek.marks = skipMarks
        val selected = Color.rgb(255, 183, 77)
        b.btnSkipHead.imageTintList = ColorStateList.valueOf(if (skipMarks.headMs > 0) selected else Color.WHITE)
        b.btnSkipTail.imageTintList = ColorStateList.valueOf(if (skipMarks.tailMs > 0) selected else Color.WHITE)
    }

    private fun markEpisodeSkip(head: Boolean) {
        if ((if (head) skipMarks.headMs else skipMarks.tailMs) > 0) {
            clearEpisodeSkip(head)
            return
        }
        val p = player ?: return
        val key = skipScope() ?: return
        val duration = p.duration
        if (!prepared || !p.isCurrentMediaItemSeekable || duration <= 0 || duration == C.TIME_UNSET) return
        val position = p.currentPosition
        val marks = if (head) skipMarks.copy(headMs = position)
            else skipMarks.copy(tailMs = duration - position)
        if (position <= 0 || position >= duration ||
            (head && marks.headEnd(duration) == 0L) || (!head && marks.tailStart(duration) == null)
        ) {
            showGestureHint(getString(R.string.player_skip_invalid), autoHide = true, holdMs = 1500)
            return
        }
        skipMarks = marks
        syncVideoRepeat()
        // Setting a mark records the boundary without changing the current playback.
        if (head) headApplied = true else tailArmed = false
        MediaPrefStore.putSkip(this, key, marks)
        syncSkipMarks()
        showGestureHint(getString(R.string.player_skip_marked,
            getString(if (head) R.string.player_skip_head else R.string.player_skip_tail),
            fmt((if (head) marks.headMs else marks.tailMs).toInt())), autoHide = true, holdMs = 1500)
    }

    private fun clearEpisodeSkip(head: Boolean) {
        val key = skipScope() ?: return
        skipMarks = if (head) skipMarks.copy(headMs = 0) else skipMarks.copy(tailMs = 0)
        syncVideoRepeat()
        MediaPrefStore.putSkip(this, key, skipMarks)
        syncSkipMarks()
        showGestureHint(getString(R.string.player_skip_cleared,
            getString(if (head) R.string.player_skip_head else R.string.player_skip_tail)),
            autoHide = true, holdMs = 1000)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        manualLoopOverride?.let { outState.putBoolean("loop_video", it) }
        super.onSaveInstanceState(outState)
    }

    private fun updateVideoLoop(durationMs: Long = C.TIME_UNSET) {
        val enabled = manualLoopOverride ?: (durationMs in 1L..autoLoopVideoLimitMs)
        if (loopVideo == enabled) return
        loopVideo = enabled
        syncVideoRepeat()
        syncLoopButton()
    }

    private fun syncLoopButton() {
        b.btnLoop.visibility = if (isVideo && b.toolbar.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        b.btnLoop.setImageResource(if (loopVideo) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        b.btnLoop.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (loopVideo) R.color.accent else R.color.white),
        )
        b.btnLoop.isSelected = loopVideo
    }

    private fun syncVideoRepeat() {
        val repeat = isVideo && loopVideo && skipMarks.headMs == 0L && skipMarks.tailMs == 0L
        player?.repeatMode = if (repeat) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    private fun restartVideo(skipOpening: Boolean = false) {
        val p = player ?: return
        skippedEnding = false
        episodeCompleted = false
        headApplied = skipOpening
        tailArmed = true
        playbackWanted = true
        p.seekTo(if (skipOpening) skipMarks.headEnd(p.duration) else 0L)
        p.play()
    }

    /** Returns true only when switching episodes takes ownership of the ticker. */
    private fun completePlayback(): Boolean {
        saveProgress()
        if (isVideo && loopVideo) {
            restartVideo(skipOpening = true)
        } else if (com.twig.app.Prefs.autoNextEpisode(this) && queueIndex in 0 until queue.lastIndex) {
            playAt(queueIndex + 1)
            return true
        } else if (isVideo) {
            stopRetries()
            b.loading.visibility = View.GONE
            b.btnPlay.setImageResource(R.drawable.ic_play)
            setControlsVisible(true)
        } else {
            finish()
        }
        return false
    }

    /** Stop this ticker only when switching episodes. */
    private fun applyEpisodeSkip(): Boolean {
        val p = player ?: return false
        if (skipScope() == null || scrubbing || gesture == Gesture.SEEK || !p.isPlaying ||
            !p.isCurrentMediaItemSeekable || p.duration <= 0 || p.duration == C.TIME_UNSET) return false
        if (!headApplied) {
            headApplied = true
            val end = skipMarks.headEnd(p.duration)
            if (p.currentPosition < end) { p.seekTo(end); return false }
        }
        val tail = skipMarks.tailStart(p.duration)
        if (tail != null && p.currentPosition < tail) tailArmed = true
        if (tail != null && tailArmed && p.currentPosition >= tail) {
            // An explicit ending mark completes the episode without reading the credits.
            skippedEnding = true
            return completePlayback()
        }
        return false
    }

    /**
     * Play a different episode. **Do not recreate the Activity** — the surface is still there,
     * and recreation would cause a black flash, plus we'd have to re-run the immersive / gesture /
     * orientation lock setup.
     *
     * Ending the current episode must report [PlayState.STOP]: the server uses this to end the
     * "now playing" session; without it, the session hangs, and the next episode's START collides
     * with it.
     */
    private fun playAt(index: Int) {
        val next = queue.getOrNull(index) ?: return
        stopRetries()
        retryPolicy.reset()
        playbackWanted = true
        sourceFailed = false
        saveProgress(PlayState.STOP)
        remote?.shutdown()
        remote = null
        handler.removeCallbacks(ticker)
        player?.release()
        player = null
        updateVideoLoop()
        prepared = false
        startedReported = false
        lastRemotePosition = 0L
        val old = fsSrc
        fsSrc = null
        if (old != null) Thread { runCatching { old.close() } }.apply { isDaemon = true }.start()

        queueIndex = index
        episodeCompleted = false
        file = next
        resumeFrom = 0
        b.toolbar.title = file.name
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(file.name))
        syncQueueButtons()
        // The previous episode's subtitles must not survive into this one: stale `cues` keep
        // being rendered until the new file is parsed, and they also make `onTracksChanged`
        // believe an external subtitle is already in charge.
        cues = emptyList()
        subFiles = emptyList()
        subChoice = 0
        subEnabled = true
        hdrVideo = false
        applySubtitleColor()
        b.tvSubtitle.visibility = View.GONE
        b.pgsView.setCues(emptyList())
        loadMemo()
        loadSkipMarks()
        scanSubtitles()

        // ★ The surface is already created, no surfaceCreated callback coming — manually hand
        // the holder to the resume gate so it follows the same path as the first play (wait for
        // the remote position to arrive before preparing)
        pendingHolder = b.surface.holder
        resumeReady = false
        remote = RemoteProgress.of(this, file)
        if (remote != null) {
            fetchRemoteResume()
        } else {
            resumeFrom = PlaybackStore.positionFor(this, file)
            releaseResumeGate()
        }
    }

    /**
     * Ask the server for the resume position. If the server has no record (or marks the video
     * as fully watched), fall back to the local copy — switching devices, or having previously
     * watched this from local, the local record still matters.
     *
     * A timeout fallback is required: when the network stalls, "wait for the position" must not
     * become "never plays", which on screen just looks like a stuck loading spinner with no clue.
     */
    private fun fetchRemoteResume() {
        val r = remote ?: return
        resumeReady = false
        Thread {
            val pos = runCatching { r.position() }.getOrElse { e ->
                android.util.Log.w("twig", "playback: resume position fetch failed: ${e.message}")
                -1L
            }
            runOnUiThread {
                if (resumeReady) return@runOnUiThread // the timeout path already let it through, don't change the position
                resumeFrom = if (pos > 0) pos else PlaybackStore.positionFor(this, file)
                releaseResumeGate()
            }
        }.apply { isDaemon = true; name = "twig-resume" }.start()
        handler.postDelayed({
            if (!resumeReady) {
                android.util.Log.w("twig", "playback: resume position timed out, starting from 0")
                releaseResumeGate()
            }
        }, RESUME_TIMEOUT_MS)
    }

    private fun releaseResumeGate() {
        resumeReady = true
        val h = pendingHolder ?: return
        pendingHolder = null
        startPlayback(h)
    }
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) { resizeSurface() }
    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isVideo) immersive()
        if (hasFocus) {
            wakeScreen()
        } else {
            // Dialogs own their touch events; leave the video bright while they are in use.
            handler.removeCallbacks(dimRunnable)
            handler.removeCallbacks(screenOffRunnable)
        }
        scheduleControlsHide()
    }

    private fun immersive() {
        StatusBarFullscreen.configureImmersiveWindow(this, com.twig.app.Prefs.fillCutout(this))
    }

    override fun onResume() {
        super.onResume()
        applySubtitleAppearance()
        wakeScreen()
    }

    override fun onPause() {
        super.onPause()
        saveProgress()
        val loading = sourceJob?.isActive == true || retryPending
        stopRetries()
        if (loading) sourceFailed = true
        // In the background the window isn't visible, so the timers mean nothing; onResume decides again
        handler.removeCallbacks(dimRunnable)
        handler.removeCallbacks(screenOffRunnable)
        handler.removeCallbacks(hideControls)
        touchingControls = false
    }

    /**
     * Persist playback progress once. SharedPreferences reads are in-memory and writes go through
     * apply() (asynchronous to disk), so calling on the main thread is fine; the "should we save
     * / delete" decisions are all in [PlaybackStore.save].
     */
    private fun saveProgress(state: PlayState = PlayState.PROGRESS) {
        if (!isVideo || !prepared) return
        val p = player ?: return
        val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
        lastSaveAt = SystemClock.elapsedRealtime()
        val r = remote
        saveGate.onPlayingChanged(p.isPlaying, lastSaveAt)
        if (!skippedEnding && !saveGate.canSave(lastSaveAt)) {
            // A quick seek/exit must not update progress, but an existing server session
            // still needs STOP using its last accepted position.
            if (r != null && startedReported && state == PlayState.STOP) {
                r.report(lastRemotePosition, dur, PlayState.STOP)
            }
            return
        }
        val position = if (skippedEnding) dur else p.currentPosition
        if (r != null) {
            // Progress is the server's job: reporting goes on a background thread (see RemoteProgress),
            // the local copy is no longer written
            if (!startedReported) { startedReported = true; r.report(position, dur, PlayState.START) }
            lastRemotePosition = position
            r.report(position, dur, state)
        } else if (!episodeCompleted) {
            if (skippedEnding || p.playbackState == Player.STATE_ENDED) {
                episodeCompleted = true
                PlaybackStore.completeEpisode(this, file,
                    if (queueIndex >= 0) queue.getOrNull(queueIndex + 1) else null)
            } else {
                PlaybackStore.save(this, file, position, dur)
            }
        }
    }

    override fun onDestroy() {
        stopRetries()
        networkCallback?.let { connectivity.unregisterNetworkCallback(it) }
        networkCallback = null
        super.onDestroy()
        // Report STOP on this exit: the server uses this to end the "now playing" session,
        // otherwise the session hangs
        saveProgress(PlayState.STOP)
        remote?.shutdown()
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(dimRunnable)
        handler.removeCallbacks(screenOffRunnable)
        handler.removeCallbacks(hideHint)
        handler.removeCallbacks(hideControls)
        player?.release() // asynchronous teardown, doesn't block the main thread
        player = null
        val src = fsSrc; fsSrc = null
        // SMB-dedicated connection cleanup goes on the smb-io thread, in the background to avoid waiting
        if (src != null) Thread { runCatching { src.close() } }.apply { isDaemon = true }.start()
    }

    /** [h:]mm:ss — the hour part appears only for material an hour or longer. */
    private fun fmt(ms: Int): String {
        val s = ms / 1000
        val h = s / 3600
        return if (h > 0) "%d:%02d:%02d".format(h, s / 60 % 60, s % 60)
        else "%02d:%02d".format(s / 60, s % 60)
    }

    companion object {
        internal fun isRetryableConnectionError(error: Throwable): Boolean {
            val chain = generateSequence(error) { it.cause }.take(20).toList()
            if (chain.any { it is java.io.FileNotFoundException || it is SecurityException ||
                    it is androidx.media3.common.ParserException || it is IllegalArgumentException ||
                    it is IllegalStateException }) return false
            val root = chain.last()
            if (root is RuntimeException && root !is com.twig.core.FsException) return false
            if (chain.any { it is com.twig.core.FsException }) {
                val message = chain.joinToString(" ") { it.message.orEmpty() }.lowercase(java.util.Locale.ROOT)
                if (listOf("denied", "not found", "not_found", "no such file", "authentication", "unauthorized", "forbidden",
                        "http 401", "http 403", "http 404", "http 410", "http 416")
                        .any { it in message }) return false
                return true
            }
            return chain.any { it is java.io.IOException }
        }

        internal fun isRetryableNetworkError(error: PlaybackException): Boolean = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> true
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> isRetryableConnectionError(error)
            else -> false
        }

        const val SCALE_BEST_FIT = 0 // original aspect ratio, shown in full
        const val SCALE_CROP = 1     // preserve aspect, crop to fill
        const val SCALE_FILL = 2     // stretch to fill
        /** Upper bound for waiting on the remote resume position: beyond this, start from the beginning — don't let one network hiccup become "stuck on the loading spinner forever". */
        private const val RESUME_TIMEOUT_MS = 2500L
        private const val CONTROLS_HIDE_DELAY = 10_000L
        /** Brightness a paused screen falls back to: dark enough to save power and to stop being a
         *  lamp in a dark room, bright enough that the paused frame is still recognisable. */
        private const val DIM_BRIGHTNESS = 0.05f
        /** After this long paused, stop holding the screen awake at all and let the system turn it
         *  off — dimmed-but-on is for "I'll be right back", not for a video paused and forgotten. */
        private const val SCREEN_OFF_DELAY = 10 * 60_000L
        private const val EXTRA_SCHEME = "scheme"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_FALLBACK_MIME = "fallbackMime"
        private const val EXTRA_AS_VIDEO = "asVideo"
        private const val EXTRA_FROM_START = "fromStart"
        private const val EXTRA_HISTORY_CONNECTION = "historyConnection"
        private const val EXTRA_INDEX_SOURCE = "indexSource"

        /** [asVideo]: the user chose "View as video" — treat the file as video whatever its
         * extension says. An extension no extractor claims leaves the container to sniffing,
         * which is what such a file needs anyway; and there is no episode queue: its siblings are judged
         * by extension, so the file is not among them. */
        fun start(context: Context, file: XFile, asVideo: Boolean = false, fromStart: Boolean = false) {
            context.startActivity(playerIntent(context, file, asVideo, fromStart))
        }

        fun startAsMedia(context: Context, file: XFile, video: Boolean) {
            context.startActivity(playerIntent(context, file, asVideo = video, fromStart = false).apply {
                putExtra(EXTRA_FALLBACK_MIME, if (video) "video/*" else "audio/*")
            })
        }

        /** Start immediately; the activity resolves the connection and real metadata behind its spinner. */
        fun startRecent(context: Context, mark: PlaybackMark, fromStart: Boolean = false) {
            val pending = XFile("file", mark.path, isDir = false, displayName = mark.name)
            context.startActivity(playerIntent(context, pending, asVideo = true, fromStart = fromStart).apply {
                putExtra(EXTRA_HISTORY_CONNECTION, mark.connLabel)
            })
        }

        internal fun startIndexed(context: Context, file: XFile, source: com.twig.app.index.FileIndexSource?) {
            context.startActivity(playerIntent(context, file, asVideo = true, fromStart = false).apply {
                // An empty source identifies a local system media-library result.
                putExtra(EXTRA_INDEX_SOURCE, source?.id.orEmpty())
            })
        }

        private fun playerIntent(context: Context, file: XFile, asVideo: Boolean, fromStart: Boolean): Intent =
            Intent(context, MediaPlayerActivity::class.java).apply {
                putExtra(EXTRA_SCHEME, file.scheme)
                putExtra(EXTRA_PATH, file.path)
                putExtra(EXTRA_NAME, file.name)
                putExtra(EXTRA_SIZE, file.size)
                putExtra(EXTRA_AS_VIDEO, asVideo)
                putExtra(EXTRA_FROM_START, fromStart)
            }
    }
}
