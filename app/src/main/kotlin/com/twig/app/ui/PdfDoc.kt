package com.twig.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Point
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.RenderParams
import android.graphics.pdf.models.selection.SelectionBoundary
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.annotation.RequiresApi
import com.twig.app.OpenFiles
import com.twig.app.SafFileSystem
import com.twig.app.ShareSourceFileSystem
import com.twig.app.StreamProvider
import com.twig.core.XFile
import java.io.File
import java.util.concurrent.Executors

/**
 * One open PDF document, plus the single worker thread that every PdfRenderer call runs on.
 *
 * ★ **Serial rendering is a physical limit, not a tuning choice**: PdfRenderer is not
 * thread-safe, and it allows only **one page open at a time** — `openPage` throws
 * IllegalStateException while another page is still open. Handing pages to a pool the way
 * [Thumbs] does for images would only produce crashes, so everything is funnelled through
 * [post] onto one thread.
 *
 * ★ PdfRenderer needs a **seekable fd**, which is the same constraint [Thumbs] renders PDF
 * thumbnails under: only `file`, SAF and `content://` entries can be opened (the last one is
 * how another app's ACTION_VIEW arrives, and [open] materialises the providers that can only
 * stream). Network / in-archive PDFs still go to an external app.
 *
 * ★ Bitmaps handed to `render` must be ARGB_8888 (PdfRenderer rejects other configs), and
 * the page is drawn **over** whatever the bitmap already holds without clearing it — so
 * every target is erased to white first, exactly as `Thumbs.genPdf` does.
 */
