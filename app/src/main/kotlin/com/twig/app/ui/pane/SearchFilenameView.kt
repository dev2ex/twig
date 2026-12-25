package com.twig.app.ui.pane

import android.content.Context
import android.icu.text.BreakIterator
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.util.AttributeSet
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/** Keep the filename match visible at the width assigned to this particular row. */
class SearchFilenameView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    TextView(context, attrs) {

    private val defaultMaxLines by lazy { maxLines }
    private var matchedName: SpannableString? = null

    internal fun clearMatches() {
        if (matchedName == null) return
        matchedName = null
        maxLines = defaultMaxLines
    }

    internal fun bindName(name: String, terms: List<String>) {
        clearMatches()
        var marked: SpannableString? = null
        for (term in terms) {
            var start = name.indexOf(term, ignoreCase = true)
            while (start >= 0) {
                val highlighted = marked ?: SpannableString(name).also { marked = it }
                highlighted.setSpan(BackgroundColorSpan(0x66FFC107), start, start + term.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                start = name.indexOf(term, start + 1, ignoreCase = true)
            }
        }
        if (marked != null) {
            val originalMaxLines = defaultMaxLines
            matchedName = marked
            if (originalMaxLines != 1) maxLines = 1
        }
        text = matchedName ?: name
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        matchedName?.let { name ->
            val available = (MeasureSpec.getSize(widthMeasureSpec) - compoundPaddingLeft - compoundPaddingRight)
                .coerceAtLeast(0)
            val display = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED ||
                paint.measureText(name.toString()) <= available
            ) name else fitMatch(name, available.toFloat())
            if (!TextUtils.equals(text, display)) text = display
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        matchedName?.let { info.text = it.toString() }
    }

    private fun fitMatch(name: SpannableString, width: Float): CharSequence {
        val matches = name.getSpans(0, name.length, BackgroundColorSpan::class.java)
        val first = matches.minBy { name.getSpanStart(it) }
        val plain = name.toString()
        val boundaries = BreakIterator.getCharacterInstance().apply { setText(plain) }
        val firstStart = name.getSpanStart(first)
        var start = if (boundaries.isBoundary(firstStart)) firstStart else boundaries.preceding(firstStart)
        fun endBoundary(index: Int): Int =
            if (boundaries.isBoundary(index)) index else boundaries.following(index)

        fun excerpt(from: Int, to: Int): CharSequence = SpannableStringBuilder().apply {
            if (from > 0) append('…')
            append(name, from, to)
            // Span endpoints are exclusive, so the trailing ellipsis stays unmarked.
            if (to < name.length) append('…')
        }
        fun fits(from: Int, to: Int): Boolean = paint.measureText(buildString {
            if (from > 0) append('…')
            append(plain, from, to)
            if (to < name.length) append('…')
        }) <= width

        var end = endBoundary(name.getSpanEnd(first))
        if (!fits(start, end)) {
            return TextUtils.ellipsize(excerpt(start, name.length), paint, width, TextUtils.TruncateAt.END)
        }
        for (match in matches.sortedBy { name.getSpanEnd(it) }) {
            val candidate = endBoundary(name.getSpanEnd(match))
            if (candidate > end && fits(start, candidate)) end = candidate
        }
        var extendLeft = start > 0
        var extendRight = end < name.length
        while (extendLeft || extendRight) {
            if (extendLeft) {
                val previous = boundaries.preceding(start)
                if (fits(previous, end)) start = previous else extendLeft = false
                extendLeft = extendLeft && start > 0
            }
            if (extendRight) {
                val next = boundaries.following(end)
                if (fits(start, next)) end = next else extendRight = false
                extendRight = extendRight && end < name.length
            }
        }
        return excerpt(start, end)
    }
}
