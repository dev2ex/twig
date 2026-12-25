package com.twig.app.ui.largeeditor

import android.graphics.Canvas
import android.graphics.Picture
import android.text.Layout

/** Replays native drawing commands instead of traversing every span of a long line each frame.
 * This is not a bitmap: storage follows the bounded window's glyphs, not its pixel width.
 * Only a viewport-sized vertical band plus overscan is recorded. The owner invalidates on
 * text, style or paint changes; layout identity also invalidates geometry automatically.
 */
internal class TextDrawingCache {
    private var picture: Picture? = null
    private var recordedLayout: Layout? = null
    private var recordedTop = 0
    private var recordedBottom = 0

    fun clear() { picture = null; recordedLayout = null }

    fun draw(canvas: Canvas, layout: Layout, top: Int, bottom: Int) {
        val visibleTop = top.coerceIn(0, layout.height)
        val visibleBottom = bottom.coerceIn(visibleTop, layout.height)
        if (picture == null || recordedLayout !== layout || visibleTop < recordedTop || visibleBottom > recordedBottom) {
            val overscan = (bottom - top).coerceAtLeast(1)
            recordedTop = layout.getLineTop(layout.getLineForVertical((visibleTop - overscan).coerceAtLeast(0)))
            recordedBottom = layout.getLineBottom(layout.getLineForVertical((visibleBottom + overscan).coerceAtMost(layout.height)))
            val next = Picture()
            val recording = next.beginRecording(layout.width, layout.height)
            try {
                recording.clipRect(0, recordedTop, layout.width, recordedBottom)
                layout.draw(recording)
            } finally { next.endRecording() }
            picture = next; recordedLayout = layout
        }
        canvas.drawPicture(picture!!)
    }
}
