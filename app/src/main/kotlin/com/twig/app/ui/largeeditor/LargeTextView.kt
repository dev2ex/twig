package com.twig.app.ui.largeeditor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.text.*
import android.util.AttributeSet
import android.view.*
import android.view.inputmethod.*
import com.twig.core.edit.TextWindow
import com.twig.app.R
import com.twig.app.Prefs
import com.twig.app.ui.CodeHighlighter
import java.nio.charset.Charset

/** A bounded native text viewport, not an EditText. Only the current byte window owns an Editable/Layout.
 * Composing text stays in this viewport until committed; the byte document never stores invalid surrogates.
 */
class LargeTextView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE; textSize = Prefs.viewerTextSize(context) * resources.displayMetrics.scaledDensity
        color = 0xFFEEEEEE.toInt()
    }
    private val decoration = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var text = SpannableStringBuilder()
    private var page: TextWindow? = null
    private var charset = Charsets.UTF_8
    private var layout: StaticLayout? = null
    private var layoutDirty = true
    private var installing = false
    private var offsetY = 0f
    private var offsetX = 0f
    private var anchor = -1
    private var selecting = false
    private var reveal = false
    private var mode: ActionMode? = null
    var onDelta: ((Long, Long, String) -> Unit)? = null
    var onProblem: ((Throwable) -> Unit)? = null
    var lineEnding = "\n"
    var editable = false
        set(value) { field = value; invalidate() }
    var wrap = true
        set(value) { field = value; offsetX = 0f; layoutDirty = true; invalidate() }
    val windowStart: Long get() = page?.start ?: 0
    val windowEnd: Long get() = page?.end ?: 0
    val caretByte: Long get() = page?.let { p -> p.byteAt(boundary(p, Selection.getSelectionEnd(text).coerceAtLeast(0))) } ?: 0
    val composing: Boolean get() = BaseInputConnection.getComposingSpanStart(text) >= 0

    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            layoutDirty = true; reveal = true; invalidate()
            if (!installing) { removeCallbacks(flushTask); post(flushTask) }
        }
    }
    private val flushTask = Runnable { flush() }
    init {
        isFocusableInTouchMode = true
        val theme = CodeHighlighter.THEMES[Prefs.codeTheme(context).coerceIn(CodeHighlighter.THEMES.indices)]
        paint.color = theme.fg
        setBackgroundColor(theme.bg)
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    fun show(window: TextWindow, encoding: Charset, cursor: Long = window.start) {
        removeCallbacks(flushTask)
        mode?.finish()
        installing = true
        text.removeSpan(watcher)
        text = SpannableStringBuilder(window.text)
        text.setSpan(watcher, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        text.filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
            if (dest.length.toLong() - (dend - dstart) + (end - start) > TextWindow.WINDOW_BYTES * 4) {
                post { onProblem?.invoke(IllegalStateException(context.getString(R.string.large_editor_window_full))) }
                // Reject the entire operation, including replacement, instead of silently truncating a paste.
                dest.subSequence(dstart, dend).toString()
            } else null
        })
        page = window; charset = encoding
        Selection.setSelection(text, window.indexAt(cursor))
        installing = false; offsetX = 0f; offsetY = 0f; layoutDirty = true; reveal = true
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(this)
        invalidate()
    }

    fun finishComposition(): Boolean {
        BaseInputConnection.removeComposingSpans(text)
        return flush()
    }

    /** Returns false while composition is provisional or if the window could not be committed. */
    fun flush(): Boolean {
        if (installing || composing) return false
        val before = page ?: return true
        val after = text.toString()
        if (after == before.text) return true
        try {
            val updated = TextWindow.fromText(before.start, after, charset)
            var start = 0
            while (start < minOf(before.text.length, after.length) && before.text[start] == after[start]) start++
            while (start > 0 && (!before.isBoundary(start) || !updated.isBoundary(start))) start--
            var oldEnd = before.text.length; var newEnd = after.length
            while (oldEnd > start && newEnd > start && before.text[oldEnd - 1] == after[newEnd - 1]) { oldEnd--; newEnd-- }
            while (!before.isBoundary(oldEnd) || !updated.isBoundary(newEnd)) { oldEnd++; newEnd++ }
            onDelta?.invoke(before.byteAt(start), before.byteAt(oldEnd), after.substring(start, newEnd))
            page = updated
            return true
        } catch (e: Exception) { onProblem?.invoke(e); return false }
    }

    private fun ensureLayout(): StaticLayout {
        val width = if (wrap) (width - paddingLeft - paddingRight).coerceAtLeast(1) else 1_000_000
        if (layoutDirty || layout == null || layout!!.width != width) {
            layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()
            layoutDirty = false
            offsetY = offsetY.coerceIn(0f, (layout!!.height - height + paddingTop + paddingBottom).coerceAtLeast(0).toFloat())
        }
        return layout!!
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { layoutDirty = true }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = ensureLayout()
        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        canvas.translate(paddingLeft - offsetX, paddingTop - offsetY)
        val start = Selection.getSelectionStart(text).coerceAtLeast(0)
        val end = Selection.getSelectionEnd(text).coerceAtLeast(0)
        if (reveal) {
            val line = l.getLineForOffset(end)
            val top = l.getLineTop(line).toFloat(); val bottom = l.getLineBottom(line).toFloat()
            val available = (height - paddingTop - paddingBottom).coerceAtLeast(1)
            if (top < offsetY) offsetY = top
            if (bottom > offsetY + available) offsetY = (bottom - available).coerceAtLeast(0f)
            if (!wrap) {
                val x = l.getPrimaryHorizontal(end)
                val horizontal = (width - paddingLeft - paddingRight - dp(3)).coerceAtLeast(1)
                if (x < offsetX) offsetX = x
                if (x > offsetX + horizontal) offsetX = x - horizontal
            }
            reveal = false
            canvas.restore()
            canvas.save()
            canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
            canvas.translate(paddingLeft - offsetX, paddingTop - offsetY)
        }
        if (start != end) {
            path.reset(); l.getSelectionPath(minOf(start, end), maxOf(start, end), path)
            decoration.color = 0x665A9EFF; canvas.drawPath(path, decoration)
        }
        l.draw(canvas)
        if (editable && hasFocus()) {
            val line = l.getLineForOffset(end)
            val x = l.getPrimaryHorizontal(end)
            decoration.color = paint.color; decoration.strokeWidth = dp(2).toFloat().coerceAtLeast(1f)
            canvas.drawLine(x, l.getLineTop(line).toFloat(), x, l.getLineBottom(line).toFloat(), decoration)
        }
        canvas.restore()
    }

    private fun hit(x: Float, y: Float): Int {
        val l = ensureLayout()
        val line = l.getLineForVertical((y - paddingTop + offsetY).toInt().coerceAtLeast(0))
        val index = l.getOffsetForHorizontal(line, x - paddingLeft + offsetX)
        return page?.let { boundary(it, index) } ?: 0
    }
    private fun boundary(p: TextWindow, index: Int): Int {
        var at = index.coerceIn(0, p.text.length)
        while (at > 0 && !p.isBoundary(at)) at--
        return at
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
            mode?.finish(); requestFocus(); finishComposition()
            Selection.setSelection(text, hit(e.x, e.y)); invalidate()
            if (editable) (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(this@LargeTextView, InputMethodManager.SHOW_IMPLICIT)
            performClick(); return true
        }
        override fun onScroll(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, dx: Float, dy: Float): Boolean {
            if (selecting) Selection.setSelection(text, anchor, hit(e2.x, e2.y))
            else {
                offsetY = (offsetY + dy).coerceIn(0f, (ensureLayout().height - height + paddingTop + paddingBottom).coerceAtLeast(0).toFloat())
                if (!wrap) offsetX = (offsetX + dx).coerceIn(0f, (0 until ensureLayout().lineCount)
                    .maxOfOrNull { ensureLayout().getLineWidth(it) }?.minus(width - paddingLeft - paddingRight)?.coerceAtLeast(0f) ?: 0f)
            }
            invalidate(); return true
        }
        override fun onLongPress(e: android.view.MotionEvent) {
            finishComposition(); anchor = hit(e.x, e.y); selecting = true
            val end = if (anchor < text.length) Character.offsetByCodePoints(text, anchor, 1) else anchor
            Selection.setSelection(text, anchor, end); showActions(); invalidate()
        }
    })
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (!isEnabled) return false
        val result = gestures.onTouchEvent(event)
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) selecting = false
        return result || super.onTouchEvent(event)
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    private fun showActions() {
        mode?.finish()
        mode = startActionMode(object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                if (editable) { menu.add(0, android.R.id.cut, 1, android.R.string.cut); menu.add(0, android.R.id.paste, 2, android.R.string.paste) }
                menu.add(0, android.R.id.selectAll, 3, android.R.string.selectAll)
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                action(item.itemId)
                if (item.itemId != android.R.id.selectAll) mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: ActionMode) { this@LargeTextView.mode = null }
        }, ActionMode.TYPE_FLOATING)
    }

    internal fun action(id: Int): Boolean {
        if ((id == android.R.id.cut || id == android.R.id.paste) && (!editable || !isEnabled)) return false
        val start = minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(0)
        val end = maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(start)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        when (id) {
            android.R.id.selectAll -> Selection.setSelection(text, 0, text.length)
            android.R.id.copy, android.R.id.cut -> {
                clipboard.setPrimaryClip(ClipData.newPlainText(null, text.subSequence(start, end)))
                if (id == android.R.id.cut && editable) { text.delete(start, end); Selection.setSelection(text, start) }
            }
            android.R.id.paste -> if (editable) {
                val paste = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context) ?: return true
                text.replace(start, end, paste)
            }
            else -> return false
        }
        invalidate(); return true
    }

    override fun onCheckIsTextEditor() = editable
    private fun notifyIme() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).updateSelection(this,
            Selection.getSelectionStart(text), Selection.getSelectionEnd(text),
            BaseInputConnection.getComposingSpanStart(text), BaseInputConnection.getComposingSpanEnd(text))
        reveal = true; invalidate()
    }
    override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
        if (!editable) return null
        info.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        info.initialSelStart = Selection.getSelectionStart(text)
        info.initialSelEnd = Selection.getSelectionEnd(text)
        return object : BaseInputConnection(this, true) {
            override fun getEditable(): Editable = text
            override fun commitText(value: CharSequence?, newCursorPosition: Int): Boolean =
                this@LargeTextView.editable && isEnabled && super.commitText(if (value?.toString() == "\n") lineEnding else value,
                    newCursorPosition).also { notifyIme(); post(flushTask) }
            override fun setComposingText(value: CharSequence?, newCursorPosition: Int): Boolean =
                this@LargeTextView.editable && isEnabled && super.setComposingText(value, newCursorPosition).also { notifyIme() }
            override fun finishComposingText(): Boolean = super.finishComposingText().also { notifyIme(); post(flushTask) }
            override fun setSelection(start: Int, end: Int): Boolean = super.setSelection(start, end).also { notifyIme() }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!this@LargeTextView.editable || !isEnabled || beforeLength < 0 || afterLength < 0) return false
                val left = minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(0)
                val right = maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(left)
                var from = (left.toLong() - beforeLength).coerceAtLeast(0).toInt()
                var to = (right.toLong() + afterLength).coerceAtMost(text.length.toLong()).toInt()
                if (beforeLength > 0 && from > 0 && from < text.length && text[from] == '\n' && text[from - 1] == '\r') from--
                if (afterLength > 0 && to > 0 && to < text.length && text[to - 1] == '\r' && text[to] == '\n') to++
                if (from in 1 until text.length && Character.isLowSurrogate(text[from]) && Character.isHighSurrogate(text[from - 1])) from--
                if (to in 1 until text.length && Character.isLowSurrogate(text[to]) && Character.isHighSurrogate(text[to - 1])) to++
                return super.deleteSurroundingText(left - from, to - right).also { notifyIme(); post(flushTask) }
            }
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                this@LargeTextView.editable && isEnabled && super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                    .also { notifyIme(); post(flushTask) }
            override fun performContextMenuAction(id: Int) = action(id)
            override fun sendKeyEvent(event: KeyEvent): Boolean = if (event.action == KeyEvent.ACTION_DOWN)
                onKeyDown(event.keyCode, event) else true
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!editable || !isEnabled) return super.onKeyDown(keyCode, event)
        var at = Selection.getSelectionEnd(text).coerceAtLeast(0)
        if (event.isCtrlPressed) return when (keyCode) {
            KeyEvent.KEYCODE_A -> action(android.R.id.selectAll)
            KeyEvent.KEYCODE_C -> action(android.R.id.copy)
            KeyEvent.KEYCODE_X -> action(android.R.id.cut)
            KeyEvent.KEYCODE_V -> action(android.R.id.paste)
            else -> super.onKeyDown(keyCode, event)
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> {
                var start = minOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                var end = maxOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                if (start == end) {
                    if (keyCode == KeyEvent.KEYCODE_DEL && start > 0) start = Character.offsetByCodePoints(text, start, -1)
                    if (keyCode == KeyEvent.KEYCODE_FORWARD_DEL && end < text.length) end = Character.offsetByCodePoints(text, end, 1)
                    if (start > 0 && start < text.length && text[start] == '\n' && text[start - 1] == '\r') start--
                    if (end > 0 && end < text.length && text[end - 1] == '\r' && text[end] == '\n') end++
                }
                text.delete(start, end); Selection.setSelection(text, start)
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && at > 0) at = Character.offsetByCodePoints(text, at, -1)
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && at < text.length) at = Character.offsetByCodePoints(text, at, 1)
                Selection.setSelection(text, at)
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val l = ensureLayout(); val line = l.getLineForOffset(at)
                val next = (line + if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1).coerceIn(0, l.lineCount - 1)
                Selection.setSelection(text, l.getOffsetForHorizontal(next, l.getPrimaryHorizontal(at)))
            }
            KeyEvent.KEYCODE_ENTER -> {
                val start = minOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val end = maxOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                text.replace(start, end, lineEnding); Selection.setSelection(text, start + lineEnding.length)
            }
            else -> {
                val cp = event.unicodeChar
                if (cp == 0) return super.onKeyDown(keyCode, event)
                val start = minOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val end = maxOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val insert = String(Character.toChars(cp)); text.replace(start, end, insert)
                Selection.setSelection(text, start + insert.length)
            }
        }
        layoutDirty = true; notifyIme(); return true
    }
    override fun onDetachedFromWindow() { removeCallbacks(flushTask); mode?.finish(); super.onDetachedFromWindow() }
}
