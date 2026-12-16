package com.twig.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.os.Build
import android.text.Html
import android.util.Log
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccessRead
import com.tom_roush.pdfbox.io.ScratchFile
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.math.roundToInt
import java.util.IdentityHashMap

internal data class PdfComment(
    val author: String?,
    val text: String,
    val replies: List<PdfComment> = emptyList(),
    val anchor: PointF? = null,
)

/** Draw annotations outside the platform renderer's display flags on the same page tile. */
internal class PdfAnnotations private constructor(private val document: PDDocument) : Closeable {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val emptyPages = HashSet<Int>()

    fun render(index: Int, bitmap: Bitmap, matrix: Matrix) {
        if (index in emptyPages) return
        try {
            val page = document.getPage(index)
            val annotations = page.cosObject.array("Annots")
            if (annotations == null || annotations.size() == 0) {
                emptyPages.add(index)
                return
            }
            val box = page.cropBox
            val canvas = Canvas(bitmap)
            canvas.concat(matrix)
            canvas.concat(pageTransform(page))
            canvas.clipRect(box.lowerLeftX, box.lowerLeftY, box.upperRightX, box.upperRightY)
            for (i in 0 until annotations.size()) {
                try {
                    val annotation = annotations.getObject(i) as? COSDictionary ?: continue
                    drawAnnotation(canvas, annotation)
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot render annotation $i on page $index", e)
                }
            }
        } catch (e: Exception) {
            emptyPages.add(index)
            Log.w(TAG, "Cannot render annotations on page $index", e)
        }
    }

    private fun pageTransform(page: PDPage): Matrix {
        val box = page.cropBox
        return Matrix().apply {
            setScale(1f, -1f)
            postTranslate(-box.lowerLeftX, box.upperRightY)
            postRotate(page.rotation.toFloat())
            when (page.rotation) {
                90 -> postTranslate(box.height, 0f)
                180 -> postTranslate(box.width, box.height)
                270 -> postTranslate(0f, box.width)
            }
        }
    }

    fun comments(pageIndex: Int, tap: PointF? = null, slop: Float = 0f): List<PdfComment> {
        val page = document.getPage(pageIndex)
        val annotations = page.cosObject.array("Annots") ?: return emptyList()
        val entries = IdentityHashMap<COSDictionary, PdfComment>()
        val order = ArrayList<COSDictionary>()
        for (i in 0 until annotations.size()) {
            val annotation = annotations.getObject(i) as? COSDictionary ?: continue
            val comment = readComment(annotation) ?: continue
            if (entries.put(annotation, comment) == null) order.add(annotation)
        }
        if (entries.isEmpty()) return emptyList()
        fun root(annotation: COSDictionary): COSDictionary {
            var current = annotation
            // Replies can be nested. Bound traversal even for circular references.
            repeat(minOf(order.size, 64)) {
                if (current.getNameAsString("RT") == "Group") return current
                val parent = current.getDictionaryObject("IRT") as? COSDictionary ?: return current
                if (parent !in entries) return current
                current = parent
            }
            return annotation
        }
        val target = if (tap != null) {
            val inverse = Matrix()
            if (!pageTransform(page).invert(inverse)) return emptyList()
            val point = floatArrayOf(tap.x, tap.y)
            inverse.mapPoints(point)
            order.asReversed()
                .filter { hit(it, point[0], point[1], slop) }
                .minWithOrNull(compareBy<COSDictionary> { !hit(it, point[0], point[1], minOf(slop, 1f)) }
                    .thenBy { bounds(it)?.let { rect -> rect.width() * rect.height() } ?: Float.MAX_VALUE })
                ?.let(::root) ?: return emptyList()
        } else null
        val groups = order.groupBy(::root)
        val transform = pageTransform(page)
        return groups.mapNotNull { (parent, thread) ->
            if (target != null && parent !== target) return@mapNotNull null
            entries.getValue(parent).copy(
                replies = thread.filter { it !== parent }.map(entries::getValue),
                anchor = commentAnchor(parent, transform),
            )
        }
    }

