package com.twig.app.ui

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.LruCache
import kotlin.math.roundToInt

/** Render once per label and density. Each ImageView owns its own drawable wrapper. */
internal object DocumentIcons {
    private val icons = LruCache<Pair<Int, String>, Bitmap>(48)
    private val paper = Path().apply {
        moveTo(6f, 2f)
        lineTo(14f, 2f)
        lineTo(20f, 8f)
        lineTo(20f, 20f)
        quadTo(20f, 22f, 18f, 22f)
        lineTo(6f, 22f)
        quadTo(4f, 22f, 4f, 20f)
        lineTo(4f, 4f)
        quadTo(4f, 2f, 6f, 2f)
        close()
        moveTo(13f, 9f)
        lineTo(18.5f, 9f)
        lineTo(13f, 3.5f)
        close()
    }

    fun icon(resources: Resources, extension: String): Bitmap? {
        val label = when (extension) {
            "txt" -> return null
            "properties" -> "PROP"
            "gradle" -> "GRDL"
            "swift" -> "SWFT"
            "scala" -> "SCAL"
            "patch" -> "PTCH"
            "jsonl" -> "JSNL"
            "ndjson" -> "NDJS"
            else -> if (extension.length in 1..4) extension.uppercase() else return null
        }
        val metrics = resources.displayMetrics
        val key = metrics.densityDpi to label
        icons.get(key)?.let { return it }
        val size = (24 * metrics.density).roundToInt()
        val bitmap = Bitmap.createBitmap(metrics, size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(size / 24f, size / 24f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFF42A5F5.toInt()
        canvas.drawPath(paper, paint)
        paint.color = 0xFF125A9C.toInt()
        canvas.drawRoundRect(0.5f, 10f, 23.5f, 20f, 1.5f, 1.5f, paint)
        paint.color = Color.WHITE
        paint.typeface = Typeface.DEFAULT_BOLD
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 8.5f
        paint.textScaleX = minOf(1f, 19f / paint.measureText(label))
        canvas.drawText(label, 12f, 18f, paint)
        icons.put(key, bitmap)
        return bitmap
    }
}
