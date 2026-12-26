package com.twig.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.twig.app.R

/**
 * A transient, draggable scrollbar. The caller supplies scroll progress and can
 * supply the visible share of the content to grow the thumb above its 44dp minimum.
 * Touches outside the visible thumb's hit area pass through to the content below.
 *
 * A change to [fraction] reveals the thumb; [poke] can also reveal it at the same
 * position. It fades out after scrolling or dragging stops. Disable it when the
 * content fits in the viewport.
 */
class FastScrollBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Use the bottom edge instead of the side edge. Set before attaching the view. */
    var horizontal = false

    private val activeThumbColor = context.getColor(R.color.accent)

    /** Reports progress in 0..1 and whether the gesture has ended. */
    var onDrag: ((Float, Boolean) -> Unit)? = null

    var onGrab: (() -> Unit)? = null

    var viewportFraction = 0f
        set(value) {
            val next = value.coerceIn(0f, 1f)
            if (field == next) return
            field = next
            invalidate()
        }

    var dragging = false
        private set

    /** Thumb position fraction; maintained internally during a drag, otherwise synced in from list scrolling. */
    var fraction = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v == field) return
            field = v
            if (!dragging) poke()
            invalidate()
        }

    private val dp = resources.displayMetrics.density
    private var dragThumbLength = 0f
    internal val thumbLength: Float
        get() {
            if (dragging) return dragThumbLength
            val track = trackLength().toFloat()
            val minimum = minOf(track, THUMB_DP * dp)
            val maximum = maxOf(minimum, track - SLOP_DP * dp)
            return (track * viewportFraction).coerceIn(minimum, maximum)
        }
    private var grabPosition = 0f
    private var grabFraction = 0f
    private var pointerId = MotionEvent.INVALID_POINTER_ID
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val hideRunnable = Runnable { fadeOut() }

    init {
        // Starts hidden and stays hidden until something moves — the bar is feedback about
        // scrolling, so there is nothing to say before any has happened.
        alpha = 0f
        visibility = INVISIBLE
    }

    /**
     * Show the bar and restart its countdown. Called automatically whenever [fraction] changes,
     * so hosts get the behaviour for free; call it directly only to reveal the bar without a
     * position change.
     */
    fun poke() {
        if (!isEnabled) return
        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 1f
        visibility = VISIBLE
        if (!dragging) postDelayed(hideRunnable, HIDE_MS)
    }

    private fun fadeOut() {
        animate().alpha(0f).setDuration(FADE_MS)
            .withEndAction { visibility = INVISIBLE }
            .start()
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        if (!enabled) {
            if (dragging) finishDrag()
            removeCallbacks(hideRunnable)
            animate().cancel()
            alpha = 0f
            visibility = INVISIBLE
        }
    }

    override fun onDetachedFromWindow() {
        if (dragging) finishDrag()
        animate().cancel()
        super.onDetachedFromWindow()
        removeCallbacks(hideRunnable)
    }

    override fun onDraw(canvas: Canvas) {
        if (!isEnabled) return
        // Thumb only, no track: the bar shows itself while you are moving and goes away after,
        // so a permanent rail down the edge would be the one part of it that never earned its
        // place on screen.
        val top = thumbTop()
        val crossSize = if (horizontal) height else width
        val thickness = minOf(crossSize.toFloat(), (if (dragging) 9 else 6) * dp)
        paint.color = if (dragging) activeThumbColor else THUMB_COLOR
        if (horizontal) {
            val bottom = height.toFloat()
            canvas.drawRect(top, bottom - thickness, top + thumbLength, bottom, paint)
        } else {
            val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) 0f else width - thickness
            canvas.drawRect(left, top, left + thickness, top + thumbLength, paint)
        }
    }

    private fun trackLength(): Int = if (horizontal) width else height

    private fun thumbTop(): Float = (trackLength() - thumbLength).coerceAtLeast(0f) * fraction

    private fun position(event: MotionEvent, index: Int): Float =
        if (horizontal) event.getX(index) else event.getY(index)

    internal fun canGrabAt(position: Float): Boolean {
        val top = thumbTop()
        return isEnabled && alpha > 0f && position >= top - SLOP_DP * dp &&
            position <= top + thumbLength + SLOP_DP * dp
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || alpha <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val down = position(event, 0)
                if (!canGrabAt(down)) return false
                grabPosition = down
                dragThumbLength = thumbLength
                grabFraction = fraction
                pointerId = event.getPointerId(0)
                dragging = true
                poke()
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                onGrab?.invoke()
            }
            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) update(position(event, index))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) {
                    update(position(event, event.actionIndex))
                    finishDrag()
                }
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) finishDrag()
        }
        return true
    }

    private fun update(position: Float) {
        val range = trackLength() - thumbLength
        val next = if (range <= 0f) 0f else (grabFraction + (position - grabPosition) / range).coerceIn(0f, 1f)
        if (next == fraction) return
        fraction = next
        onDrag?.invoke(fraction, false)
    }

    private fun finishDrag() {
        dragging = false
        pointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)
        onDrag?.invoke(fraction, true)
        poke()
        invalidate()
    }

    private companion object {
        const val THUMB_DP = 44f
        const val SLOP_DP = 6f // leave a little margin above and below the thumb so even thick fingers hit it
        const val THUMB_COLOR = 0xB0808080.toInt()

        /** Idle time before the bar fades out, matching the PDF viewer's page counter. */
        const val HIDE_MS = 1000L
        const val FADE_MS = 200L
    }
}
