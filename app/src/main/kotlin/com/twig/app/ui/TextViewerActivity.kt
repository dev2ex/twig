package com.twig.app.ui

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.Layout
import android.text.Spannable
import android.text.Spanned
import android.text.method.KeyListener
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.twig.app.TwigActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.twig.app.Connections
import com.twig.app.Format
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.TextCodec
import com.twig.app.TextEncodingStore
import com.twig.app.databinding.ActivityTextViewerBinding
import com.twig.core.FsRegistry
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.UUID

/**
 * Built-in plain-text viewer / editor. Reads through [FsRegistry]'s `openInput`, so text files on local storage, inside
 * archives, on FTP, etc. can all be viewed directly — no need to extract / download first. Another reuse of the unified
 * FileSystem abstraction. Recognised code extensions go through [CodeHighlighter] for lexical highlighting (themes
 * like Monokai, switchable from the menu); the search icon in the action bar opens a search bar, highlights every hit,
 * and ▲▼ jump between them.
 *
 * Markdown and HTML open rendered by default. The pencil opens the source editor when available.
 * "Open as text" in the long-press menu opens read-only source.
 *
 * Editing: the same EditText toggles read-only / editable in place ([enterEdit]); save goes through [writeAtomically]
 * back to the same source. Editing is disallowed in three cases (see [editBlockReason] and [canEdit]) — all are
 * scenarios where "save would destroy the original file", better not to expose the entry:
 *  1. The file exceeded [MAX_BYTES] and was truncated — saving would chop the file down to 1 MB;
 *  2. **No encoding strictly decoded it** — the U+FFFDs produced by [readTextFile]'s lenient decode would be
 *     irreversible damage on save;
 *  3. The source is read-only overall (7z/RAR/restic/git viewer/`share`) or the entry isn't writable.
 *
 * ★ Encoding isn't a binary "UTF-8 vs non-UTF-8" — [TextCodec] recognising a file as GBK (etc.) is still editable,
 * but it **must be written back in the original encoding** ([fileCharset] + [fileBom]) — saving as UTF-8 leaves the
 * contents character-for-character unchanged, but other programs then open it as mojibake. When the original encoding
 * can't represent a newly-typed character (e.g. emoji inside GBK), the save fails; that's when we ask the user whether
 * to convert to UTF-8.
 */
class TextViewerActivity : TwigActivity() {

    private lateinit var b: ActivityTextViewerBinding
    private var raw: String = ""
    private var rawLower: String = ""
    private var tokens: List<CodeHighlighter.Token> = emptyList()
    private var isCode = false
    private var isMarkdown = false
    private lateinit var currentFile: XFile
    private var saveParent: XFile? = null
    private val saveAsDialog = SaveAsDialog(this)
    private val webFilePicker = WebViewFilePicker(this)
    private val previewDownloads = PreviewDownloads(this, saveAsDialog)
    private var fileName: String = ""
    private var lang: CodeHighlighter.Lang? = null
    private var isHtml = false
    private var isPreviewable = false
    private var previewMode = false
    // The request interceptor reads the current preview's network permission on a background thread.
    @Volatile private var loadExternalResources = false
    private var markdownExternalResources = false
    private val temporaryPreviewId by lazy { UUID.randomUUID().toString() }
    private val htmlPreviewPreferences by lazy { getSharedPreferences("twig_html_preview", MODE_PRIVATE) }
    private val temporaryHtmlPermissions = mutableSetOf<String>()
    private var javascriptMenuItem: MenuItem? = null
    private var externalResourcesMenuItem: MenuItem? = null
    private var previewScrollToRestore: Pair<Int, Int>? = null

    @Volatile private var htmlDocument: HtmlDocument? = null
    private var htmlPreviewVersion = 0
    // Return to the selected view when editing ends.
    private var previewHome = false
    private var sourceLoaded = false
    private var searchMenuItem: MenuItem? = null

    // Edit state
    private var truncated = false

    /** Encoding used when reading; null = no encoding strictly decoded it (lenient UTF-8 display); editing is disallowed. */
    private var fileCharset: Charset? = Charsets.UTF_8
    private var selectedCharset: Charset? = null
    private var loading = false

    /** Original BOM at the file's head (stripped during decode); restored verbatim on save. */
    private var fileBom: ByteArray? = null
    private var canEdit = false
    private var editMode = false
    private var dirty = false
    private var saving = false
    private var liveHighlight = false
    private var settingText = false // applyTheme's setText shouldn't be treated as a user edit
    private var hlGen = 0 // invalidation marker for in-flight re-highlighting
    private var editMenuItem: MenuItem? = null
    private var saveMenuItem: MenuItem? = null
    private var saveAsMenuItem: MenuItem? = null
    private var softBreaksMenuItem: MenuItem? = null
    private var wrapMenuItem: MenuItem? = null
    private var lineNumbersMenuItem: MenuItem? = null
    private var themeMenuItem: MenuItem? = null

    /** Read-only state removes the keyListener (still selectable / copyable); edit state restores it — the original lives here. */
    private var savedKeyListener: KeyListener? = null

    // Pinch-zoom font size: in sp, restored from Prefs in onCreate, written back on gesture end.
    private var contentTextSizeSp = 13f

    // Search state: hit offsets, current index, applied highlight spans (must be re-applied after theme change rebuilds text)
    private var matches: List<Int> = emptyList()
    private var matchLen = 0
    private var cur = -1
    private val hitSpans = ArrayList<Any>()
    private var curSpan: Any? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityTextViewerBinding.inflate(layoutInflater)
        setContentView(b.root)

        val scheme = intent.getStringExtra(EXTRA_SCHEME) ?: return finish()
        val path = intent.getStringExtra(EXTRA_PATH) ?: return finish()
        val name = intent.getStringExtra(EXTRA_NAME) ?: path

