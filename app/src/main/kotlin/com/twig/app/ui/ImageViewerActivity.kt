package com.twig.app.ui

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import android.graphics.drawable.Animatable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.twig.app.TwigActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.databinding.ActivityImageViewerBinding
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt
import com.twig.app.ui.player.MusicDialogs

/**
 * Image viewer = slideshow on the same screen (modelled on SambaGallery):
 * a single zoomable view + swipe-to-page; keep the current image while switching / auto-playing, show a spinner in
 * the top-right until the new image is ready. Full-screen immersive; single tap toggles floating bars; double tap
 * cycles zoom modes; shuffle playback.
 *
 * Two entry points:
 * - [start]: a fixed list (tapping a single image from the file list, sibling images already in memory), index
 *   starts from 0 and doesn't change.
 * - [startSlideshow]: takes only the directory, and this Activity uses [scanImages] to recursively scan in the
 *   background — displays the first image found, keeps playing while continuing to scan and append; no need to
 *   wait for the entire tree to finish scanning (the benefit is especially noticeable for network sources);
 *   the toolbar subtitle shows scan progress. Neither entry point stuffs a large list into Intent extras
 *   ([pendingImages] is passed within the process), to avoid thousands of images' path / filename arrays
 *   blowing past the binder 1MB single-transaction limit (TransactionTooLargeException).
 */
class ImageViewerActivity : TwigActivity() {
    override val insetMode = InsetMode.MEDIA

    private lateinit var b: ActivityImageViewerBinding

    private var images = mutableListOf<XFile>()  // original discovery order; only appended, never reordered — source of truth for real index
    private var order = mutableListOf<Int>()     // playback order (when shuffled, a permutation of images' indices)
    private var pos = 0                          // position within order; current = order[pos] is the real index
    private var shuffle = false
    private var playing = false
    private val failedSinceLastImage = mutableSetOf<Int>()
    private var loadToken = 0                    // prevent stale loads from overwriting
    private var autoFit = true                   // rotate the image to fit the screen orientation
    private val failedImage by lazy {
        Bitmap.createBitmap(96, 96, Bitmap.Config.RGB_565).apply {
            eraseColor(Color.rgb(40, 40, 40))
        }
    }
    private var currentFailed = false
    private var currentLoading = false           // the current image is loading (downloading)
    private data class PendingPage(val previousIndex: Int, val direction: Int, val previousFailed: Boolean)
    private var pendingPage: PendingPage? = null
    private var showingFirstFrame = false
    private val pageLoads = mutableMapOf<String, Deferred<PageResult?>>()
    private val prefetching = mutableSetOf<String>()
    private val unreadableImages = mutableSetOf<String>()
    private var scanDone = true                  // whether the slideshow's recursive scan has finished (always true in fixed-list mode)
    private var wantAutoPlay = false              // slideshow mode: start playing automatically once an image is ready
    private var canSelect = true                 // Only same-directory browsing can sync selection back to the tree

    /** Pane selection, updated by the viewer (deduped by scheme/path, preserves selection order); after exit they sync as multi-select on the tree, see [pendingResult]. */
    private val picked = LinkedHashMap<Pair<String, String>, XFile>()
    private var changed = false                  // an image was deleted, the file panel needs a refresh

    private sealed interface PageResult {
        data class Still(val image: Decoded) : PageResult
        data class Animated(val image: AnimatedImage) : PageResult
        data object Failed : PageResult
    }

    private data class CachedImage(val image: Decoded, val previewOnly: Boolean = false)

    /** Capacity by byte count: with the downsampling cap relaxed, a single bitmap can reach tens of MB; "6 of those" would OOM. */
    private val cache = object : LruCache<String, CachedImage>(
        ((Runtime.getRuntime().maxMemory() / 4) / 1024).toInt().coerceAtLeast(16 * 1024),
    ) {
        override fun sizeOf(key: String, value: CachedImage) = (value.image.bmp.byteCount / 1024).coerceAtLeast(1)
    }

