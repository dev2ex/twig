package com.twig.app.ui.hex

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.view.ActionMode
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.R
import kotlin.math.abs

internal enum class HexCopyFormat { HEX, HEX_COMPACT, CHARACTERS }

/** Byte-based selection across recycled rows. Only visible rows participate in hit testing/drawing. */
internal class HexSelection(
    private val activity: Activity,
    private val list: RecyclerView,
    private val pane: HexPane,
    private val available: () -> Boolean,
    private val editable: () -> Boolean,
    private val copy: (Long, Long, HexCopyFormat) -> Unit,
    private val edit: (Long, Long, Boolean) -> Unit,
    private val changed: () -> Unit,
) : RecyclerView.SimpleOnItemTouchListener() {
    private val density = list.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = HexPane.CUR_BG or 0xFF000000.toInt() }
    private var mode: ActionMode? = null
    private var hexColumn = true
    private var dragging = false
    private var anchor = 0L
    private var initial = false
    private var downX = 0f
    private var downY = 0f
    private var x = 0f
    private var y = 0f
    private var handleOffsetY = 0f
    private var disposed = false
    private val detector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (pane.selection == null) return false
            clear()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (!available()) return
            val hit = hit(e.x, e.y, chooseColumn = true) ?: return
            list.stopScroll()
            anchor = hit
            initial = true
            dragging = true
            handleOffsetY = 0f
            downX = e.x; downY = e.y; x = e.x; y = e.y
            setRange(hit, hit + 1)
            list.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            list.postDelayed(autoScroll, 16)
        }
    })
    private val decoration = object : RecyclerView.ItemDecoration() {
        override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            val range = pane.selection ?: return
            for ((offset, end) in listOf(range.first to false, range.second to true)) {
                val p = point(offset, end) ?: continue
                c.drawLine(p.x, p.y - 12 * density, p.x, p.y + 5 * density, paint)
                c.drawCircle(p.x, p.y + 7 * density, 7 * density, paint)
            }
        }
    }
    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { mode?.invalidateContentRect() }
    }
    private val autoScroll = object : Runnable {
        override fun run() {
            if (!dragging || disposed || !available()) return
            val edge = 36 * density
            val delta = when {
                y < edge -> -((edge - y) / 4).coerceIn(1f, 16 * density)
                y > list.height - edge -> ((y - list.height + edge) / 4).coerceIn(1f, 16 * density)
                else -> 0f
            }
            if (delta != 0f) { list.scrollBy(0, delta.toInt()); extend() }
            list.postDelayed(this, 16)
        }
    }

    init {
        pane.selectionEnabled = true
        list.addItemDecoration(decoration)
        list.addOnItemTouchListener(this)
        list.addOnScrollListener(scrollListener)
    }

    fun restore(start: Long, end: Long, hex: Boolean) {
        if (start < 0 || start >= end || end > pane.size) return
        hexColumn = hex
        setRange(start, end)
    }
    val isHexColumn get() = hexColumn
    fun refreshActions() { mode?.invalidate() }

    fun clear() {
        stopDragging()
        pane.selection = null
        mode?.finish()
        mode = null
        list.invalidateItemDecorations()
        changed()
    }
    fun stopDragging() {
        dragging = false
        list.removeCallbacks(autoScroll)
    }
    fun cancelGesture() {
        stopDragging()
        val now = android.os.SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        detector.onTouchEvent(cancel)
        cancel.recycle()
    }
    fun destroy() {
        disposed = true
        cancelGesture()
        clear()
        list.removeOnItemTouchListener(this)
        list.removeItemDecoration(decoration)
        list.removeOnScrollListener(scrollListener)
        pane.selectionEnabled = false
    }

    override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
        if (!available()) { cancelGesture(); return false }
        if (e.pointerCount > 1) { cancelGesture(); return false }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val range = pane.selection
            if (range != null) {
                val candidates = listOf(false, true).mapNotNull { end ->
                    point(if (end) range.second else range.first, end)?.let { Triple(end, it, abs(e.x - it.x) + abs(e.y - it.y - 7 * density)) }
                }
                val handle = candidates.filter { abs(e.x - it.second.x) <= 24 * density && abs(e.y - it.second.y - 7 * density) <= 24 * density }
                    .minByOrNull { it.third }
                if (handle != null) {
                    dragging = true; initial = false
                    anchor = if (handle.first) range.first else range.second - 1
                    x = e.x; y = e.y
                    handleOffsetY = e.y - (handle.second.y - 6 * density)
                    list.stopScroll()
                    mode?.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
                    list.postDelayed(autoScroll, 16)
                    return true
                }
            }
        }
        val handled = if (!dragging) detector.onTouchEvent(e) else false
        if (dragging) {
            // The first intercepted event only cancels the child; it may never reach onTouchEvent,
            // especially when a stationary long press is released without any MOVE events.
            onTouchEvent(rv, e)
            return true
        }
        return handled && e.actionMasked == MotionEvent.ACTION_UP
    }
    override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
        if (e.pointerCount > 1 || !available()) { cancelGesture(); return }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                x = e.x; y = e.y
                // Keep a single byte selected through the stationary MOVE/jitter after long press.
                if (!initial || abs(x - downX) > slop || abs(y - downY) > slop) {
                    initial = false
                    mode?.hide(ActionMode.DEFAULT_HIDE_DURATION.toLong())
                    extend()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelGesture()
                mode?.hide(0)
                mode?.invalidateContentRect()
            }
        }
    }

    private fun extend() {
        val at = hit(x, y - handleOffsetY, chooseColumn = false) ?: return
        setRange(minOf(anchor, at), maxOf(anchor, at) + 1)
    }
    private fun setRange(start: Long, end: Long) {
        if (pane.selection == start to end && mode != null) return
        pane.selection = start to end
        if (mode == null) mode = activity.startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, 1, 0, R.string.hex_copy_hex).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 4, 1, R.string.hex_copy_hex_compact)
                menu.add(0, 2, 2, R.string.hex_copy_characters).setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, 3, 3, R.string.viewer_edit)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.findItem(3).isVisible = editable()
                return true
            }
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val range = pane.selection ?: return false
                if (!available()) return true
                when (item.itemId) {
                    1, 2, 4 -> copy(range.first, range.second, when (item.itemId) {
                        1 -> HexCopyFormat.HEX
                        4 -> HexCopyFormat.HEX_COMPACT
                        else -> HexCopyFormat.CHARACTERS
                    })
                    3 -> if (editable()) edit(range.first, range.second, hexColumn)
                    else -> return false
                }
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                this@HexSelection.mode = null
                pane.selection = null
                stopDragging()
                list.invalidateItemDecorations()
                changed()
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val range = pane.selection ?: return
                val p = point(range.first, false) ?: point(range.second, true) ?: PointF(0f, 0f)
                val location = IntArray(2); list.getLocationOnScreen(location)
                val origin = IntArray(2); view.getLocationOnScreen(origin)
                val px = (p.x + location[0] - origin[0]).toInt()
                val py = (p.y + location[1] - origin[1]).toInt()
                outRect.set(px, py - (20 * density).toInt(), px + 1, py)
            }
        }, ActionMode.TYPE_FLOATING)
        mode?.invalidateContentRect()
        list.invalidateItemDecorations()
        changed()
    }

    private fun hit(px: Float, py: Float, chooseColumn: Boolean): Long? {
        if (pane.size == 0L || list.childCount == 0) return null
        val row = (0 until list.childCount).map(list::getChildAt)
            .minByOrNull { abs((it.top + it.bottom) / 2f - py) } ?: return null
        val pos = list.getChildAdapterPosition(row)
        if (pos < 0) return null
        val hex = row.findViewById<TextView>(R.id.hex)
        val chars = row.findViewById<TextView>(R.id.chars)
        if (chooseColumn) {
            hexColumn = when {
                px >= chars.left && px <= chars.right -> false
                px >= hex.left && px <= hex.right -> true
                else -> return null
            }
        }
        val text = if (hexColumn) hex else chars
        if (text.text.isEmpty()) return null
        val len = minOf(pane.bpr.toLong(), pane.size - pos.toLong() * pane.bpr).toInt()
        if (len <= 0) return null
        val index = text.getOffsetForPosition(px - text.left, py - row.top - text.top) / if (hexColumn) 3 else 1
        return pos.toLong() * pane.bpr + index.coerceIn(0, len - 1)
    }
    private fun point(offset: Long, end: Boolean): PointF? {
        val rowIndex = ((if (end) offset - 1 else offset) / pane.bpr).toInt()
        val holder = list.findViewHolderForAdapterPosition(rowIndex) ?: return null
        val row = holder.itemView
        val text = row.findViewById<TextView>(if (hexColumn) R.id.hex else R.id.chars)
        val layout = text.layout ?: return null
        val byte = (offset - rowIndex.toLong() * pane.bpr).toInt()
        val index = (if (hexColumn) byte * 3 - if (end) 1 else 0 else byte).coerceIn(0, text.length())
        return PointF(row.left + text.left + text.totalPaddingLeft + layout.getPrimaryHorizontal(index),
            (row.top + text.top + text.totalPaddingTop + layout.getLineBottom(0)).toFloat()
                .coerceAtMost(list.height - 14 * density))
    }
}
