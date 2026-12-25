package com.twig.app.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.core.animation.doOnEnd
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Zoomable image view (modelled on SambaGallery interactions, self-drawn without
 * a third-party library):
 * - Double-tap cycles between FIT (centred, no cropping) / CROP (one direction
 *   cropped) / ACTUAL (1:1, draggable to see local details).
 * - Drag pans (when the image exceeds the view); pinch for free zoom.
 * - Single-tap callback ([onTap]); a quick swipe triggers page-turn ([onPage])
 *   when the image fits along the swipe axis.
 * - When zoomed in enough that the base bitmap gets interpolated ([scale] > 1),
 *   requests a hi-res region from outside ([onNeedHiRes]) and overlays it on
 *   top of the base bitmap — the base bitmap is decoded down-sampled to save
 *   memory, and zoom-in details come from this layer.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {

    var onTap: (() -> Unit)? = null

    /** Long-press callback (pops up an action menu). */
    var onLongPress: (() -> Unit)? = null

    /** dir=-1 previous, +1 next. A non-null axis requests a slide after loading. */
    var onPage: ((Int, Boolean?) -> Unit)? = null

    class PagePreview(
        val image: Drawable,
        val width: Int,
        val height: Int,
        val actual: Float,
        val rotation: Int,
        val zoomMode: Int? = null,
    ) {
        init {
            image.setBounds(0, 0, width, height)
        }
    }

    fun bitmapPage(bitmap: Bitmap, actual: Float, rotation: Int, zoomMode: Int? = null): PagePreview {
        val image = BitmapDrawable(resources, bitmap).apply { isFilterBitmap = true }
        return PagePreview(image, bitmap.width, bitmap.height, actual, rotation, zoomMode)
    }

    /** When set, enables drag-to-page and supplies the adjacent page if it is cached. */
    var pagePreview: ((Int) -> PagePreview?)? = null
    var isPageBoundary: ((Int) -> Boolean)? = null
    private var ignoreTouch = false
    private var pageDrag = false
    private var pageHorizontal = true
    private var pannedHorizontally = false
    private var pannedVertically = false
    private var pageDistance = 0f
    private var pageOffset = 0f
    private var pageDirection = 0
    private var adjacent: PagePreview? = null
    private var pageAnimator: ValueAnimator? = null
    private val panScroller = OverScroller(context)
    private val pageExtent get() = if (pageHorizontal) width else height
    private val pageStride get() = pageExtent + 12f * resources.displayMetrics.density
    private val boundaryOffset get() = 24f * resources.displayMetrics.density

    fun resetPaging() {
        panScroller.forceFinished(true)
        val animator = pageAnimator
        pageAnimator = null
        animator?.cancel()
        pageDrag = false
        pageDistance = 0f
        pageOffset = 0f
        pageDirection = 0
        adjacent = null
        invalidate()
    }

    private fun dragPage(distance: Float) {
        pageDistance = distance.coerceIn(-pageStride, pageStride)
        val direction = if (pageDistance > 0f) -1 else 1
        if (direction != pageDirection || adjacent == null) {
            pageDirection = direction
            adjacent = pagePreview?.invoke(direction)
        }
        pageOffset = when {
            adjacent != null -> pageDistance
            isPageBoundary?.invoke(direction) == true ->
                pageDistance * boundaryOffset / (abs(pageDistance) + boundaryOffset * 4f)
            else -> 0f
        }
        invalidate()
    }

    private fun panOrPage(dx: Float, dy: Float) {
        val horizontal = pageHorizontal
        var travel = if (horizontal) dx else dy
        val reversing = pageDrag
        if (pageDrag) {
            travel += pageDistance
            if (travel * pageDistance > 0f) {
                dragPage(travel)
                return
            }
            resetPaging()
        }

        // A drag that has already panned along this axis must end before it can page.
        val panned = if (horizontal) pannedHorizontally else pannedVertically
        val position = if (horizontal) tx else ty
        val overflow = (if (horizontal) imgW else imgH) * scale - pageExtent
        val remainingPan = if (travel > 0f) -position else position + overflow
        val edgeTolerance = 12f * resources.displayMetrics.density
        if (!panned && abs(travel) > 0.01f && (overflow <= 0f || remainingPan <= edgeTolerance)) {
            pageDrag = true
            dragPage(travel)
            return
        }

        val oldX = tx
        val oldY = ty
        tx += if (horizontal) travel else if (reversing) 0f else dx
        ty += if (!horizontal) travel else if (reversing) 0f else dy
        clampAndApply()
        pannedHorizontally = pannedHorizontally || tx != oldX
        pannedVertically = pannedVertically || ty != oldY
        if (tx != oldX || ty != oldY) notifyViewport()
    }

    private fun settlePage(commit: Boolean) {
        pageDrag = false
        val direction = pageDirection
        val turn = commit && isPageBoundary?.invoke(direction) != true
        if (!turn && pageOffset == 0f) {
            resetPaging()
            return
        }
        if (turn) adjacent = pagePreview?.invoke(direction)
        if (turn && adjacent == null) {
            val horizontal = pageHorizontal
            resetPaging()
            onPage?.invoke(direction, horizontal)
            return
        }
        animatePageOffset(if (turn) -direction * pageStride else 0f) { finished ->
            if (finished && turn) onPage?.invoke(direction, null)
        }
    }

    fun bounceAtPageBoundary(direction: Int, horizontal: Boolean) {
        if (drawable == null || pageAnimator != null || pageDrag) return
        resetPaging()
        pageHorizontal = horizontal
        pageOffset = -direction * boundaryOffset * 0.6f
        animatePageOffset(0f) {}
    }

    fun slideToLoadedPage(direction: Int, horizontal: Boolean, preview: PagePreview, show: () -> Unit) {
        resetPaging()
        pageDirection = direction
        pageHorizontal = horizontal
        adjacent = preview
        // If interrupted by resizing or leaving the screen, display the already-loaded result.
        animatePageOffset(-direction * pageStride) { show() }
    }

    private fun animatePageOffset(target: Float, onEnd: (Boolean) -> Unit) {
        val animator = ValueAnimator.ofFloat(pageOffset, target)
        pageAnimator = animator
        animator.duration = 180L
        animator.interpolator = DecelerateInterpolator()
        animator.addUpdateListener {
            pageOffset = it.animatedValue as Float
            invalidate()
        }
        animator.doOnEnd {
            val finished = pageAnimator === animator
            if (finished) {
                pageAnimator = null
                resetPaging()
            }
            onEnd(finished)
        }
        animator.start()
    }

    /**
     * Need a hi-res region: parameter is the visible area (with padding) as a rect
     * in **the current displayed bitmap**'s coordinate system, plus the current
     * zoom factor (used to determine the region's own down-sampling). Once decoded
     * asynchronously, calls back via [setHiRes].
     */
    var onNeedHiRes: ((RectF, Float) -> Unit)? = null

    /**
     * Viewport changed (zoom / pan / mode switch). The image-compare page uses it
     * to sync the other side; changes caused by [applyViewport] do **not** callback,
     * otherwise both sides would feed each other endlessly.
     */
    var onViewport: (() -> Unit)? = null
    private var syncing = false

    private val m = Matrix()
    private var hasShownImage = false
    private var imgW = 0f
    private var imgH = 0f
    private var scale = 1f
    private var tx = 0f
    private var ty = 0f
    private var mode = MODE_FIT
    private var temporaryMode: Int? = null
    private var suppressLongPress = false
    private var scaledTouch = false
    /** Bitmap → original image pixels ratio (decoded down-sampling ratio); the actual-size mode scales up by this to render the image at its true size. */
    private var actualScale = 1f
    private var vectorImage = false
    private var animatedImage = false

    private var hiRes: Bitmap? = null
    private var hiResRect: RectF? = null // in displayed bitmap coordinates, corresponds 1:1 with hiRes
    private var hiResScale = 0f          // the scale when this region was requested, used to decide whether to re-decode at the new factor
    private val hiResViewRect = RectF()
    private val hiResPaint = Paint().apply { isFilterBitmap = true }
    private val hiResReq = Runnable { requestHiRes() }

    private val fitScale get() = if (imgW == 0f) 1f else minOf(width / imgW, height / imgH)
    private val cropScale get() = if (imgW == 0f) 1f else maxOf(width / imgW, height / imgH)
    private val maxScale get() = maxOf(cropScale, actualScale) * if (vectorImage) 16f else 2f

    /**
     * Zoom lower bound. ★ Cannot unconditionally use [fitScale]: under [MODE_FIT_ACTUAL]
     * an image smaller than the container should display at 1:1, and that scale is
     * smaller than fitScale — capping the lower bound at fitScale would snap it back
     * to fill as soon as it's synced / pinched.
     */
    private val minScale get() =
        if (initialMode == MODE_FIT_ACTUAL) minOf(fitScale, actualScale) else fitScale

    /** Which mode to use after changing the image, and where the double-tap cycle starts. Defaults to [MODE_FIT]. */
    var initialMode = MODE_FIT

    /** Reapply the selected zoom mode when replacing the image. */
    var keepZoomMode = false

    /** The double-tap cycle's stages. CROP is meaningless in compare scenarios, so it switches to cycling between "actual / fit". */
    private val modeCycle get() =
        if (initialMode == MODE_FIT_ACTUAL) intArrayOf(MODE_FIT_ACTUAL, MODE_FIT, MODE_ACTUAL)
        else intArrayOf(MODE_FIT, MODE_CROP, MODE_ACTUAL)

    init {
        scaleType = ScaleType.MATRIX
    }

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { onTap?.invoke(); return true }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            // Quick-scale starts with the second DOWN, before ScaleGestureDetector is in progress.
            suppressLongPress = true
            val cycle = modeCycle
            val i = cycle.indexOf(temporaryMode ?: mode)
            val next = cycle[(if (i < 0) 0 else i + 1) % cycle.size]
            if (temporaryMode == null) mode = next else temporaryMode = next
            applyMode()
            notifyViewport()
            return true
        }

        // ★ Same-named member: omitting this@ZoomableImageView would resolve to the listener's own onLongPress
        override fun onLongPress(e: MotionEvent) {
            if (!suppressLongPress) this@ZoomableImageView.onLongPress?.invoke()
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleGesture.isInProgress || e2.pointerCount > 1) return true
            if (pagePreview != null && !scaledTouch && !suppressLongPress && e1 != null) {
                if (!pageDrag) pageHorizontal = abs(e2.x - e1.x) >= abs(e2.y - e1.y)
                panOrPage(-dx, -dy)
            } else {
                tx -= dx; ty -= dy; clampAndApply(); notifyViewport()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaledTouch) return true // Scaling may already have ended while processing this UP.
            if (pageDrag) {
                val velocity = if (pageHorizontal) vx else vy
                val crossVelocity = if (pageHorizontal) vy else vx
                if (velocity * pageDistance > 0 && abs(velocity) > maxOf(abs(crossVelocity), 500f)) {
                    settlePage(commit = true)
                }
                return true
            }
            // Preserve panning when the image overflows along the swipe axis.
            val horizontal = abs(vx) > abs(vy)
            val velocity = if (horizontal) vx else vy
            val fits = if (horizontal) imgW * scale <= width + 1f else imgH * scale <= height + 1f
            val panned = if (horizontal) pannedHorizontally else pannedVertically
            if (fits && !panned && abs(velocity) > 500f) {
                onPage?.invoke(if (velocity > 0) -1 else 1, horizontal)
                return true
            }
            return pagePreview != null && flingPan(vx, vy)
        }
    })

    private fun flingPan(vx: Float, vy: Float): Boolean {
        val minX = floor(minOf(0f, width - imgW * scale)).toInt()
        val minY = floor(minOf(0f, height - imgH * scale)).toInt()
        val velocityX = if (minX < 0) vx.roundToInt() else 0
        val velocityY = if (minY < 0) vy.roundToInt() else 0
        if (velocityX == 0 && velocityY == 0) return false

        panScroller.fling(
            tx.roundToInt().coerceIn(minX, 0), ty.roundToInt().coerceIn(minY, 0),
            velocityX, velocityY, minX, 0, minY, 0,
        )
        postInvalidateOnAnimation()
        return true
    }

    override fun computeScroll() {
        if (!panScroller.computeScrollOffset()) return
        if (imgW * scale > width) tx = panScroller.currX.toFloat()
        if (imgH * scale > height) ty = panScroller.currY.toFloat()
        clampAndApply()
        notifyViewport()
        if (!panScroller.isFinished) postInvalidateOnAnimation()
    }

    private val scaleGesture = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            suppressLongPress = true
            scaledTouch = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val f = d.scaleFactor
            val ns = (scale * f).coerceIn(minScale, maxScale)
            // Zoom around the pinch focus
            tx = d.focusX - (d.focusX - tx) * (ns / scale)
            ty = d.focusY - (d.focusY - ty) * (ns / scale)
            scale = ns
            clampAndApply()
            notifyViewport()
            return true
        }
    })

    /**
     * Set a new image, using [initialMode] unless [keepZoomMode] is enabled.
     * @param actual bitmap → original image pixels ratio (decoded down-sampling ratio),
     *   used by the "actual size" mode to render the image at its true size.
     */
    fun setImage(bmp: Bitmap, actual: Float = 1f, vector: Boolean = false, temporaryMode: Int? = null) {
        resetPaging()
        this.temporaryMode = temporaryMode
        if (temporaryMode == null) {
            if (!keepZoomMode || !hasShownImage) mode = initialMode
            hasShownImage = true
        }
        animatedImage = false
        clearHiRes()
        setImageBitmap(bmp)
        imgW = bmp.width.toFloat(); imgH = bmp.height.toFloat()
        actualScale = actual
        vectorImage = vector
        if (width > 0) applyMode()
    }

    /** Animated frames share the ordinary pan/zoom matrix, without static region overlays. */
    fun setAnimatedImage(image: Drawable, actual: Float, preserveViewport: Boolean = false) {
        val previousViewport = if (preserveViewport) viewport() else null
        if (!preserveViewport) resetPaging()
        temporaryMode = null
        if (!keepZoomMode || !hasShownImage) mode = initialMode
        hasShownImage = true
        clearHiRes()
        animatedImage = true
        vectorImage = false
        setImageDrawable(image)
        imgW = image.intrinsicWidth.toFloat(); imgH = image.intrinsicHeight.toFloat()
        actualScale = actual
        if (previousViewport != null) applyViewport(previousViewport)
        else if (width > 0) applyMode()
    }

    fun clearImage() {
        resetPaging()
        clearHiRes()
        setImageDrawable(null)
        imgW = 0f
        imgH = 0f
    }

    /** Deliver a hi-res region ([rect] must be the rectangle given when [onNeedHiRes] was issued). */
    fun setHiRes(bmp: Bitmap, rect: RectF) {
        hiRes = bmp
        hiResRect = rect
        invalidate()
    }

    private fun clearHiRes() {
        removeCallbacks(hiResReq)
        // Don't recycle: this bitmap may still be referenced by the previous frame's canvas, GC is safer
        hiRes = null
        hiResRect = null
        hiResScale = 0f
    }

    override fun onDraw(canvas: Canvas) {
        if (pageOffset == 0f) {
            drawCurrent(canvas)
            return
        }
        canvas.save()
        val dx = if (pageHorizontal) pageOffset else 0f
        val dy = if (pageHorizontal) 0f else pageOffset
        canvas.translate(dx, dy)
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        drawCurrent(canvas)
        canvas.restore()

        val preview = adjacent ?: return
        val rotated = preview.rotation != 0
        val imageWidth = if (rotated) preview.height else preview.width
        val imageHeight = if (rotated) preview.width else preview.height
        val fit = minOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val previewScale = when (preview.zoomMode ?: mode) {
            MODE_CROP -> maxOf(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
            MODE_ACTUAL -> preview.actual
            MODE_FIT_ACTUAL -> minOf(fit, preview.actual)
            else -> fit
        }
        val step = pageDirection * pageStride
        val left = if (pageHorizontal) dx + step else 0f
        val top = if (pageHorizontal) 0f else dy + step
        canvas.save()
        canvas.clipRect(left, top, left + width, top + height)
        canvas.translate(left + width / 2f, top + height / 2f)
        canvas.rotate(preview.rotation.toFloat())
        canvas.scale(previewScale, previewScale)
        canvas.translate(-preview.width / 2f, -preview.height / 2f)
        preview.image.draw(canvas)
        canvas.restore()
    }

    @Suppress("DEPRECATION") // DIFFERENCE clipping also works on API 24/25, before clipOutRect.
    private fun drawCurrent(canvas: Canvas) {
        val h = hiRes
        val r = hiResRect
        if (vectorImage && h != null && r != null) {
            // Replace the base pixels: compositing a translucent SVG twice darkens its colours.
            m.mapRect(hiResViewRect, r)
            canvas.save()
            canvas.clipRect(hiResViewRect, Region.Op.DIFFERENCE)
            super.onDraw(canvas)
            canvas.restore()
        } else {
            super.onDraw(canvas)
        }
        if (h == null || r == null) return
        canvas.save()
        canvas.concat(m) // same transform as the base bitmap, hi-res region falls into bitmap coordinates
        canvas.drawBitmap(h, null, r, hiResPaint)
        canvas.restore()
    }

    /** Request a hi-res region after zoom/pan settles; drop it when zoomed back out so the bitmap isn't interpolated, saving memory. */
    private fun scheduleHiRes() {
        removeCallbacks(hiResReq)
        if (animatedImage) return
        if ((!vectorImage && actualScale <= 1f) || scale <= 1.01f) { // original image has no more pixels, or the bitmap isn't zoomed yet
            if (hiRes != null) { clearHiRes(); invalidate() }
            return
        }
        postDelayed(hiResReq, HIRES_DELAY_MS)
    }

    private fun requestHiRes() {
        if (imgW == 0f) return
        // Reverse-transform the visible area back to bitmap coordinates, then pad it — small pans don't need a re-decode
        val pad = HIRES_PAD
        val vw = width / scale; val vh = height / scale
        val rect = RectF(
            ((-tx / scale) - vw * pad).coerceAtLeast(0f),
            ((-ty / scale) - vh * pad).coerceAtLeast(0f),
            ((-tx + width) / scale + vw * pad).coerceAtMost(imgW),
            ((-ty + height) / scale + vh * pad).coerceAtMost(imgH),
        )
        if (rect.width() < 1f || rect.height() < 1f) return
        val have = hiResRect
        // If the existing region covers the current view and the scale hasn't changed much, don't re-decode
        if (have != null && have.contains(rect) && scale / hiResScale in 0.7f..1.4f) return
        hiResScale = scale
        onNeedHiRes?.invoke(rect, scale)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        resetPaging()
        if (imgW > 0) applyMode()
    }

    private fun applyMode() {
        scale = when (temporaryMode ?: mode) {
            MODE_FIT -> fitScale
            MODE_CROP -> cropScale
            // Display at the image's true pixel size, but not exceeding the container — large
            // images scale down just enough to fit, small images stay at 1:1 and aren't enlarged
            MODE_FIT_ACTUAL -> minOf(actualScale, fitScale)
            else -> actualScale // actual size: at the image's true pixel size (draggable to see local details)
        }
        val sw = imgW * scale; val sh = imgH * scale
        tx = (width - sw) / 2f
        ty = (height - sh) / 2f
        clampAndApply()
    }

    private fun clampAndApply() {
        val sw = imgW * scale; val sh = imgH * scale
        tx = if (sw <= width) (width - sw) / 2f else tx.coerceIn(width - sw, 0f)
        ty = if (sh <= height) (height - sh) / 2f else ty.coerceIn(height - sh, 0f)
        m.reset(); m.postScale(scale, scale); m.postTranslate(tx, ty)
        imageMatrix = m
        scheduleHiRes()
    }

    /**
     * Push viewport changes outward. **Only call after user gestures**, never for
     * image swap or layout (applyMode on first sizing) — each side settling at its
     * own actual size is part of the initial state; whichever finishes loading
     * later would push its viewport onto the other side, and then neither would
     * be at actual size.
     */
    private fun notifyViewport() {
        if (!syncing) onViewport?.invoke()
    }

    /**
     * The current viewport's position within the image, **normalised to the image's
     * own dimensions**: [top-left u, top-left v, viewport-covered width ratio].
     * Normalising lets two **differently-sized** images align to the same content —
     * syncing by viewport pixel offsets would misalign immediately when the same
     * photo changes resolution.
     */
    fun viewport(): FloatArray? {
        if (imgW <= 0f || imgH <= 0f || scale <= 0f || width == 0) return null
        return floatArrayOf(-tx / scale / imgW, -ty / scale / imgH, width / (scale * imgW))
    }

    /** Move the viewport to the position described by [viewport]. If the other image is smaller, scale is clamped by the fit lower bound — that's a physical limit. */
    fun applyViewport(v: FloatArray) {
        if (imgW <= 0f || imgH <= 0f || width == 0 || v[2] <= 0f) return
        syncing = true
        scale = (width / (v[2] * imgW)).coerceIn(minScale, maxScale)
        tx = -v[0] * imgW * scale
        ty = -v[1] * imgH * scale
        clampAndApply()
        syncing = false
    }

    /** Left/right edges are left for the system edge-back gesture; touches inside this width are not handled at all, so the page-turn gesture and it don't fight. */
    private val edgeGuardPx get() = 24f * resources.displayMetrics.density

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN &&
            (event.x < edgeGuardPx || event.x > width - edgeGuardPx)
        ) {
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) ignoreTouch = pageAnimator != null
        if (ignoreTouch) return true
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            scaledTouch = true
            if (pageDrag) resetPaging()
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            panScroller.forceFinished(true)
            suppressLongPress = false
            scaledTouch = false
            pannedHorizontally = false
            pannedVertically = false
        }
        scaleGesture.onTouchEvent(event)
        gesture.onTouchEvent(event)
        if (pageDrag && event.actionMasked == MotionEvent.ACTION_UP) {
            settlePage(commit = abs(pageDistance) >= pageExtent * 0.25f)
        } else if (pageDrag && event.actionMasked == MotionEvent.ACTION_CANCEL) {
            settlePage(commit = false)
        }
        // Allow pan after zoom-in, prevent parent interception
        if (imgW * scale > width + 1f || imgH * scale > height + 1f)
            parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    companion object {
        private const val HIRES_DELAY_MS = 150L // only decode after the gesture settles, don't fire repeatedly during a pinch
        private const val HIRES_PAD = 0.15f     // visible area padding ratio (padding is quadratic in memory, don't be greedy)

        /** Fit the container (may enlarge small images to fill). */
        const val MODE_FIT = 0
        /** Crop to fill. */
        const val MODE_CROP = 1
        /** The image's true pixel size. */
        const val MODE_ACTUAL = 2
        /** True pixel size, but scale down to just fit when exceeding the container. */
        const val MODE_FIT_ACTUAL = 3
    }
}
