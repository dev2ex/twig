package com.twig.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import kotlin.math.roundToInt
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.R
import com.twig.app.TwigActivity
import com.twig.app.databinding.ActivityEpubViewerBinding
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.SequenceInputStream
import java.util.Collections
import java.util.UUID

class EpubViewerActivity : TwigActivity() {
    private lateinit var b: ActivityEpubViewerBinding
    private lateinit var book: EpubBook
    private val origin = "https://${UUID.randomUUID()}.invalid/"
    private val positions by lazy { getSharedPreferences("epub_positions", MODE_PRIVATE) }
    private lateinit var key: String
    private val slidingToolbar by lazy { SlidingToolbar(b.toolbar) }
    private var layoutVersion = 0L
    private var chapter = 0
    private var ready = false
    private var restore = 0
    private lateinit var paths: List<String>
    private lateinit var prev: MenuItem
    private lateinit var next: MenuItem

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val file = XFile(intent.getStringExtra("scheme") ?: return finish(),
            intent.getStringExtra("path") ?: return finish(), false, intent.getLongExtra("size", 0))
        key = UUID.nameUUIDFromBytes("${file.scheme}:${file.path}".toByteArray()).toString()
        b = ActivityEpubViewerBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.title = intent.getStringExtra("name")
        b.toolbar.setNavigationOnClickListener { finish() }
        with(b.web.settings) {
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            useWideViewPort = false
            setSupportZoom(false)
            textZoom = positions.getInt("$key.zoom", textZoom)
            displayZoomControls = false
            cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        }
        lifecycleScope.launch {
            var opened: EpubBook? = null
            try {
                book = withContext(Dispatchers.IO) {
                    EpubBook(file).also { opened = it; it.load() }
                }
                opened = null
                paths = book.chapters.map { Uri.decode(it.substringBefore('#')) }
                setupToolbar()
                b.web.webViewClient = ReaderClient()
                setupScrolling()
                restore = positions.getInt("$key.y", 0)
                show(positions.getInt(key, 0).takeIf { it in paths.indices } ?: 0)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                errorMessage()
                finish()
            } finally {
                if (opened != null) withContext(NonCancellable + Dispatchers.IO) { opened?.close() }
            }
        }
    }

    private fun textPinch() = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var zoom = 100f
        private var anchor = 0f
        private var focus = 0f

        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            val web = b.web
            if (!ready || web.contentHeight == 0) return false
            zoom = web.settings.textZoom.toFloat()
            focus = detector.focusY
            // Keep the same relative point in the chapter under the fingers after reflow.
            anchor = (web.scrollY + focus) / web.contentHeight
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(50f, 300f)
            val web = b.web
            val percent = zoom.roundToInt()
            if (web.settings.textZoom == percent) return true
            web.settings.textZoom = percent
            val fraction = anchor
            val offset = focus
            web.postVisualStateCallback(++layoutVersion, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (requestId == layoutVersion && ready && !isDestroyed) {
                        web.scrollTo(0, (fraction * web.contentHeight - offset).roundToInt())
                    }
                }
            })
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private fun setupScrolling() {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val threshold = 64 * resources.displayMetrics.density
        var startX = 0f
        var startY = 0f
        var lastY = 0f
        var atTop = false
        var atBottom = false
        var tracking = false
        var dragging = false
        val pinch = textPinch()
        var pinching = false
        b.web.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                layoutVersion++
                pinching = false
            }
            pinch.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !pinching) {
                // End WebView's single-finger drag before taking over the gesture.
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                view.onTouchEvent(cancel)
                cancel.recycle()
                pinching = true
            }
            val y = event.rawY
            val dy = y - startY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = y
                    lastY = y
                    tracking = ready
                    atTop = !view.canScrollVertically(-1)
                    atBottom = !view.canScrollVertically(1)
                }
                MotionEvent.ACTION_MOVE -> if (tracking) {
                    if (!dragging && maxOf(kotlin.math.abs(dy), kotlin.math.abs(event.rawX - startX)) > slop) {
                        dragging = kotlin.math.abs(dy) > kotlin.math.abs(event.rawX - startX)
                        tracking = dragging
                    }
                    if (dragging) {
                        slidingToolbar.drag(y - lastY, view.canScrollVertically(-1))
                        lastY = y
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        slidingToolbar.release(view.canScrollVertically(-1))
                        if (ready && event.actionMasked == MotionEvent.ACTION_UP) {
                            if (atBottom && dy < -threshold && !view.canScrollVertically(1)) {
                                show(chapter + 1)
                            } else if (atTop && dy > threshold && !view.canScrollVertically(-1) && chapter > 0) {
                                show(chapter - 1)
                            }
                        }
                    }
                    tracking = false
                    dragging = false
                }
            }
            pinching
        }
    }

    private fun setupToolbar() {
        fun action(title: Int, icon: Int, click: () -> Unit) = b.toolbar.menu.add(title).apply {
            setIcon(icon)
            this.icon?.mutate()?.setTint(android.graphics.Color.WHITE)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { click(); true }
        }
        prev = action(R.string.epub_prev, R.drawable.ic_diff_prev) { show(chapter - 1) }
        next = action(R.string.epub_next, R.drawable.ic_diff_next) { show(chapter + 1) }
        action(R.string.epub_contents, R.drawable.ic_epub_contents) {
            val items = book.contents.ifEmpty {
                book.chapters.mapIndexed { i, url -> paths[i].substringAfterLast('/') to url }
            }
            AlertDialog.Builder(this).setTitle(R.string.epub_contents)
                .setItems(items.map { it.first }.toTypedArray()) { _, i ->
                    navigate(origin + items[i].second)
                }.show()
        }
    }

    private fun show(index: Int) {
        if (index in paths.indices) navigate(origin + book.chapters[index])
    }

    private fun navigate(url: String) {
        if (!url.startsWith(origin)) return
        val index = paths.indexOf(Uri.parse(url).path?.removePrefix("/"))
        if (index < 0) return
        layoutVersion++
        chapter = index
        ready = false
        prev.isEnabled = index > 0
        next.isEnabled = index < paths.lastIndex
        for (item in listOf(prev, next)) item.icon?.alpha = if (item.isEnabled) 255 else 90
        b.toolbar.subtitle = "${index + 1} / ${paths.size}"
        b.toolbar.setSubtitleTextColor(android.graphics.Color.WHITE)
        b.web.loadUrl(url)
    }

    private fun errorMessage() {
        Toast.makeText(this, R.string.err_hash_read_error, Toast.LENGTH_SHORT).show()
    }

    private inner class ReaderClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame && request.hasGesture()) navigate(request.url.toString())
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val uri = request.url
            val path = uri.path?.removePrefix("/")
            val type = book.types[path]
            if (uri.toString().startsWith(origin) && path != null && type != null) {
                try {
                    val mime = if (type == "application/xhtml+xml") "text/html" else type
                    val bytes = book.read(path)
                    val stream = when (mime) {
                        "text/html" -> reflow(bytes)
                        "text/css" -> stylesheet(bytes)
                        else -> bytes.inputStream()
                    }
                    val response = WebResourceResponse(mime, "UTF-8", stream)
                    response.responseHeaders = mapOf("Content-Security-Policy" to
                        "default-src 'none'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:; base-uri 'none'; form-action 'none'")
                    return response
                } catch (_: Exception) {
                    // Missing resources must never fall through to the network.
                }
            }
            if (request.isForMainFrame) view.post { errorMessage() }
            return WebResourceResponse("text/plain", "UTF-8", 404, "Missing", emptyMap(), null)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (Uri.parse(url).path?.removePrefix("/") != paths[chapter]) return
            if (restore > 0) view.scrollTo(0, restore)
            restore = 0
            ready = true
        }
    }

    override fun onPause() {
        if (ready) positions.edit()
            .putInt(key, chapter)
            .putInt("$key.y", b.web.scrollY)
            .putInt("$key.zoom", b.web.settings.textZoom)
            .apply()
        super.onPause()
    }

    override fun onDestroy() {
        if (::b.isInitialized) {
            (b.web.parent as? android.view.ViewGroup)?.removeView(b.web)
            b.web.destroy()
        }
        if (::book.isInitialized) lifecycleScope.launch(NonCancellable + Dispatchers.IO) { book.close() }
        super.onDestroy()
    }

    companion object {
        private val layout = """
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
              html, body {
                width:auto !important; min-width:0 !important; max-width:100% !important;
                box-sizing:border-box; overflow-wrap:break-word;
              }
              body { margin-inline:3% !important; }
              article, section, main, div, p, figure, blockquote, pre, table, img, svg, video {
                box-sizing:border-box; max-width:100% !important; min-width:0 !important;
              }
              figure, blockquote { margin-inline:4%; width:auto !important; }
              img:not([style*="height" i][style*="em" i]), svg, video { height:auto !important; }
              img[style*="height" i][style*="em" i] { object-fit:contain; }
              img, svg, figure { float:none !important; }
              :is(div, p, span, a, picture):has(> img, > svg, > a > img) { float:none !important; }
              img:not([width]), img[width$="%"] { width:auto !important; }
              img[width]:not([width$="%"]) { object-fit:scale-down; }
              pre {
                overflow-x:auto !important; white-space:pre !important;
              }
              pre * { white-space:inherit !important; }
              table { display:block; overflow-x:auto; }
            </style>
        """.trimIndent().toByteArray()

        // A book may encode each source line as a separate monospace div.
        // Only group siblings when every element in the container is a matching line.
        private val monospaceRule = Regex(
            """(?:^|[}])([^{}]+)\{[^{}]*?font-family\s*:[^;{}]*?\bmonospace\b""", RegexOption.IGNORE_CASE
        )
        private val lineClass = Regex("""\.([a-zA-Z_][a-zA-Z0-9_-]*)$""")

        private fun stylesheet(bytes: ByteArray): java.io.InputStream {
            val css = String(bytes, Charsets.ISO_8859_1)
            val classes = monospaceRule.findAll(css).flatMap { rule ->
                rule.groupValues[1].split(',').mapNotNull { lineClass.find(it.trim())?.value }
            }.distinct().take(64)
            val extra = buildString {
                for (name in classes) {
                    val group = "div:has(> div$name):not(:has(> :not(div$name)))"
                    append("\n$group")
                    append("{overflow-x:auto !important}")
                    append("$group > div$name, $group > div$name *{white-space:pre !important}")
                }
            }
            return SequenceInputStream(bytes.inputStream(), extra.byteInputStream())
        }

        // Insert after publisher styles without decoding or copying the entire chapter.
        private val headEnd = Regex("""</head\s*>|<body\b""", RegexOption.IGNORE_CASE)

        private fun reflow(bytes: ByteArray): SequenceInputStream {
            // Latin-1 keeps character indices identical to byte offsets in the UTF-8 input.
            val prefix = String(bytes, 0, minOf(bytes.size, 65536), Charsets.ISO_8859_1)
            val at = headEnd.find(prefix)?.range?.first ?: 0
            return SequenceInputStream(Collections.enumeration(listOf(
                bytes.inputStream(0, at), layout.inputStream(), bytes.inputStream(at, bytes.size - at)
            )))
        }

        fun start(context: Context, file: XFile) {
            context.startActivity(Intent(context, EpubViewerActivity::class.java)
                .putExtra("scheme", file.scheme).putExtra("path", file.path)
                .putExtra("name", file.name).putExtra("size", file.size))
        }
    }
}
