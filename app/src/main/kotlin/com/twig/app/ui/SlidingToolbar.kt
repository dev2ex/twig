package com.twig.app.ui

import android.animation.ValueAnimator
import android.view.View
import android.widget.LinearLayout

/** Keep the toolbar and the content below it together in the same layout pass. */
internal class SlidingToolbar(private val bar: View) {
    private var animator: ValueAnimator? = null
    private var offset: Int
        get() = (bar.layoutParams as LinearLayout.LayoutParams).topMargin
        set(value) {
            if (offset == value) return
            val params = bar.layoutParams as LinearLayout.LayoutParams
            params.topMargin = value
            bar.layoutParams = params
        }

    val collapsed get() = offset < 0

    fun drag(dy: Float, canHide: Boolean) {
        if (dy <= 0 && !canHide) return
        animator?.cancel()
        offset = (offset + dy.toInt()).coerceIn(-bar.height, 0)
    }

    fun release(canHide: Boolean) {
        settle(if (canHide && -offset * 2 >= bar.height) -bar.height else 0)
    }

    fun show() = settle(0)
    fun hide() = settle(-bar.height)

    fun reset() {
        animator?.cancel()
        offset = 0
    }

    private fun settle(target: Int) {
        animator?.cancel()
        if (offset == target) return
        animator = ValueAnimator.ofInt(offset, target).apply {
            duration = 160
            addUpdateListener { offset = it.animatedValue as Int }
            start()
        }
    }
}