        fileName = name
        saveParent = intent.getStringExtra(EXTRA_SAVE_PARENT)?.let { XFile(scheme, it, true) }
        b.toolbar.title = name
        b.toolbar.setNavigationOnClickListener { handleBack() }
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(name))

        // Read-only state: remove the keyListener — no keyboard pop, no cursor. Just removing it isn't enough;
        // we also need setTextIsSelectable(true) to truly guarantee long-press select/copy (it doesn't touch
        // keyListener, only manages movement method and focusable/clickable, and subsequent setText still passes
        // BufferType.EDITABLE explicitly — it won't get internally changed to SPANNABLE). Enter edit mode and just
        // restore the keyListener (see enterEdit) — no view swap, no text move.
        savedKeyListener = b.content.keyListener
        b.content.keyListener = null
        b.content.setTextIsSelectable(true)
        WebSearch.attach(b.content)
        b.content.isCursorVisible = false
        b.content.breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
        b.content.hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        wireEditor()

        b.lineNumbers.target = b.content
        b.lineNumbers.numberColor = ContextCompat.getColor(this, R.color.text_secondary)
        applyLineNumbers()

        // Font size: restored from last remembered value; pinch-zoom adjusts in real time, written back to Prefs on release.
        contentTextSizeSp = Prefs.viewerTextSize(this)
        b.content.setTextSize(TypedValue.COMPLEX_UNIT_SP, contentTextSizeSp)
        b.scroll.onScale = { factor -> applyTextSize(contentTextSizeSp * factor) }
        b.scroll.onScaleEnd = { Prefs.setViewerTextSize(this, contentTextSizeSp) }

        // Horizontal scroll indicator pinned to the viewport's bottom (native draws at the content's bottom edge, hidden if you don't scroll to the end)
        b.scroll.hsv = b.hscroll
        b.hscroll.setOnScrollChangeListener { _, _, _, _, _ -> b.scroll.invalidate() }

        searchMenuItem = b.toolbar.menu.add(R.string.action_search).apply {
            setIcon(R.drawable.ic_search)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { toggleSearch(true); true }
        }
        editMenuItem = b.toolbar.menu.add(R.string.viewer_edit).apply {
            setIcon(R.drawable.ic_edit)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            isVisible = false
            setOnMenuItemClickListener {
                if (isHtml && previewMode) openHtmlSource() else enterEdit()
                true
            }
        }
        saveMenuItem = b.toolbar.menu.add(0, R.id.viewer_save, 0, R.string.viewer_save).apply {
            setIcon(R.drawable.ic_save)
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            isVisible = false
            setOnMenuItemClickListener { save(); true }
        }
        saveAsMenuItem = b.toolbar.menu.add(0, R.id.viewer_save_as, 0, R.string.save_as).apply {
            isVisible = false
            setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener { saveAs(); true }
        }
        b.toolbar.menu.add(0, R.id.viewer_encoding, 0, R.string.settings_text_charsets).apply {
            setOnMenuItemClickListener { pickEncoding(); true }
        }
        javascriptMenuItem = b.toolbar.menu.add(R.string.viewer_enable_javascript).apply {
            isVisible = false
            isCheckable = true
            setOnMenuItemClickListener {
                val script = htmlDocument?.script ?: return@setOnMenuItemClickListener false
                setPreviewPermission(script, HtmlPreviewPermission.JAVASCRIPT, !b.webview.settings.javaScriptEnabled)
                b.webview.stopLoading()
                reloadPreview()
                true
            }
        }
        externalResourcesMenuItem = b.toolbar.menu.add(R.string.viewer_load_external_resources).apply {
            isVisible = false
            setOnMenuItemClickListener {
                val script = htmlDocument?.script
                if (script != null) {
                    setPreviewPermission(script, HtmlPreviewPermission.EXTERNAL_RESOURCES, !loadExternalResources)
                } else {
                    markdownExternalResources = true
                }
                b.webview.stopLoading()
                reloadPreview()
                true
            }
        }
        softBreaksMenuItem = b.toolbar.menu.add(R.string.viewer_markdown_soft_breaks).apply {
            isVisible = false
            isCheckable = true
            setOnMenuItemClickListener {
                val on = !Prefs.markdownSoftBreaks(this@TextViewerActivity)
                Prefs.setMarkdownSoftBreaks(this@TextViewerActivity, on)
                reloadPreview()
                true
            }
        }
        wrapMenuItem = b.toolbar.menu.add(R.string.viewer_wrap).apply {
            isCheckable = true
            isChecked = Prefs.viewerWrap(this@TextViewerActivity)
            setOnMenuItemClickListener {
                val on = !Prefs.viewerWrap(this@TextViewerActivity)
                Prefs.setViewerWrap(this@TextViewerActivity, on)
                it.isChecked = on
                applyWrap()
                true
            }
        }
        lineNumbersMenuItem = b.toolbar.menu.add(R.string.viewer_line_numbers).setOnMenuItemClickListener {
            pickLineNumbers()
            true
        }
        val previewFormat = intent.getStringExtra(EXTRA_PREVIEW_FORMAT)
        lang = CodeHighlighter.langFor(previewFormat?.let { "preview.$it" } ?: name)
        if (lang != null) {
            themeMenuItem = b.toolbar.menu.add(R.string.viewer_theme).setOnMenuItemClickListener { pickTheme(); true }
        }
        val ext = previewFormat ?: name.substringAfterLast('.', "").lowercase()
        isHtml = ext == "html" || ext == "htm"
        isPreviewable = isHtml || lang?.markdown == true
        b.hscroll.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) applyWrap()
        }
        b.scroll.post { applyWrap() }

        // Carry the displayName: content:// paths don't include the file name; losing it means losing the extension (used for syntax-highlight / preview detection)
        currentFile = XFile(scheme = scheme, path = path, isDir = false, displayName = name,
            size = intent.getLongExtra(EXTRA_SIZE, 0), lastModified = intent.getLongExtra(EXTRA_MODIFIED, 0))
        selectedCharset = TextEncodingStore.get(this, currentFile)
        setupWebView()
        wireSearchBar()
        val startPreview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
        if (isHtml && startPreview && !intent.getBooleanExtra(EXTRA_EDIT, false)) {
            previewHome = true
            showDocumentPreview()
        } else {
            load(currentFile, startPreview)
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() = handleBack()

    override fun onStop() {
        previewDownloads.stop()
        super.onStop()
    }

    override fun onDestroy() {
        webFilePicker.cancel()
        previewDownloads.destroy()
        saveAsDialog.destroy()
        b.content.removeCallbacks(relightTask)
        super.onDestroy()
    }

    /** Back during editing: first exit edit state, prompt on unsaved changes; only really exit if neither applies. */
    private fun handleBack() {
        when {
            saving || saveAsDialog.isSaving -> return // write in progress, don't let the Activity run away
            editMode && dirty -> confirmDiscard()
            editMode -> exitEdit()
            isHtml && previewHome && !previewMode -> showDocumentPreview()
            else -> finish()
        }
    }

    /**
     * Static previews resolve relative resources through the document's filesystem.
     * Scripted previews use a separate origin and restrict relative resources to the local document directory.
     * External resources need session consent. Cross-document navigation stays outside the preview.
     */
    private fun setupWebView() {
        b.webview.settings.javaScriptEnabled = false
        b.webview.settings.allowFileAccess = false
        b.webview.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(b.webview, false)
        b.webview.settings.blockNetworkLoads = true
        b.webview.settings.setSupportZoom(true)
        b.webview.settings.builtInZoomControls = true
        b.webview.settings.displayZoomControls = false
        b.webview.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView, icon: Bitmap) {
                val document = htmlDocument ?: return
                if (previewMode && view.url?.substringBefore('#') == document.url) {
                    Thumbs.recordHtmlFavicon(this@TextViewerActivity, document.file, icon)
                }
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams): Boolean {
                if (activeScriptOrigin(view) != null) {
                    return webFilePicker.open(callback, params)
                }
                callback.onReceiveValue(null)
                return true
            }
        }
        b.webview.setDownloadListener { url, agent, disposition, mime, size ->
            val origin = activeScriptOrigin(b.webview)
            if (origin != null && url != null) {
                previewDownloads.offer(b.webview, origin, loadExternalResources, url, agent.orEmpty(), disposition, mime, size)
            }
        }
        b.webview.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                val document = htmlDocument
                val script = document?.script
                // Inline image URLs stay in WebView. They do not require network permission.
                if (script != null && !request.isForMainFrame &&
                    request.url.toString().startsWith("data:image/", ignoreCase = true)
                ) return null
                if (isScriptHost(request.url.host) &&
                    (request.url.host != script?.host || request.url.scheme != "https")
                ) return emptyResponse()
                val previewHost = script?.host ?: WEBVIEW_HOST
                if (request.url.scheme != "https" || request.url.host != previewHost ||
                    (script != null && request.url.port != -1 && request.url.port != 443)
                ) {
                    if (request.url.host == WEBVIEW_HOST || request.url.host == script?.host) return emptyResponse()
                    val network = request.url.scheme == "http" || request.url.scheme == "https"
                    return if (loadExternalResources && network) null else emptyResponse()
                }
                if (request.isForMainFrame && document != null && request.url.toString() == document.url) {
                    return runCatching {
                        openHtmlResponse(document)
                    }.getOrElse {
                        val message = getString(R.string.viewer_load_failed, it.message.orEmpty())
                        WebResourceResponse("text/plain", "UTF-8", message.byteInputStream())
                    }
                }
                return runCatching {
                    // Uri.path is already decoded, and the base URL itself is the file's real directory
                    // (see webviewBaseUrl()), so when the browser resolves "../" it climbs along the real directory
                    // depth, not getting truncated at a "fake root" earlier — parent-directory relative refs just work.
                    val abs = normalizePath(request.url.path.orEmpty().ifEmpty { return emptyResponse() })
                    if (script != null) {
                        if (request.method != "GET" || request.isForMainFrame) return emptyResponse()
                        val canonicalPrefix = script.canonicalPrefix ?: return emptyResponse()
                        if (!abs.startsWith(script.pathPrefix)) return emptyResponse()
                        val resource = File(abs).canonicalFile
                        if (!resource.path.startsWith(canonicalPrefix) || !resource.isFile) return emptyResponse()
                        val mime = when (resource.extension.lowercase()) {
                            "js", "mjs" -> "text/javascript"
                            "css" -> "text/css"
                            "ico" -> "image/x-icon"
                            else -> OpenFiles.mimeOf(resource.name).takeIf { it.startsWith("image/") }
                                ?: return emptyResponse()
                        }
                        return WebResourceResponse(
                            mime, null, 200, "OK", PREVIEW_RESOURCE_HEADERS, resource.inputStream(),
                        )
                    }
                    val target = XFile(currentFile.scheme, abs, isDir = false)
                    val input = FsRegistry.of(target).openInput(target)
                    WebResourceResponse(OpenFiles.mimeOf(target.name), "", input)
                // Never fall back to WebView's loader, even when a relative resource is missing.
                }.getOrElse { emptyResponse() }
            }

            override fun onPageFinished(view: WebView, url: String) {
                val position = previewScrollToRestore ?: return
                previewScrollToRestore = null
                view.post { view.scrollTo(position.first, position.second) }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val script = htmlDocument?.script
                if ((url.scheme == "http" || url.scheme == "https") &&
                    url.host != WEBVIEW_HOST && !isScriptHost(url.host) &&
                    (script == null || request.isForMainFrame && request.hasGesture())
                ) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }
        }
        // Hit counter for preview-mode search (see runPreviewSearch). Only the final callback of a
        // pass carries the real total — the interim ones stream partial counts as the page is walked.
        b.webview.setFindListener { active, count, done ->
            if (!done) return@setFindListener
            b.searchCount.text = if (count == 0) "0" else "${active + 1}/$count"
        }
    }

    private fun activeScriptOrigin(view: WebView): String? {
        if (!previewMode) return null
        val host = htmlDocument?.script?.host ?: return null
        val origin = "https://$host"
        return origin.takeIf { view.url?.startsWith("$origin/") == true }
    }

    private fun reloadPreview() {
        previewScrollToRestore = b.webview.scrollX to b.webview.scrollY
        renderPreview()
    }

    private fun scriptPreview(file: XFile): ScriptPreview {
        val source = when (file.scheme) {
            "file", "saf" -> file.scheme
            else -> Connections.ofScheme(file.scheme)?.let {
                "connection\u0000${it.type}\u0000${it.label()}\u0000${it.domain}\u0000${it.user}"
            }
        }
        val identity = source ?: "temporary\u0000$temporaryPreviewId\u0000${file.scheme}"
        val hash = MessageDigest.getInstance("SHA-256").digest("$identity\u0000${file.path}".toByteArray())
            .take(20).joinToString("") { "%02x".format(it) }
        // Separate registrable domains prevent a Domain cookie from being shared across documents.
        val host = "$SCRIPT_HOST_PREFIX$hash.invalid"
        // Only direct local files have a canonical path we can check before opening a resource.
        val directory = if (file.scheme == "file") File(file.parentPath) else null
        return ScriptPreview(host, normalizePath(file.parentPath).trimEnd('/') + "/", directory, source != null)
    }

    private fun hasPreviewPermission(script: ScriptPreview, permission: HtmlPreviewPermission): Boolean {
        val key = "${script.host}.${permission.key}"
        return if (script.persistent) htmlPreviewPreferences.getBoolean(key, false) else key in temporaryHtmlPermissions
    }

    private fun setPreviewPermission(script: ScriptPreview, permission: HtmlPreviewPermission, enabled: Boolean) {
        val key = "${script.host}.${permission.key}"
        if (script.persistent) {
            val editor = htmlPreviewPreferences.edit()
            if (enabled) editor.putBoolean(key, true) else editor.remove(key)
            editor.apply()
        } else if (enabled) {
            temporaryHtmlPermissions.add(key)
        } else {
            temporaryHtmlPermissions.remove(key)
        }
    }

    private fun applyPreviewNetworkPermission(allowed: Boolean) {
        loadExternalResources = allowed
        b.webview.settings.blockNetworkLoads = !allowed
    }

    private fun openHtmlResponse(document: HtmlDocument): WebResourceResponse {
        val input = document.text?.byteInputStream() ?: FsRegistry.of(document.file).openInput(document.file)
        if (document.charset != null) {
            return WebResourceResponse("text/html", document.charset, 200, "OK", document.headers, input)
        }
        val buffered = input.buffered(HTML_ENCODING_SAMPLE_BYTES + 1)
        try {
            // Detect the encoding from a short prefix, then replay it from the same stream.
            buffered.mark(HTML_ENCODING_SAMPLE_BYTES + 1)
            val charset = readTextFile(buffered, HTML_ENCODING_SAMPLE_BYTES, sample = true).charset ?: Charsets.UTF_8
            buffered.reset()
            return WebResourceResponse("text/html", charset.name(), 200, "OK", document.headers, buffered)
        } catch (error: Exception) {
            runCatching { buffered.close() }
            throw error
        }
    }

    private fun showDocumentPreview() {
        previewMode = true
        renderPreview()
        applyPreviewVisibility()
    }

    private fun renderPreview() {
        webFilePicker.cancel()
        previewDownloads.cancelRead()
        val script = if (isHtml) scriptPreview(currentFile) else null
        val javascript = script != null && hasPreviewPermission(script, HtmlPreviewPermission.JAVASCRIPT)
        val external = if (script == null) markdownExternalResources
            else hasPreviewPermission(script, HtmlPreviewPermission.EXTERNAL_RESOURCES)
        applyPreviewNetworkPermission(external)
        externalResourcesMenuItem?.isCheckable = script != null
        externalResourcesMenuItem?.isChecked = script != null && external
        b.webview.settings.domStorageEnabled = javascript
        javascriptMenuItem?.isChecked = javascript
        if (script != null) {
            b.webview.settings.javaScriptEnabled = javascript
            val url = webviewBaseUrl(script.host) + Uri.encode(currentFile.name) + "?preview=" + ++htmlPreviewVersion
            val text = raw.takeIf { sourceLoaded && !truncated }
            val charset = when {
                text != null -> "UTF-8"
                sourceLoaded -> fileCharset?.name()
                else -> selectedCharset?.name()
            }
            val network = if (external) " http: https:" else ""
            val scripts = if (javascript) "'self' 'unsafe-inline' blob:$network" else "'none'"
            // WebView does not consistently expose the request destination to the interceptor.
            // CSP confines the allowed file types to their browser load paths. Blob reads support export.
            val headers = PREVIEW_RESOURCE_HEADERS + mapOf(
                "Content-Security-Policy" to
                    "default-src 'none'; script-src $scripts; " +
                    "style-src 'self' 'unsafe-inline'$network; img-src 'self' data: blob:$network; " +
                    "connect-src blob:; child-src 'none'; worker-src 'none'; form-action 'none'; base-uri 'none'",
                "Referrer-Policy" to "no-referrer",
                "X-DNS-Prefetch-Control" to "off",
            )
            htmlDocument = HtmlDocument(url, currentFile, charset, text, headers, script)
            b.webview.loadUrl(url)
            return
        }
        htmlDocument = null
        val preserveSoftBreaks = Prefs.markdownSoftBreaks(this)
        softBreaksMenuItem?.isChecked = preserveSoftBreaks
        val markdown = MarkdownHtml.render(raw, preserveSoftBreaks)
        // Markdown's CSP permits only the generated table layout script.
        b.webview.settings.javaScriptEnabled = markdown.hasTableLayout
        b.webview.loadDataWithBaseURL(webviewBaseUrl(), markdown.html, "text/html", "utf-8", null)
    }

    /**
     * A fake origin (no network) + the file's real directory path, composed into the base URL for relative-resource
     * resolution. The path depth must be real — using a fixed root ("https://host/") would make the browser's
     * "../xxx" parse truncate at the root (RFC 3986 remove_dot_segments has nothing left to climb past an empty path),
     * so parent-directory relative references would forever break, and only siblings / sub-dirs work. Laying out
     * the base URL at the real directory depth lets ".." climb up along the real hierarchy.
     */
    private fun webviewBaseUrl(host: String = WEBVIEW_HOST): String {
        val dir = currentFile.parentPath.trim('/')
        val encoded = if (dir.isEmpty()) "" else dir.split('/').joinToString("/") { Uri.encode(it) }
        return if (encoded.isEmpty()) "https://$host/" else "https://$host/$encoded/"
    }

    private fun applyPreviewVisibility() {
        if (!previewMode && (htmlDocument != null || b.webview.settings.javaScriptEnabled)) {
            webFilePicker.cancel()
            previewDownloads.cancelRead()
            b.webview.settings.javaScriptEnabled = false
            b.webview.settings.domStorageEnabled = false
            b.webview.stopLoading()
            htmlDocument = null
            applyPreviewNetworkPermission(false)
            b.webview.loadUrl("about:blank")
        }
        b.scroll.visibility = if (previewMode) View.GONE else View.VISIBLE
        b.webview.visibility = if (previewMode) View.VISIBLE else View.GONE
        syncNavBar() // preview page's background is the markdown set (follows system light/dark), unrelated to the code theme
        syncEditMenu()
    }

    /** Normalize path: collapse `.`/`..`, strip extra slashes (same algorithm as [com.twig.app.M3uPlaylist]). */
    private fun normalizePath(path: String): String {
        val stack = ArrayList<String>()
        for (p in path.split('/')) when (p) {
            "", "." -> {}
            ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
            else -> stack.add(p)
        }
        return "/" + stack.joinToString("/")
    }

    /**
     * Word wrap: TextView inside HorizontalScrollView is measured as UNSPECIFIED, so layoutParams width doesn't apply,
     * but maxWidth still takes effect in non-EXACTLY mode — clamp to viewport width and lines wrap; horizontal
     * scroll naturally disappears. Turning it off restores MAX_VALUE and we go back to long-line horizontal scroll.
     * No need to touch the layout hierarchy.
     */
    private fun applyTextSize(sp: Float) {
        contentTextSizeSp = sp.coerceIn(MIN_TEXT_SIZE_SP, MAX_TEXT_SIZE_SP)
        b.content.setTextSize(TypedValue.COMPLEX_UNIT_SP, contentTextSizeSp)
        b.lineNumbers.requestLayout()
        b.lineNumbers.invalidate()
    }

    private fun applyWrap() {
        b.content.maxWidth = if (Prefs.viewerWrap(this)) {
            // Subtract the cursor pad: CodeEditText adds it back after measuring; without subtracting,
            // wrap ends up a few pixels wider than the viewport and a phantom horizontal scroll appears.
            // Also subtract the gutter: it shares the row with hscroll (layout_weight="1"), so the space
            // actually available to content is narrower than the whole viewport by the gutter's width.
            val vp = if (b.scroll.width > 0) b.scroll.width else resources.displayMetrics.widthPixels
            val gutter = if (b.lineNumbers.visibility == View.VISIBLE) b.lineNumbers.width else 0
            (vp - gutter - b.content.cursorPad).coerceAtLeast(1)
        } else {
            Int.MAX_VALUE
        }
        b.lineNumbers.invalidate()
    }

    private fun pickLineNumbers() {
        val positions = Prefs.ViewerLineNumbers.entries
        val labels = arrayOf(
            getString(R.string.compare_side_left),
            getString(R.string.compare_side_right),
            getString(R.string.common_off),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.viewer_line_numbers)
            .setSingleChoiceItems(labels, positions.indexOf(Prefs.viewerLineNumbers(this))) { dialog, which ->
                Prefs.setViewerLineNumbers(this, positions[which])
                applyLineNumbers()
                dialog.dismiss()
            }
            .show()
    }

    private fun applyLineNumbers() {
        val position = Prefs.viewerLineNumbers(this)
        val onRight = position == Prefs.ViewerLineNumbers.RIGHT
        val visible = position != Prefs.ViewerLineNumbers.OFF
        b.editorRow.layoutDirection = if (onRight) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        b.lineNumbers.visibility = if (visible) View.VISIBLE else View.GONE
        val inset = (12 * resources.displayMetrics.density).toInt()
        val gutterInset = b.content.cursorPad
        b.content.setPadding(
            if (visible && !onRight) gutterInset else inset,
            b.content.paddingTop,
            if (visible && onRight) gutterInset else inset,
            b.content.paddingBottom,
        )
        refreshLineNumbers()
        applyWrap()
    }

    /** [LineNumberGutter] rereads [b.content]'s live Layout on every draw for row positions — this only needs to
     * keep its logical line count (hence gutter width) and redraw in sync after text or size changes. */
    private fun refreshLineNumbers() {
        val text = b.content.text
        b.lineNumbers.lineCount = if (text.isNullOrEmpty()) 1 else text.count { it == '\n' } + 1
        b.lineNumbers.invalidate()
    }

    // ---- Search ----

    private fun wireSearchBar() {
        b.searchInput.doAfterTextChanged { runSearch(jumpFirst = true) }
        b.searchInput.setOnEditorActionListener { _, _, _ -> move(1); true }
        b.searchPrev.setOnClickListener { move(-1) }
        b.searchNext.setOnClickListener { move(1) }
        b.searchClose.setOnClickListener { toggleSearch(false) }
    }

    private fun toggleSearch(show: Boolean) {
        b.searchBar.visibility = if (show) View.VISIBLE else View.GONE
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (show) {
            b.searchInput.requestFocus()
            imm.showSoftInput(b.searchInput, 0)
        } else {
            imm.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
            b.searchInput.setText("")
            runSearch(jumpFirst = false) // clear highlights
            // Unconditional: entering edit mode leaves preview *first* and closes the bar after,
            // so by now previewMode is already false while the render still holds its matches.
            b.webview.clearMatches()
        }
    }

    /**
     * Full-text search and highlight every hit (case-insensitive, hit count capped to guard against
     * pathological input). In preview mode the source text isn't what's on screen, so the search is
     * handed to the WebView instead — see [runPreviewSearch].
     */
    private fun runSearch(jumpFirst: Boolean) {
        if (previewMode) {
            runPreviewSearch(b.searchInput.text.toString())
            return
        }
        val sp = b.content.text as? Spannable
        hitSpans.forEach { sp?.removeSpan(it) }
        hitSpans.clear()
        curSpan?.let { sp?.removeSpan(it) }
        curSpan = null
        cur = -1
        val q = b.searchInput.text.toString()
        matchLen = q.length
        if (q.isEmpty() || sp == null) {
            matches = emptyList()
            b.searchCount.text = ""
            return
        }
        val ql = q.lowercase()
        val list = ArrayList<Int>()
        var i = rawLower.indexOf(ql)
        while (i >= 0 && list.size < MAX_MATCHES) {
            list.add(i)
            i = rawLower.indexOf(ql, i + ql.length)
        }
        matches = list
        for (m in list) {
            val s = BackgroundColorSpan(HIT_BG)
            sp.setSpan(s, m, m + matchLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            hitSpans.add(s)
        }
        if (list.isEmpty()) b.searchCount.text = "0" else if (jumpFirst) jumpTo(0)
    }

    /**
     * Preview-mode search: the WebView's own find-in-page rather than our offsets into [raw].
     * The rendered page is a different document from the source — a markdown table becomes cells,
     * a fenced block becomes a `<pre>`, and `**bold**`'s asterisks aren't on screen at all — so a
     * source offset has nothing to scroll to. Find-in-page highlights and scrolls in the rendered
     * layout, and reports its counts through the [setFindListener] wired in [setupWebView].
     */
    private fun runPreviewSearch(query: String) {
        b.webview.clearMatches()
        if (query.isEmpty()) {
            b.searchCount.text = ""
            return
        }
        b.webview.findAllAsync(query)
    }

    private fun move(delta: Int) {
        // findNext wraps around by itself and re-fires the find listener with the new ordinal.
        if (previewMode) {
            b.webview.findNext(delta > 0)
            return
        }
        if (matches.isEmpty()) return
        jumpTo((cur + delta + matches.size) % matches.size)
    }

    private fun jumpTo(index: Int) {
        val sp = b.content.text as? Spannable ?: return
        cur = index
        val pos = matches[index]
        curSpan?.let { sp.removeSpan(it) }
        val s = BackgroundColorSpan(CUR_BG)
        sp.setSpan(s, pos, pos + matchLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        curSpan = s
        b.searchCount.text = "${index + 1}/${matches.size}"
        b.content.post {
            val layout = b.content.layout ?: return@post
            val line = layout.getLineForOffset(pos)
            val y = layout.getLineTop(line) - b.scroll.height / 3
            b.scroll.smoothScrollTo(0, maxOf(0, y))
            val x = layout.getPrimaryHorizontal(pos).toInt() - b.hscroll.width / 3
            b.hscroll.smoothScrollTo(maxOf(0, x), 0)
        }
    }

    // ---- Editing ----

    private fun wireEditor() {
        b.content.doAfterTextChanged {
            refreshLineNumbers()
            if (settingText || !editMode) return@doAfterTextChanged
            hlGen++ // text changed, in-flight token batch invalidated
            if (!dirty) {
                dirty = true
                updateTitle()
            }
            if (liveHighlight) scheduleRelight()
        }
    }

    /** Reason editing is blocked; null means it's allowed. A non-writable source isn't in this list — that case simply doesn't expose the entry. */
    private fun editBlockReason(): String? = when {
        truncated -> getString(R.string.viewer_readonly_truncated, Format.size(MAX_BYTES))
        fileCharset == null -> getString(R.string.viewer_readonly_encoding)
        else -> null
    }

    private fun openHtmlSource() {
        if (loading) return
        if (!sourceLoaded) {
            load(currentFile, startPreview = true, openSourceAfterLoad = true)
            return
        }
        previewMode = false
        applyPreviewVisibility()
        if (canEdit) enterEdit() else toast(getString(R.string.share_readonly))
        if (!editMode) runSearch(false)
    }

    private fun enterEdit() {
        if (loading) return
        editBlockReason()?.let { toast(it); return }
        if (!canEdit) return
        // Editing always happens on the source text, so the pencil doubles as "leave the render".
        // [exitEdit] brings the preview back, so the pair reads as one preview <-> edit round trip.
        if (previewMode) {
            previewMode = false
            applyPreviewVisibility()
        }
        editMode = true
        if (b.searchBar.visibility == View.VISIBLE) toggleSearch(false)
        b.content.keyListener = savedKeyListener
        b.content.isCursorVisible = true
        // ★ The cursor blink timer only restarts on **actual focus change** (Editor.onFocusChanged → makeBlink),
        //   and setCursorVisible(true) just invalidates once. When entering edit mode the body is **already focused**
        //   — onCreate's setTextIsSelectable made it the page's only focusable view, so layout auto-focuses it,
        //   and requestFocus() returns immediately without doing anything. So if the cursor drawn that frame happens
        //   to be in the "off" phase, no one ever repaints it, and the symptom is "cursor is invisible, type one character
        //   to make it appear" (text change goes through handleTextChanged → makeBlink). clearFocus first to force a real
        //   focus change; internally it makes the root view find focus again — the body is the only focusable, so focus
        //   cycles around in place, and the blink comes alive.
        b.content.clearFocus()
        b.content.clearFocus()
        b.content.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(b.content, 0)
        syncEditMenu()
    }

    private fun exitEdit() {
        editMode = false
        b.content.keyListener = null
        b.content.isCursorVisible = false
        b.content.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(b.content.windowToken, 0)
        syncEditMenu()
        if (previewHome) showDocumentPreview()
    }

    private fun syncEditMenu() {
        // Read-only text can be reloaded from disk and may exceed Binder's state limit.
        b.content.isSaveEnabled = editMode
        editMenuItem?.isVisible = !editMode && (canEdit || isHtml && previewMode)
        saveMenuItem?.isVisible = editMode
        saveAsMenuItem?.isVisible = editMode
        if (editMode) {
            ToolbarLongPress.bind(b.toolbar, actions = mapOf(R.id.viewer_save to { save(exitAfter = true) }))
        }
        // Search yields to editing: hit offsets get scrambled by edits
        searchMenuItem?.isVisible = !editMode
        javascriptMenuItem?.isVisible = previewMode && isHtml
        externalResourcesMenuItem?.isVisible = previewMode
        // Wrap/line numbers/theme act on the raw-text view (b.content); the rendered
        // WebView has none of those, so they are noise while a markdown/HTML preview is showing.
        softBreaksMenuItem?.isVisible = previewMode && !isHtml
        wrapMenuItem?.isVisible = !previewMode
        lineNumbersMenuItem?.isVisible = !previewMode
        themeMenuItem?.isVisible = !previewMode && isCode
    }

    private fun updateTitle() {
        b.toolbar.title = if (dirty) "*$fileName" else fileName
    }

    private fun confirmDiscard() {
        AlertDialog.Builder(this)
            .setTitle(R.string.viewer_discard_title)
            .setMessage(R.string.viewer_discard_msg)
            .setPositiveButton(R.string.viewer_save) { _, _ -> save(exitAfter = true) }
            .setNegativeButton(R.string.viewer_discard_ok) { _, _ ->
                dirty = false
                applyTheme() // discard changes, lay raw back down
                updateTitle()
                exitEdit()
            }
            .setNeutralButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Save. **Write back in the encoding the file was read with**, not always UTF-8: a GBK file silently converted to
     * UTF-8 shows no anomaly in twig (it recognises it itself), but other programs open it as mojibake — the user
     * changed one line, and the whole file is ruined.
     *
     * If the original encoding can't represent the new content (e.g. emoji inside GBK), don't force-save:
     * [TextCodec.encode] returns null, surface the stuck characters and let the user pick "save as UTF-8" or go back.
     */
    private fun save(exitAfter: Boolean = false) {
        if (loading || saving || saveAsDialog.isSaving) return
        val text = b.content.text.toString()
        val cs = fileCharset ?: Charsets.UTF_8 // fallback: if we got into edit state, decoding must have succeeded once
        val bytes = TextCodec.encode(text, cs, fileBom)
        if (bytes == null) {
            askConvertUtf8(cs, text) {
                fileCharset = Charsets.UTF_8
                fileBom = null
                updateEncodingLabel()
                save(exitAfter)
            }
            return
        }
        saving = true
        b.loadingBox.visibility = View.VISIBLE
        lifecycleScope.launch {
            val r = runCatching {
                withContext(Dispatchers.IO) {
                    writeAtomically(currentFile, bytes, saveParent)
                }
            }
            saving = false
            b.loadingBox.visibility = View.GONE
            r.fold(
                onSuccess = { saved ->
                    currentFile = saved.copy(size = bytes.size.toLong())
                    if (selectedCharset != null) {
                        selectedCharset = cs
                        TextEncodingStore.put(this@TextViewerActivity, currentFile, cs)
                    }
                    fileName = currentFile.name
                    intent.removeExtra(EXTRA_PREVIEW_FORMAT)
            intent.putExtra(EXTRA_SCHEME, currentFile.scheme).putExtra(EXTRA_PATH, currentFile.path)
                        .putExtra(EXTRA_NAME, fileName)
                    raw = text
                    rawLower = text.lowercase()
                    dirty = false
                    updateTitle()
                    if (isCode && !liveHighlight) relight() // large files don't rescan while typing, catch up after save
                    toast(getString(R.string.viewer_saved))
                    if (exitAfter) exitEdit()
                },
                onFailure = { showSaveError(it) },
            )
        }
    }

    /** Save a snapshot of the edited text; choosing or cancelling a destination never changes the original. */
    private fun saveAs(cs: Charset = fileCharset ?: Charsets.UTF_8, bom: ByteArray? = fileBom) {
        if (loading || !editMode || saving || saveAsDialog.isSaving) return
        val text = b.content.text.toString()
        val bytes = TextCodec.encode(text, cs, bom)
        if (bytes == null) {
            askConvertUtf8(cs, text) { saveAs(Charsets.UTF_8, null) }
            return
        }
        saveAsDialog.offerBytes(fileName, bytes) { saved ->
            currentFile = saved.file.copy(size = bytes.size.toLong())
            saveParent = saved.directory
            fileName = currentFile.name
            fileCharset = cs
            fileBom = bom
            if (selectedCharset != null) {
                selectedCharset = cs
            }
            TextEncodingStore.put(this, currentFile, selectedCharset)
            raw = text
            rawLower = text.lowercase()
            dirty = b.content.text.toString() != text
            intent.putExtra(EXTRA_SCHEME, currentFile.scheme).putExtra(EXTRA_PATH, currentFile.path)
                .putExtra(EXTRA_NAME, fileName).putExtra(EXTRA_SAVE_PARENT, saved.directory.path).putExtra(EXTRA_EDIT, true)
            @Suppress("DEPRECATION")
            setTaskDescription(ActivityManager.TaskDescription(fileName))
            lang = CodeHighlighter.langFor(fileName)
            isCode = lang != null
            isMarkdown = lang?.markdown == true
            val ext = fileName.substringAfterLast('.', "").lowercase()
            isHtml = ext == "html" || ext == "htm"
            isPreviewable = isHtml || isMarkdown
            previewHome = previewHome && isPreviewable
            liveHighlight = isCode && text.length <= CodeHighlighter.MAX_LIVE_HIGHLIGHT
            ++hlGen
            tokens = emptyList()
            b.content.typeface = if (isMarkdown) Typeface.DEFAULT else Typeface.MONOSPACE
            b.content.text?.let { CodeHighlighter.applyTo(it, emptyList(), currentTheme()) }
            if (isCode) {
                if (themeMenuItem == null) themeMenuItem = b.toolbar.menu.add(R.string.viewer_theme)
                    .setOnMenuItemClickListener { pickTheme(); true }
                relight()
            }
            updateTitle()
            updateEncodingLabel()
            syncEditMenu()
        }
    }

    /** Both save paths require explicit consent when the current encoding cannot represent the edits. */
    private fun askConvertUtf8(cs: Charset, text: String, converted: () -> Unit) {
        val chars = TextCodec.unmappable(text, cs).joinToString(" ")
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.viewer_charset_failed_title, cs.name()))
            .setMessage(getString(R.string.viewer_charset_failed, cs.name(), chars))
            .setPositiveButton(R.string.viewer_save_as_utf8) { _, _ -> converted() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** For non-UTF-8 files, show the encoding name under the title — the user needs to know they're seeing "decoded as GBK". */
    private fun updateEncodingLabel() {
        val cs = fileCharset
        b.toolbar.subtitle = if (cs == null || cs == Charsets.UTF_8) null else cs.name()
    }

    private fun scheduleRelight() {
        b.content.removeCallbacks(relightTask)
        b.content.postDelayed(relightTask, RELIGHT_DELAY)
    }

    private val relightTask = Runnable { relight() }

    /**
     * Re-highlight during editing. **Rescan the whole document** — only a full tokenize gets cross-line comment /
     * multi-line string / md-fence state right (same reasoning as [DiffActivity] scanning each side in one go and
     * slicing per line), a partial rescan will scramble the colours. The scan itself runs on a background thread,
     * and back on the main thread only [CodeHighlighter.applyTo] swaps spans in place.
     */
    private fun relight() {
        val l = lang ?: return
        val ed: Editable = b.content.text ?: return
        // ★ Never touch spans during IME composition: the composing text is itself marked by spans,
        //   removing them this round collapses the pinyin string on the spot (lost characters / duplicates
        //   going to the screen). Defer to after the composition is committed.
        if (BaseInputConnection.getComposingSpanStart(ed) >= 0) {
            scheduleRelight()
            return
        }
        val text = ed.toString()
        val gen = ++hlGen
        lifecycleScope.launch {
            val toks = withContext(Dispatchers.Default) { CodeHighlighter.tokenize(text, l) }
            if (gen != hlGen) return@launch // text changed during the scan, this batch is invalid
            val live: Editable = b.content.text ?: return@launch
            if (live.length != text.length) return@launch
            tokens = toks
            CodeHighlighter.applyTo(live, toks, currentTheme())
        }
    }

    // ---- Loading and themes ----

    private fun pickEncoding() {
        if (loading || saving || saveAsDialog.isSaving) return
        val names = (listOf("UTF-8", "UTF-16LE", "UTF-16BE") + TextCodec.CANDIDATES + "ISO-8859-1").distinct()
        val options = listOf(getString(R.string.viewer_encoding_auto)) + names
        val checked = selectedCharset?.let { cs -> names.indexOfFirst { Charset.forName(it) == cs } + 1 } ?: 0
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_text_charsets)
            .setSingleChoiceItems(options.toTypedArray(), checked) { dialog, index ->
                dialog.dismiss()
                val charset = if (index == 0) null else Charset.forName(names[index - 1])
                if (charset == selectedCharset) return@setSingleChoiceItems
                val reopen = {
                    if (isHtml && previewMode) {
                        selectedCharset = charset
                        TextEncodingStore.put(this, currentFile, charset)
                        sourceLoaded = false
                        b.toolbar.subtitle = charset?.takeUnless { it == Charsets.UTF_8 }?.name()
                        reloadPreview()
                    } else {
                        load(currentFile, previewHome, charset, explicit = true)
                    }
                }
                if (dirty) AlertDialog.Builder(this)
                    .setTitle(R.string.viewer_discard_title)
                    .setMessage(R.string.viewer_discard_msg)
                    .setPositiveButton(R.string.viewer_discard_ok) { _, _ -> reopen() }
                    .setNegativeButton(android.R.string.cancel, null).show()
                else reopen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun load(
        file: XFile,
        startPreview: Boolean,
        charset: Charset? = selectedCharset,
        explicit: Boolean = false,
        openSourceAfterLoad: Boolean = false,
    ) {
        val l = lang
        loading = true
        b.content.isEnabled = false
        b.loadingBox.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val read = readTextFile(file, MAX_BYTES.toInt(), charset, fallback = !explicit)
                    val full = if (read.truncated) {
                        read.text + "\n\n" + getString(R.string.viewer_too_large, Format.size(MAX_BYTES))
                    } else {
                        read.text
                    }
                    // tokens are computed off-thread; theme switches just re-colour, no rescan
                    val toks = if (l != null && full.length <= CodeHighlighter.MAX_HIGHLIGHT) {
                        CodeHighlighter.tokenize(full, l)
                    } else {
                        emptyList()
                    }
                    Loaded(full, full.lowercase(), toks, read.truncated, read.charset, read.bom, canWriteTo(file))
                }
            }
            b.loadingBox.visibility = View.GONE
            loading = false
            b.content.isEnabled = true
            result.fold(
                onSuccess = { r ->
                    selectedCharset = charset?.takeIf { it == r.charset }
                    if (explicit || selectedCharset != charset) TextEncodingStore.put(this@TextViewerActivity, file, selectedCharset)
                    val wasEditing = editMode
                    if (wasEditing) exitEdit()
                    dirty = false
                    ++hlGen
                    matches = emptyList()
                    hitSpans.clear()
                    curSpan = null
                    previewMode = false
                    updateTitle()
                    sourceLoaded = true
                    raw = r.text
                    rawLower = r.lower
                    tokens = r.tokens
                    truncated = r.truncated
                    fileCharset = r.charset
                    fileBom = r.bom
                    updateEncodingLabel()
                    isCode = l != null
                    isMarkdown = l?.markdown == true
                    // Rescanning the whole document on every keystroke drops frames at scale; over the threshold,
                    // only highlight on entry to edit / after save
                    liveHighlight = isCode && raw.length <= CodeHighlighter.MAX_LIVE_HIGHLIGHT
                    // Truncated / non-UTF-8 still get the button — tap shows a Toast explaining why;
                    // read-only source hides the entry entirely
                    canEdit = r.writable
                    applyTheme()
                    syncEditMenu()
                    previewHome = startPreview && isPreviewable
                    if (openSourceAfterLoad) {
                        openHtmlSource()
                        return@fold
                    }
                    if (wasEditing || (!explicit && intent.getBooleanExtra(EXTRA_EDIT, false))) {
                        // Explicitly asked to edit (a file we just created) — that beats the render,
                        // which exitEdit will drop back to afterwards when previewHome is set.
                        enterEdit() // fine if it can't build: enterEdit itself rejects non-editable cases
                    } else if (previewHome) {
                        previewMode = true
                        renderPreview()
                    }
                    applyPreviewVisibility()
                    if (!editMode && !previewMode) {
                        runSearch(false)
                    }
                },
                onFailure = {
                    if (explicit || openSourceAfterLoad) toast(getString(R.string.viewer_load_failed,
                        if (it is java.nio.charset.CharacterCodingException) getString(R.string.viewer_encoding_invalid, charset?.name())
                        else it.message ?: ""))
                    else setContentText(getString(R.string.viewer_load_failed, it.message ?: ""))
                },
            )
        }
    }

    private fun currentTheme(): CodeHighlighter.Theme =
        CodeHighlighter.THEMES[Prefs.codeTheme(this).coerceIn(0, CodeHighlighter.THEMES.size - 1)]

    /**
     * Lay [raw] back into the view and colour it by theme.
     *
     * ★ Building a Spannable first and then setText hits an old large-file trap: the text is held as EDITABLE,
     * `setText(spannable, EDITABLE)` has to copy every one of the tens of thousands of spans into the
     * SpannableStringBuilder (quadratic cost). So here we setText plain text first (zero spans to copy), then
     * call [CodeHighlighter.applyTo] directly on the Editable — only one setSpan pass.
     */
    private fun applyTheme() {
        // Markdown body uses the system default font (as opposed to code); fenced code blocks / inline code spans
        // come with their own monospace override, and other file types are unaffected, continuing to use the monospace font from the layout.
        b.content.typeface = if (isMarkdown) Typeface.DEFAULT else Typeface.MONOSPACE
        setContentText(raw)
        // Background / default foreground don't care whether the language is recognised — plain text with no
        // lexical highlighting also uses the same theme palette, otherwise opening a file with an unknown extension
        // would have colours mismatched with the highlighted files next to it.
        val t = currentTheme()
        b.scroll.setBackgroundColor(t.bg)
        b.content.setTextColor(t.fg)
        b.lineNumbers.numberColor = t.colors[2] // COMMENT — muted but tuned for this theme's own background
        syncNavBar()
        if (isCode) {
            b.content.text?.let { CodeHighlighter.applyTo(it, tokens, t) }
        }
        // Text got a new instance, search highlight spans are all lost; if the search bar is open, re-apply
        hitSpans.clear()
        curSpan = null
        if (b.searchBar.visibility == View.VISIBLE && b.searchInput.text.isNotEmpty()) {
            runSearch(jumpFirst = false)
        }
    }

    /**
     * Tint the navigation bar to the bottom-most layer's colour. **The two states don't pull from the same palette**:
     * the text area follows the "viewer colours" (code theme, independent of system light/dark), whereas the
     * markdown preview is a self-contained HTML inside a WebView, whose background is decided by its
     * `prefers-color-scheme` — i.e. follows system light/dark.
     */
    private fun syncNavBar() {
        val night = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        NavBarTint.apply(
            this,
            if (previewMode) MarkdownHtml.pageBg(night) else currentTheme().bg,
        )
    }

    /** Lay text; [settingText] shields doAfterTextChanged so programmatic assignment isn't treated as a user edit. */
    private fun setContentText(text: CharSequence) {
        settingText = true
        b.content.setText(text, TextView.BufferType.EDITABLE)
        settingText = false
    }

    private fun pickTheme() {
        val names = CodeHighlighter.THEMES.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.viewer_theme)
            .setSingleChoiceItems(names, Prefs.codeTheme(this).coerceIn(0, names.size - 1)) { d, i ->
                Prefs.setCodeTheme(this, i)
                // Edit mode can't re-lay text (cursor and unsaved changes would vanish), just recolour in place
                if (editMode) {
                    val t = currentTheme()
                    b.scroll.setBackgroundColor(t.bg)
                    b.content.setTextColor(t.fg)
                    b.lineNumbers.numberColor = t.colors[2]
                    syncNavBar()
                    b.content.text?.let { e -> CodeHighlighter.applyTo(e, tokens, t) }
                } else {
                    applyTheme()
                }
                d.dismiss()
            }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** Save failures go through a dialog, not a Toast: the underlying error strings (SMB NTSTATUS etc.) are long, and Toast can't fit them. */
    private fun showSaveError(e: Throwable) {
        AlertDialog.Builder(this)
            .setTitle(R.string.viewer_save_failed_title)
            .setMessage(e.message ?: e.toString())
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private enum class HtmlPreviewPermission(val key: String) {
        JAVASCRIPT("javascript"),
        EXTERNAL_RESOURCES("external_resources"),
    }

    private class ScriptPreview(
        val host: String,
        val pathPrefix: String,
        directory: File?,
        val persistent: Boolean,
    ) {
        val canonicalPrefix: String? by lazy {
            runCatching { directory?.canonicalPath?.trimEnd('/')?.plus("/") }.getOrNull()
        }
    }

    private class HtmlDocument(
        val url: String,
        val file: XFile,
        val charset: String?,
        val text: String?,
        val headers: Map<String, String>,
        val script: ScriptPreview?,
    )

    private class Loaded(
        val text: String,
        val lower: String,
        val tokens: List<CodeHighlighter.Token>,
        val truncated: Boolean,
        val charset: Charset?,
        val bom: ByteArray?,
        val writable: Boolean,
    )


    companion object {
        private const val EXTRA_SCHEME = "scheme"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_MODIFIED = "modified"
        private const val EXTRA_PREVIEW = "preview"
        private const val EXTRA_PREVIEW_FORMAT = "previewFormat"
        private const val EXTRA_EDIT = "edit"
        private const val EXTRA_SAVE_PARENT = "save_parent"
        private const val HTML_ENCODING_SAMPLE_BYTES = 8 * 1024
        private const val MAX_BYTES = 1L * 1024 * 1024 // 1 MB cap, to avoid OOM
        private const val MAX_MATCHES = 2000
        private const val RELIGHT_DELAY = 300L // how long to wait after typing stops before re-highlighting
        private const val MIN_TEXT_SIZE_SP = 8f
        private const val MAX_TEXT_SIZE_SP = 40f
        private const val HIT_BG = 0x66FFC107 // all hits: translucent amber
        private val CUR_BG = 0xB3FF6F00.toInt() // current hit: deep orange

        // Fake origin for the preview WebView: shouldInterceptRequest uses the host to identify "this is a relative
        // resource request we issued ourselves", not a real network call — images / CSS / etc. relative paths are
        // actually read via FileSystem. The path part of the base URL is built dynamically from the file's real
        // directory (see webviewBaseUrl()); it can't be a fixed root, otherwise "../" gets truncated early, see that function's comment.
        private const val WEBVIEW_HOST = "twig.local"
        private const val SCRIPT_HOST_PREFIX = "twig-preview-"

        internal fun isScriptHost(host: String?): Boolean =
            host != null && host.startsWith(SCRIPT_HOST_PREFIX, ignoreCase = true) &&
                host.endsWith(".invalid", ignoreCase = true)
        private val PREVIEW_RESOURCE_HEADERS = mapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )

        /**
         * [preview]: markdown/html open rendered by default. Pass `false` to open the source.
         *
         * [edit]: go straight into edit mode once loaded (used when opening a newly-created empty file, saves one tap).
         */
        fun start(
            context: Context,
            file: XFile,
            preview: Boolean = OpenFiles.isPreviewable(file),
            edit: Boolean = false,
            previewFormat: String? = null,
        ) {
            context.startActivity(
                Intent(context, TextViewerActivity::class.java).apply {
                    putExtra(EXTRA_SCHEME, file.scheme)
                    putExtra(EXTRA_PATH, file.path)
                    putExtra(EXTRA_NAME, file.name)
                    putExtra(EXTRA_SIZE, file.size)
                    putExtra(EXTRA_MODIFIED, file.lastModified)
                    if (preview || previewFormat != null) putExtra(EXTRA_PREVIEW, true)
                    if (previewFormat != null) putExtra(EXTRA_PREVIEW_FORMAT, previewFormat)
                    if (edit) putExtra(EXTRA_EDIT, true)
                },
            )
        }
    }
}
