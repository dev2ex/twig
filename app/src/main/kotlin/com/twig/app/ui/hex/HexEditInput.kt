package com.twig.app.ui.hex

import android.content.Context
import android.text.Editable
import android.text.SpannableString
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.appcompat.widget.AppCompatEditText

/** Insert/overtype editing of the dialog buffer. IME updates retain overwritten text until composition finishes. */
internal open class HexEditInput(context: Context) : AppCompatEditText(context) {
    var insertMode = false
    var onInsertToggle: (() -> Unit)? = null
    var textMode = false
    private var internalChange = false
    private var imeChange = false
    private var composingOverwrite = false
    private var composingTail: CharSequence = ""
    private var selected = false
    private var previousUnits = 0
    private var changeStart = 0
    private var inserted = 0

    init {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {
                if (textMode && count > 0 && s is Editable) {
                    for (span in s.getSpans(start, start + count, HexEditText.RawBytes::class.java)) {
                        s.removeSpan(span)
                    }
                }
                if (internalChange || imeChange) return
                selected = selectionStart != selectionEnd
                previousUnits = units(s.subSequence(start, start + count))
            }
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {
                changeStart = start; inserted = count
            }
            override fun afterTextChanged(s: Editable) {
                if (internalChange || imeChange || insertMode || selected || inserted == 0) return
                val end = (changeStart + inserted).coerceAtMost(s.length)
                val count = (units(s.subSequence(changeStart, end)) - previousUnits).coerceAtLeast(0)
                consumeTail(end, count)
            }
        })
    }

    fun setBuffer(value: CharSequence, caret: Int = 0) {
        composingOverwrite = false; composingTail = ""
        internalChange = true
        try { setText(value); setSelection(caret.coerceIn(0, length())) }
        finally { internalChange = false }
    }

    private fun units(value: CharSequence): Int = if (textMode) Character.codePointCount(value, 0, value.length)
        else value.count { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    private fun consumeTail(start: Int, count: Int): CharSequence {
        if (count <= 0) return ""
        val value = text ?: return ""
        var end = start
        var remaining = count
        while (end < value.length && remaining > 0) {
            if (textMode) { end += Character.charCount(Character.codePointAt(value, end)); remaining-- }
            else { if (value[end].digitToIntOrNull(16) != null) remaining--; end++ }
        }
        internalChange = true
        val caret = selectionEnd
        val removed = SpannableString(value.subSequence(start, end))
        try {
            value.delete(start, end)
            setSelection(caret.coerceIn(0, value.length))
        } finally { internalChange = false }
        return removed
    }

    private fun restoreComposingTail() {
        val value = text ?: return
        val end = BaseInputConnection.getComposingSpanEnd(value)
        if (end < 0 || composingTail.isEmpty()) return
        internalChange = true
        val startSelection = selectionStart; val endSelection = selectionEnd
        try {
            value.insert(end, composingTail)
            setSelection(startSelection, endSelection)
        } finally { internalChange = false }
        composingTail = ""
    }

    fun finishComposition() {
        val value = text ?: return
        BaseInputConnection.removeComposingSpans(value)
        composingOverwrite = false; composingTail = ""
    }

    private fun backspaceMovesCaret(): Boolean {
        val value = text ?: return false
        // A keyboard must still be able to shorten its own unfinished composing text.
        return !insertMode && BaseInputConnection.getComposingSpanStart(value) < 0
    }

    private fun moveLeft(count: Int, codePoints: Boolean): Boolean {
        val value = text ?: return true
        val start = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
        var target = start
        if (selectionStart == selectionEnd) {
            target = if (codePoints) Character.offsetByCodePoints(value, start,
                -minOf(count, Character.codePointCount(value, 0, start)))
            else (start - count).coerceAtLeast(0)
            if (target > 0 && target < value.length && Character.isLowSurrogate(value[target]) &&
                Character.isHighSurrogate(value[target - 1])) target--
            if (!textMode) while (target > 0 && value[target].isWhitespace()) target--
        }
        setSelection(target)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DEL && backspaceMovesCaret()) return moveLeft(1, true)
        if (keyCode == KeyEvent.KEYCODE_INSERT) {
            finishComposition()
            onInsertToggle?.invoke() ?: run { insertMode = !insertMode }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(base, false) {
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0 && afterLength == 0 && backspaceMovesCaret()) return moveLeft(beforeLength, false)
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0 && afterLength == 0 && backspaceMovesCaret()) return moveLeft(beforeLength, true)
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }
            override fun setComposingText(value: CharSequence?, newCursorPosition: Int): Boolean {
                val current = text ?: return false
                if (BaseInputConnection.getComposingSpanStart(current) < 0)
                    composingOverwrite = selectionStart == selectionEnd && !insertMode
                if (composingOverwrite) restoreComposingTail()
                imeChange = true
                val result = try { super.setComposingText(value, newCursorPosition) } finally { imeChange = false }
                val start = BaseInputConnection.getComposingSpanStart(current)
                val end = BaseInputConnection.getComposingSpanEnd(current)
                if (result && composingOverwrite && start >= 0 && end > start)
                    composingTail = consumeTail(end, units(current.subSequence(start, end)))
                return result
            }
            override fun commitText(value: CharSequence?, newCursorPosition: Int): Boolean {
                val current = text ?: return false
                val composing = BaseInputConnection.getComposingSpanStart(current) >= 0
                val overwrite = !insertMode && if (composing) composingOverwrite else selectionStart == selectionEnd
                val start = if (composing) BaseInputConnection.getComposingSpanStart(current) else minOf(selectionStart, selectionEnd)
                if (composing && composingOverwrite) restoreComposingTail()
                imeChange = true
                val result = try { super.commitText(value, newCursorPosition) } finally { imeChange = false }
                if (result && overwrite && value != null) consumeTail((start + value.length).coerceAtMost(length()), units(value))
                composingOverwrite = false; composingTail = ""
                return result
            }
            override fun finishComposingText(): Boolean {
                finishComposition()
                return super.finishComposingText()
            }
        }
    }
}