    private fun commentAnchor(annotation: COSDictionary, transform: Matrix): PointF? {
        val type = annotation.getNameAsString(COSName.SUBTYPE)
        // Sticky notes have an icon and free text already puts its content on the page.
        if (type == "Text" || type == "FreeText") return null
        if (type == "Line") {
            val line = annotation.array("L")?.coordinates()
            if (line?.size == 4) {
                val end = floatArrayOf(line[2], line[3])
                transform.mapPoints(end)
                return PointF(end[0], end[1])
            }
        }
        val quads = annotation.array("QuadPoints")?.coordinates()
        val rect = if (quads != null && quads.size >= 8 && quads.size % 8 == 0) {
            val last = quads.size - 8
            RectF(quads[last], quads[last + 1], quads[last], quads[last + 1]).apply {
                for (i in last + 2 until quads.size step 2) {
                    left = minOf(left, quads[i])
                    top = minOf(top, quads[i + 1])
                    right = maxOf(right, quads[i])
                    bottom = maxOf(bottom, quads[i + 1])
                }
            }
        } else {
            bounds(annotation) ?: return null
        }
        transform.mapRect(rect)
        return PointF(rect.right, rect.centerY())
    }

    private fun readComment(annotation: COSDictionary): PdfComment? {
        if (!visible(annotation)) return null
        val type = annotation.getNameAsString(COSName.SUBTYPE)
        if (type !in commentTypes) return null
        val text = annotation.getString(COSName.CONTENTS)?.trim()?.takeIf { it.isNotEmpty() }
            ?: annotation.getString("RC")?.let { Html.fromHtml(it, Html.FROM_HTML_MODE_LEGACY).toString().trim() }
                ?.takeIf { it.isNotEmpty() }
            ?: return null
        return PdfComment(annotation.getString(COSName.T)?.trim()?.takeIf { it.isNotEmpty() }, text)
    }

    private fun bounds(annotation: COSDictionary): RectF? {
        val rect = annotation.array("Rect")?.coordinates() ?: return null
        if (rect.size != 4) return null
        return RectF(minOf(rect[0], rect[2]), minOf(rect[1], rect[3]), maxOf(rect[0], rect[2]), maxOf(rect[1], rect[3]))
    }

    private fun hit(annotation: COSDictionary, x: Float, y: Float, slop: Float): Boolean {
        val type = annotation.getNameAsString(COSName.SUBTYPE)
        // A diagonal line's bounding rectangle can cover otherwise unrelated text.
        if (type == "Line") {
            val line = annotation.array("L")?.coordinates()
            if (line?.size == 4) return nearStroke(line, x, y, slop)
        }
        if (type == "Ink") {
            val lines = annotation.array("InkList")
            if (lines != null) return (0 until lines.size()).any {
                val points = (lines.getObject(it) as? COSArray)?.coordinates() ?: return@any false
                nearStroke(points, x, y, slop)
            }
        }
        if (type == "PolyLine" || type == "Polygon") {
            val vertices = annotation.array("Vertices")?.coordinates()
            if (vertices != null && vertices.size >= 4 && vertices.size % 2 == 0) {
                if (type == "PolyLine") return nearStroke(vertices, x, y, slop)
                var inside = false
                var last = vertices.size - 2
                for (i in vertices.indices step 2) {
                    val ax = vertices[last]
                    val ay = vertices[last + 1]
                    val bx = vertices[i]
                    val by = vertices[i + 1]
                    if ((ay > y) != (by > y) && x < ax + (bx - ax) * (y - ay) / (by - ay)) inside = !inside
                    last = i
                }
                return inside || nearStroke(vertices + vertices.copyOfRange(0, 2), x, y, slop)
            }
        }
        val quads = annotation.array("QuadPoints")?.coordinates()
        if (quads != null && quads.size >= 8) {
            return (0..quads.size - 8 step 8).any { start ->
                val xs = (start..start + 6 step 2).map { quads[it] }
                val ys = (start + 1..start + 7 step 2).map { quads[it] }
                x in xs.min() - slop..xs.max() + slop && y in ys.min() - slop..ys.max() + slop
            }
        }
        val rect = bounds(annotation) ?: return false
        if (type == "Circle") {
            val rx = rect.width() / 2 + slop
            val ry = rect.height() / 2 + slop
            return rx > 0f && ry > 0f && hypot((x - rect.centerX()) / rx, (y - rect.centerY()) / ry) <= 1f
        }
        return x in rect.left - slop..rect.right + slop && y in rect.top - slop..rect.bottom + slop
    }

