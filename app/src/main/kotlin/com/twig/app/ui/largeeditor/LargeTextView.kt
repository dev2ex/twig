package com.twig.app.ui.largeeditor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.os.SystemClock
import android.text.*
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.ReplacementSpan
import android.widget.OverScroller
import android.util.AttributeSet
import android.util.TypedValue
import android.view.*
import android.view.inputmethod.*
import com.twig.core.edit.TextWindow
import com.twig.app.ui.pane.ScrollAxisLock
import com.twig.app.R
import com.twig.app.Prefs
import com.twig.app.ui.CodeColorTheme
import com.twig.app.ui.CodeHighlighter
import java.nio.charset.Charset
import com.twig.app.ui.hex.HexPane

/** A bounded native text viewport, not an EditText. Only the current byte window owns an Editable/Layout.
 * Composing text stays in this viewport until committed; the byte document never stores invalid surrogates.
 */
class LargeTextView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var textSizeSp = Prefs.viewerTextSize(context)
    private fun textSizePx() =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, textSizeSp, resources.displayMetrics)

    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = textSizePx()
        color = 0xFFEEEEEE.toInt()
    }
    private val numberPaint = TextPaint(paint).apply { alpha = 145; textAlign = Paint.Align.RIGHT }
    private val textLeft: Int get() = paddingLeft + if (gutterOnRight) 0 else gutterWidth
    private val textRight: Int get() = width - paddingRight - if (gutterOnRight) gutterWidth else 0
    private val gutterOnRight: Boolean get() = lineNumberPosition == Prefs.ViewerLineNumbers.RIGHT
    private var gutterWidth = 0
    private var gutterDigits = 1
    internal val lineNumberGutterWidth: Int get() = gutterWidth
    private var logicalStarts = intArrayOf(0)
    private var numbersDirty = true
    internal var firstLineNumber: Long? = null
        private set
    private var totalLineCount: Long? = null
    private var firstStartsLine = false
    private val decoration = Paint(Paint.ANTI_ALIAS_FLAG)
    private var whitespaceColor: Int
    private val path = Path()
    private var text = SpannableStringBuilder()
    private var page: TextWindow? = null
    private var charset = Charsets.UTF_8
    private val textDrawing = TextDrawingCache()
    private var caretLayout: Layout? = null
    private var caretIndex = -1
    private var caretX = 0f
    private var caretBlinkStart = SystemClock.uptimeMillis()
    private val redrawCaret = Runnable { invalidate() }
    private var textChangedSinceFlush = false
    private var layout: StaticLayout? = null
    private var layoutDirty = true
    private var horizontalExtent = 0f
    private var horizontalWidths = FloatArray(0)
    private var horizontalRange: com.twig.core.edit.TextLineRange? = null
    // Later logical rows start at column zero even when the first row is only a tail.
    private var lineStartViewport = false
    private var prefixLayout: StaticLayout? = null
    private val prefixDrawing = TextDrawingCache()
    private var following: FollowingRows? = null
    private var followingLayouts = emptyList<StaticLayout>()
    private var followingDrawings = emptyList<TextDrawingCache>()
    private var installing = false
    private var offsetY = 0f
    private var offsetX = 0f
    private var anchor = -1
    private var selecting = false
    private var handleGesture = false
    private var selectionPointer = -1
    private var dragIndex = 0
    private var dragX = 0f; private var dragY = 0f
    private var dragOffsetX = 0f; private var dragOffsetY = 0f
    private var wordStart = 0; private var wordEnd = 0
    private var selectionTouchX = 0f; private var selectionTouchY = 0f
    private var wordDragStarted = false
    private var selectionScrollPosted = false
    private var reveal = false
    private var centerJump = false
    private var jumpUntil = 0L
    fun markJump() {
        centerJump = true
        jumpUntil = android.os.SystemClock.uptimeMillis() + 850
        invalidate()
        postInvalidateDelayed(860)
    }
    private var mode: ActionMode? = null
    private class SyntaxColor(color: Int) : ForegroundColorSpan(color)
    private val scroller = OverScroller(context)
    private var flingX = 0; private var flingY = 0
    private var overscrollY = 0f
    private var detachedCaret: Long? = null
    var globalSelectionEnabled = false
    var onGoToLine: ((Boolean) -> Unit)? = null
    var textBudget: Long = Long.MAX_VALUE
    var onSelectionMenu: ((Menu, () -> Unit) -> Unit)? = null
    var onDocumentAction: ((Int, Pair<Long, Long>, String?) -> Unit)? = null
    private var globalSelection: com.twig.core.edit.DocumentSelection? = null
    private var compositionSelection: Pair<Long, Long>? = null
    private var compositionLocalStart = 0
    private var compositionSuffix = 0
    private var inputRejected = false
    private var wordDocumentStart = 0L; private var wordDocumentEnd = 0L
    private var gestureAnchor = 0L
    companion object {
        private const val CARET_BLINK_MS = 500L
        const val REPLACE_SELECTION = -100
        const val PASTE_LINE = -101
        const val CLIPBOARD_LINE = "com.twig.app.clipboard.LINE"
    }
    private fun selectLocal(start: Int, end: Int = start) {
        globalSelection = null
        Selection.setSelection(text, start, end)
    }
    private fun hasExternalSelection(): Boolean {
        val range = selectedBytes ?: return false
        val p = page ?: return false
        return range.first < p.start || range.second > p.end
    }
    private fun documentRange(): Pair<Long, Long> {
        globalSelection?.let { return it.offsets() }
        val p = page ?: return 0L to 0L
        return p.byteAt(boundary(p, Selection.getSelectionStart(text).coerceAtLeast(0))) to
            p.byteAt(boundary(p, Selection.getSelectionEnd(text).coerceAtLeast(0)))
    }
    private fun selectDocument(start: Long, end: Long) {
        val p = page ?: return
        detachedCaret = null
        Selection.setSelection(text, p.indexAt(start), p.indexAt(end))
        globalSelection = if (start == end) null else
            com.twig.core.edit.DocumentSelection(com.twig.core.edit.DocumentOffset(start), com.twig.core.edit.DocumentOffset(end))
        if (start == end && start !in p.start..p.end) detachedCaret = start
        invalidate()
    }
    fun selectRange(start: Long, end: Long) {
        selectDocument(start, end)
        notifyIme(revealCaret = false); onViewportChanged?.invoke()
    }

    private val deferredInput = ArrayList<() -> Boolean>()
    var onRevealCaret: ((Long) -> Unit)? = null
    var onWindowRequest: ((Long, Long) -> Unit)? = null
    var onTextReady: ((TextWindow?) -> Unit)? = null
    var onHighlightPolicyChanged: (() -> Unit)? = null
    var onViewportChanged: (() -> Unit)? = null
    var documentSize = 0L
    var bom = 0
    var generation = 0L
        private set
    internal val windowText: String get() = text.toString()
    internal val currentWindow: TextWindow? get() = page
    internal val viewportByte: Long get() = viewportAnchor().first
    var onDelta: ((Long, Long, String) -> Unit)? = null
    var onPendingTextChanged: (() -> Unit)? = null
    val hasPendingText: Boolean get() = textChangedSinceFlush
    var onProblem: ((Throwable) -> Unit)? = null
    var lineEnding = "\n"
    var editable = false
        set(value) {
            if (field == value) return
            field = value
            enforceHighlightPolicy()
            resetCaretBlink(); onHighlightPolicyChanged?.invoke()
        }
    var lineNumberPosition = Prefs.ViewerLineNumbers.LEFT
        set(value) {
            field = value
            gutterWidth = if (lineNumbers) numberPaint.measureText("9".repeat(gutterDigits)).toInt() + dp(12) else 0
            if (following != null) clearFollowingRows()
            layoutDirty = true; invalidate()
        }
    var lineNumbers: Boolean
        get() = lineNumberPosition != Prefs.ViewerLineNumbers.OFF
        set(value) {
            lineNumberPosition = when {
                !value -> Prefs.ViewerLineNumbers.OFF
                lineNumbers -> lineNumberPosition
                else -> Prefs.ViewerLineNumbers.LEFT
            }
        }
    fun applyTheme() {
        val theme = CodeColorTheme.resolve(context)
        paint.color = theme.fg; numberPaint.color = theme.fg; numberPaint.alpha = 145
        whitespaceColor = theme.commentColor
        setBackgroundColor(theme.bg); textDrawing.clear(); clearFollowingRows(); invalidate()
    }
    fun changeTextSize(size: Float, persist: Boolean = true) {
        textSizeSp = size.coerceIn(8f, 40f)
        if (persist) Prefs.setViewerTextSize(context, textSizeSp)
        paint.textSize = textSizePx()
        numberPaint.textSize = paint.textSize
        clearFollowingRows()
        lineNumbers = lineNumbers
        layoutDirty = true; invalidate()
    }
    private val scaleGesture = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            changeTextSize(textSizeSp * detector.scaleFactor, persist = false)
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) { Prefs.setViewerTextSize(context, textSizeSp) }
    })
    var wrap = true
        set(value) { field = value; offsetX = 0f; lineStartViewport = false; clearFollowingRows(); layoutDirty = true; invalidate() }
    val windowStart: Long get() = page?.start ?: 0
    val windowEnd: Long get() = page?.end ?: 0
    internal val hasSelection: Boolean get() = selectedBytes != null
    val selectedBytes: Pair<Long, Long>? get() {
        val p = page ?: return null
        globalSelection?.offsets()?.let { (a, b) -> return if (a == b) null else minOf(a, b) to maxOf(a, b) }
        if (detachedCaret != null) return null
        val a = Selection.getSelectionStart(text)
        val b = Selection.getSelectionEnd(text)
        if (a < 0 || b < 0 || a == b) return null
        return p.byteAt(boundary(p, minOf(a, b))) to p.byteAt(boundary(p, maxOf(a, b)))
    }
    val caretByte: Long get() = globalSelection?.caret?.value ?: detachedCaret ?: page?.let { p -> p.byteAt(boundary(p, Selection.getSelectionEnd(text).coerceAtLeast(0))) } ?: 0
    val composing: Boolean get() = BaseInputConnection.getComposingSpanStart(text) >= 0

    private val watcher = object : TextWatcher, SpanWatcher {
        private fun styleChanged(what: Any) {
            if (what is TabWidth) return // The layout builder manages tab spans.
            if (what is android.text.style.CharacterStyle || what is android.text.style.ParagraphStyle) {
                textDrawing.clear()
                if (what is android.text.style.MetricAffectingSpan || what is android.text.style.ParagraphStyle) layoutDirty = true
                invalidate()
            }
        }
        override fun onSpanAdded(s: Spannable, what: Any, start: Int, end: Int) { styleChanged(what) }
        override fun onSpanRemoved(s: Spannable, what: Any, start: Int, end: Int) { styleChanged(what) }
        override fun onSpanChanged(s: Spannable, what: Any, oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int) { styleChanged(what) }
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            val wasPending = textChangedSinceFlush
            textChangedSinceFlush = true; textDrawing.clear(); horizontalRange = null; clearFollowingRows()
            layoutDirty = true; numbersDirty = true; reveal = true
            enforceHighlightPolicy(); resetCaretBlink()
            if (!installing) {
                if (!wasPending) onPendingTextChanged?.invoke()
                removeCallbacks(flushTask); post(flushTask)
            }
        }
    }
    private val flushTask = Runnable { flush() }
    init {
        isFocusableInTouchMode = true
        val theme = CodeColorTheme.resolve(context)
        paint.color = theme.fg
        whitespaceColor = theme.commentColor
        setBackgroundColor(theme.bg)
        // The host overlays its scrollbar; keep ordinary content padding on both sides.
        setPadding(dp(6), dp(2), dp(6), dp(2))
        numberPaint.color = paint.color; numberPaint.alpha = 145
        gutterWidth = numberPaint.measureText("9".repeat(gutterDigits)).toInt() + dp(12)
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    fun show(window: TextWindow, encoding: Charset, cursor: Long = window.start, rolling: Boolean = false,
        preserveViewport: Boolean = false, retainSyntax: Boolean = rolling,
        initialHighlight: List<CodeHighlighter.Token>? = null, revealCaret: Boolean = !preserveViewport) {
        val syntax = if (retainSyntax) syntaxSources() else emptyList()
        val previousX = offsetX
        val previousY = offsetY
        removeCallbacks(flushTask)
        val retained = if (rolling && globalSelectionEnabled && hasSelection) documentRange() else null
        if (!rolling) { endSelectionGesture(); mode?.finish() }
        generation++; detachedCaret = null
        compositionSelection = null
        if (!rolling) scroller.forceFinished(true)
        installing = true
        // A same-window edit can keep the IME connection and its extracted-text monitor.
        val reuseInput = preserveViewport && !rolling && page?.start == window.start && charset == encoding && !composing
        text.removeSpan(watcher)
        if (reuseInput) {
            text.filters = emptyArray()
            text.clearSpans()
            text.replace(0, text.length, window.text)
        } else {
            extractedTextToken = null
            text = SpannableStringBuilder(window.text)
        }
        text.setSpan(watcher, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        text.filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
            val delta = (end - start - (dend - dstart)).toLong()
            val selected = compositionSelection
            val addedUnits = if (selected != null && textBudget != Long.MAX_VALUE)
                dest.length + delta - compositionLocalStart - compositionSuffix - (selected.second - selected.first) / 2
                else dest.length.toLong() - (page?.text?.length ?: window.text.length) + delta
            val capacityExceeded = addedUnits > textBudget
            if (capacityExceeded || dest.length.toLong() + delta > TextWindow.WINDOW_BYTES * 4) {
                inputRejected = true
                post { onProblem?.invoke(IllegalStateException(context.getString(if (capacityExceeded) R.string.editor_text_limit else R.string.editor_window_full))) }
                // Reject the entire operation, including replacement, instead of silently truncating a paste.
                dest.subSequence(dstart, dend).toString()
            } else if (com.twig.core.edit.TextEncoding.legacy(encoding) &&
                com.twig.app.TextCodec.encode(source.subSequence(start, end).toString(), encoding) == null) {
                inputRejected = true
                post { onProblem?.invoke(IllegalArgumentException(context.getString(R.string.editor_unmappable, encoding.name()))) }
                dest.subSequence(dstart, dend).toString()
            } else null
        })
        page = window; charset = encoding
        textChangedSinceFlush = false; textDrawing.clear()
        totalLineCount = null; horizontalRange = null; lineStartViewport = false; clearFollowingRows()
        firstLineNumber = if (window.start == bom.toLong()) 1L else null
        firstStartsLine = window.start == bom.toLong() || syntax.any { (old, _, startsLine) ->
            old.start == window.start && startsLine ||
                window.start > old.start && window.start <= old.end && old.text.getOrNull(old.indexAt(window.start) - 1) == '\n'
        }
        numbersDirty = true
        detachedCaret = cursor.takeIf { it !in window.start..window.end }
        selectLocal( window.indexAt(cursor))
        retained?.let { selectDocument(it.first, it.second) }
        if (rolling && selecting) anchor = window.indexAt(gestureAnchor)
        installing = false; offsetX = 0f; offsetY = 0f; layoutDirty = true; reveal = true
        if (initialHighlight != null) applyHighlight(generation, initialHighlight)
        else if (syntax.isNotEmpty()) reuseSyntax(window, text, windowHighlightPolicy(), syntax)
        if (preserveViewport) {
            ensureLayout()
            offsetX = if (wrap) 0f else previousX.coerceIn(0f, maxOffsetX())
            offsetY = previousY.coerceIn(0f, maxOffsetY())
        }
        reveal = revealCaret
        if (reuseInput) notifyIme(revealCaret = false)
        else (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(this)
        invalidate()
        onTextReady?.invoke(window.takeIf { initialHighlight != null })
        val actions = deferredInput.toList(); deferredInput.clear()
        actions.forEach { it() }
    }

    private fun maxOffsetY() = (displayHeight() - height + paddingTop + paddingBottom).coerceAtLeast(0).toFloat()
    val scrollFraction: Float get() {
        if (!canScrollDocument) return 0f
        if (windowStart <= bom && windowEnd >= documentSize) {
            val maximum = maxOffsetY()
            return if (maximum == 0f) 0f else offsetY / maximum
        }
        if (windowEnd >= documentSize && offsetY >= maxOffsetY() - 1f) return 1f
        return if (documentSize <= bom) 0f else ((verticalViewportByte() - bom).toDouble() / (documentSize - bom)).toFloat().coerceIn(0f, 1f)
    }
    val canScrollDocument: Boolean get() {
        if (page == null) return false
        val maximum = maxOffsetY()
        val rows = following
        if (!wrap && rows != null && rows.owner.start <= bom && rows.reachesEnd) return maximum > 0f
        if (!wrap && totalLineCount != null && totalLineCount!! <=
            (height - paddingTop - paddingBottom).coerceAtLeast(0) / ensureLayout().getLineBottom(0).coerceAtLeast(1)) return false
        // A partial unwrapped line continues horizontally, not vertically. Unloaded bytes
        // alone are not evidence of vertical overflow; never scan the source to show a bar.
        if (!wrap && ensureLayout().lineCount == 1 && maximum == 0f) return false
        return windowStart > bom || windowEnd < documentSize || maximum > 0f
    }

    private fun verticalViewportByte(): Long {
        if (!wrap) followingHit(textLeft.toFloat(), paddingTop.toFloat())?.let { return it.row.range.start }
        val p = page ?: return 0L
        val l = ensureLayout()
        val line = l.getLineForVertical(offsetY.toInt())
        return p.byteAt(boundary(p, l.getLineStart(line)))
    }

    internal val verticalViewportFraction: Float get() {
        val l = ensureLayout()
        val visibleHeight = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        if (windowStart <= bom && windowEnd >= documentSize)
            return (visibleHeight.toFloat() / l.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        val total = totalLineCount ?: return 0f
        updateLogicalStarts()
        // Wrapped rows are local layout data. Extrapolate their average height per logical
        // line rather than measuring/layouting the entire document.
        val estimatedHeight = l.height.toDouble() / logicalStarts.size * total.coerceAtLeast(1)
        return (visibleHeight / estimatedHeight).toFloat().coerceIn(0f, 1f)
    }

    private fun maxOffsetX(): Float {
        ensureLayout()
        var extent = horizontalExtent
        if (lineStartViewport) {
            extent = prefixLayout?.horizontalLineWidth(0) ?: 0f
            for (row in 1 until horizontalWidths.size) extent = maxOf(extent, horizontalWidths[row])
        }
        return if (wrap) 0f else (extent - (textRight - textLeft)).coerceAtLeast(0f)
    }
    internal val horizontalScrollFraction: Float get() {
        if (lineStartViewport && horizontalLine(ensureLayout()) == 0) {
            val data = following ?: return 0f
            val prefix = data.prefix ?: return 0f
            val prefixText = prefixLayout ?: return 0f
            val at = prefix.byteAt(boundary(prefix, prefixText.getOffsetForHorizontal(0, offsetX)))
            return ((at - data.owner.start).toDouble() / (data.owner.end - data.owner.start).coerceAtLeast(1)).toFloat()
        }
        val range = horizontalRange
        if (range != null && !wrap) {
            val l = ensureLayout()
            val p = page ?: return 0f
            val line = l.getLineForOffset(p.indexAt(maxOf(range.start, windowStart)))
            if (range.end in windowStart..windowEnd &&
                l.getLineForOffset(page!!.indexAt(range.end)) == line &&
                offsetX >= (l.getPrimaryHorizontal(page!!.indexAt(range.end)) - (textRight - textLeft)).coerceAtLeast(0f) - 1f)
                return 1f
            return if (range.end <= range.start) 0f else
                ((p.byteAt(boundary(p, l.getOffsetForHorizontal(line, offsetX))) - range.start).toDouble() /
                    (range.end - range.start)).toFloat().coerceIn(0f, 1f)
        }
        val maximum = maxOffsetX()
        return if (maximum == 0f) 0f else (offsetX / maximum).coerceIn(0f, 1f)
    }
    internal val canScrollHorizontally: Boolean get() = page != null && maxOffsetX() > 0f
    private fun horizontalLine(l: Layout): Int {
        val first = l.getLineForVertical(offsetY.toInt())
        val last = l.getLineForVertical((offsetY + height - paddingTop - paddingBottom).toInt().coerceAtLeast(0))
        return (first..last).maxByOrNull {
            if (lineStartViewport && it == 0) prefixLayout?.horizontalLineWidth(0) ?: horizontalWidths.getOrElse(0) { 0f }
            else horizontalWidths.getOrElse(it) { l.horizontalLineWidth(it) }
        } ?: first
    }
    internal val horizontalAnchorByte: Long get() {
        val p = page ?: return 0
        val l = ensureLayout()
        return if (lineStartViewport && horizontalLine(l) == 0) following?.owner?.start ?: p.start
            else p.byteAt(boundary(p, l.getLineStart(horizontalLine(l))))
    }
    internal val horizontalLineIsLoaded: Boolean get() {
        val l = ensureLayout()
        val line = horizontalLine(l)
        val start = l.getLineStart(line); val end = l.getLineEnd(line)
        if (lineStartViewport && line == 0) return false
        return (start > 0 || windowStart <= bom || firstStartsLine) &&
            ((end > start && text[end - 1] == '\n') || windowEnd >= documentSize)
    }
    internal val horizontalScrollLeft: Int get() = textLeft
    internal val horizontalScrollRightInset: Int get() = width - textRight
    internal fun scrollHorizontally(fraction: Float) {
        stopScrolling()
        scrollViewport(maxOffsetX() * fraction.coerceIn(0f, 1f) - offsetX, 0f)
    }

    fun stopScrolling() { scroller.forceFinished(true); overscrollY = 0f }
    /** Moving the viewport never moves the editing caret. Input can restore an off-screen caret. */
    fun navigate(window: TextWindow, encoding: Charset, target: Long, caret: Long) {
        val selection = if (globalSelectionEnabled) selectedBytes else null
        val horizontal = offsetX
        show(window, encoding, caret, retainSyntax = true)
        selection?.let { selectDocument(it.first, it.second) }
        val l = ensureLayout()
        val index = window.indexAt(target)
        offsetY = if (target >= documentSize) maxOffsetY() else l.getLineTop(l.getLineForOffset(index)).toFloat().coerceAtMost(maxOffsetY())
        // A byte-proportional vertical seek can land inside a row. Its column is
        // not a request to scroll every visible row horizontally.
        offsetX = if (wrap) 0f else horizontal.coerceIn(0f, maxOffsetX())
        reveal = false; invalidate(); onViewportChanged?.invoke()
    }
    internal fun navigateHorizontal(window: TextWindow, encoding: Charset, target: Long, caret: Long,
        range: com.twig.core.edit.TextLineRange, fraction: Float) {
        val retained = following?.takeIf { it.owner == range }
        val syntax = if (retained != null) syntaxSources() else emptyList()
        navigate(window, encoding, target, caret)
        if (retained != null) installFollowingRows(retained, syntax)
        horizontalRange = range
        val l = ensureLayout()
        val index = window.indexAt(target)
        val line = l.getLineForOffset(index)
        val maximum = (l.horizontalLineWidth(line) - (textRight - textLeft)).coerceAtLeast(0f)
        offsetX = when {
            fraction <= 0f -> 0f
            fraction >= 1f -> (l.getPrimaryHorizontal(index) - (textRight - textLeft)).coerceIn(0f, maximum)
            else -> l.getPrimaryHorizontal(index).coerceIn(0f, maximum)
        }
        reveal = false; invalidate(); onViewportChanged?.invoke()
    }

    fun scrollWithinDocument(fraction: Float): Boolean {
        if (windowStart > bom || windowEnd < documentSize) return false
        stopScrolling(); offsetY = maxOffsetY() * fraction.coerceIn(0f, 1f)
        reveal = false; invalidate(); onViewportChanged?.invoke(); return true
    }
    internal var currentSearchMatch: Pair<Long, Long>? = null
        private set
    private class SearchHits(val ranges: List<Pair<Long, Long>>, val bidi: Boolean)
    private val searchHits = java.util.IdentityHashMap<TextWindow, SearchHits>()
    internal val searchWindows: List<TextWindow> get() = buildList {
        page?.let { add(it) }
        independentRows().forEach { add(it.row.window) }
    }
    internal fun clearSearchHighlights() {
        currentSearchMatch = null; searchHits.clear(); invalidate()
    }
    internal fun clearCurrentSearchMatch() {
        if (currentSearchMatch == null) return
        currentSearchMatch = null
        invalidate()
    }
    internal fun hasSearchHighlights(window: TextWindow): Boolean = searchHits.containsKey(window)

    internal fun applySearchHighlights(window: TextWindow, hits: List<Pair<Long, Long>>) {
        val windows = searchWindows
        searchHits.keys.retainAll(windows.toSet())
        if (windows.any { it === window }) {
            val chars = window.text.toCharArray()
            searchHits[window] = SearchHits(hits, java.text.Bidi.requiresBidi(chars, 0, chars.size))
            invalidate()
        }
    }
    fun revealSearchMatch(start: Long, end: Long) {
        mode?.finish(); endSelectionGesture()
        val p = page ?: return
        detachedCaret = null
        selectLocal(p.indexAt(start))
        val l = ensureLayout()
        val index = p.indexAt(start)
        val line = l.getLineForOffset(index)
        val available = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val top = l.getLineTop(line).toFloat()
        val bottom = l.getLineBottom(line).toFloat()
        if (top < offsetY) offsetY = top
        else if (bottom > offsetY + available) offsetY = (bottom - available).coerceAtLeast(0f)
        if (!wrap) {
            val x = l.getPrimaryHorizontal(index)
            val horizontal = (textRight - textLeft - dp(3)).coerceAtLeast(1)
            if (x < offsetX) offsetX = x
            else if (x > offsetX + horizontal) offsetX = x - horizontal
        }
        notifyIme(revealCaret = false)
        reveal = false
        currentSearchMatch = start to end
        onViewportChanged?.invoke()
        invalidate()
    }
    private fun drawSearchHighlights(canvas: Canvas, window: TextWindow, l: Layout, top: Int, bottom: Int, horizontal: Float) {
        if (textChangedSinceFlush || composing) return
        val cached = searchHits[window]
        if (cached == null && currentSearchMatch == null) return
        val hits = cached?.ranges.orEmpty()
        val first = l.getLineForVertical(top.coerceAtLeast(0))
        val last = l.getLineForVertical(bottom.coerceAtMost(l.height))
        for (line in first..last) {
            var firstIndex = l.getLineStart(line)
            var lastIndex = l.getLineEnd(line)
            // Cull the horizontal tail of long LTR rows too. Mixed bidi rows retain their
            // full logical range because a visual interval can contain disjoint ranges.
            if (!wrap && cached?.bidi == false) {
                firstIndex = maxOf(firstIndex, l.getOffsetForHorizontal(line, horizontal - paint.textSize * 2))
                lastIndex = minOf(lastIndex, l.getOffsetForHorizontal(line,
                    horizontal + textRight - textLeft + paint.textSize * 2) + 1)
            }
            val visibleStart = window.byteAt(boundary(window, firstIndex))
            val visibleEnd = window.byteAt(boundary(window, lastIndex))
            // Sorted ranges let scrolling skip offscreen hits without walking the window.
            var low = 0; var high = hits.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (hits[middle].second <= visibleStart) low = middle + 1 else high = middle
            }
            fun draw(hit: Pair<Long, Long>, color: Int) {
                val a = maxOf(hit.first, visibleStart); val b = minOf(hit.second, visibleEnd)
                if (a >= b) return
                path.reset(); l.getSelectionPath(window.indexAt(a), window.indexAt(b), path)
                decoration.color = color; canvas.drawPath(path, decoration)
            }
            while (low < hits.size && hits[low].first < visibleEnd) draw(hits[low++], com.twig.app.ui.hex.HexPane.HIT_BG)
            currentSearchMatch?.let { draw(it, com.twig.app.ui.hex.HexPane.CUR_BG) }
        }
    }

    private fun windowHighlightPolicy(): WindowHighlightPolicy = WindowHighlightPolicy(text,
        partialStart = windowStart > bom && !firstStartsLine)
    internal val highlightWindows: List<TextWindow> get() = buildList {
        page?.takeIf { windowHighlightPolicy().hasAllowedRows }?.let { add(it) }
        following?.prefix?.let { add(it) }
        following?.rows?.forEachIndexed { index, row ->
            if (isSupplementary(index) && WindowHighlightPolicy(row.window.text,
                    partialStart = row.window.start > row.range.start).hasAllowedRows) add(row.window)
        }
    }
    private data class SyntaxSource(val window: TextWindow, val text: Spanned, val startsLine: Boolean)

    private fun syntaxSources(): List<SyntaxSource> {
        if (composing || textChangedSinceFlush) return emptyList()
        return buildList {
            page?.let { add(SyntaxSource(it, text, firstStartsLine)) }
            val data = following ?: return@buildList
            data.prefix?.let { add(SyntaxSource(it, prefixLayout?.text as Spanned, true)) }
            data.rows.forEachIndexed { index, row ->
                add(SyntaxSource(row.window, followingLayouts[index].text as Spanned, row.window.start == row.range.start))
            }
        }
    }

    private fun reuseSyntax(window: TextWindow, target: SpannableStringBuilder, policy: WindowHighlightPolicy,
        sources: List<SyntaxSource>) {
        val projected = ArrayList<CodeHighlighter.Token>()
        for ((old, source) in sources) {
            val start = maxOf(old.start, window.start)
            val end = minOf(old.end, window.end)
            if (start >= end) continue
            val from = old.indexAt(start)
            val to = old.indexAt(end)
            val destination = window.indexAt(start)
            if (to - from != window.indexAt(end) - destination ||
                !old.text.regionMatches(from, window.text, destination, to - from)) continue
            for (span in source.getSpans(from, to, SyntaxColor::class.java)) {
                val a = maxOf(from, source.getSpanStart(span))
                val b = minOf(to, source.getSpanEnd(span))
                if (a < b) projected.add(CodeHighlighter.Token(a - from + destination, b - from + destination, span.foregroundColor))
            }
        }
        // The primary window and following samples can cover the same bytes.
        var covered = 0
        val unique = projected.sortedBy { it.start }.mapNotNull {
            val start = maxOf(it.start, covered)
            if (start >= it.end) null
            else it.copy(start = start).also { covered = it.end }
        }
        replaceSyntax(target, policy.filter(unique))
    }

    private fun syntaxColor(target: Spanned, span: SyntaxColor) =
        CodeHighlighter.Token(target.getSpanStart(span), target.getSpanEnd(span), span.foregroundColor)

    private fun replaceSyntax(target: SpannableStringBuilder, colors: List<CodeHighlighter.Token>): Boolean {
        val spans = target.getSpans(0, target.length, SyntaxColor::class.java)
        val existing = spans.map { syntaxColor(target, it) }
        if (existing == colors) return false
        val missing = colors.toMutableSet()
        var changed = false
        spans.forEachIndexed { index, span ->
            if (!missing.remove(existing[index])) {
                target.removeSpan(span)
                changed = true
            }
        }
        for (color in missing) target.setSpan(SyntaxColor(color.kind), color.start, color.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return changed || missing.isNotEmpty()
    }

    private fun enforceHighlightPolicy() {
        val spans = text.getSpans(0, text.length, SyntaxColor::class.java)
        if (spans.isEmpty()) return
        val colors = spans.map { syntaxColor(text, it) }.sortedBy { it.start }
        if (replaceSyntax(text, windowHighlightPolicy().filter(colors))) textDrawing.clear()
    }

    internal fun applyHighlight(expectedGeneration: Long, tokens: List<CodeHighlighter.Token>, window: TextWindow? = null) {
        if (expectedGeneration != generation || composing || textChangedSinceFlush) return
        val target: SpannableStringBuilder
        val policy: WindowHighlightPolicy
        val drawing: TextDrawingCache
        if (window == null || window === page) {
            target = text
            policy = windowHighlightPolicy()
            drawing = textDrawing
        } else if (window === following?.prefix) {
            target = prefixLayout?.text as? SpannableStringBuilder ?: return
            policy = WindowHighlightPolicy(target, partialStart = false)
            drawing = prefixDrawing
        } else {
            val rows = following?.rows ?: return
            val index = rows.indexOfFirst { it.window === window }
            if (index < 0 || !isSupplementary(index)) return
            target = followingLayouts[index].text as SpannableStringBuilder
            policy = WindowHighlightPolicy(target, partialStart = window.start > rows[index].range.start)
            drawing = followingDrawings[index]
        }
        val theme = CodeColorTheme.resolve(context)
        val colors = policy.filter(tokens).map { token ->
            token.copy(kind = theme.colors.getOrNull(token.kind) ?: theme.colors[if (token.kind == 7) 0 else 1], level = 0)
        }
        if (replaceSyntax(target, colors)) {
            // Color-only spans never change row geometry or IME composition.
            drawing.clear()
            invalidate()
        }
    }

    private fun viewportAnchor(): Triple<Long, Float, Float> {
        if (!wrap) followingHit(textLeft.toFloat(), paddingTop.toFloat())?.let { hit ->
            val sample = hit.sample
            return Triple(hit.row.window.byteAt(hit.index), sample.top - offsetY,
                sample.layout.getPrimaryHorizontal(hit.index) - sample.horizontal)
        }
        val p = page ?: return Triple(0L, 0f, 0f)
        val l = ensureLayout()
        val line = if (!wrap && offsetX > 0f) horizontalLine(l) else l.getLineForVertical(offsetY.toInt())
        val index = boundary(p, if (wrap) l.getLineStart(line) else l.getOffsetForHorizontal(line, offsetX))
        return Triple(p.byteAt(index), l.getLineTop(line) - offsetY, l.getPrimaryHorizontal(index) - offsetX)
    }

    /** Install overlapping bytes at the current pixel anchor, never at a stale request-time anchor. */
    internal fun roll(window: TextWindow, encoding: Charset, expectedGeneration: Long): Boolean {
        if (composing || (selecting && !globalSelectionEnabled) || !flush() || generation != expectedGeneration) return false
        if (hasSelection && !globalSelectionEnabled) return false
        val anchor = viewportAnchor()
        if (anchor.first < window.start || anchor.first >= window.end) return false
        val caret = caretByte
        val selection = if (globalSelectionEnabled && hasSelection) documentRange() else null
        val retainedHorizontalRange = horizontalRange?.takeIf { anchor.first in it.start..it.end }
        val retainedFollowing = following?.takeIf { anchor.first in it.owner.start..it.owner.end }
        val syntax = if (retainedFollowing != null) syntaxSources() else emptyList()
        val oldX = offsetX
        val oldStart = windowStart
        val extraY = overscrollY
        show(window, encoding, if (caret in window.start..window.end) caret else anchor.first, rolling = true)
        if (selection != null) selectDocument(selection.first, selection.second)
        else if (caret !in window.start..window.end) detachedCaret = caret
        horizontalRange = retainedHorizontalRange
        if (retainedFollowing != null) installFollowingRows(retainedFollowing, syntax)
        val l = ensureLayout(); val index = window.indexAt(anchor.first)
        offsetY = (l.getLineTop(l.getLineForOffset(index)) - anchor.second + extraY).coerceIn(0f,
            maxOffsetY())
        offsetX = if (wrap) 0f else if (window.start == oldStart) oldX else (l.getPrimaryHorizontal(index) - anchor.third).coerceAtLeast(0f)
        offsetX = offsetX.coerceIn(0f, maxOffsetX())
        reveal = false; overscrollY = 0f; invalidate(); onViewportChanged?.invoke()
        if (selecting && !selectionScrollPosted) { selectionScrollPosted = true; postOnAnimation(selectionScroll) }
        return true
    }

    internal fun scrollViewport(dx: Float, dy: Float) {
        val maximum = maxOffsetY()
        val wanted = offsetY + dy
        if (wanted.coerceIn(0f, maximum) != offsetY) horizontalRange = null
        offsetY = wanted.coerceIn(0f, maximum)
        overscrollY = (wanted - offsetY).coerceIn(-height.toFloat(), height.toFloat())
        if (!wrap) offsetX = (offsetX + dx).coerceIn(0f, maxOffsetX())
        reveal = false; invalidate(); onViewportChanged?.invoke()
        if (!wrap && kotlin.math.abs(dx) > kotlin.math.abs(dy)) requestWindow(dx, horizontal = true)
        else requestWindow(dy)
    }

    private fun requestWindow(direction: Float, horizontal: Boolean = false) {
        val p = page ?: return
        if (composing || ((selecting || hasSelection) && !globalSelectionEnabled) || !flush()) return
        if (!horizontal && direction > 0f) followingHit(textLeft.toFloat(), paddingTop.toFloat())?.let {
            if (it.sample.top > 0) { onWindowRequest?.invoke(it.row.window.start, generation); return }
        }
        if (p.start <= bom && p.end >= documentSize) return
        val l = ensureLayout()
        val first = if (horizontal) horizontalLine(l) else l.getLineForVertical(offsetY.toInt())
        val last = l.getLineForVertical((offsetY + height).toInt())
        if (horizontal && lineStartViewport && first == 0) {
            val prefix = following?.prefix ?: return
            val prefixText = prefixLayout ?: return
            val at = prefix.byteAt(boundary(prefix, prefixText.getOffsetForHorizontal(0, offsetX)))
            if (direction > 0 && at > prefix.start + (prefix.end - prefix.start) * 3 / 4)
                onWindowRequest?.invoke((at - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(prefix.start), generation)
            return
        }
        if (horizontal) {
            val continuesRight = p.end < documentSize && l.getLineEnd(first) == text.length && text.lastOrNull() != '\n'
            val continuesLeft = p.start > bom && l.getLineStart(first) == 0 && !firstStartsLine
            if (direction > 0 && !continuesRight || direction < 0 && !continuesLeft) return
            if (l.lineCount == 1) {
                if (direction > 0 && (p.end >= documentSize || offsetX < horizontalExtent / 2)) return
                if (direction < 0 && (p.start <= bom || offsetX > horizontalExtent / 2)) return
            }
            val index = boundary(p, l.getOffsetForHorizontal(first, offsetX))
            if (direction > 0 && p.end < documentSize && index > text.length * 3 / 4) {
                val start = p.byteAt(boundary(p, (index - text.length / 2).coerceAtLeast(0)))
                if (start > p.start) onWindowRequest?.invoke(start, generation)
            } else if (direction < 0 && p.start > bom && index < text.length / 4) {
                onWindowRequest?.invoke((p.start - TextWindow.WINDOW_BYTES / 2).coerceAtLeast(bom.toLong()), generation)
            }
            return
        }
        if (direction > 0 && p.end < documentSize && l.getLineEnd(last) > text.length * 3 / 4) {
            val index = boundary(p, l.getLineStart((first - 8).coerceAtLeast(0)))
            val start = p.byteAt(index)
            if (start > p.start) onWindowRequest?.invoke(start, generation)
        } else if (direction < 0 && p.start > bom && l.getLineStart(first) < text.length / 4) {
            // Prepending half a window can discard rows still visible at the bottom,
            // especially with tall viewports and unwrapped lines. Leave room for them
            // (and two overscan rows) so roll() does not clamp the retained pixel anchor.
            val retainedEnd = p.byteAt(boundary(p, l.getLineEnd((last + 2).coerceAtMost(l.lineCount - 1))))
            val available = TextWindow.WINDOW_BYTES - (retainedEnd - p.start) - 4
            // If the entire bounded window fits onscreen, reaching its top must
            // still allow navigation to earlier bytes.
            val shift = if (available <= 0 && offsetY == 0f) TextWindow.WINDOW_BYTES / 2L
                else minOf(TextWindow.WINDOW_BYTES / 2L, available)
            if (shift > 0) onWindowRequest?.invoke((p.start - shift).coerceAtLeast(bom.toLong()), generation)
        }
    }

    private fun deferToCaret(action: () -> Boolean): Boolean {
        val caret = detachedCaret ?: return false
        deferredInput.add(action)
        if (deferredInput.size == 1) onRevealCaret?.invoke(caret)
        return true
    }

    private var replayingBoundaryInput = false

    /** Load context around a window edge, retaining the caret and replaying the accepted input. */
    private fun deferAtBoundary(before: Int, after: Int, action: () -> Boolean): Boolean {
        if (replayingBoundaryInput || onRevealCaret == null || composing || hasSelection) return false
        val at = Selection.getSelectionEnd(text).coerceAtLeast(0)
        val needsBefore = before > at && windowStart > bom
        val needsAfter = after > text.length - at && windowEnd < documentSize
        if (!needsBefore && !needsAfter) return false
        if (!flush()) return true
        val caret = caretByte
        detachedCaret = caret
        deferredInput.add {
            replayingBoundaryInput = true
            try { action() } finally { replayingBoundaryInput = false }
        }
        if (deferredInput.size == 1) onRevealCaret?.invoke(caret)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollViewport((scroller.currX - flingX).toFloat(), (scroller.currY - flingY).toFloat())
            flingX = scroller.currX; flingY = scroller.currY
            postInvalidateOnAnimation()
        }
    }

    fun finishComposition(): Boolean {
        BaseInputConnection.removeComposingSpans(text)
        return flush()
    }

    /** Returns false while composition is provisional or if the window could not be committed. */
    fun flush(): Boolean {
        if (installing || composing) return false
        val before = page ?: return true
        if (!textChangedSinceFlush && compositionSelection == null) { inputRejected = false; return true }
        val after = text.toString()
        if (after == before.text && (compositionSelection == null || inputRejected)) {
            compositionSelection?.let { selectDocument(it.first, it.second) }
            compositionSelection = null; inputRejected = false; textChangedSinceFlush = false
            onPendingTextChanged?.invoke()
            return true
        }
        try {
            fun boundaryAfter(index: Int) = index == 0 || index == after.length ||
                !Character.isHighSurrogate(after[index - 1]) || !Character.isLowSurrogate(after[index])
            var start = 0
            while (start < minOf(before.text.length, after.length) && before.text[start] == after[start]) start++
            while (start > 0 && (!before.isBoundary(start) || !boundaryAfter(start))) start--
            var oldEnd = before.text.length; var newEnd = after.length
            while (oldEnd > start && newEnd > start && before.text[oldEnd - 1] == after[newEnd - 1]) { oldEnd--; newEnd-- }
            while (!before.isBoundary(oldEnd) || !boundaryAfter(newEnd)) { oldEnd++; newEnd++ }
            val fullRange = compositionSelection
            val inserted = if (fullRange == null) after.substring(start, newEnd)
                else after.substring(compositionLocalStart, after.length - compositionSuffix)
            val updated = before.replacing(start, oldEnd, after.substring(start, newEnd), charset)
            compositionSelection = null
            if (fullRange == null) {
                if (globalSelectionEnabled) documentSize += updated.end - before.end
                if (textBudget != Long.MAX_VALUE) textBudget -= after.length - before.text.length
            }
            if (fullRange != null) onDocumentAction?.invoke(REPLACE_SELECTION, fullRange, inserted)
            else onDelta?.invoke(before.byteAt(start), before.byteAt(oldEnd), inserted)
            page = updated; generation++; textChangedSinceFlush = false
            onPendingTextChanged?.invoke()
            onTextReady?.invoke(null)
            return true
        } catch (e: Exception) { onProblem?.invoke(e); return false }
    }

    fun applyLineNumbers(expectedGeneration: Long, number: Long?, startsLine: Boolean, totalLines: Long? = null) {
        if (generation != expectedGeneration) return
        val startsChanged = firstStartsLine != startsLine
        firstLineNumber = number; firstStartsLine = startsLine; totalLineCount = totalLines
        if (startsLine) lineStartViewport = false
        if (startsChanged) { enforceHighlightPolicy(); onHighlightPolicyChanged?.invoke() }
        // Grow only when needed, so indexing completion does not continually reflow the viewport.
        updateLogicalStarts()
        reserveLineNumberWidth((number ?: 1L) + logicalStarts.size - 1)
        invalidate()
    }

    fun reserveLineNumberWidth(lastLine: Long) {
        gutterDigits = maxOf(gutterDigits, lastLine.coerceAtLeast(1).toString().length)
        val desired = numberPaint.measureText("9".repeat(gutterDigits)).toInt() + dp(12)
        if (lineNumbers && desired > gutterWidth) {
            val atEnd = windowEnd >= documentSize && offsetY >= maxOffsetY() - 1f
            val anchor = viewportAnchor()
            gutterWidth = desired; layoutDirty = true
            page?.let { p ->
                val l = ensureLayout()
                offsetY = if (atEnd) maxOffsetY() else
                    (l.getLineTop(l.getLineForOffset(p.indexAt(anchor.first))) - anchor.second).coerceIn(0f, maxOffsetY())
            }
        }
        invalidate()
    }

    /** Logical starts are bounded by the current Editable, never the whole document. */
    private fun updateLogicalStarts() {
        if (!numbersDirty) return
        val starts = IntArray(1 + text.count { it == '\n' })
        var next = 1
        for (i in text.indices) if (text[i] == '\n') starts[next++] = i + 1
        logicalStarts = starts; numbersDirty = false
    }
    internal fun visibleLineLabels(): List<Pair<Int, String>> {
        if (!lineNumbers) return emptyList()
        val l = ensureLayout(); updateLogicalStarts()
        val first = l.getLineForVertical(offsetY.toInt())
        val last = l.getLineForVertical((offsetY + height - paddingTop - paddingBottom).toInt().coerceAtLeast(0))
        val labels = (first..last).mapNotNull { row ->
            val start = l.getLineStart(row)
            val logical = logicalStarts.binarySearch(start)
            if (logical < 0 || (wrap && logical == 0 && !firstStartsLine && firstLineNumber != null)) null
            else row to ((firstLineNumber ?: following?.firstNumber)?.let { (it + logical).toString() } ?: "…")
        }
        val data = following ?: return labels
        val tops = followingTops(l)
        return labels + data.rows.indices.mapNotNull { index ->
            val row = index + 1
            if (row < l.lineCount || tops[row] > offsetY + height - paddingTop - paddingBottom ||
                tops[row] + followingLayouts[index].height < offsetY) null
            else row to ((firstLineNumber ?: data.firstNumber)?.let { (it + row).toString() } ?: "…")
        }
    }

    private fun clearFollowingRows() {
        following = null; followingLayouts = emptyList(); followingDrawings = emptyList()
        prefixLayout = null; prefixDrawing.clear()
    }
    internal val needsFollowingRows: Boolean get() = !wrap && !composing && page != null && following == null &&
        (windowStart > bom || windowEnd < documentSize) &&
        (lineStartViewport || ensureLayout().height < height + ensureLayout().getLineBottom(0))
    internal val followingRowCount: Int get() = ((height - paddingTop - paddingBottom) /
        ensureLayout().getLineBottom(0).coerceAtLeast(1) + 3).coerceIn(2, 128)
    internal fun applyFollowingRows(expectedGeneration: Long, rows: FollowingRows): Boolean {
        if (wrap || composing || !flush() || generation != expectedGeneration) return false
        installFollowingRows(rows)
        offsetY = offsetY.coerceIn(0f, maxOffsetY())
        invalidate(); onViewportChanged?.invoke()
        return true
    }
    private fun installFollowingRows(rows: FollowingRows, previous: List<SyntaxSource> = emptyList()) {
        val syntax = syntaxSources() + previous
        fun layout(window: TextWindow, partialStart: Boolean): StaticLayout {
            val sample = SpannableStringBuilder(window.text)
            if (syntax.isNotEmpty()) reuseSyntax(window, sample, WindowHighlightPolicy(sample, partialStart), syntax)
            return buildTextLayout(sample, noWrapWidth, false)
        }
        following = rows
        prefixLayout = rows.prefix?.let { layout(it, partialStart = false) }
        prefixDrawing.clear()
        followingLayouts = rows.rows.map { layout(it.window, partialStart = it.window.start > it.range.start) }
        followingDrawings = rows.rows.map { TextDrawingCache() }
        onHighlightPolicyChanged?.invoke()
    }
    private fun followingTops(l: Layout): IntArray {
        val data = following ?: return intArrayOf(0)
        val tops = IntArray(data.rows.size + 2)
        for (row in 0..data.rows.size) {
            val rowHeight = if (row < l.lineCount) l.getLineBottom(row) - l.getLineTop(row)
                else followingLayouts[row - 1].height
            tops[row + 1] = tops[row] + rowHeight
        }
        return tops
    }
    private fun displayHeight(): Int {
        val l = ensureLayout()
        return if (following == null) l.height else maxOf(l.height, followingTops(l).last())
    }
    private fun displayBaseline(l: Layout, row: Int): Int = if (row < l.lineCount) l.getLineBaseline(row)
        else followingTops(l)[row] + followingLayouts[row - 1].getLineBaseline(0)
    private fun followingOffset(index: Int): Float {
        val data = following ?: return offsetX
        val row = data.rows[index]
        val p = page ?: return offsetX
        val l = ensureLayout()
        val firstEnd = boundary(p, l.getLineEnd(0))
        val bytes = (p.byteAt(firstEnd) - p.start).coerceAtLeast(1)
        val perByte = horizontalWidths.getOrElse(0) { 0f } / bytes
        val primaryColumn = if (lineStartViewport) 0L else p.start - data.owner.start
        val rowColumn = row.window.start - row.range.start
        return offsetX + ((primaryColumn - rowColumn).toDouble() * perByte).toFloat()
    }
    private fun isSupplementary(index: Int): Boolean = following?.rows?.get(index)?.range?.start?.let { it >= windowEnd } == true
    private data class IndependentRow(val row: FollowingRow, val layout: StaticLayout,
        val drawing: TextDrawingCache, val top: Int, val horizontal: Float)
    private fun independentRows(): List<IndependentRow> {
        val data = following ?: return emptyList()
        val l = ensureLayout(); val tops = followingTops(l)
        return buildList {
            val prefix = data.prefix; val prefixText = prefixLayout
            if (lineStartViewport && prefix != null && prefixText != null)
                add(IndependentRow(FollowingRow(data.owner, prefix), prefixText, prefixDrawing, 0, offsetX))
            for (index in data.rows.indices) if (isSupplementary(index))
                add(IndependentRow(data.rows[index], followingLayouts[index], followingDrawings[index],
                    tops[index + 1], followingOffset(index)))
        }
    }
    private fun drawFollowingRows(canvas: Canvas) {
        val selected = selectedBytes
        for (sample in independentRows()) {
            val row = sample.row; val rowLayout = sample.layout
            val top = paddingTop + sample.top - offsetY
            if (top > height - paddingBottom || top + rowLayout.height < paddingTop) continue
            canvas.save()
            canvas.clipRect(textLeft, paddingTop, textRight, height - paddingBottom)
            canvas.translate(textLeft - sample.horizontal, top)
            drawSearchHighlights(canvas, row.window, rowLayout, (offsetY - sample.top).toInt(), (offsetY + height - sample.top).toInt(), sample.horizontal)
            if (selected != null && selected.first < row.window.end && selected.second > row.window.start) {
                val start = row.window.indexAt(selected.first)
                val end = row.window.indexAt(selected.second)
                path.reset(); rowLayout.getSelectionPath(start, end, path)
                decoration.color = 0x665A9EFF; canvas.drawPath(path, decoration)
                drawSelectedWhitespace(canvas, rowLayout, start, end, 0, rowLayout.height, sample.horizontal)
            }
            sample.drawing.draw(canvas, rowLayout, 0, rowLayout.height)
            canvas.restore()
        }
    }
    private data class FollowingHit(val sample: IndependentRow, val index: Int) {
        val row: FollowingRow get() = sample.row
    }
    private fun followingHit(x: Float, y: Float): FollowingHit? {
        val vertical = y - paddingTop + offsetY
        for (sample in independentRows()) {
            if (vertical < sample.top || vertical >= sample.top + sample.layout.height) continue
            val at = boundary(sample.row.window, sample.layout.getOffsetForHorizontal(0, x - textLeft + sample.horizontal))
            return FollowingHit(sample, at)
        }
        return null
    }

    private val noWrapWidth = 1_000_000
    private class RtlViewportMargin(width: Int) : LeadingMarginSpan.Standard(width)
    private class TabWidth(val width: Int) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int,
            fm: Paint.FontMetricsInt?): Int = width

        override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float,
            top: Int, y: Int, bottom: Int, paint: Paint) = Unit
    }

    private fun Layout.horizontalLineWidth(line: Int): Float {
        val margin = (text as? Spanned)?.takeIf { getParagraphDirection(line) < 0 }
            ?.getSpans(getLineStart(line), getLineEnd(line), RtlViewportMargin::class.java)
            ?.firstOrNull()?.getLeadingMargin(true) ?: 0
        return (getLineWidth(line) - margin).coerceAtLeast(0f)
    }

    private fun buildTextLayout(content: SpannableStringBuilder, layoutWidth: Int, wrapped: Boolean): StaticLayout {
        val firstTab = content.indexOf('\t')
        val tabWidth = kotlin.math.round(paint.measureText("  ")).toInt()
        val covered = if (firstTab >= 0) BooleanArray(content.length) else null
        for (span in content.getSpans(0, content.length, TabWidth::class.java)) {
            val index = content.getSpanStart(span)
            if (covered != null && span.width == tabWidth && content.getSpanEnd(span) == index + 1 &&
                content.getOrNull(index) == '\t' && !covered[index]) {
                covered[index] = true
            } else {
                content.removeSpan(span)
            }
        }
        if (covered != null) {
            for (index in firstTab until content.length) {
                if (content[index] == '\t' && !covered[index])
                    content.setSpan(TabWidth(tabWidth), index, index + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // An unwrapped layout uses a wide canvas. Anchor RTL paragraphs to the visible
        // viewport, or to their own width when longer, so their glyphs remain scrollable.
        for (margin in content.getSpans(0, content.length, RtlViewportMargin::class.java)) content.removeSpan(margin)
        val direction = TextDirectionHeuristics.FIRSTSTRONG_LTR
        if (!wrapped && TextDirectionHeuristics.ANYRTL_LTR.isRtl(content, 0, content.length)) {
            var start = 0
            while (start < content.length) {
                val end = content.indexOf('\n', start).let { if (it < 0) content.length else it + 1 }
                if (direction.isRtl(content, start, end - start)) {
                    val measured = kotlin.math.ceil(Layout.getDesiredWidth(content, start, end, paint)).toInt()
                    val lineWidth = maxOf(textRight - textLeft, measured + 1).coerceIn(1, layoutWidth)
                    content.setSpan(RtlViewportMargin(layoutWidth - lineWidth), start, end, Spanned.SPAN_PARAGRAPH)
                }
                start = end
            }
        }
        return StaticLayout.Builder.obtain(content, 0, content.length, paint, layoutWidth)
            .setTextDirection(direction)
            .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build()
    }

    private fun ensureLayout(): StaticLayout {
        val width = if (wrap) (textRight - textLeft).coerceAtLeast(1) else noWrapWidth
        if (layoutDirty || layout == null || layout!!.width != width) {
            textDrawing.clear()
            caretLayout = null
            layout = buildTextLayout(text, width, wrap)
            horizontalWidths = if (wrap) FloatArray(0) else FloatArray(layout!!.lineCount) { layout!!.horizontalLineWidth(it) }
            horizontalExtent = horizontalWidths.maxOrNull() ?: 0f
            layoutDirty = false
            val displayed = if (following == null) layout!!.height else maxOf(layout!!.height, followingTops(layout!!).last())
            offsetY = offsetY.coerceIn(0f, (displayed - height + paddingTop + paddingBottom).coerceAtLeast(0).toFloat())
        }
        return layout!!
    }

    private fun caretHorizontal(l: Layout, index: Int): Float {
        if (caretLayout !== l || caretIndex != index) {
            caretX = l.getPrimaryHorizontal(index)
            caretLayout = l; caretIndex = index
        }
        return caretX
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // A keyboard resize must keep a visible editing caret above the new bottom edge.
        // Preserve explicit scrolling when the user has already moved away from that caret.
        if (h < oldh && editable && hasFocus() && detachedCaret == null && !hasSelection) {
            layout?.let { previous ->
                val end = Selection.getSelectionEnd(text).coerceIn(0, text.length)
                val line = previous.getLineForOffset(end)
                if (previous.getLineBottom(line) > offsetY &&
                    previous.getLineTop(line) < offsetY + oldh - paddingTop - paddingBottom) {
                    stopScrolling()
                    reveal = true
                }
            }
        }
        if (w != oldw && following != null) clearFollowingRows()
        layoutDirty = true
        invalidate()
    }
    private fun drawSelectedWhitespace(canvas: Canvas, layout: Layout, start: Int, end: Int,
        top: Int, bottom: Int, horizontal: Float) {
        val value = layout.text
        val right = horizontal + textRight - textLeft
        val markerSize = paint.textSize * 0.25f
        val first = layout.getLineForVertical(top)
        val last = layout.getLineForVertical(bottom)
        decoration.color = whitespaceColor
        decoration.strokeWidth = (markerSize * 0.25f).coerceAtLeast(1f)
        for (line in first..last) {
            val lineStart = layout.getLineStart(line)
            val lineEnd = layout.getLineEnd(line)
            var from = maxOf(start, lineStart)
            var to = minOf(end, lineEnd)
            if (from >= to) continue
            // A visual slice is a contiguous range only on a unidirectional LTR row.
            if (!wrap && layout.getParagraphDirection(line) > 0 &&
                (lineStart until lineEnd).none { layout.isRtlCharAt(it) }) {
                from = maxOf(from, layout.getOffsetForHorizontal(line, horizontal) - 1)
                to = minOf(to, layout.getOffsetForHorizontal(line, right) + 1)
            }
            val y = (layout.getLineTop(line) + layout.getLineBottom(line)) * 0.5f
            for (index in from until to) {
                val char = value[index]
                if (char != ' ' && char != '\t') continue
                val x = endpointHorizontal(layout, index, true, value)
                val next = if (layout.getLineForOffset(index + 1) == line) {
                    endpointHorizontal(layout, index + 1, false, value)
                } else {
                    // The next caret belongs to the next visual line.
                    x + (if (layout.isRtlCharAt(index)) -1 else 1) * paint.measureText(if (char == '\t') "  " else " ")
                }
                val center = (x + next) * 0.5f
                if (center < horizontal - markerSize || center > right + markerSize) continue
                if (char == ' ') {
                    canvas.drawCircle(center, y, (markerSize * 0.28f).coerceAtLeast(1f), decoration)
                } else {
                    val half = minOf(markerSize, kotlin.math.abs(next - x) * 0.4f)
                    val direction = if (next < x) -1 else 1
                    val tip = center + half * direction
                    val shoulder = tip - half * direction
                    canvas.drawLine(center - half * direction, y, tip, y, decoration)
                    canvas.drawLine(shoulder, y - half * 0.6f, tip, y, decoration)
                    canvas.drawLine(shoulder, y + half * 0.6f, tip, y, decoration)
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = ensureLayout()
        canvas.save()
        canvas.clipRect(textLeft, paddingTop, textRight, height - paddingBottom)
        canvas.translate(textLeft - offsetX, paddingTop - offsetY)
        val start = Selection.getSelectionStart(text).coerceAtLeast(0)
        val end = Selection.getSelectionEnd(text).coerceAtLeast(0)
        if (reveal) {
            val line = l.getLineForOffset(end)
            if (!wrap) lineStartViewport = line > 0 && windowStart > bom && !firstStartsLine
            val top = l.getLineTop(line).toFloat(); val bottom = l.getLineBottom(line).toFloat()
            val available = (height - paddingTop - paddingBottom).coerceAtLeast(1)
            if (centerJump) {
                offsetY = ((top + bottom - available) / 2).coerceIn(0f, (l.height - available).coerceAtLeast(0).toFloat())
                centerJump = false
            }
            if (top < offsetY) offsetY = top
            if (bottom > offsetY + available) offsetY = (bottom - available).coerceAtLeast(0f)
            if (!wrap) {
                val x = caretHorizontal(l, end)
                val horizontal = (textRight - textLeft - dp(3)).coerceAtLeast(1)
                if (x < offsetX) offsetX = x
                if (x > offsetX + horizontal) offsetX = x - horizontal
            }
            reveal = false
            canvas.restore()
            canvas.save()
            canvas.clipRect(textLeft, paddingTop, textRight, height - paddingBottom)
            canvas.translate(textLeft - offsetX, paddingTop - offsetY)
        }
        canvas.save()
        if (android.os.SystemClock.uptimeMillis() < jumpUntil) {
            val row = l.getLineForOffset(end)
            canvas.drawRect(offsetX, l.getLineTop(row).toFloat(), offsetX + width, l.getLineBottom(row).toFloat(),
                android.graphics.Paint().apply { color = 0x3577AFFF })
        }
        if (lineStartViewport) canvas.clipRect(0, l.getLineBottom(0), l.width, l.height)
        page?.let { drawSearchHighlights(canvas, it, l, offsetY.toInt(), (offsetY + height - paddingTop - paddingBottom).toInt(), offsetX) }
        if (start != end) {
            val from = minOf(start, end)
            val to = maxOf(start, end)
            path.reset(); l.getSelectionPath(from, to, path)
            decoration.color = 0x665A9EFF; canvas.drawPath(path, decoration)
            drawSelectedWhitespace(canvas, l, from, to, offsetY.toInt(),
                (offsetY + height - paddingTop - paddingBottom).toInt(), offsetX)
        }
        if (!wrap && horizontalExtent > (textRight - textLeft).coerceAtLeast(1) * 2) {
            textDrawing.draw(canvas, l, offsetY.toInt(), (offsetY + height - paddingTop - paddingBottom).toInt())
        } else l.draw(canvas)
        removeCallbacks(redrawCaret)
        if (page != null && start == end && !hasSelection && editable && hasFocus() && detachedCaret == null) {
            val elapsed = SystemClock.uptimeMillis() - caretBlinkStart
            if (hasWindowFocus() && isShown) postDelayed(redrawCaret, CARET_BLINK_MS - elapsed % CARET_BLINK_MS)
            if (!hasWindowFocus() || elapsed / CARET_BLINK_MS % 2 == 0L) {
                val line = l.getLineForOffset(end)
                val x = caretHorizontal(l, end)
                decoration.color = paint.color; decoration.strokeWidth = dp(2).toFloat().coerceAtLeast(1f)
                canvas.drawLine(x, l.getLineTop(line).toFloat(), x, l.getLineBottom(line).toFloat(), decoration)
            }
        }
        canvas.restore()
        canvas.restore()
        drawFollowingRows(canvas)
        if (lineNumbers) {
            val divider = (if (gutterOnRight) textRight + dp(5) else textLeft - dp(5)).toFloat()
            val labelX = if (gutterOnRight) width - paddingRight - dp(2) else textLeft - dp(10)
            canvas.save()
            canvas.clipRect(if (gutterOnRight) textRight + dp(4) else paddingLeft, paddingTop,
                if (gutterOnRight) width - paddingRight else textLeft - dp(4), height - paddingBottom)
            for ((row, label) in visibleLineLabels()) {
                canvas.drawText(label, labelX.toFloat(), paddingTop + displayBaseline(l, row) - offsetY, numberPaint)
            }
            canvas.restore()
            decoration.color = paint.color; decoration.alpha = 35; decoration.strokeWidth = dp(1).toFloat().coerceAtLeast(1f)
            canvas.drawLine(divider, paddingTop.toFloat(), divider, (height - paddingBottom).toFloat(), decoration)
            decoration.alpha = 255
        }
        decoration.color = 0xFF5A9EFF.toInt()
        for (handle in selectionHandles()) {
            val radius = dp(8).toFloat()
            path.reset(); path.moveTo(handle.tipX, handle.tipY)
            path.lineTo(handle.x - radius, handle.y); path.lineTo(handle.x + radius, handle.y); path.close()
            canvas.drawPath(path, decoration)
            canvas.drawCircle(handle.x, handle.y, radius, decoration)
        }
        onViewportChanged?.invoke()
    }

    private fun hit(x: Float, y: Float): Int {
        val l = ensureLayout()
        val line = l.getLineForVertical((y - paddingTop + offsetY).toInt().coerceAtLeast(0))
        val index = l.getOffsetForHorizontal(line, x - textLeft + offsetX)
        return page?.let { boundary(it, index) } ?: 0
    }
    private fun boundary(p: TextWindow, index: Int): Int {
        var at = index.coerceIn(0, p.text.length)
        while (at > 0 && !p.isBoundary(at)) at--
        return at
    }

    private val scrollAxis = ScrollAxisLock(ViewConfiguration.get(context).scaledTouchSlop)

    private var shiftAtTouchDown = false
    private fun shiftHeld(event: MotionEvent) =
        editable && KeyEvent.metaStateHasModifiers(
            (quickModifiers or event.metaState) and KeyEvent.META_SHIFT_MASK, KeyEvent.META_SHIFT_ON)

    private val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scrollAxis.reset()
            scroller.forceFinished(true)
            return true
        }
        override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
            if (!finishComposition()) return false
            val extend = shiftAtTouchDown || shiftHeld(e)
            val fixed = selectionAnchor
            mode?.finish(); requestFocus()
            detachedCaret = null
            val extra = followingHit(e.x, e.y)
            val window = page
            if (extend && window != null) {
                val target = extra?.let { it.row.window.byteAt(it.index) } ?: window.byteAt(hit(e.x, e.y))
                selectDocument(fixed, target)
                if (hasSelection) showActions()
            } else if (extra != null) {
                val at = extra.row.window.byteAt(extra.index)
                selectDocument(at, at); onRevealCaret?.invoke(at)
            } else selectLocal(hit(e.x, e.y))
            notifyIme(revealCaret = false); onViewportChanged?.invoke()
            if (editable) (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(this@LargeTextView, InputMethodManager.SHOW_IMPLICIT)
            performClick(); return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val axis = if (wrap) ScrollAxisLock.Axis.VERTICAL else scrollAxis.update(dx, dy)
            when (axis) {
                ScrollAxisLock.Axis.VERTICAL -> scrollViewport(0f, dy)
                ScrollAxisLock.Axis.HORIZONTAL -> scrollViewport(dx, 0f)
                null -> Unit
            }
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (selecting) return false
            val axis = if (wrap) ScrollAxisLock.Axis.VERTICAL else scrollAxis.axis ?: return false
            val vx = if (axis == ScrollAxisLock.Axis.HORIZONTAL) -velocityX.toInt() else 0
            val vy = if (axis == ScrollAxisLock.Axis.VERTICAL) -velocityY.toInt() else 0
            flingX = 0; flingY = 0
            scroller.fling(0, 0, vx, vy, -10000000, 10000000, -10000000, 10000000)
            postInvalidateOnAnimation(); return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (!selecting && !shiftAtTouchDown) beginWordSelection(e, asciiWords = true)
        }
        override fun onDoubleTap(e: MotionEvent) = true
        override fun onDoubleTapEvent(e: MotionEvent): Boolean {
            // onDoubleTap receives the first DOWN; use the actual second DOWN for its position.
            if (e.actionMasked == MotionEvent.ACTION_DOWN) return beginWordSelection(e)
            return true
        }
    }
    private val gestures = GestureDetector(context, gestureListener)

    private fun wordRange(value: CharSequence, at: Int, asciiWords: Boolean): Pair<Int, Int> {
        if (asciiWords) {
            val boundaries = BreakIterator.getCharacterInstance()
            boundaries.setText(value.toString())
            var end = boundaries.following(at)
            var start = boundaries.previous()

            fun isAsciiWordCharacter(from: Int, to: Int): Boolean {
                if (to != from + 1) return false
                val ch = value[from]
                return ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'
            }

            if (isAsciiWordCharacter(start, end)) {
                while (start > 0) {
                    val previous = boundaries.preceding(start)
                    if (!isAsciiWordCharacter(previous, start)) break
                    start = previous
                }
                while (end < value.length) {
                    val next = boundaries.following(end)
                    if (!isAsciiWordCharacter(end, next)) break
                    end = next
                }
            }
            return start to end
        }

        fun kind(index: Int): Int {
            val cp = Character.codePointAt(value, index)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) return 0
            return if (cp < 128 && "`~!@#\$%^&*()-=+[{]}\\|;:'\",.<>/?".indexOf(cp.toChar()) >= 0) 1 else 2
        }
        val category = kind(at)
        var start = at; var end = Character.offsetByCodePoints(value, at, 1)
        while (start > 0) {
            val previous = Character.offsetByCodePoints(value, start, -1)
            if (kind(previous) != category) break
            start = previous
        }
        while (end < value.length && kind(end) == category) end = Character.offsetByCodePoints(value, end, 1)
        return start to end
    }
    private fun beginFollowingWord(hit: FollowingHit, event: MotionEvent, asciiWords: Boolean): Boolean {
        val window = hit.row.window
        if (!globalSelectionEnabled || window.text.isEmpty()) return false
        var at = hit.index.coerceAtMost(window.text.lastIndex).let {
            if (!window.isBoundary(it)) it - 1 else it
        }
        if (at > 0) {
            val l = hit.sample.layout
            val right = endpointHorizontal(l, at, false, window.text)
            var previous = Character.offsetByCodePoints(window.text, at, -1)
            while (previous > 0 && kotlin.math.abs(endpointHorizontal(l, previous, true, window.text) - right) < 0.01f)
                previous = Character.offsetByCodePoints(window.text, previous, -1)
            val left = endpointHorizontal(l, previous, true, window.text)
            val x = event.x - textLeft + hit.sample.horizontal
            if (x > minOf(left, right) && x < maxOf(left, right)) at = previous
        }
        val (start, end) = wordRange(window.text, at, asciiWords)
        wordDocumentStart = window.byteAt(start); wordDocumentEnd = window.byteAt(end)
        selectDocument(wordDocumentStart, wordDocumentEnd)
        requestFocus(); selecting = true; handleGesture = false
        selectionPointer = event.getPointerId(0); anchor = 0; dragIndex = 0; wordStart = 0; wordEnd = 0
        gestureAnchor = wordDocumentStart
        dragX = event.x; dragY = event.y; dragOffsetX = 0f; dragOffsetY = 0f
        selectionTouchX = event.x; selectionTouchY = event.y; wordDragStarted = false
        parent?.requestDisallowInterceptTouchEvent(true)
        notifyIme(revealCaret = false); showActions(); onViewportChanged?.invoke(); invalidate()
        return true
    }

    /** Code-editor word boundaries, shared by long press and double tap. */
    private fun beginWordSelection(e: MotionEvent, asciiWords: Boolean = false): Boolean {
        if (!finishComposition() || text.isEmpty()) return false
        followingHit(e.x, e.y)?.let { return beginFollowingWord(it, e, asciiWords) }
        requestFocus(); detachedCaret = null
        var at = hit(e.x, e.y)
        // Caret hit testing rounds to the nearest boundary. Choose the preceding glyph
        // when it actually contains the finger, so right halves of words/spaces agree.
        if (at > 0) {
            val l = ensureLayout()
            val line = l.getLineForVertical((e.y - paddingTop + offsetY).toInt().coerceAtLeast(0))
            val right = endpointHorizontal(l, at, false)
            var previous = Character.offsetByCodePoints(text, at, -1)
            // Zero-advance marks share their base glyph. Walk back to its visible
            // edge using the same layout that draws it, without copying the window.
            while (previous > l.getLineStart(line) && l.getLineForOffset(previous) == line &&
                kotlin.math.abs(endpointHorizontal(l, previous, true) - right) < 0.01f) {
                previous = Character.offsetByCodePoints(text, previous, -1)
            }
            if (l.getLineForOffset(previous) == line) {
                val left = endpointHorizontal(l, previous, true)
                val x = e.x - textLeft + offsetX
                if (x > minOf(left, right) && x < maxOf(left, right)) at = previous
            }
        }
        at = at.coerceAtMost(text.length - 1)
        if (at > 0 && Character.isLowSurrogate(text[at]) && Character.isHighSurrogate(text[at - 1])) at--
        val (start, end) = wordRange(text, at, asciiWords)
        anchor = start
        selectLocal( start, end)
        selecting = true; handleGesture = false; selectionPointer = e.getPointerId(0); dragIndex = end
        dragX = e.x; dragY = e.y; dragOffsetX = 0f; dragOffsetY = 0f
        wordStart = start; wordEnd = end
        wordDocumentStart = page!!.byteAt(start); wordDocumentEnd = page!!.byteAt(end)
        gestureAnchor = wordDocumentStart
        selectionTouchX = e.x; selectionTouchY = e.y; wordDragStarted = false
        parent?.requestDisallowInterceptTouchEvent(true)
        notifyIme(revealCaret = false); showActions(); onViewportChanged?.invoke(); invalidate()
        return true
    }
    internal data class SelectionHandle(val start: Boolean, val x: Float, val y: Float, val tipX: Float, val tipY: Float)

    /** Handles are view coordinates, separate from the clipped/translated text canvas. */
    internal fun selectionHandles(): List<SelectionHandle> {
        if (page == null || detachedCaret != null) return emptyList()
        val p = page ?: return emptyList()
        val range = documentRange()
        val a = p.indexAt(range.first); val b = p.indexAt(range.second)
        if (range.first == range.second) return emptyList()
        val l = ensureLayout()
        return listOf(true to minOf(a, b), false to maxOf(a, b)).mapNotNull { (start, index) ->
            val position = if (start) minOf(range.first, range.second) else maxOf(range.first, range.second)
            if (position !in p.start..p.end) return@mapNotNull null
            val line = l.getLineForOffset(index)
            if (lineStartViewport && line == 0) return@mapNotNull null
            val rtl = l.isRtlCharAt(if (start) index.coerceAtMost(text.lastIndex) else (index - 1).coerceAtLeast(0))
            val horizontal = endpointHorizontal(l, index, start)
            val x = textLeft + horizontal - offsetX
            val top = paddingTop + l.getLineTop(line) - offsetY
            val bottom = paddingTop + l.getLineBottom(line) - offsetY
            if (bottom < paddingTop || top > height - paddingBottom || x < textLeft || x > textRight) null
            else {
                val direction = if (start != rtl) -1 else 1
                SelectionHandle(start, x + direction * dp(8), bottom + dp(8), x, bottom)
            }
        } + followingSelectionHandles()
    }

    private fun followingSelectionHandles(): List<SelectionHandle> {
        val selected = selectedBytes ?: return emptyList()
        return independentRows().flatMap { sample ->
            val row = sample.row; val l = sample.layout
            listOf(true to selected.first, false to selected.second).mapNotNull { (start, position) ->
                if (position !in row.window.start..row.window.end) return@mapNotNull null
                val at = row.window.indexAt(position)
                val x = textLeft + endpointHorizontal(l, at, start, row.window.text) - sample.horizontal
                val bottom = paddingTop + sample.top + l.getLineBottom(0) - offsetY
                if (bottom < paddingTop || bottom > height - paddingBottom || x < textLeft || x > textRight) null
                else {
                    val rtl = row.window.text.isNotEmpty() && l.isRtlCharAt((if (start) at else at - 1).coerceIn(0, row.window.text.lastIndex))
                    SelectionHandle(start, x + (if (start != rtl) -1 else 1) * dp(8), bottom + dp(8), x, bottom)
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) { endSelectionGesture(); return false }
        scaleGesture.onTouchEvent(event)
        if (event.pointerCount > 1 || scaleGesture.isInProgress) {
            endSelectionGesture()
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            gestures.onTouchEvent(cancel); cancel.recycle(); return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            shiftAtTouchDown = shiftHeld(event)
            gestures.setOnDoubleTapListener(gestureListener.takeUnless { shiftAtTouchDown })
            val handle = selectionHandles().takeUnless { shiftAtTouchDown }?.minByOrNull { (it.x - event.x) * (it.x - event.x) + (it.y - event.y) * (it.y - event.y) }
                ?.takeIf { kotlin.math.abs(it.x - event.x) <= dp(24) && kotlin.math.abs(it.y - event.y) <= dp(24) }
            if (handle != null && finishComposition()) {
                requestFocus(); stopScrolling(); detachedCaret = null
                anchor = if (handle.start) maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                    else minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                val range = selectedBytes!!
                gestureAnchor = if (handle.start) range.second else range.first
                dragIndex = if (handle.start) minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                    else maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                selecting = true; handleGesture = true; selectionPointer = event.getPointerId(0)
                dragOffsetX = handle.tipX - event.x; dragOffsetY = handle.tipY - event.y - 1f
                dragX = event.x; dragY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
                mode?.hide(200)
                return true
            }
        }
        if (selecting) {
            val index = event.findPointerIndex(selectionPointer)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> if (index >= 0) {
                    dragX = event.getX(index); dragY = event.getY(index)
                    if (!handleGesture && !wordDragStarted) {
                        val dx = dragX - selectionTouchX; val dy = dragY - selectionTouchY
                        val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                        if (dx * dx + dy * dy <= slop * slop) return true
                        wordDragStarted = true
                    }
                    updateDraggedSelection()
                    if (!selectionScrollPosted) { selectionScrollPosted = true; postOnAnimation(selectionScroll) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!handleGesture) gestures.onTouchEvent(event)
                    endSelectionGesture()
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        showActions(); mode?.invalidateContentRect(); notifyIme(revealCaret = false)
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == selectionPointer) {
                    val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                    if (!handleGesture) gestures.onTouchEvent(cancel)
                    cancel.recycle(); endSelectionGesture()
                }
            }
            return true
        }
        return gestures.onTouchEvent(event) || super.onTouchEvent(event)
    }

    private fun updateDraggedSelection() {
        val hitIndex = dragHit(dragX + dragOffsetX, dragY + dragOffsetY)
        dragIndex = hitIndex
        if (!handleGesture) {
            // MOVE events also arrive for a stationary long press. Keep the original
            // token intact; dragging outside extends from its opposite edge. Handles
            // remain independent so an intentional handle drag can shorten the range.
            anchor = if (dragIndex < wordStart) wordEnd else wordStart
            if (dragIndex in wordStart..wordEnd) dragIndex = wordEnd
        }
        if (globalSelectionEnabled) {
            val p = page ?: return
            val extra = followingHit(dragX + dragOffsetX, dragY + dragOffsetY)
            val next = extra?.row?.window?.byteAt(extra.index) ?: p.byteAt(boundary(p, hitIndex))
            val end = if (!handleGesture && next in wordDocumentStart..wordDocumentEnd) wordDocumentEnd else next
            if (!handleGesture) gestureAnchor = if (next < wordDocumentStart) wordDocumentEnd else wordDocumentStart
            selectDocument(gestureAnchor, end)
            anchor = p.indexAt(gestureAnchor)
        } else selectLocal(anchor.coerceIn(0, text.length), dragIndex)
        mode?.hide(200); mode?.invalidateContentRect()
        notifyIme(revealCaret = false); onViewportChanged?.invoke()
    }
    private fun endpointHorizontal(l: Layout, index: Int, start: Boolean, value: CharSequence = text): Float {
        val line = l.getLineForOffset(index)
        val rtl = l.isRtlCharAt(if (start) index.coerceAtMost(value.lastIndex) else (index - 1).coerceAtLeast(0))
        return if (rtl == (l.getParagraphDirection(line) < 0)) l.getPrimaryHorizontal(index) else l.getSecondaryHorizontal(index)
    }

    /** Native hit testing prefers paragraph carets. A bidi boundary also has a selection-side
     * position. Consider a bounded set of nearby visual/logical candidates, preserving the
     * moving endpoint on equal-position ties; never scan every character of a long line.
     */
    private fun dragHit(x: Float, y: Float): Int {
        val native = hit(x, y)
        val l = ensureLayout()
        val line = l.getLineForVertical((y - paddingTop + offsetY).toInt().coerceAtLeast(0))
        fun rtl(at: Int) = text.isNotEmpty() && l.isRtlCharAt(at.coerceIn(0, text.lastIndex))
        if (l.getParagraphDirection(line) > 0 && !rtl(dragIndex) && !rtl(native) && !rtl(native - 1)) return native
        val candidates = linkedSetOf<Int>()
        for (at in intArrayOf(native, dragIndex, anchor, l.getOffsetToLeftOf(native), l.getOffsetToRightOf(native))) {
            if (at !in 0..text.length) continue
            candidates.add(at)
            if (at > 0) candidates.add(Character.offsetByCodePoints(text, at, -1))
            if (at < text.length) candidates.add(Character.offsetByCodePoints(text, at, 1))
        }
        val target = x - textLeft + offsetX
        var best = native; var distance = Float.POSITIVE_INFINITY
        for (at in candidates) {
            if (at !in l.getLineStart(line)..l.getLineEnd(line) || page?.isBoundary(at) != true) continue
            val delta = if (at == anchor) minOf(kotlin.math.abs(l.getPrimaryHorizontal(at) - target),
                kotlin.math.abs(l.getSecondaryHorizontal(at) - target))
                else kotlin.math.abs(endpointHorizontal(l, at, at < anchor) - target)
            if (delta < distance - 0.25f || (kotlin.math.abs(delta - distance) <= 0.25f &&
                    kotlin.math.abs(at - dragIndex) < kotlin.math.abs(best - dragIndex))) {
                best = at; distance = delta
            }
        }
        return best
    }
    private val selectionScroll = object : Runnable {
        override fun run() {
            selectionScrollPosted = false
            if (!selecting || !isEnabled || !isAttachedToWindow) return
            fun speed(value: Float, low: Int, high: Int): Float {
                val edge = dp(24).toFloat()
                return when {
                    value < low + edge -> -((low + edge - value) / 3).coerceIn(1f, dp(24).toFloat())
                    value > high - edge -> ((value - high + edge) / 3).coerceIn(1f, dp(24).toFloat())
                    else -> 0f
                }
            }
            val dx = if (wrap) 0f else speed(dragX, textLeft, textRight)
            val dy = speed(dragY, paddingTop, height - paddingBottom)
            val oldX = offsetX; val oldY = offsetY
            if (dx != 0f || dy != 0f) {
                scrollViewport(dx, dy) // selecting prevents loading another byte window
                updateDraggedSelection()
                if (oldX != offsetX || oldY != offsetY) {
                    selectionScrollPosted = true; postOnAnimation(this)
                }
            }
        }
    }
    private fun endSelectionGesture() {
        selecting = false; selectionPointer = -1
        removeCallbacks(selectionScroll); selectionScrollPosted = false
        parent?.requestDisallowInterceptTouchEvent(false)
    }
    private fun resetCaretBlink() {
        removeCallbacks(redrawCaret)
        caretBlinkStart = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        resetCaretBlink()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        resetCaretBlink()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(redrawCaret)
        endSelectionGesture(); mode?.finish(); removeCallbacks(flushTask); textDrawing.clear()
        super.onDetachedFromWindow()
    }
    override fun performClick(): Boolean { super.performClick(); return true }

    private fun showActions() {
        if (mode != null) { mode?.invalidate(); mode?.invalidateContentRect(); return }
        mode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, android.R.id.copy, 0, android.R.string.copy)
                if (globalSelectionEnabled) menu.add(0, R.id.web_search, 10, R.string.web_search)
                if (editable) { menu.add(0, android.R.id.cut, 1, android.R.string.cut); menu.add(0, android.R.id.paste, 2, android.R.string.paste) }
                menu.add(0, android.R.id.selectAll, 3, if (globalSelectionEnabled || windowStart <= bom && windowEnd >= documentSize)
                    android.R.string.selectAll else R.string.editor_select_window)
                onSelectionMenu?.invoke(menu) { mode.finish() }
                return true
            }
            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                action(item.itemId)
                if (item.itemId != android.R.id.selectAll) mode.finish()
                return true
            }
            override fun onGetContentRect(mode: ActionMode, view: View, outRect: android.graphics.Rect) {
                val l = ensureLayout()
                val at = minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(0)
                val line = l.getLineForOffset(at)
                val top = (paddingTop + l.getLineTop(line) - offsetY).toInt().coerceIn(paddingTop, (height - paddingBottom).coerceAtLeast(paddingTop))
                outRect.set(textLeft, top, textRight.coerceAtLeast(textLeft + 1),
                    (top + l.getLineBottom(line) - l.getLineTop(line)).coerceAtMost(height))
            }
            override fun onDestroyActionMode(mode: ActionMode) {
                if (this@LargeTextView.mode === mode) this@LargeTextView.mode = null
            }
        }, ActionMode.TYPE_FLOATING)
    }

    private fun clipboardText(item: android.content.ClipData.Item): String {
        val limit = (com.twig.core.edit.EditorLimits.FULL_TEXT_BYTES / 2).toInt()
        item.text?.let {
            require(it.length <= limit) { context.getString(R.string.editor_text_limit) }
            return it.toString()
        }
        val uri = item.uri ?: return item.intent?.toUri(android.content.Intent.URI_INTENT_SCHEME).orEmpty()
        val descriptor = try { context.contentResolver.openTypedAssetFileDescriptor(uri, "text/*", null) }
            catch (_: java.io.FileNotFoundException) { null }
        if (descriptor == null) return uri.toString()
        return descriptor.use { asset -> asset.createInputStream().reader(Charsets.UTF_8).use { reader ->
            val out = StringBuilder(); val buffer = CharArray(4096)
            while (true) {
                val n = reader.read(buffer); if (n < 0) break
                require(out.length <= limit - n) { context.getString(R.string.editor_text_limit) }
                out.append(buffer, 0, n)
            }
            out.toString()
        } }
    }
    internal val selectionAnchor get() = if (hasSelection) documentRange().first else caretByte
    internal var onModifiersChanged: ((Int) -> Unit)? = null
    internal var quickModifiers = 0
        set(value) {
            field = value
            onModifiersChanged?.invoke(value)
        }

    internal fun insertSymbol(value: String): Boolean {
        if (page == null || detachedCaret != null || hasExternalSelection()) return false
        requestFocus()
        stopScrolling()
        mode?.finish()
        val a = Selection.getSelectionStart(text)
        val b = Selection.getSelectionEnd(text)
        val start = minOf(a, b)
        text.replace(start, maxOf(a, b), value)
        if (!inputRejected) selectLocal(start + 1)
        notifyIme()
        flush()
        return true
    }

    internal fun moveToLocalEdge(end: Boolean, flags: Int): Boolean {
        val window = page ?: return false
        val at = caretByte
        if (at !in window.start..window.end) return false
        val index = window.indexAt(at)
        val target = if (flags and KeyEvent.META_CTRL_ON != 0) {
            if (end) documentSize else bom.toLong()
        } else if (end) {
            val lf = text.indexOf('\n', index)
            when {
                lf < 0 -> documentSize
                lf == 0 && window.start > bom -> return false
                lf > 0 && text[lf - 1] == '\r' -> window.byteAt(lf - 1)
                else -> window.byteAt(lf)
            }
        } else {
            val lf = text.lastIndexOf('\n', index - 1)
            if (lf < 0 && window.start > bom && !firstStartsLine) return false
            window.byteAt(lf + 1)
        }
        if (target !in window.start..window.end) return false
        requestFocus()
        stopScrolling()
        mode?.finish()
        selectDocument(if (flags and KeyEvent.META_SHIFT_ON != 0) selectionAnchor else target, target)
        notifyIme()
        onViewportChanged?.invoke()
        return true
    }

    internal fun quickKey(code: Int) {
        requestFocus()
        stopScrolling()
        onKeyDown(code, KeyEvent(KeyEvent.ACTION_DOWN, code))
    }

    internal fun action(id: Int): Boolean {
        if ((id == android.R.id.cut || id == android.R.id.paste) && (!editable || !isEnabled)) return false
        val start = minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(0)
        val end = maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text)).coerceAtLeast(start)
        if (globalSelectionEnabled && onDocumentAction != null) {
            if (!finishComposition()) return false
            if (id == android.R.id.selectAll) {
                selectRange(bom.toLong(), documentSize)
                mode?.invalidateContentRect()
                return true
            }
            val caret = caretByte
            val range = selectedBytes ?: (caret to caret)
            if (id == android.R.id.paste) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return true
                val value = try { clipboardText(clip.getItemAt(0)) }
                    catch (e: Exception) { onProblem?.invoke(e); return true }
                val line = range.first == range.second && clip.description.extras?.getBoolean(CLIPBOARD_LINE) == true
                onDocumentAction?.invoke(if (line) PASTE_LINE else id, range, value)
            } else onDocumentAction?.invoke(id, range, null)
            return true
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        when (id) {
            android.R.id.selectAll -> selectLocal( 0, text.length)
            android.R.id.copy, android.R.id.cut -> {
                clipboard.setPrimaryClip(ClipData.newPlainText(null, text.subSequence(start, end)))
                if (id == android.R.id.cut && editable) { text.delete(start, end); selectLocal( start) }
            }
            android.R.id.paste -> if (editable) {
                val paste = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context) ?: return true
                text.replace(start, end, paste)
            }
            else -> return false
        }
        if (id == android.R.id.cut || id == android.R.id.paste) flush()
        notifyIme(revealCaret = false); mode?.invalidateContentRect(); onViewportChanged?.invoke()
        invalidate(); return true
    }

    override fun onCheckIsTextEditor() = editable
    private var extractedTextToken: Int? = null

    // IME offsets are local to this Editable, even when the window starts mid-document.
    private fun extractImeText() = ExtractedText().apply {
        text = this@LargeTextView.text.toString()
        selectionStart = Selection.getSelectionStart(this@LargeTextView.text)
        selectionEnd = Selection.getSelectionEnd(this@LargeTextView.text)
        partialStartOffset = -1
        partialEndOffset = -1
    }

    private fun notifyIme(revealCaret: Boolean = true) {
        val ime = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        ime.updateSelection(this,
            Selection.getSelectionStart(text), Selection.getSelectionEnd(text),
            BaseInputConnection.getComposingSpanStart(text), BaseInputConnection.getComposingSpanEnd(text))
        extractedTextToken?.let { ime.updateExtractedText(this, it, extractImeText()) }
        if (revealCaret && detachedCaret == null) reveal = true
        resetCaretBlink()
    }
    override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
        if (!editable) return null
        extractedTextToken = null
        info.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        info.initialSelStart = Selection.getSelectionStart(text)
        info.initialSelEnd = Selection.getSelectionEnd(text)
        if (android.os.Build.VERSION.SDK_INT >= 30) info.setInitialSurroundingText(text.toString())
        val inputText = text
        return object : BaseInputConnection(this, true) {
            override fun getEditable(): Editable = text
            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
                if (inputText !== text) return null
                if (flags and InputConnection.GET_EXTRACTED_TEXT_MONITOR != 0) {
                    extractedTextToken = request?.token
                }
                return extractImeText()
            }
            override fun commitText(value: CharSequence?, newCursorPosition: Int): Boolean {
                if (quickModifiers != 0 && inputText === text && isEnabled && this@LargeTextView.editable) {
                    val flags = quickModifiers
                    val ch = value?.singleOrNull()
                    if (flags and KeyEvent.META_CTRL_ON != 0) {
                        when (ch?.lowercaseChar()) {
                            'g' -> { onGoToLine?.invoke(flags and KeyEvent.META_SHIFT_ON != 0); return true }
                            'a' -> return action(android.R.id.selectAll)
                            'c' -> return action(android.R.id.copy)
                            'x' -> return action(android.R.id.cut)
                            'v' -> return action(android.R.id.paste)
                        }
                    } else if (ch != null && flags and KeyEvent.META_SHIFT_ON != 0) {
                        return commitInput(ch.uppercase(), newCursorPosition)
                    }
                }
                return commitInput(value, newCursorPosition)
            }

            private fun commitInput(value: CharSequence?, newCursorPosition: Int): Boolean {
                if (this@LargeTextView.editable && isEnabled && globalSelectionEnabled && compositionSelection == null &&
                    (hasExternalSelection() || (value?.length ?: 0) > TextWindow.WINDOW_BYTES)) {
                    if ((value?.length ?: 0).toLong() * 2 > com.twig.core.edit.EditorLimits.FULL_TEXT_BYTES) {
                        onProblem?.invoke(IllegalArgumentException(context.getString(R.string.editor_text_limit))); return true
                    }
                    val insert = if (value?.toString() == "\n") lineEnding else value?.toString().orEmpty()
                    onDocumentAction?.invoke(REPLACE_SELECTION, selectedBytes ?: (caretByte to caretByte), insert)
                    return true
                }
                if (compositionSelection == null) globalSelection = null
                return this@LargeTextView.editable && (isEnabled || deferredInput.isNotEmpty()) && (deferToCaret { commitText(value, newCursorPosition) } || super.commitText(if (value?.toString() == "\n") lineEnding else value,
                    newCursorPosition).also { notifyIme(); post(flushTask) })
            }
            override fun setComposingText(value: CharSequence?, newCursorPosition: Int): Boolean {
                if (this@LargeTextView.editable && isEnabled && globalSelectionEnabled && hasExternalSelection() && compositionSelection == null) {
                    compositionSelection = selectedBytes
                    compositionLocalStart = minOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                    compositionSuffix = text.length - maxOf(Selection.getSelectionStart(text), Selection.getSelectionEnd(text))
                    globalSelection = null
                }
                if (compositionSelection == null) globalSelection = null
                return this@LargeTextView.editable && (isEnabled || deferredInput.isNotEmpty()) && (deferToCaret { setComposingText(value, newCursorPosition) } || super.setComposingText(value, newCursorPosition).also { notifyIme() })
            }
            // restartInput closes the old connection after show() installs another Editable.
            // Completion is bookkeeping, not new input at the retained offscreen caret.
            override fun finishComposingText(): Boolean {
                if (inputText !== text) return true
                if (deferredInput.isNotEmpty()) {
                    deferredInput.add {
                        BaseInputConnection.removeComposingSpans(text)
                        notifyIme(revealCaret = false); post(flushTask); true
                    }
                    return true
                }
                return super.finishComposingText().also { notifyIme(revealCaret = false); post(flushTask) }
            }
            override fun setSelection(start: Int, end: Int): Boolean {
                if (inputText !== text) return false
                // Keyboards echo selection during input synchronization. An unchanged selection
                // must not scroll back to the caret after explicit viewport navigation.
                if (start == Selection.getSelectionStart(text) && end == Selection.getSelectionEnd(text)) return true
                if (detachedCaret != null) return false
                globalSelection = null
                return super.setSelection(start, end).also { notifyIme() }
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (!this@LargeTextView.editable || (!isEnabled && deferredInput.isEmpty()) || beforeLength < 0 || afterLength < 0) return false
                if (deferToCaret { deleteSurroundingText(beforeLength, afterLength) }) return true
                if (deferAtBoundary(beforeLength, afterLength) { deleteSurroundingText(beforeLength, afterLength) }) return true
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
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (!this@LargeTextView.editable || (!isEnabled && deferredInput.isEmpty()) || beforeLength < 0 || afterLength < 0) return false
                if (deferToCaret { deleteSurroundingTextInCodePoints(beforeLength, afterLength) }) return true
                val at = Selection.getSelectionEnd(text).coerceAtLeast(0)
                val before = if (beforeLength > Character.codePointCount(text, 0, at)) at + 1 else 0
                val after = if (afterLength > Character.codePointCount(text, at, text.length)) text.length - at + 1 else 0
                if (deferAtBoundary(before, after) { deleteSurroundingTextInCodePoints(beforeLength, afterLength) }) return true
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength).also { notifyIme(); post(flushTask) }
            }
            override fun performContextMenuAction(id: Int) =
                if (id == android.R.id.paste || id == android.R.id.cut) deferToCaret { action(id) } || action(id) else action(id)
            override fun sendKeyEvent(event: KeyEvent): Boolean = if (event.action == KeyEvent.ACTION_DOWN)
                onKeyDown(event.keyCode, event) else true
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!editable || (!isEnabled && deferredInput.isEmpty())) return super.onKeyDown(keyCode, event)
        if (quickModifiers != 0 && !KeyEvent.isModifierKey(keyCode)) {
            val flags = event.metaState or quickModifiers
            return handleKey(keyCode, KeyEvent(event.downTime, event.eventTime, event.action, keyCode,
                event.repeatCount, flags, event.deviceId, event.scanCode, event.flags, event.source))
        }
        return handleKey(keyCode, event)
    }

    private fun handleKey(keyCode: Int, event: KeyEvent): Boolean {
        if (deferToCaret { handleKey(keyCode, event) }) return true
        var at = Selection.getSelectionEnd(text).coerceAtLeast(0)
        if (globalSelectionEnabled && hasExternalSelection() && !event.isCtrlPressed) {
            val insert = when (keyCode) {
                KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL -> ""
                KeyEvent.KEYCODE_ENTER -> lineEnding
                KeyEvent.KEYCODE_TAB -> "\t"
                else -> event.unicodeChar.takeIf { it != 0 }?.let { String(Character.toChars(it)) }
            }
            if (insert != null) { onDocumentAction?.invoke(REPLACE_SELECTION, selectedBytes!!, insert); return true }
        }
        val arrow = keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT
        val anchor = if (arrow && event.isShiftPressed) selectionAnchor else null
        if (event.isCtrlPressed && !arrow) return when (keyCode) {
            KeyEvent.KEYCODE_A -> action(android.R.id.selectAll)
            KeyEvent.KEYCODE_C -> action(android.R.id.copy)
            KeyEvent.KEYCODE_X -> action(android.R.id.cut)
            KeyEvent.KEYCODE_V -> action(android.R.id.paste)
            else -> super.onKeyDown(keyCode, event)
        }
        val before = when (keyCode) {
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_DPAD_LEFT -> 1
            KeyEvent.KEYCODE_DPAD_UP -> if (ensureLayout().getLineForOffset(at) == 0) at + 1 else 0
            else -> 0
        }
        val after = when (keyCode) {
            KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_DPAD_RIGHT -> 1
            KeyEvent.KEYCODE_DPAD_DOWN -> if (ensureLayout().getLineForOffset(at) == ensureLayout().lineCount - 1) text.length - at + 1 else 0
            else -> 0
        }
        if (deferAtBoundary(before, after) { handleKey(keyCode, event) }) return true
        fun moveCaret(index: Int) {
            val window = page
            if (anchor != null && window != null) selectDocument(anchor, window.byteAt(boundary(window, index)))
            else selectLocal(index)
        }
        globalSelection = null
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
                text.delete(start, end); selectLocal( start)
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val left = keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                if (event.isCtrlPressed) {
                    fun word(c: Char) = c.isLetterOrDigit() || c == '_'
                    if (left) {
                        while (at > 0 && !word(text[at - 1])) at--
                        while (at > 0 && word(text[at - 1])) at--
                    } else {
                        while (at < text.length && word(text[at])) at++
                        while (at < text.length && !word(text[at])) at++
                    }
                } else if (left && at > 0) at = Character.offsetByCodePoints(text, at, -1)
                else if (!left && at < text.length) at = Character.offsetByCodePoints(text, at, 1)
                if (at in 1 until text.length && text[at - 1] == '\r' && text[at] == '\n')
                    at += if (left) -1 else 1
                moveCaret(at)
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val l = ensureLayout(); val line = l.getLineForOffset(at)
                val next = (line + if (keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1).coerceIn(0, l.lineCount - 1)
                at = l.getOffsetForHorizontal(next, l.getPrimaryHorizontal(at))
                moveCaret(at)
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_TAB -> {
                val start = minOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val end = maxOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val insert = if (keyCode == KeyEvent.KEYCODE_TAB) "\t" else lineEnding
                text.replace(start, end, insert)
                if (!inputRejected) selectLocal(start + insert.length)
            }
            else -> {
                val cp = event.unicodeChar
                if (cp == 0) return super.onKeyDown(keyCode, event)
                val start = minOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val end = maxOf(at, Selection.getSelectionStart(text).coerceAtLeast(0))
                val insert = String(Character.toChars(cp)); text.replace(start, end, insert)
                selectLocal( start + insert.length)
            }
        }
        layoutDirty = true; notifyIme(); return true
    }
}
