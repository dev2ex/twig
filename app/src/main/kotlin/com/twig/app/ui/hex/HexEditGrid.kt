package com.twig.app.ui.hex

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.text.InputType
import android.view.ActionMode
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.Locale

/** A native editable buffer presented as an eight-byte grid. Addresses never enter the buffer/IME. */
internal class HexEditGrid(context: Context) : HexEditInput(context) {
    var fileOffset = 0L
    var offsetDigits = 6
    var characterColor = currentTextColor
    var addressColor = currentTextColor
    private var charset: Charset = Charsets.UTF_8
    private var changes = ByteArray(0)
    private var bytes = ByteArray(0)
    private data class Glyph(val start: Int, val end: Int, val byte: Int, val row: Int, val x: Float, val label: String, val endByte: Int = byte + 1, val invalid: Boolean = false)
    private var glyphs = emptyList<Glyph>()
    private var passiveText = emptyList<Glyph>()
    private var passiveRows = emptyMap<Int, List<Glyph>>()
    private var rowGlyphs = emptyMap<Int, List<Glyph>>()
    private var endRow = 0
    private var endX = 0f
    private var contentRight = 0f
    private var displayScale = 1f
    private val baseTextSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
        14f, resources.displayMetrics)
    private val basePaint by lazy { android.text.TextPaint(paint).apply { textSize = baseTextSize } }
    private var baseRight = 0f
    val baseContentWidth get() = kotlin.math.ceil(maxOf((offsetDigits + 2 + 26 + 2) * basePaint.measureText("0"), baseRight)).toInt() +
        (6 * resources.displayMetrics.density).toInt()
    val contentWidth get() = kotlin.math.ceil(maxOf(textLeft + cellWidth * 2, contentRight)).toInt() +
        (6 * resources.displayMetrics.density).toInt()
    private var mode: ActionMode? = null
    private var anchor = -1
    private var dragging = false
    private var ready = false
    private var caretVisible = true
    private val blink = object : Runnable {
        override fun run() {
            if (!canBlink()) return
            caretVisible = !caretVisible
            invalidate()
            postDelayed(this, 500)
        }
    }
    private fun canBlink() = isAttachedToWindow && isShown && windowVisibility == View.VISIBLE && hasWindowFocus() && hasFocus() &&
        isEnabled && selectionStart >= 0 && selectionStart == selectionEnd

    private fun resetBlink() {
        if (!ready) return
        removeCallbacks(blink)
        caretVisible = true
        invalidate()
        if (canBlink()) postDelayed(blink, 500)
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        resetBlink()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        resetBlink()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        resetBlink()
    }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        resetBlink()
    }
    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        resetBlink()
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resetBlink()
    }
    val rowHeight get() = maxOf(1, (22 * resources.displayMetrics.density * displayScale).toInt(), (textSize * 20 / 14).toInt())
    val cellWidth get() = paint.measureText("0")
    val hexLeft get() = (offsetDigits + 2) * cellWidth
    val textLeft get() = hexLeft + 26 * cellWidth
    val rowCount get() = (endRow + 1).coerceAtLeast(1)
    var onColumnChange: ((Boolean) -> Boolean)? = null
    var onRowsChanged: (() -> Unit)? = null

    init {
        typeface = android.graphics.Typeface.MONOSPACE; textSize = 14f
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setPadding(0, 0, 0, 0); background = null
        isCursorVisible = false; setHorizontallyScrolling(false)
        imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
        ready = true
    }

    fun update(value: ByteArray?, cs: Charset) {
        bytes = value ?: ByteArray(0); changes = ByteArray(0); charset = cs
        rebuild()
    }

    fun setChanges(kinds: ByteArray) { changes = kinds; invalidate() }

    fun setDisplayScale(scale: Float) {
        if (displayScale == scale) return
        displayScale = scale
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, baseTextSize * scale)
        rebuild(false)
    }

    private fun rebuild(reveal: Boolean = true) {
        if (!ready) return
        val value = text.toString()
        val result = ArrayList<Glyph>()
        var index = 0
        var unit = 0
        var row = 0
        var x = 0f
        var right = textLeft + cellWidth * 2
        val encoder = charset.newEncoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
        val encoded = if (textMode) ByteBuffer.allocate(HexEditData.MAX_BYTES * 4 + 16) else null
        val chars = CharBuffer.wrap(value).apply { limit(0) }
        var byteOffset = 0
        val decodedTokens = if (textMode) HexEditData.textTokens(bytes, charset)
            .takeIf { tokens -> tokens.joinToString("") { it.raw } == value } else null
        if (decodedTokens != null) {
            for (token in decodedTokens) {
                val nextRow = token.byte / 8
                if (nextRow != row) { row = nextRow; x = 0f }
                result.add(Glyph(index, index + token.raw.length, token.byte, row, textLeft + x, token.text, token.endByte))
                x += paint.measureText(token.text)
                right = maxOf(right, textLeft + x)
                index += token.raw.length
            }
            byteOffset = bytes.size
        }
        if (!textMode) {
            for (offset in HexEditData.hexDigitOffsets(value)) {
                row = unit / 16; x = hexLeft + (unit % 16 / 2 * 3 + unit % 2) * cellWidth
                val char = value[offset]
                result.add(Glyph(offset, offset + 1, unit / 2, row, x, char.toString(),
                    invalid = char !in '0'..'9' && char !in 'a'..'f' && char !in 'A'..'F'))
                unit++
            }
        }
        while (textMode && index < value.length) {
            val end = index + Character.charCount(Character.codePointAt(value, index))
            val nextRow = byteOffset / 8
            if (nextRow != row) { row = nextRow; x = 0f }
            val raw = value.substring(index, end)
            val label = HexEditData.visible(raw)
            result.add(Glyph(index, end, byteOffset, row, textLeft + x, label))
            x += paint.measureText(label)
            right = maxOf(right, textLeft + x)
            chars.limit(end)
            val status = encoder.encode(chars, encoded!!, end == value.length)
            // Invalid input remains visible and editable; strict conversion controls Apply.
            byteOffset = if (status.isError) byteOffset + 1 else encoded.position()
            if (status.isError) { chars.position(end); encoder.reset() }
            result[result.lastIndex] = result.last().copy(endByte = byteOffset)
            index = end
        }

        if (textMode && bytes.isNotEmpty() && result.isNotEmpty()) {
            // Stateful encoders may emit a trailing reset sequence after the final character.
            result[result.lastIndex] = result.last().copy(endByte = bytes.size)
            byteOffset = bytes.size
        }
        if (!textMode) {
            endRow = unit / 16
            endX = hexLeft + (unit % 16 / 2 * 3 + unit % 2) * cellWidth
        } else {
            endRow = byteOffset / 8
            endX = if (endRow == row) textLeft + x else textLeft
        }
        glyphs = result
        rowGlyphs = result.groupBy { it.row }
        var passiveRow = -1
        var passiveX = 0f
        passiveText = if (textMode) emptyList() else HexEditData.textTokens(bytes, charset).map { token ->
            val r = token.byte / 8
            if (r != passiveRow) { passiveRow = r; passiveX = textLeft }
            Glyph(0, 0, token.byte, r, passiveX, token.text, token.endByte).also {
                passiveX += paint.measureText(token.text)
                right = maxOf(right, passiveX)
            }
        }
        passiveRows = passiveText.groupBy { it.row }
        contentRight = maxOf(right, if (textMode) endX + cellWidth * 2 else 0f)
        val baseCell = basePaint.measureText("0")
        val baseTextLeft = (offsetDigits + 2 + 26) * baseCell
        val textRows = if (textMode) rowGlyphs else passiveRows
        val widest = textRows.values.maxOfOrNull { glyphs -> glyphs.sumOf { basePaint.measureText(it.label).toDouble() }.toFloat() } ?: 0f
        val caretWidth = if (textMode) (textRows[endRow]?.sumOf { basePaint.measureText(it.label).toDouble() }?.toFloat() ?: 0f) + baseCell * 2 else 0f
        baseRight = baseTextLeft + maxOf(widest, caretWidth)
        requestLayout(); invalidate(); onRowsChanged?.invoke()
        if (reveal && hasFocus()) post { revealCaret() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // TextView still needs a Layout for its native InputConnection, but it never paints that layout.
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(rowHeight, MeasureSpec.EXACTLY))
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), rowCount * rowHeight)
    }

    private fun caret(offset: Int): Pair<Int, Float> {
        val glyph = glyphs.firstOrNull { it.end > offset }
        return if (glyph == null) endRow to endX else glyph.row to glyph.x
    }

    override fun bringPointIntoView(offset: Int): Boolean = false
    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (!ready) return
        resetBlink()
        if (hasFocus() && selEnd >= 0) revealCaret()
    }
    private fun revealCaret() {
        val (row, x) = caret(selectionEnd)
        requestRectangleOnScreen(Rect(x.toInt(), row * rowHeight, (x + cellWidth * 2).toInt(), (row + 1) * rowHeight))
    }

    fun caretBoundsIfVisible(viewport: Rect): Rect? {
        if (!hasFocus() || selectionEnd < 0) return null
        val (row, x) = caret(selectionEnd)
        val bounds = Rect(x.toInt(), row * rowHeight, (x + cellWidth * 2).toInt(), (row + 1) * rowHeight)
        return bounds.takeIf { viewport.contains(it) }
    }

    override fun onDraw(canvas: Canvas) {
        val clip = canvas.clipBounds
        val first = (clip.top / rowHeight).coerceAtLeast(0)
        val last = (clip.bottom / rowHeight).coerceAtMost(rowCount - 1)
        val baseline = (rowHeight - paint.fontMetrics.bottom - paint.fontMetrics.top) / 2f
        val normal = currentTextColor
        val selectionStart = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
        val selectionEnd = maxOf(this.selectionStart, this.selectionEnd).coerceAtLeast(0)
        val selectedBytes = if (selectionStart == selectionEnd) emptySet() else glyphs.filter { it.start < selectionEnd && it.end > selectionStart }.flatMap { (it.byte until it.endByte).toList() }.toSet()
        val byRow = rowGlyphs
        for (row in first..last) {
            val y = row * rowHeight.toFloat()
            paint.color = addressColor
            canvas.drawText((fileOffset + row.toLong() * 8).toString(16).uppercase(Locale.ROOT).padStart(offsetDigits, '0'), 0f, y + baseline, paint)
            paint.color = (addressColor and 0x00FFFFFF) or HexPane.DIVIDER_ALPHA
            canvas.drawText("│", hexLeft + 24 * cellWidth, y + baseline, paint)
            if (textMode) {
                for (i in row * 8 until minOf(row * 8 + 8, bytes.size)) {
                    val left = hexLeft + i % 8 * 3 * cellWidth
                    drawCell(canvas, "%02X".format(bytes[i].toInt() and 255), left, y, baseline,
                        HexEditDiff.background(changes.getOrElse(i) { HexEditDiff.SAME }), i in selectedBytes)
                }
            } else {
                for (glyph in passiveRows[row].orEmpty()) {
                    val changed = HexEditDiff.background(HexEditDiff.kind(changes, glyph.byte, glyph.endByte))
                    drawCell(canvas, glyph.label, glyph.x, y, baseline, changed, (glyph.byte until glyph.endByte).any { it in selectedBytes }, characterColor)
                }
            }
            for (glyph in byRow[row].orEmpty()) {
                val changed = HexEditDiff.background(HexEditDiff.kind(changes, glyph.byte, glyph.endByte))
                drawCell(canvas, glyph.label, glyph.x, y, baseline, changed,
                    glyph.start < selectionEnd && glyph.end > selectionStart,
                    if (glyph.invalid) android.graphics.Color.rgb(229, 57, 53) else if (textMode) characterColor else normal)
            }
        }
        if (canBlink() && caretVisible) {
            val (row, x) = caret(selectionEnd)
            paint.color = normal
            canvas.drawRect(x, row * rowHeight + 2f, x + resources.displayMetrics.density * 1.5f, (row + 1) * rowHeight - 2f, paint)
        }
        paint.color = normal
    }

    private fun drawCell(canvas: Canvas, value: String, x: Float, y: Float, baseline: Float, changed: Int, selected: Boolean, color: Int = currentTextColor) {
        if (changed != 0 || selected) {
            paint.color = if (selected) HexPane.CUR_BG else changed
            canvas.drawRect(x, y, x + paint.measureText(value), y + rowHeight, paint)
        }
        paint.color = color
        canvas.drawText(value, x, y + baseline, paint)
    }

    internal fun offsetAt(x: Float, y: Float): Int {
        val row = (y / rowHeight).toInt().coerceIn(0, rowCount - 1)
        val candidates = rowGlyphs[row].orEmpty()
        // A tap in the passive column selects its corresponding byte in the active column.
        if (!textMode && x >= textLeft) {
            val byte = byteAt(x, y)
            return candidates.firstOrNull { it.byte >= byte }?.start ?: candidates.lastOrNull()?.end ?: length()
        }
        if (textMode && x < textLeft) {
            val byte = row * 8 + ((x - hexLeft) / (3 * cellWidth)).toInt().coerceIn(0, 7)
            return glyphs.lastOrNull { it.byte <= byte }?.start ?: 0
        }
        return candidates.firstOrNull { x < it.x + paint.measureText(it.label) / 2 }?.start
            ?: candidates.lastOrNull()?.end ?: length()
    }

    private fun byteAt(x: Float, y: Float): Int {
        val row = (y / rowHeight).toInt().coerceIn(0, rowCount - 1)
        if (x < textLeft) return row * 8 + ((x - hexLeft) / (3 * cellWidth)).toInt().coerceIn(0, 8)
        val candidates = (if (textMode) rowGlyphs[row].orEmpty() else passiveRows[row].orEmpty())
        return candidates.firstOrNull { x < it.x + paint.measureText(it.label) }?.byte
            ?: (row * 8 + 8).coerceAtMost(bytes.size)
    }

    /** Switching columns preserves the selected byte and refuses a lossy text conversion. */
    internal fun selectColumn(textColumn: Boolean, byte: Int): Boolean {
        if (textMode != textColumn && onColumnChange?.invoke(textColumn) != true) return false
        val offset = if (byte >= bytes.size) length()
            else if (textMode) glyphs.lastOrNull { it.byte <= byte }?.start ?: 0
            else glyphs.firstOrNull { it.byte >= byte }?.start ?: length()
        setSelection(offset)
        return true
    }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            mode?.finish(); requestFocus()
            if (textMode != (e.x >= textLeft)) {
                if (!selectColumn(e.x >= textLeft, byteAt(e.x, e.y))) return true
            } else setSelection(offsetAt(e.x, e.y))
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this@HexEditGrid, InputMethodManager.SHOW_IMPLICIT)
            performClick()
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            requestFocus()
            if (textMode != (e.x >= textLeft) && !selectColumn(e.x >= textLeft, byteAt(e.x, e.y))) return
            anchor = offsetAt(e.x, e.y)
            val end = glyphs.firstOrNull { it.start >= anchor }?.end ?: length()
            setSelection(anchor, end)
            dragging = true; parent.requestDisallowInterceptTouchEvent(true)
            showActions()
        }
    })

    private var downX = 0f
    private var downY = 0f
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                parent.parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (!dragging && kotlin.math.abs(event.x - downX) > android.view.ViewConfiguration.get(context).scaledTouchSlop &&
                kotlin.math.abs(event.x - downX) > kotlin.math.abs(event.y - downY))
                parent.parent.requestDisallowInterceptTouchEvent(false)
        }
        detector.onTouchEvent(event)
        if (dragging && event.actionMasked == MotionEvent.ACTION_MOVE) {
            val end = offsetAt(event.x, event.y)
            setSelection(minOf(anchor, end), maxOf(anchor, end))
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            dragging = false; parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    private fun showActions() {
        mode?.finish()
        mode = startActionMode(object : ActionMode.Callback2() {
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val (row, x) = caret(selectionEnd)
                outRect.set(x.toInt(), row * rowHeight, (x + cellWidth * 2).toInt(), (row + 1) * rowHeight)
            }
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.cut, 0, android.R.string.cut)
                menu.add(0, android.R.id.copy, 1, android.R.string.copy)
                menu.add(0, android.R.id.paste, 2, android.R.string.paste)
                menu.add(0, android.R.id.selectAll, 3, android.R.string.selectAll)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                onTextContextMenuItem(item.itemId)
                if (item.itemId != android.R.id.selectAll) mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) { this@HexEditGrid.mode = null }
        }, ActionMode.TYPE_FLOATING)
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            val (row, x) = caret(selectionEnd)
            val next = offsetAt(x, (row + if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1) * rowHeight + rowHeight / 2f)
            if (event.isShiftPressed) setSelection(selectionStart, next) else setSelection(next)
            return true
        }
        if ((keyCode == KeyEvent.KEYCODE_MOVE_HOME || keyCode == KeyEvent.KEYCODE_MOVE_END) && !event.isCtrlPressed) {
            val (row, _) = caret(selectionEnd)
            val members = rowGlyphs[row].orEmpty()
            val next = if (keyCode == KeyEvent.KEYCODE_MOVE_HOME) members.firstOrNull()?.start ?: length()
                else members.lastOrNull()?.end ?: length()
            if (event.isShiftPressed) setSelection(selectionStart, next) else setSelection(next)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        mode?.finish()
        super.onDetachedFromWindow()
    }
}