    private fun nearStroke(points: FloatArray, x: Float, y: Float, slop: Float): Boolean {
        if (points.size == 2) return hypot(x - points[0], y - points[1]) <= slop
        for (i in 0..points.size - 4 step 2) {
            val dx = points[i + 2] - points[i]
            val dy = points[i + 3] - points[i + 1]
            val px = x - points[i]
            val py = y - points[i + 1]
            val length = dx * dx + dy * dy
            val t = if (length > 0f) ((px * dx + py * dy) / length).coerceIn(0f, 1f) else 0f
            if (hypot(px - t * dx, py - t * dy) <= slop) return true
        }
        return false
    }

    private fun visible(annotation: COSDictionary) = annotation.getInt(COSName.F, 0) and (2 or 32) == 0

    private fun drawAnnotation(canvas: Canvas, annotation: COSDictionary) {
        // Hidden and NoView suppress screen rendering.
        if (!visible(annotation)) return
        val type = annotation.getNameAsString(COSName.SUBTYPE) ?: return
        if (type == "Text" && Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            if (annotation.getDictionaryObject("IRT") != null || readComment(annotation) == null) return
            val rect = bounds(annotation) ?: return
            paint.pathEffect = null
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(255, 214, 88)
            canvas.drawRoundRect(rect, 2f, 2f, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Color.DKGRAY
            paint.strokeWidth = 1f
            canvas.drawRoundRect(rect, 2f, 2f, paint)
            return
        }
        if (type !in supportedTypes) return

        val opacity = annotation.getFloat(COSName.CA, 1f).coerceIn(0f, 1f)
        if (!opacity.isFinite() || opacity == 0f) return
        val stroke = color(annotation.array("C"), opacity, Color.BLACK)
        val fill = color(annotation.array("IC"), opacity, Color.TRANSPARENT)
        val border = annotation.array("Border")
        val borderStyle = annotation.getDictionaryObject(COSName.BS) as? COSDictionary
        val width = (borderStyle?.getFloat(COSName.W, 1f) ?: border?.number(2) ?: 1f).coerceAtLeast(0f)
        if (!width.isFinite()) return
        val dash = when (borderStyle?.getNameAsString(COSName.S)) {
            "D" -> borderStyle.array("D")?.coordinates() ?: floatArrayOf(3f, 3f)
            null -> (border?.getObjectIfPresent(3) as? COSArray)?.coordinates()
            else -> null
        }
        paint.strokeWidth = width
        paint.strokeCap = if (type == "Ink") Paint.Cap.ROUND else Paint.Cap.BUTT
        paint.strokeJoin = if (type == "Ink") Paint.Join.ROUND else Paint.Join.MITER
        paint.pathEffect = dashEffect(dash)
        path.rewind()

        when (type) {
            "Square", "Circle" -> {
                val rect = annotation.array("Rect")?.coordinates() ?: return
                if (rect.size != 4) return
                val bounds = RectF(
                    minOf(rect[0], rect[2]), minOf(rect[1], rect[3]),
                    maxOf(rect[0], rect[2]), maxOf(rect[1], rect[3]),
                )
                bounds.inset(minOf(width / 2, bounds.width() / 2), minOf(width / 2, bounds.height() / 2))
                if (type == "Circle") {
                    path.addOval(bounds, Path.Direction.CW)
                } else {
                    path.addRect(bounds, Path.Direction.CW)
                }
                drawPath(canvas, fill, stroke)
            }
            "Line" -> {
                val line = annotation.array("L")?.coordinates() ?: return
                if (line.size != 4 || width == 0f) return
                addPolyline(line)
                drawPath(canvas, Color.TRANSPARENT, stroke)
                val endings = annotation.array("LE")
                paint.pathEffect = null
                drawArrow(canvas, endings?.name(0), line[2], line[3], line[0], line[1], fill, stroke)
                drawArrow(canvas, endings?.name(1), line[0], line[1], line[2], line[3], fill, stroke)
            }
            "Polygon", "PolyLine" -> {
                addPolyline(annotation.array("Vertices")?.coordinates() ?: return)
                if (type == "Polygon") path.close()
                drawPath(canvas, if (type == "Polygon") fill else Color.TRANSPARENT, stroke)
            }
            "Ink" -> {
                val lines = annotation.array("InkList") ?: return
                for (i in 0 until lines.size()) {
                    val points = (lines.getObject(i) as? COSArray)?.coordinates() ?: continue
                    if (points.size == 2 && width > 0f && Color.alpha(stroke) != 0) {
                        paint.color = stroke
                        paint.style = Paint.Style.STROKE
                        canvas.drawPoint(points[0], points[1], paint)
                    }
                    addPolyline(points)
                }
                drawPath(canvas, Color.TRANSPARENT, stroke)
            }
            "Underline", "Squiggly" -> {
                if (Color.alpha(stroke) == 0) return
                val points = annotation.array("QuadPoints")?.coordinates() ?: return
                paint.pathEffect = null
                drawTextMarkup(canvas, points, stroke, type == "Squiggly")
            }
        }
    }

    private fun drawPath(canvas: Canvas, fill: Int, stroke: Int) {
        if (Color.alpha(fill) != 0) {
            paint.color = fill
            paint.style = Paint.Style.FILL
            canvas.drawPath(path, paint)
        }
        if (Color.alpha(stroke) != 0 && paint.strokeWidth > 0f) {
            paint.color = stroke
            paint.style = Paint.Style.STROKE
            canvas.drawPath(path, paint)
        }
    }

    private fun addPolyline(points: FloatArray) {
        if (points.size < 4 || points.size % 2 != 0) return
        path.moveTo(points[0], points[1])
        for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
    }

    private fun drawArrow(
        canvas: Canvas, style: String?, fromX: Float, fromY: Float, toX: Float, toY: Float, fill: Int, stroke: Int,
    ) {
        if (style == null) return
        if (style !in arrowStyles) return
        val dx = toX - fromX
        val dy = toY - fromY
        val length = hypot(dx, dy)
        if (length <= 0f || !length.isFinite()) return
        val size = minOf(paint.strokeWidth * 8f, length)
        val along = if (style.startsWith("R")) -size else size
        val baseX = toX - dx / length * along
        val baseY = toY - dy / length * along
        val wingX = -dy / length * size * 0.35f
        val wingY = dx / length * size * 0.35f
        path.rewind()
        path.moveTo(baseX + wingX, baseY + wingY)
        path.lineTo(toX, toY)
        path.lineTo(baseX - wingX, baseY - wingY)
        val closed = style.endsWith("ClosedArrow")
        if (closed) path.close()
        drawPath(canvas, if (closed) fill else Color.TRANSPARENT, stroke)
    }

    private fun drawTextMarkup(canvas: Canvas, points: FloatArray, color: Int, squiggly: Boolean) {
        paint.color = color
        paint.style = Paint.Style.STROKE
        for (i in 0..points.size - 8 step 8) {
            // Acrobat and Okular use top-left, top-right, bottom-left, bottom-right.
            // The PDF specification orders quad corners counterclockwise.
            val cross = (points[i + 2] - points[i]) * (points[i + 5] - points[i + 1]) -
                (points[i + 3] - points[i + 1]) * (points[i + 4] - points[i])
            val bottom = if (cross < 0f) i + 4 else i
            val topLeft = if (cross < 0f) i else i + 6
            val x = points[bottom]
            val y = points[bottom + 1]
            val dx = points[bottom + 2] - x
            val dy = points[bottom + 3] - y
            val riseX = points[topLeft] - x
            val riseY = points[topLeft + 1] - y
            val length = hypot(dx, dy)
            val height = hypot(riseX, riseY)
            if (!length.isFinite() || !height.isFinite() || length <= 0f || height <= 0f) continue

            paint.strokeWidth = height * 0.055f
            if (!squiggly) {
                canvas.drawLine(x, y, x + dx, y + dy, paint)
                continue
            }
            val steps = (length / (height * 0.13f)).toInt().coerceIn(2, 4096)
            path.rewind()
            path.moveTo(x, y)
            for (step in 1..steps) {
                val t = step.toFloat() / steps
                val rise = if (step % 2 == 1) 0.12f else 0f
                path.lineTo(x + dx * t + riseX * rise, y + dy * t + riseY * rise)
            }
            canvas.drawPath(path, paint)
        }
    }

    private fun color(array: COSArray?, opacity: Float, default: Int): Int {
        val components = array?.coordinates()
        val alpha = (opacity * 255).roundToInt()
        if (components == null) return (default and 0x00ffffff) or (minOf(alpha, Color.alpha(default)) shl 24)
        fun channel(value: Float) = (value.coerceIn(0f, 1f) * 255).roundToInt()
        return when (components.size) {
            1 -> channel(components[0]).let { Color.argb(alpha, it, it, it) }
            3 -> Color.argb(alpha, channel(components[0]), channel(components[1]), channel(components[2]))
            4 -> {
                val black = components[3].coerceIn(0f, 1f)
                Color.argb(alpha, channel((1 - components[0]) * (1 - black)),
                    channel((1 - components[1]) * (1 - black)), channel((1 - components[2]) * (1 - black)))
            }
            else -> Color.TRANSPARENT
        }
    }

    private fun dashEffect(dash: FloatArray?): DashPathEffect? {
        if (dash == null || dash.isEmpty() || dash.any { it < 0 } || dash.all { it == 0f }) return null
        return DashPathEffect(if (dash.size % 2 == 0) dash else dash + dash, 0f)
    }

    private fun COSDictionary.array(name: String) = getDictionaryObject(name) as? COSArray

    private fun COSArray.getObjectIfPresent(index: Int) = if (index < size()) getObject(index) else null

    private fun COSArray.name(index: Int) = (getObjectIfPresent(index) as? COSName)?.name

    private fun COSArray.number(index: Int) =
        (getObjectIfPresent(index) as? COSNumber)?.floatValue()?.takeIf { it.isFinite() }

    private fun COSArray.coordinates(): FloatArray? =
        FloatArray(size()) { number(it) ?: return null }

    override fun close() = document.close()

    companion object {
        private const val TAG = "twig-pdf-annotations"
        private val supportedTypes = setOf("Square", "Circle", "Line", "Polygon", "PolyLine", "Ink", "Squiggly", "Underline")
        private val commentTypes = supportedTypes + setOf("Text", "FreeText", "Highlight", "StrikeOut", "Stamp", "Caret")

        private val arrowStyles = setOf("OpenArrow", "ClosedArrow", "ROpenArrow", "RClosedArrow")

        fun open(context: Context, descriptor: ParcelFileDescriptor, password: String?): PdfAnnotations? {
            return try {
                val source = PdfAnnotationSource(descriptor)
                try {
                    val scratch = ScratchFile(MemoryUsageSetting.setupTempFileOnly().setTempDir(context.cacheDir))
                    try {
                        val parser = PDFParser(source, password.orEmpty(), scratch)
                        parser.parse()
                        PdfAnnotations(parser.pdDocument)
                    } catch (e: Exception) {
                        runCatching { scratch.close() }
                        throw e
                    }
                } catch (e: Exception) {
                    runCatching { source.close() }
                    throw e
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot read PDF annotations", e)
                null
            }
        }
    }
}

/** Positional reads keep PDFBox independent of PdfRenderer's cursor on the same descriptor. */
private class PdfAnnotationSource(descriptor: ParcelFileDescriptor) : RandomAccessRead {
    private val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    private val channel = stream.channel
    private val buffer = ByteArray(16 * 1024)
    private var bufferStart = -1L
    private var bufferLength = 0
    private var position = 0L

    override fun length() = channel.size()
    override fun getPosition() = position
    override fun isClosed() = !channel.isOpen
    override fun isEOF() = peek() < 0
    override fun available() = (length() - position).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()

    override fun seek(position: Long) {
        if (position < 0) throw IOException("Negative PDF offset")
        this.position = position
    }

    override fun rewind(bytes: Int) = seek(position - bytes)

    override fun peek(): Int {
        val offset = bufferedOffset()
        return if (offset >= 0) buffer[offset].toInt() and 0xff else -1
    }

    override fun read(): Int {
        val value = peek()
        if (value >= 0) position++
        return value
    }

    override fun read(bytes: ByteArray) = read(bytes, 0, bytes.size)

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val start = bufferedOffset()
        if (start < 0) return -1
        val count = minOf(length, bufferLength - start)
        buffer.copyInto(bytes, offset, start, start + count)
        position += count
        return count
    }

    override fun readFully(length: Int): ByteArray {
        if (length > available()) throw EOFException("PDF object exceeds the remaining file")
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("Unexpected end of PDF")
            offset += count
        }
        return bytes
    }

    private fun bufferedOffset(): Int {
        if (position < bufferStart || position >= bufferStart + bufferLength) {
            bufferLength = channel.read(ByteBuffer.wrap(buffer), position)
            bufferStart = position
        }
        return if (bufferLength > 0) (position - bufferStart).toInt() else -1
    }

    override fun close() = stream.close()
}