class PdfDoc private constructor(
    private val pfd: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    private val annotationFd: ParcelFileDescriptor?,
    context: Context,
    password: String?,
) {
    class PasswordRequired(cause: SecurityException) : Exception(cause)

    val pageCount: Int = renderer.pageCount

    /** Page sizes in PDF points (1/72"), index-aligned. See [measureFrom] for why they start out uniform. */
    private val pw = FloatArray(pageCount)
    private val ph = FloatArray(pageCount)

    @Volatile private var closed = false

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "pdf-render") }

    private val annotations = lazy { annotationFd?.let { PdfAnnotations.open(context, it, password) } }

    init {
        // Measure page 0 up front and assume the whole document matches it, so the strip has a
        // usable height immediately. Nearly every PDF really is uniform; [measureFrom] corrects
        // the rest in the background rather than making the first frame wait on a 500-page walk.
        renderer.openPage(0).use { p ->
            pw.fill(p.width.toFloat())
            ph.fill(p.height.toFloat())
        }
    }

    fun pageWidth(i: Int): Float = pw[i]

    fun pageHeight(i: Int): Float = ph[i]

    /** Widest page in the document — the strip's own width, every page is centred inside it. */
    fun maxWidth(): Float = pw.max()

    /** Run [body] on the render thread; dropped once [close] has been called. */
    private fun post(body: () -> Unit) {
        if (closed) return
        runCatching { exec.execute { if (!closed) runCatching { body() } } }
    }

    /**
     * Measure real page sizes starting at [from], in batches, calling [onBatch] with the
     * exhausted index after each one.
     *
     * ★ Deliberately re-posted per batch instead of looping over every page in one task: the
     * executor is FIFO and shared with rendering, so a single 500-page walk would hold the
     * render thread for a few hundred ms and the first screen would stay blank. Batching lets
     * page renders interleave.
     */
    fun measureFrom(from: Int = 1, batch: Int = 32, onBatch: (Int) -> Unit) {
        if (from >= pageCount) return
        post {
            val end = minOf(from + batch, pageCount)
            for (i in from until end) {
                runCatching {
                    renderer.openPage(i).use { p ->
                        pw[i] = p.width.toFloat()
                        ph[i] = p.height.toFloat()
                    }
                }
            }
            onBatch(end)
            measureFrom(end, batch, onBatch)
        }
    }

    /**
     * Render page [index] at [scale] px-per-point, but only the [w]×[h] px sub-rectangle whose
     * top-left sits at ([left], [top]) **in the scaled page's own pixel space**.
     *
     * Rendering a sub-rectangle rather than the whole page is what makes zoom affordable: a
     * full A4 page at 8× would be ~130 MB of bitmap, while a viewport-sized tile stays bounded
     * no matter how far in the user zooms.
     */
    fun renderTile(
        index: Int,
        scale: Float,
        left: Float,
        top: Float,
        w: Int,
        h: Int,
        wanted: (() -> Boolean)? = null,
        onDone: (Bitmap?) -> Unit,
    ) {
        post {
            // ★ Checked here, on the render thread, immediately before the work: the queue is
            // FIFO and a fling can outrun it by several pages, so by the time a request reaches
            // the front the page is often long gone. Rendering it anyway delays the page the
            // user is actually looking at.
            if (wanted != null && !wanted()) {
                onDone(null)
                return@post
            }
            val bmp = runCatching {
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                b.eraseColor(Color.WHITE)
                val m = Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(-left, -top)
                }
                renderer.openPage(index).use { p ->
                    renderPage(p, b, m)
                }
                b.setHasAlpha(false)
                b
            }.getOrNull()
            onDone(bmp)
        }
    }

    private fun renderPage(page: PdfRenderer.Page, bitmap: Bitmap, matrix: Matrix) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            AnnotationRendering.render(page, bitmap, matrix)
        } else {
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        annotations.value?.render(page.index, bitmap, matrix)
    }

    internal fun comments(
        page: Int,
        tap: PointF? = null,
        slop: Float = 0f,
        onDone: (List<PdfComment>) -> Unit,
    ) {
        post {
            val comments = runCatching { annotations.value?.comments(page, tap, slop) }.getOrNull()
            onDone(comments.orEmpty())
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private object AnnotationRendering {
        private val params = RenderParams.Builder(PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            .setRenderFlags(
                RenderParams.FLAG_RENDER_TEXT_ANNOTATIONS or RenderParams.FLAG_RENDER_HIGHLIGHT_ANNOTATIONS,
            )
            .build()

        fun render(page: PdfRenderer.Page, bitmap: Bitmap, matrix: Matrix) {
            page.render(bitmap, null, matrix, params)
        }
    }

    /**
     * Horizontal content box of **one page** — the `[left, right]` fractions of the page width
     * that actually carry ink. Null when nothing usable was found (a dark or full-bleed page),
     * in which case the caller falls back to plain fit-width.
     *
     * ★ Measured per page, from the page being read, rather than shared across the document.
     * The trade that buys is real and worth knowing: a title page and a body page can crop to
     * different zoom levels, so re-cropping on a different page changes the zoom. It is scoped
     * to the double-tap for exactly that reason — the crop is measured when you ask for it and
     * then held, so scrolling never moves the zoom under you.
     */
    fun contentBoxOf(index: Int, onDone: (FloatArray?) -> Unit) {
        post { onDone(runCatching { scanPage(index) }.getOrNull()) }
    }

    /**
     * Search pages for [query], visiting them in [order] and reporting each page's hits as they
     * are found. Rectangles come back in page points, the same space [renderTile] scales from.
     *
     * ★ Only callable when [TEXT_SUPPORTED]. `PdfRenderer` gained text APIs in Android 15 with
     * **no SDK-extension backport** (`PdfRendererPreV` has them further back, but it is a
     * separate class that would also have to take over rendering) — so on older systems there is
     * no text to search and the UI hides the entry entirely rather than offering a dead one.
     *
     * ★ Batched and self-reposting for the same reason [measureFrom] is: this shares the one
     * render thread with page drawing, and searching a long document in a single task would
     * freeze scrolling until it finished. [cancelled] is polled between pages so a changed query
     * or a closed search bar stops the walk almost immediately instead of running to the end.
     */
    /**
     * Select the text lying between two points on [page], both given in page points, and report
     * the selected string together with the rectangles covering it.
     *
     * ★ Selection is per page because `selectContent` is: there is no boundary type that spans
     * sheets. A selection that runs off the bottom of one page therefore stops there, which is
     * also what most readers do.
     *
     * ★ Passing the same point twice is how a word is selected — the platform widens a degenerate
     * boundary pair out to the word under it. That is what a long-press relies on.
     */
    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    fun selectText(page: Int, sx: Int, sy: Int, ex: Int, ey: Int, onDone: (String, List<RectF>) -> Unit) {
        post {
            val selection = runCatching {
                renderer.openPage(page).use { p ->
                    p.selectContent(
                        SelectionBoundary(Point(sx, sy)),
                        SelectionBoundary(Point(ex, ey)),
                    )
                }
            }.getOrNull()
            val contents = selection?.selectedTextContents.orEmpty()
            onDone(contents.joinToString("") { it.text }, contents.flatMap { it.bounds })
        }
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    fun searchPages(
        order: IntArray,
        query: String,
        batch: Int = 6,
        cancelled: () -> Boolean,
        onHits: (page: Int, hits: List<List<RectF>>) -> Unit,
        onDone: () -> Unit,
    ) {
        searchBatch(order, 0, query, batch, cancelled, onHits, onDone)
    }

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun searchBatch(
        order: IntArray,
        at: Int,
        query: String,
        batch: Int,
        cancelled: () -> Boolean,
        onHits: (page: Int, hits: List<List<RectF>>) -> Unit,
        onDone: () -> Unit,
    ) {
        if (at >= order.size) {
            onDone()
            return
        }
        post {
            if (cancelled()) {
                onDone()
                return@post
            }
            val end = minOf(at + batch, order.size)
            for (k in at until end) {
                if (cancelled()) {
                    onDone()
                    return@post
                }
                val page = order[k]
                val hits = runCatching {
                    renderer.openPage(page).use { p -> p.searchText(query).map { it.bounds } }
                }.getOrNull()
                if (!hits.isNullOrEmpty()) onHits(page, hits)
            }
            searchBatch(order, end, query, batch, cancelled, onHits, onDone)
        }
    }

    /** Content columns of one page, as [left, right] fractions of the page width; null when the page has no detectable ink. */
    private fun scanPage(index: Int): FloatArray? {
        val aspect = ph[index] / pw[index]
        val w = SCAN_WIDTH
        val h = (w * aspect).toInt().coerceIn(1, 4 * SCAN_WIDTH)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.WHITE)
            val m = Matrix().apply { setScale(w / pw[index], h / ph[index]) }
            renderer.openPage(index).use { p ->
                renderPage(p, bmp, m)
            }
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)

            // Paper colour first: a scan's background is a noisy grey, not #FFFFFF, so a fixed
            // "is it white" test would call the entire page ink and crop nothing. Take the
            // brightness 20% of pixels sit at or above — on any text page that is solidly paper.
            val hist = IntArray(256)
            for (v in px) hist[lum(v)]++
            var seen = 0
            var paper = 255
            val cut = px.size / 5
            for (v in 255 downTo 0) {
                seen += hist[v]
                if (seen >= cut) { paper = v; break }
            }
            // A dark or full-bleed page has no margins to trim; saying so beats inventing a box.
            if (paper < 96) return null
            val ink = paper - 32

            // ★ Skip a band at the top and bottom of the sheet. Running heads and page numbers
            // very often sit out in the *outer* margin, and a single one of them makes the
            // content box span the full page width — the margin on that side then never gets
            // trimmed, which is not what the reader was asking to fill the screen with.
            val y0 = (h * EDGE_BAND).toInt()
            val y1 = (h * (1 - EDGE_BAND)).toInt().coerceAtLeast(y0 + 1)

            // ★ A column is content only when it holds a real run of ink. This was
            // `maxOf(1, h / 200)`, which for a scan this size is literally **one pixel** — so a
            // speck of scanner dust or JPEG ringing near the sheet edge pinned the box to the
            // full page width and defeated cropping entirely.
            val need = maxOf(2, (y1 - y0) / 100)
            var left = -1
            var right = -1
            for (x in 0 until w) {
                var n = 0
                var y = y0
                while (y < y1) {
                    if (lum(px[y * w + x]) < ink && ++n >= need) break
                    y++
                }
                if (n >= need) {
                    if (left < 0) left = x
                    right = x
                }
            }
            if (left < 0) return null
            // ★ Cap the trim at [MAX_CROP_SIDE] per side — at most half the sheet in total.
            // Margin detection is a heuristic run over a 160px scan, and when it misreads a page
            // (a mostly-blank one, a scan with a dark gutter) an uncapped box zooms into a narrow
            // strip and leaves the reader somewhere unrecognisable with no obvious way back. The
            // cap bounds how wrong a bad guess can look.
            return floatArrayOf(
                (left / w.toFloat()).coerceAtMost(MAX_CROP_SIDE),
                ((right + 1) / w.toFloat()).coerceAtLeast(1f - MAX_CROP_SIDE),
            )
        } finally {
            bmp.recycle()
        }
    }

    private fun lum(c: Int): Int =
        (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8

    fun close() {
        if (closed) return
        closed = true
        // Tear down on the render thread: closing the renderer out from under an in-flight
        // openPage/render is a native crash, and the executor is the only thing that knows
        // when the last one finished.
        runCatching {
            exec.execute {
                if (annotations.isInitialized()) runCatching { annotations.value?.close() }
                runCatching { annotationFd?.close() }
                runCatching { renderer.close() }
                runCatching { pfd.close() }
            }
            exec.shutdown()
        }
    }

    /** Keep the original attachment across password prompts. PdfRenderer owns each duplicate.
     * Only descriptor handoff is synchronized so destruction never waits for provider I/O.
     */
    class OpenSession(private val file: XFile) : AutoCloseable {
        private var pending: ParcelFileDescriptor? = null
        private var closed = false

        override fun close() {
            val fd = synchronized(this) {
                closed = true
                pending.also { pending = null }
            }
            runCatching { fd?.close() }
        }

        fun open(ctx: Context, password: String?): PdfDoc? {
            if (file.scheme != ShareSourceFileSystem.SCHEME) {
                fromFd(ctx, fdOf(ctx, file), password)?.let { return it }
                return fromFd(ctx, cachedFd(ctx, file), password)
            }
            val retained = synchronized(this) {
                if (closed) return null
                pending.also { pending = null }
            }
            val original = retained ?: runCatching { prepare(ctx) }
                .onFailure { Log.w(TAG, "Cannot prepare PDF attachment", it) }.getOrNull() ?: return null
            var keep = false
            try {
                // Duplicates share the current offset with the previous renderer.
                Os.lseek(original.fileDescriptor, 0, OsConstants.SEEK_SET)
                return fromFd(ctx, original.dup(), password)
            } catch (e: PasswordRequired) {
                synchronized(this) {
                    if (!closed) {
                        pending = original
                        keep = true
                    }
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Cannot read PDF attachment", e)
                return null
            } finally {
                if (!keep) runCatching { original.close() }
            }
        }

        private fun prepare(ctx: Context): ParcelFileDescriptor? {
            val fd = fdOf(ctx, file) ?: return cachedFd(ctx, file)
            if (runCatching { Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET) }.isSuccess) return fd

            // Consume a pipe directly. Reopening its URI may fail even on the first password prompt.
            return ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                val temp = File.createTempFile("pdf-", ".pdf", ctx.cacheDir)
                try {
                    temp.outputStream().use { input.copyTo(it) }
                    ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY)
                } finally {
                    // The open descriptor keeps the bytes alive until the last reader closes.
                    temp.delete()
                }
            }
        }
    }

    companion object {
        /** Width in px each page is rendered at for margin detection — enough to separate a glyph from the margin, small enough to be free. */
        private const val SCAN_WIDTH = 160

        /** Fraction of the page height ignored at the top and bottom when looking for horizontal content — the running-head band. */
        private const val EDGE_BAND = 0.06f

        /** Most of the page width that may be trimmed from either side; both sides together can therefore never exceed half the sheet. */
        private const val MAX_CROP_SIDE = 0.25f

        /**
         * Whether this device can read a PDF's text at all.
         *
         * ★ Android 15 (API 35) is a hard floor, not a conservative guess: `searchText` and
         * friends are listed as `sdks=None` in the platform's api-versions, i.e. they were never
         * backported through the SDK extensions. The extension-backported route is the separate
         * `PdfRendererPreV` class, which would have to take over rendering too — deliberately not
         * taken, see [searchPages].
         */
        val TEXT_SUPPORTED: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

        private const val TAG = "twig-pdf"

        val PASSWORD_SUPPORTED: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM

        private fun cachedFd(ctx: Context, file: XFile): ParcelFileDescriptor? {
            val local = runCatching { OpenFiles.materialize(ctx, file) }
                .onFailure { Log.w(TAG, "materialize failed: ${file.scheme}:${file.path}", it) }
                .getOrNull() ?: return null
            return runCatching {
                ParcelFileDescriptor.open(local, ParcelFileDescriptor.MODE_READ_ONLY)
            }.onFailure { Log.w(TAG, "cannot open the cached copy $local", it) }.getOrNull()
        }

        /**
         * Read-only fd for [file]: local files open straight, another app's `content://` goes
         * through its own provider, and anything else (archives, network, apps tree, …) goes
         * through **our** [StreamProvider] — which already decides proxy-fd vs. materialize by
         * whether the source has real positional reads, so that policy lives in one place.
         * Null when no fd could be obtained; [open] then falls back to a plain copy.
         */
        private fun fdOf(ctx: Context, file: XFile): ParcelFileDescriptor? = when (file.scheme) {
            "file" -> runCatching {
                ParcelFileDescriptor.open(File(file.path), ParcelFileDescriptor.MODE_READ_ONLY)
            }.onFailure { Log.w(TAG, "cannot open local ${file.path}", it) }.getOrNull()
            SafFileSystem.SCHEME, ShareSourceFileSystem.SCHEME ->
                runCatching { ctx.contentResolver.openFileDescriptor(Uri.parse(file.path), "r") }
                    .onFailure { Log.w(TAG, "no fd from provider ${file.path}", it) }.getOrNull()
            else ->
                runCatching {
                    ctx.contentResolver.openFileDescriptor(StreamProvider.uriFor(ctx, file), "r")
                }.onFailure { Log.w(TAG, "no fd for ${file.scheme}:${file.path}", it) }.getOrNull()
        }

        /** Hand [pfd] to PdfRenderer, closing it again on any failure — the fd is ours from here on. */
        private fun fromFd(ctx: Context, pfd: ParcelFileDescriptor?, password: String?): PdfDoc? {
            if (pfd == null) return null
            // The platform renderer can detach its descriptor during construction.
            val annotationFd = runCatching { pfd.dup() }.getOrNull()
            val renderer = try {
                if (PASSWORD_SUPPORTED) PdfRenderer(pfd, LoadParams.Builder().apply {
                    if (password != null) setPassword(password)
                }.build()) else PdfRenderer(pfd)
            } catch (e: SecurityException) {
                // Copying the same bytes cannot fix encryption; preserve the reason for the UI.
                runCatching { annotationFd?.close() }
                runCatching { pfd.close() }
                throw PasswordRequired(e)
            } catch (e: Exception) {
                Log.w(TAG, "PdfRenderer rejected the fd", e)
                runCatching { annotationFd?.close() }
                runCatching { pfd.close() }
                return null
            }
            if (renderer.pageCount <= 0) {
                runCatching { renderer.close() }
                runCatching { annotationFd?.close() }
                runCatching { pfd.close() }
                return null
            }
            return runCatching { PdfDoc(pfd, renderer, annotationFd, ctx.applicationContext, password) }.getOrElse {
                runCatching { renderer.close() }
                runCatching { annotationFd?.close() }
                runCatching { pfd.close() }
                null
            }
        }
    }
}
