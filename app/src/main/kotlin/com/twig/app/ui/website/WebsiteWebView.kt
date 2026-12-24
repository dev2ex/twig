package com.twig.app.ui.website

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.WebView
import kotlin.math.abs
import kotlin.math.max
import com.twig.app.ui.SlidingToolbar

/** Single-finger axis locking and optional refresh; pinch gestures stay with WebView. */
open class WebsiteWebView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : WebView(ctx, attrs) {
    var doubleTapToolbar = false
        set(value) {
            if (field != value) {
                lastTapTime = -1L
                if (toolbarTap) { cancelPickGesture(); toolbarTap = false }
            }
            field = value
        }
    var onDoubleTapToolbar: () -> Unit = {}
    private var lastTapTime = -1L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var toolbarTap = false
    private val doubleTapSlop = ViewConfiguration.get(ctx).scaledDoubleTapSlop
    internal var slidingToolbar: SlidingToolbar? = null
    private var startRawY = 0f
    private var lastRawY = 0f
    private var canHide = false
    private var draggingToolbar = false
    private var reachedTop = false
    var pullToRefresh = false
    var lockScrollAxis = false
    var onPullProgress: (Float) -> Unit = {}
    var onRefresh: () -> Unit = {}
    /** Consume inspection taps before Chromium sees them; scrolling and pinching remain native. */
    var onPickElement: ((Float, Float) -> Unit)? = null
        set(value) {
            if (field !== value) { cancelPickGesture(); toolbarTap = false; lastTapTime = -1L }
            field = value
        }
    private var pickDown: MotionEvent? = null
    private var pickForwarding = false
    private var discardPickTail = false
    private val pageTopProbe by lazy(LazyThreadSafetyMode.NONE) {
        context.assets.open("website_scroll_top.js").bufferedReader().use { it.readText() }
    }
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val refreshDistance = 144 * resources.displayMetrics.density
    private var startX = 0f
    private var startY = 0f
    private var axis = 0 // 0 undecided, 1 horizontal, 2 vertical
    private var multiTouch = false
    private var canPull = false
    private var pageAtTop = false
    private var gestureSerial = 0
    private var pulling = false
    private var pullDistance = 0f

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) discardPickTail = false
        if (discardPickTail) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) discardPickTail = false
            return true
        }
        if (onPickElement != null) return dispatchPickTouch(event) { x, y -> onPickElement?.invoke(x, y) }
        if (doubleTapToolbar && event.actionMasked == MotionEvent.ACTION_DOWN) {
            val dx = event.x - lastTapX
            val dy = event.y - lastTapY
            toolbarTap = lastTapTime >= 0 && event.eventTime - lastTapTime in 0..ViewConfiguration.getDoubleTapTimeout().toLong() &&
                dx * dx + dy * dy <= doubleTapSlop.toFloat() * doubleTapSlop
            lastTapTime = -1L
        }
        if (toolbarTap || pickDown != null) {
            val handled = dispatchPickTouch(event) { _, _ ->
                if (event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) onDoubleTapToolbar()
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) toolbarTap = false
            return handled
        }
        if (doubleTapToolbar && event.actionMasked == MotionEvent.ACTION_UP && !multiTouch && axis == 0 &&
            max(abs(event.x - startX), abs(event.y - startY)) <= slop &&
            event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
            lastTapTime = event.eventTime
            lastTapX = event.x
            lastTapY = event.y
        }
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) lastTapTime = -1L
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
                startRawY = event.rawY
                lastRawY = startRawY
                canHide = canScrollVertically(1)
                draggingToolbar = false
                reachedTop = false
                axis = 0
                multiTouch = false
                canPull = pullToRefresh && !canScrollVertically(-1)
                pageAtTop = false
                pulling = false
                pullDistance = 0f
                val serial = ++gestureSerial
                if (canPull || slidingToolbar != null && !canHide) {
                    requestPageScroll(startX, startY) { top, down ->
                        if (serial != gestureSerial) return@requestPageScroll
                        // A late answer may allow sliding but must never capture a scroll for refresh.
                        if (axis == 0 && canPull) pageAtTop = top
                        canHide = canHide || down
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> gestureSerial++
            MotionEvent.ACTION_POINTER_DOWN -> {
                gestureSerial++
                multiTouch = true
                axis = 0
                canPull = false
                if (pulling) {
                    pullDistance = 0f
                    onPullProgress(0f)
                }
            }
        }
        val dx = event.x - startX
        // Local coordinates move with the toolbar. Refresh distance must stay finger-relative.
        val dy = event.rawY - startRawY
        if (!multiTouch && (event.actionMasked == MotionEvent.ACTION_MOVE ||
                event.actionMasked == MotionEvent.ACTION_UP)) {
            if (axis == 0 && max(abs(dx), abs(dy)) > slop) {
                axis = if (abs(dx) > abs(dy)) 1 else 2
                // Only a downward gesture starting at the page top may refresh.
                canPull = canPull && pageAtTop && axis == 2 && dy > 0
            }
            if (canPull && axis == 2 && !pulling) {
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                pulling = true
                slidingToolbar?.show()
            }
            if (pulling && !multiTouch) {
                pullDistance = max(0f, dy - slop)
                onPullProgress((pullDistance / refreshDistance).coerceIn(0f, 1f))
            }
        }
        if (event.actionMasked == MotionEvent.ACTION_MOVE && axis == 2 && !multiTouch && !pulling) {
            slidingToolbar?.let {
                draggingToolbar = true
                it.drag(event.rawY - lastRawY, canHide)
                lastRawY = event.rawY
            }
        }
        if (draggingToolbar && (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN)) {
            draggingToolbar = false
            slidingToolbar?.release(!reachedTop)
        }
        if (pulling) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                val refresh = event.actionMasked == MotionEvent.ACTION_UP && !multiTouch && pullDistance >= refreshDistance
                pulling = false
                onPullProgress(0f)
                if (refresh) onRefresh()
            }
            // WebView already received CANCEL; never deliver half of a pointer sequence.
            return true
        }
        if (lockScrollAxis && !multiTouch && axis != 0) {
            val projected = MotionEvent.obtainNoHistory(event)
            projected.setLocation(if (axis == 2) startX else event.x, if (axis == 1) startY else event.y)
            val handled = super.dispatchTouchEvent(projected)
            projected.recycle()
            return handled
        }
        return super.dispatchTouchEvent(event)
    }

    private fun cancelPickGesture() {
        val down = pickDown ?: return
        if (pickForwarding) {
            val cancel = MotionEvent.obtain(down).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        down.recycle()
        pickDown = null
        pickForwarding = false
        discardPickTail = true
    }

    private fun dispatchPickTouch(event: MotionEvent, onTap: (Float, Float) -> Unit): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelPickGesture()
            discardPickTail = false
            pickDown = MotionEvent.obtain(event)
            pickForwarding = false
            return true
        }
        val down = pickDown ?: return true
        val distance = max(abs(event.x - down.x), abs(event.y - down.y))
        if (!pickForwarding && (event.actionMasked == MotionEvent.ACTION_MOVE ||
            event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) && (event.pointerCount > 1 || distance > slop)) {
            // Replay DOWN only once a pan/pinch is known. A tap never reaches page handlers.
            super.dispatchTouchEvent(down)
            pickForwarding = true
        }
        if (pickForwarding) super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            val pick = !pickForwarding && event.actionMasked == MotionEvent.ACTION_UP && distance <= slop
            down.recycle()
            pickDown = null
            pickForwarding = false
            if (pick && width > 0 && height > 0) onTap(
                (event.x / width).coerceIn(0f, 1f), (event.y / height).coerceIn(0f, 1f))
        }
        return true
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        reachedTop = t <= 0 && oldt > 0
        if (reachedTop && !draggingToolbar) slidingToolbar?.show()
    }

    /** WebView's own scroll offset misses fixed-header layouts with scrolling divs. */
    protected open fun requestPageScroll(x: Float, y: Float, result: (Boolean, Boolean) -> Unit) {
        if (!settings.javaScriptEnabled || width <= 0 || height <= 0) {
            result(false, false)
            return
        }
        evaluateJavascript("($pageTopProbe)(${x / width}, ${y / height})") { value ->
            val position = runCatching { org.json.JSONObject(value) }.getOrNull()
            result(position?.optBoolean("top") == true, position?.optBoolean("down") == true)
        }
    }

}