    private var shown: Decoded? = null // currently displayed decoded result
    private var animation: AnimatedImage? = null
    private var shownRot = 0           // total rotation angle of the displayed bitmap relative to the original file (EXIF + autoFit)
    private var hiResToken = 0
    private val handler = Handler(Looper.getMainLooper())
    private val advance = Runnable {
        when {
            failedSinceLastImage.isNotEmpty() -> skipFailedImage()
            scanDone && pos == order.lastIndex && !Prefs.slideshowLoop(this) -> stop()
            else -> go(1, automatic = true)
        }
    }

    private val current get() = order[pos]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityImageViewerBinding.inflate(layoutInflater)
        setContentView(b.root)

        val controlsPadding = b.controls.paddingBottom
        val controlSlots = listOf(b.selectSlot, b.btnShuffle, b.btnPrev, b.btnPlay, b.btnNext, b.btnFit, b.btnDelete)
        var controlsInsets = Insets.NONE
        fun fitControls() {
            val density = resources.displayMetrics.density
            val side = maxOf(controlsInsets.left, controlsInsets.right) + (8 * density).roundToInt()
            b.controls.setPadding(side, b.controls.paddingTop, side, controlsPadding + controlsInsets.bottom)
            if (b.root.width == 0) return
            // Equal side slots and flexible gaps keep the five middle buttons centered.
            // Shrink all seven slots together when the window cannot fit 48dp buttons.
            val buttonWidth = minOf((48 * density).roundToInt(), ((b.root.width - side * 2) / 7).coerceAtLeast(0))
            controlSlots.forEach { button ->
                if (button.layoutParams.width != buttonWidth) {
                    button.layoutParams = button.layoutParams.apply { width = buttonWidth }
                }
            }
        }
        b.root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitControls() }
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val fillCutout = Prefs.fillCutout(this)
            controlsInsets = StatusBarFullscreen.immersiveInsets(insets, fillCutout)
            fitControls()
            insets
        }

        b.toolbar.setNavigationOnClickListener { finish() }
        b.toolbar.menu.add(R.string.action_more).apply {
            setIcon(R.drawable.ic_more_vert)
            icon?.setTint(android.graphics.Color.WHITE) // default tint doesn't show against the translucent-black background
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { showActions(); true }
        }
        b.image.keepZoomMode = true
        b.image.onTap = { toggleControls() }
        b.image.onLongPress = { showActions() }
        b.image.onPage = { dir, axis ->
            if (pendingPage != null || showingFirstFrame || !currentLoading) {
                scheduleHide()
                go(dir, axis)
            }
        }
        b.image.pagePreview = preview@{ dir ->
            if ((currentLoading && !showingFirstFrame) || order.size < 2) return@preview null
            val neighbor = manualNeighborPos(dir) ?: return@preview null
            val file = images[order[neighbor]]
            cache.get(file.path)?.let { return@preview pagePreview(it.image) }
            if (!playing && file.path in unreadableImages) failedPagePreview() else null
        }
        b.image.isPageBoundary = { dir ->
            pendingPage == null && b.image.drawable != null && manualNeighborPos(dir) == null
        }
        b.image.onNeedHiRes = { rect, scale -> loadHiRes(rect, scale) }
        b.btnPrev.setOnClickListener { scheduleHide(); go(-1) }
        b.btnNext.setOnClickListener { scheduleHide(); go(1) }
        b.btnPlay.setOnClickListener { scheduleHide(); if (playing) stop() else start() }
        b.btnShuffle.setOnClickListener { scheduleHide(); toggleShuffle() }
        autoFit = Prefs.imageAutoFit(this)
        b.btnFit.alpha = if (autoFit) 1f else 0.5f
        b.btnFit.setOnClickListener { scheduleHide(); toggleAutoFit() }
        b.btnSelect.setOnClickListener {
            scheduleHide()
            if (order.isNotEmpty()) togglePick(images[current])
        }
        b.btnDelete.setOnLongClickListener {
            if (order.isNotEmpty()) confirmDelete(images[current], skipTrashConfirmation = true)
            true
        }
        b.btnDelete.setOnClickListener {
            if (order.isNotEmpty()) confirmDelete(images[current])
        }
        scheduleHide() // floating bar is visible by default, auto-hides after 3 seconds of inactivity

        val mode = intent.getIntExtra(EXTRA_MODE, MODE_FIXED)
        canSelect = mode == MODE_FIXED && intent.getBooleanExtra(EXTRA_ALLOW_SELECT, true)
        b.selectSlot.visibility = if (canSelect) View.VISIBLE else View.INVISIBLE
        b.btnDelete.visibility = if (mode == MODE_SCAN) View.INVISIBLE else View.VISIBLE
        when (mode) {
            MODE_SCAN -> {
                val scheme = intent.getStringExtra(EXTRA_SCHEME) ?: return finish()
                val rootPath = intent.getStringExtra(EXTRA_ROOT_PATH) ?: return finish()
                wantAutoPlay = true
                shuffle = Prefs.slideshowShuffle(this)
                b.btnShuffle.alpha = if (shuffle) 1f else 0.5f
                startScan(XFile(scheme, rootPath, isDir = true))
            }
            else -> {
                val pending = pendingImages
                pendingImages = null
                if (pending == null || pending.images.isEmpty()) return finish()
                images = pending.images.toMutableList()
                if (canSelect) pending.selection.forEach { picked[it.scheme to it.path] = it }
                order = images.indices.toMutableList()
                pos = intent.getIntExtra(EXTRA_INDEX, 0).coerceIn(0, images.lastIndex)
                b.btnShuffle.alpha = 0.5f
                onImagesReady()
            }
        }
    }

    private fun toggleAutoFit() {
        autoFit = !autoFit
        Prefs.setImageAutoFit(this, autoFit)
        b.btnFit.alpha = if (autoFit) 1f else 0.5f
        redrawCurrent() // immediately redraw the current image
    }

    // ---- fullscreen immersive ----

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Device rotation doesn't recreate, but we do need to re-rotate-fit the current image to the new screen orientation
        if (order.isEmpty()) return
        b.image.post { redrawCurrent() }
    }

    private fun immersive() {
        StatusBarFullscreen.configureImmersiveWindow(this, Prefs.fillCutout(this))
    }

    // ---- slideshow recursive scan (scan while playing) ----

    private fun startScan(root: XFile) {
        scanDone = false // ★ Must be set to false first; otherwise the first scanTick frame sees scanDone==true and doesn't renew itself, so the total only refreshes once
        b.loading.visibility = View.VISIBLE
        handler.postDelayed(scanTick, SCAN_TICK_MS) // the title's total refreshes on a fixed cadence, decoupled from the scan speed, to avoid triggering a refresh per image
        lifecycleScope.launch {
            var started = false
            runCatching {
                scanImages(root, Prefs.slideshowMaxImages(this@ImageViewerActivity)).collect { f ->
                    val idx = images.size
                    images.add(f)
                    if (shuffle && started) {
                        order.add((pos + 1 + (0..(order.size - pos - 1)).random()), idx)
                    } else {
                        order.add(idx)
                    }
                    if (!started) {
                        started = true
                        pos = 0
                        onImagesReady()
                    }
                }
            }
            scanDone = true
            handler.removeCallbacks(scanTick)
            if (order.isNotEmpty()) updateTitle()
            if (playing && currentFailed) {
                handler.removeCallbacks(advance)
                handler.post(advance)
            }
            if (!started) {
                if (images.isEmpty()) {
                    Toast.makeText(this@ImageViewerActivity, R.string.no_images, Toast.LENGTH_SHORT).show()
                    finish()
                } else {
                    started = true
                    pos = 0
                    onImagesReady()
                }
            }
        }
    }

    /** Title's "current/total" refreshes the total on a fixed cadence (no need to wait for an image switch to see the latest scanned count).
     *  Only updates the text, doesn't touch floating-bar visibility — during scanning the floating bar still auto-hides after 3 seconds
     *  of inactivity, and the next reveal shows the latest total. */
    private val scanTick: Runnable = object : Runnable {
        override fun run() {
            if (order.isNotEmpty()) updateTitle()
            if (!scanDone) handler.postDelayed(this, SCAN_TICK_MS)
        }
    }

    /** Image list (at least the first image) is ready: begin displaying + slideshow mode auto-plays. */
    private fun onImagesReady() {
        loadCurrent()
        if (wantAutoPlay) start()
    }

    // ---- paging / loading ----

    private fun neighborPos(delta: Int) = (pos + delta + order.size) % order.size

    private fun manualNeighborPos(delta: Int) = (pos + delta).takeIf { it in order.indices }

    private fun go(delta: Int, slideAxis: Boolean? = null, automatic: Boolean = false) {
        pendingPage?.let { pending ->
            if (delta == -pending.direction) {
                // Invalidate the pending result before resetting any running page animation.
                ++loadToken
                pendingPage = null
                currentLoading = false
                currentFailed = pending.previousFailed
                pos = order.indexOf(pending.previousIndex)
                b.image.resetPaging()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    (animation?.drawable as? Animatable)?.start()
                }
                updateTitle()
                updateSpinner()
                if (playing) scheduleNext()
            }
            return
        }
        if (automatic && order.size < 2) {
            if (playing) scheduleNext()
            return
        }
        val target = if (automatic) neighborPos(delta) else manualNeighborPos(delta)
        if (target == null) {
            if (slideAxis != null) b.image.bounceAtPageBoundary(delta, slideAxis)
            return
        }
        val previous = if (!playing && (!currentLoading || showingFirstFrame) && b.image.drawable != null) {
            PendingPage(current, delta, currentFailed)
        } else null
        pos = target
        handler.removeCallbacks(advance)
        loadCurrent(delta, slideAxis, previous)
    }

    private fun loadCurrent(direction: Int = 0, slideAxis: Boolean? = null, previous: PendingPage? = null) {
        val token = ++loadToken
        pendingPage = null
        showingFirstFrame = false
        currentFailed = false
        b.image.resetPaging()
        (animation?.drawable as? Animatable)?.stop()
        val idx = current
        val file = images[idx]
        val path = file.path
        updateTitle()

        fun display(result: PageResult) {
            val failed = result == PageResult.Failed
            val preview = if (slideAxis != null && (!failed || !playing) && b.image.drawable != null && b.image.isShown &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                when (result) {
                    PageResult.Failed -> failedPagePreview()
                    is PageResult.Still -> pagePreview(result.image)
                    is PageResult.Animated -> {
                        val drawable = result.image.drawable
                        val w = drawable.intrinsicWidth
                        val h = drawable.intrinsicHeight
                        val rotation = if (autoFit) screenFitRotation(w, h) else 0
                        ZoomableImageView.PagePreview(drawable, w, h, result.image.actual, rotation)
                    }
                }
            } else null
            val showResult = {
                if (token == loadToken) {
                    val preserveViewport = showingFirstFrame
                    pendingPage = null
                    showingFirstFrame = false
                    currentLoading = false
                    currentFailed = failed
                    updateSpinner()
                    if (failed && playing) {
                        failedSinceLastImage.add(idx)
                        skipFailedImage()
                    } else {
                        failedSinceLastImage.clear()
                        when (result) {
                            PageResult.Failed -> showFailedPage(showPlaceholder = true)
                            is PageResult.Animated -> showAnimation(result.image, preserveViewport)
                            is PageResult.Still -> if (shown !== result.image) show(result.image)
                        }
                        onCurrentReady()
                    }
                }
            }
            if (slideAxis != null && preview != null) {
                b.image.slideToLoadedPage(direction, slideAxis, preview, showResult)
            } else {
                showResult()
            }
        }

        val cached = cache.get(path)
        if (cached != null && !cached.previewOnly) {
            display(PageResult.Still(cached.image))
            return
        }
        val explicit = intent.getBooleanExtra(EXTRA_AS_IMAGE, false)
        if (!explicit && !playing && path in unreadableImages) {
            display(PageResult.Failed)
            return
        }
        // After a committed drag, keep the incoming first frame visible while animation initializes.
        if (cached != null && slideAxis == null && !playing) {
            showingFirstFrame = true
            show(cached.image)
        } else {
            pendingPage = previous
        }
        currentLoading = true; updateSpinner()
        val load = loadPage(file, explicit, cached?.image)
        lifecycleScope.launch {
            val result = load.await()
            ensureActive()
            if (token != loadToken) return@launch // already switched to a different image
            // Animation initialization can fail after a valid prefetched frame was displayed.
            val page = when {
                result != null && result != PageResult.Failed -> result
                !playing && cached != null -> PageResult.Still(cached.image)
                else -> PageResult.Failed
            }
            if (explicit && !playing && page == PageResult.Failed && !isFinishing &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                OpenFiles.openWith(this@ImageViewerActivity, file, forceChooser = true, mime = "image/*")
            ) {
                finish()
                return@launch
            }
            if (page != PageResult.Failed) unreadableImages.remove(path)
            else if (result != null && !explicit) unreadableImages.add(path)
            display(page)
        }
    }

    private fun loadPage(file: XFile, explicit: Boolean, firstFrame: Decoded? = null): Deferred<PageResult?> {
        val path = file.path
        val load = pageLoads.getOrPut(path) {
            lifecycleScope.async {
                try {
                    val result = runCatching {
                        withContext(Dispatchers.IO) { decodePage(file, explicit, firstFrame) }
                    }.getOrNull()
                    ensureActive()
                    // A canceled page turn can still warm the cache for the next swipe.
                    if (result is PageResult.Still && images.any { it === file }) {
                        cache.put(path, CachedImage(result.image))
                    }
                    result
                } finally {
                    pageLoads.remove(path)
                    updateSpinner()
                }
            }
        }
        updateSpinner()
        return load
    }

    private fun needsAnimationCheck(file: XFile, explicit: Boolean): Boolean =
        Build.VERSION.SDK_INT >= 28 && (explicit || animationCandidate(file))

    private fun decodePage(file: XFile, explicit: Boolean, firstFrame: Decoded? = null): PageResult {
        if (needsAnimationCheck(file, explicit)) {
            val local = OpenFiles.materialize(this, file)
            val animated = runCatching { decodeAnimation(this, local) }.getOrNull()
            if (animated != null) return PageResult.Animated(animated)
            return (firstFrame ?: decodeImage(this, file, local))?.let { PageResult.Still(it) } ?: PageResult.Failed
        }
        return decodeImage(this, file)?.let { PageResult.Still(it) } ?: PageResult.Failed
    }

    private fun failedPagePreview() =
        b.image.bitmapPage(failedImage, 1f, 0, zoomMode = ZoomableImageView.MODE_FIT)

    private fun skipFailedImage() {
        if (!scanDone && pos == order.lastIndex) {
            scheduleNext()
            return
        }
        val next = neighborPos(1)
        if ((next == 0 && !Prefs.slideshowLoop(this)) || order[next] in failedSinceLastImage) {
            stop()
        } else {
            go(1, automatic = true)
        }
    }

    private fun showFailedPage(showPlaceholder: Boolean) {
        (animation?.drawable as? Animatable)?.stop()
        animation = null
        shown = null
        ++hiResToken
        if (showPlaceholder) b.image.setImage(failedImage, temporaryMode = ZoomableImageView.MODE_FIT)
        else b.image.clearImage()
    }

    private fun onCurrentReady() {
        if (playing) scheduleNext()
        prefetchNeighbors()
    }

    /** Display the image: rotate to fit the screen orientation (don't change the screen orientation, only rotate the image content); pass in the actual size multiplier. */
    private fun show(d: Decoded) {
        (animation?.drawable as? Animatable)?.stop()
        animation = null
        ++hiResToken
        val extra = if (autoFit) screenFitRotation(d.bmp) else 0
        shown = d
        shownRot = (d.exifRot + extra) % 360
        b.image.setImage(if (extra == 0) d.bmp else rotate(d.bmp, extra), d.actual, d.vector != null)
    }

    private fun pagePreview(image: Decoded): ZoomableImageView.PagePreview {
        val rotation = if (autoFit) screenFitRotation(image.bmp) else 0
        return b.image.bitmapPage(image.bmp, image.actual, rotation)
    }

    private fun redrawCurrent() {
        b.image.resetPaging()
        animation?.let { showAnimation(it); return }
        shown?.let { show(it) }
    }

    private fun showAnimation(image: AnimatedImage, preserveViewport: Boolean = false) {
        (animation?.drawable as? Animatable)?.stop()
        animation = image
        shown = null
        ++hiResToken
        val drawable = image.drawable
        val extra = if (autoFit) screenFitRotation(drawable.intrinsicWidth, drawable.intrinsicHeight) else 0
        // Detach before wrapping: ImageView clears the old drawable's callback on replacement.
        b.image.setImageDrawable(null)
        b.image.setAnimatedImage(
            if (extra == 0) drawable else RotatedImageDrawable(drawable), image.actual, preserveViewport,
        )
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) (drawable as? Animatable)?.start()
    }

    /** Rotate by 90° when the image's orientation doesn't match the screen's, to fill the current screen "horizontally/vertically". */
    private fun screenFitRotation(bmp: Bitmap): Int = screenFitRotation(bmp.width, bmp.height)

    private fun screenFitRotation(width: Int, height: Int): Int {
        val screenLandscape = resources.displayMetrics.widthPixels >= resources.displayMetrics.heightPixels
        val imgLandscape = width > height
        return if (imgLandscape == screenLandscape || width == height) 0 else 90
    }

    /** Use the existing byte-bounded cache and prioritize the next slideshow image. */
    private fun prefetchNeighbors() {
        if (currentLoading || order.size < 2) return
        val neighbors = listOf(1, -1).mapNotNull { delta ->
            val neighbor = if (playing) neighborPos(delta) else manualNeighborPos(delta)
            neighbor?.let { images[order[it]] }
        }.distinct()
        val token = loadToken
        val explicit = intent.getBooleanExtra(EXTRA_AS_IMAGE, false)
        lifecycleScope.launch {
            for (file in neighbors) {
                if (token != loadToken) break
                val path = file.path
                if (cache.get(path) != null || path in unreadableImages || path in pageLoads || !prefetching.add(path)) continue
                updateSpinner()
                try {
                    val checkAnimation = needsAnimationCheck(file, explicit)
                    val result = if (!checkAnimation) {
                        loadPage(file, explicit).await()
                    } else runCatching {
                        withContext(Dispatchers.IO) {
                            val firstFrame = decodeImage(this@ImageViewerActivity, file)
                            if (firstFrame != null) PageResult.Still(firstFrame) else decodePage(file, explicit)
                        }
                    }.getOrNull()
                    if (token == loadToken) {
                        when (result) {
                            is PageResult.Still -> if (checkAnimation) {
                                cache.put(path, CachedImage(result.image, previewOnly = true))
                            }
                            PageResult.Failed -> if (!explicit) unreadableImages.add(path)
                            is PageResult.Animated, null -> Unit
                        }
                    }
                } finally {
                    prefetching.remove(path)
                    updateSpinner()
                }
            }
        }
    }

    private fun updateSpinner() {
        b.loading.visibility =
            if (currentLoading || pageLoads.isNotEmpty() || prefetching.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun scheduleNext() {
        handler.removeCallbacks(advance)
        handler.postDelayed(advance, Prefs.slideshowIntervalMs(this))
    }

    // ---- play / shuffle ----

    private fun start() {
        playing = true
        b.btnPlay.setImageResource(R.drawable.ic_pause)
        if (Prefs.slideshowKeepAwake(this)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (currentFailed) {
            loadCurrent()
        } else if (!currentLoading) {
            scheduleNext()
        }
    }

    private fun stop() {
        playing = false
        if (failedSinceLastImage.isNotEmpty() && !currentLoading) showFailedPage(showPlaceholder = false)
        failedSinceLastImage.clear()
        b.btnPlay.setImageResource(R.drawable.ic_play)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(advance)
    }

    private fun toggleShuffle() {
        if (images.isEmpty()) return
        b.image.resetPaging()
        val cur = current
        shuffle = !shuffle
        order = images.indices.toMutableList()
        if (shuffle) { order.shuffle(); order.remove(cur); order.add(0, cur) }
        pos = order.indexOf(cur).coerceAtLeast(0)
        prefetchNeighbors()
        b.btnShuffle.alpha = if (shuffle) 1f else 0.5f
    }

    private fun toggleControls() {
        setControlsVisible(b.toolbar.visibility != View.VISIBLE)
    }

    private fun setControlsVisible(show: Boolean) {
        val v = if (show) View.VISIBLE else View.GONE
        b.toolbar.visibility = v
        b.controls.visibility = v
        if (show) scheduleHide() else handler.removeCallbacks(hideControls)
    }

    private val hideControls = Runnable { setControlsVisible(false) }

    /** Floating / bottom bars auto-hide after 3 seconds of inactivity; every interaction (page / play / shuffle / fit button, manual reveal) restarts the timer. */
    private fun scheduleHide() {
        handler.removeCallbacks(hideControls)
        handler.postDelayed(hideControls, HIDE_CONTROLS_MS)
    }

    /** Title shows the "real index" (this image's position in the original scan / browse order), not the shuffle-playback sequence number —
     *  during shuffle the sequence number jumps around, but it reflects this image's actual position in the directory. */
    private fun updateTitle() {
        val f = images.getOrNull(current) ?: return
        updateSelection()
        b.toolbar.title = "${current + 1}/${images.size}  ${f.name}"
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(f.name))
    }

    // ---- action menu (long-press image / title bar "more") ----

    /**
     * The action menu for the current image. While auto-playing, opening the menu first pauses playback — otherwise
     * with the dialog open the image keeps advancing and tapping "delete" would delete a different one from the one
     * the user is looking at.
     */
    private fun showActions() {
        val file = images.getOrNull(current) ?: return
        if (playing) stop()
        handler.removeCallbacks(hideControls) // don't let the floating bar auto-hide while the menu is open
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (canSelect) {
            val on = picked.containsKey(file.scheme to file.path)
            labels += getString(if (on) R.string.action_unselect else R.string.action_select)
            acts += { togglePick(file) }
        }
        labels += getString(R.string.action_delete)
        acts += { confirmDelete(file) }
        labels += getString(R.string.action_share)
        acts += { runCatching { OpenFiles.share(this, file) } }
        labels += getString(R.string.image_info)
        acts += { MusicDialogs.showInfo(this, file, R.string.image_info) }
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(labels.toTypedArray()) { _, which -> acts[which]() }
            .setOnDismissListener { scheduleHide() }
            .show()
    }

    /** Tick / untick the current image; result is published to [pendingResult] as it changes, picked up by the file panel when it returns to the foreground. */
    private fun togglePick(file: XFile) {
        if (!canSelect) return
        if (picked.remove(file.scheme to file.path) == null) picked[file.scheme to file.path] = file
        updateSelection()
        publishResult()
    }

    private fun confirmDelete(file: XFile, skipTrashConfirmation: Boolean = false) {
        if (playing) stop()
        handler.removeCallbacks(hideControls)
        DeleteUi.confirm(this, this, listOf(file), onDismiss = { scheduleHide() }, skipTrashConfirmation = skipTrashConfirmation) { success ->
            if (success) {
                val idx = images.indexOfFirst { it.path == file.path && it.scheme == file.scheme }
                if (idx >= 0) {
                    cache.remove(file.path)
                    unreadableImages.remove(file.path)
                    picked.remove(file.scheme to file.path)
                    images.removeAt(idx)
                    order = order.filter { it != idx }.map { if (it > idx) it - 1 else it }.toMutableList()
                    changed = true
                    publishResult()
                    if (order.isEmpty()) finish()
                    else { pos = pos.coerceAtMost(order.lastIndex); loadCurrent() }
                }
            }
        }
    }

    private fun updateSelection() {
        val file = images.getOrNull(current) ?: return
        b.btnSelect.isChecked = picked.containsKey(file.scheme to file.path)
        b.selectionCount.text = if (picked.isEmpty()) "" else picked.size.toString()
        b.selectionCount.contentDescription = if (picked.isEmpty()) null else getString(R.string.title_selected_count, picked.size)
    }

    private fun publishResult() {
        pendingResult = Result(
            if (canSelect) picked.values.toList() else null,
            changed,
            order.getOrNull(pos)?.let { images.getOrNull(it) },
        )
    }

    // ---- hi-res region after zooming in (BitmapRegionDecoder) ----

    /** The base bitmap has been upscaled with interpolation; re-decode a hi-res region from the original file for the visible area and overlay it. */
    private fun loadHiRes(rect: RectF, scale: Float) {
        val d = shown ?: return
        if (d.vector == null && d.actual <= 1f) return // original has no more pixels to dig out
        val rot = shownRot
        val vw = b.image.width.coerceAtLeast(1) // View dimensions read on the main thread before entering IO
        val vh = b.image.height.coerceAtLeast(1)
        val token = ++hiResToken
        lifecycleScope.launch {
            val bmp = runCatching { withContext(Dispatchers.IO) { decodeRegion(d, rot, rect, scale, vw, vh) } }.getOrNull()
            if (token != hiResToken || bmp == null) return@launch
            if (shown === d && shownRot == rot) b.image.setHiRes(bmp, rect)
        }
    }

    override fun finish() {
        if (images.isNotEmpty() || changed) publishResult()
        super.finish()
    }

    override fun onResume() {
        super.onResume()
        (animation?.drawable as? Animatable)?.start()
    }

    override fun onPause() {
        b.image.resetPaging()
        (animation?.drawable as? Animatable)?.stop()
        super.onPause()
        stop()
    }

    override fun onDestroy() {
        (animation?.drawable as? Animatable)?.stop()
        animation = null
        super.onDestroy()
        handler.removeCallbacks(advance)
        handler.removeCallbacks(scanTick)
        handler.removeCallbacks(hideControls)
    }

    companion object {
        private const val EXTRA_MODE = "mode"
        private const val EXTRA_SCHEME = "scheme"
        private const val EXTRA_ROOT_PATH = "root_path"
        private const val EXTRA_INDEX = "index"
        private const val EXTRA_AS_IMAGE = "asImage"
        private const val EXTRA_ALLOW_SELECT = "allow_select"
        private const val MODE_FIXED = 0
        private const val MODE_SCAN = 1
        private const val SCAN_TICK_MS = 400L
        private const val HIDE_CONTROLS_MS = 3000L

        /** Pixel cap for hi-res regions: a multiple of the visible area, plus an absolute cap (≈48MB @ ARGB_8888). */
        /** In-process one-shot transfer slot for fixed-list mode: avoids passing a large list via Intent extras, which
         * triggers TransactionTooLargeException (binder's single-transaction cap is 1MB; a few thousand images' path +
         * filename array in a single directory easily exceeds it). Cleared immediately after onCreate reads it. */
        private class PendingImages(val images: List<XFile>, val selection: List<XFile>)

        @Volatile private var pendingImages: PendingImages? = null

        /**
         * Result from operations in the viewer: pane checks ([selection], null when selection is disabled) whether any image was deleted ([changed]),
         * and the image to locate on return ([currentImage]).
         * Picked up once by [PaneFragment] via [takeResult] when it returns to the foreground — the viewer is started
         * with a plain startActivity (the image list goes through [pendingImages] in-process, not through Intent),
         * and the result is returned via the same in-process slot, avoiding an extra ActivityResult contract.
         */
        class Result(val selection: List<XFile>?, val changed: Boolean, val currentImage: XFile?)

        @Volatile private var pendingResult: Result? = null

        fun takeResult(): Result? = pendingResult.also { pendingResult = null }

        /**
         * Fixed image list (e.g. sibling images in the same directory, already in memory), starts at index, doesn't auto-play.
         * [selection] carries all pane checks so changes preserve files outside this image list.
         * [allowSelect] = false is for external content:// opens (no file tree to sync, so no "Select").
         */
        fun start(
            context: Context,
            images: List<XFile>,
            startIndex: Int,
            allowSelect: Boolean = true,
            selection: List<XFile> = emptyList(),
            asImage: Boolean = false,
        ) {
            if (images.isEmpty()) return
            pendingImages = PendingImages(images, selection)
            pendingResult = null // any stale result nobody picked up last round is discarded here
            context.startActivity(
                Intent(context, ImageViewerActivity::class.java).apply {
                    putExtra(EXTRA_MODE, MODE_FIXED)
                    putExtra(EXTRA_INDEX, startIndex)
                    putExtra(EXTRA_ALLOW_SELECT, allowSelect)
                    if (asImage) putExtra(EXTRA_AS_IMAGE, true)
                },
            )
        }

        /** Slideshow: takes only the directory; the viewer recursively scans in the background, plays while scanning, and auto-plays. */
        fun startSlideshow(context: Context, dir: XFile) {
            pendingResult = null
            context.startActivity(
                Intent(context, ImageViewerActivity::class.java).apply {
                    putExtra(EXTRA_MODE, MODE_SCAN)
                    putExtra(EXTRA_SCHEME, dir.scheme)
                    putExtra(EXTRA_ROOT_PATH, dir.path)
                },
            )
        }
    }
}
