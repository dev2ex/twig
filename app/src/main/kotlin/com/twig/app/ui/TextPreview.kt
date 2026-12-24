package com.twig.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.twig.app.Connections
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.TwigActivity
import com.twig.core.FsRegistry
import com.twig.core.XFile
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.UUID
import com.twig.app.ui.share.WebViewFilePicker
import com.twig.app.ui.website.PreviewDownloads
import com.twig.app.ui.website.WebsiteWebView

/** Owns rendered previews, isolated origins and page file actions. */
internal class TextPreview(
    private val activity: TwigActivity,
    private val currentFile: () -> XFile,
    saveAs: SaveAsDialog,
    private val onReload: () -> Unit,
    private val onFind: (Int, Int) -> Unit,
) {
    val web = WebsiteWebView(activity).apply { isSaveEnabled = false }
    private val webFilePicker = WebViewFilePicker(activity)
    private val previewDownloads = PreviewDownloads(activity, saveAs)
    private var lastMarkdown = ""
    private var previewCharset: Charset? = null
    // The request interceptor reads the current preview's network permission on a background thread.
    @Volatile private var loadExternalResources = false
    private var markdownExternalResources = false
    private val temporaryPreviewId by lazy { UUID.randomUUID().toString() }
    private val htmlPreviewPreferences by lazy { activity.getSharedPreferences("twig_html_preview", Context.MODE_PRIVATE) }
    private val temporaryHtmlPermissions = mutableSetOf<String>()
    private var softBreaksMenuItem: MenuItem? = null
    private var javascriptMenuItem: MenuItem? = null
    private var externalResourcesMenuItem: MenuItem? = null
    private var previewScrollToRestore: Pair<Int, Int>? = null

    @Volatile private var htmlDocument: HtmlDocument? = null
    private var htmlPreviewVersion = 0

    init {
        setupWebView()
    }

    fun addActions(menu: Menu) {
        softBreaksMenuItem = menu.add(R.string.viewer_markdown_soft_breaks).apply {
            isVisible = false
            isCheckable = true
            setOnMenuItemClickListener {
                Prefs.setMarkdownSoftBreaks(activity, !Prefs.markdownSoftBreaks(activity))
                reloadPreview()
                true
            }
        }
        javascriptMenuItem = menu.add(R.string.viewer_enable_javascript).apply {
            isVisible = false
            isCheckable = true
            setOnMenuItemClickListener {
                val script = htmlDocument?.script ?: return@setOnMenuItemClickListener false
                setPreviewPermission(script, HtmlPreviewPermission.JAVASCRIPT, !web.settings.javaScriptEnabled)
                web.stopLoading()
                reloadPreview()
                updateActions(true)
                true
            }
        }
        externalResourcesMenuItem = menu.add(R.string.viewer_load_external_resources).apply {
            isVisible = false
            setOnMenuItemClickListener {
                val script = htmlDocument?.script
                if (script != null) {
                    setPreviewPermission(script, HtmlPreviewPermission.EXTERNAL_RESOURCES, !loadExternalResources)
                } else {
                    markdownExternalResources = true
                }
                web.stopLoading()
                reloadPreview()
                updateActions(true)
                true
            }
        }
    }

    fun updateActions(visible: Boolean) {
        val html = htmlDocument != null
        softBreaksMenuItem?.isVisible = visible && !html
        javascriptMenuItem?.isVisible = visible && html
        javascriptMenuItem?.isChecked = html && web.settings.javaScriptEnabled
        externalResourcesMenuItem?.isVisible = visible
        externalResourcesMenuItem?.isCheckable = html
        externalResourcesMenuItem?.isChecked = html && loadExternalResources
    }

    fun hide() {
        webFilePicker.cancel()
        previewDownloads.cancelRead()
        if (htmlDocument != null || web.settings.javaScriptEnabled) {
            web.settings.javaScriptEnabled = false
            web.settings.domStorageEnabled = false
            web.stopLoading()
            htmlDocument = null
            applyPreviewNetworkPermission(false)
            web.loadUrl("about:blank")
        }
        web.visibility = View.GONE
        web.onPause()
    }

    fun stop() = previewDownloads.stop()

    fun destroy() {
        webFilePicker.cancel()
        previewDownloads.destroy()
        web.stopLoading()
        web.destroy()
    }

    private fun setupWebView() {
        web.settings.javaScriptEnabled = false
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.settings.blockNetworkLoads = true
        web.settings.setSupportZoom(true)
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView, icon: Bitmap) {
                val document = htmlDocument ?: return
                if (view.visibility == View.VISIBLE && view.url?.substringBefore('#') == document.url) {
                    Thumbs.recordHtmlFavicon(activity, document.file, icon)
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
        web.setDownloadListener { url, agent, disposition, mime, size ->
            val origin = activeScriptOrigin(web)
            if (origin != null && url != null) {
                previewDownloads.offer(web, origin, loadExternalResources, url, agent.orEmpty(), disposition, mime, size)
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                val document = htmlDocument
                val script = document?.script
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
                        val message = activity.getString(R.string.viewer_load_failed, it.message.orEmpty())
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
                    val target = XFile(currentFile().scheme, abs, isDir = false)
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
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }
        }
        // Hit counter for native preview search. Only the final callback of a
        // pass carries the real total — the interim ones stream partial counts as the page is walked.
        web.setFindListener { active, count, done ->
            if (done) onFind(active, count)
        }
    }

    private fun activeScriptOrigin(view: WebView): String? {
        if (view.visibility != View.VISIBLE) return null
        val host = htmlDocument?.script?.host ?: return null
        val origin = "https://$host"
        return origin.takeIf { view.url?.startsWith("$origin/") == true }
    }

    val supportsMatchCase: Boolean
        get() = htmlDocument == null || web.settings.javaScriptEnabled

    private var searchGeneration = 0
    private var searchScriptEnabled = false

    fun clearSearch(matchCase: Boolean) {
        searchGeneration++
        if (!matchCase) {
            web.clearMatches()
            return
        }
        if (web.settings.javaScriptEnabled) {
            web.evaluateJavascript("window.getSelection().removeAllRanges()", null)
        }
        if (searchScriptEnabled) {
            web.settings.javaScriptEnabled = false
            searchScriptEnabled = false
        }
    }

    fun findExact(query: String, backwards: Boolean, result: (Boolean) -> Unit) {
        if (!supportsMatchCase) return
        // Only generated Markdown can opt into script execution for search. Its CSP
        // blocks document scripts except the nonce-protected table layout code.
        if (htmlDocument == null && !web.settings.javaScriptEnabled) {
            web.settings.javaScriptEnabled = true
            searchScriptEnabled = true
        }
        val generation = ++searchGeneration
        val literal = org.json.JSONObject.quote(query)
        web.evaluateJavascript("window.find($literal, true, $backwards, true)") {
            if (generation == searchGeneration) result(it == "true")
        }
    }

    private fun reloadPreview() {
        previewScrollToRestore = web.scrollX to web.scrollY
        if (htmlDocument != null) renderHtml(previewCharset) else renderMarkdown(lastMarkdown)
        onReload()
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
        web.settings.blockNetworkLoads = !allowed
    }

    private fun openHtmlResponse(document: HtmlDocument): WebResourceResponse {
        val input = FsRegistry.of(document.file).openInput(document.file)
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

    fun renderHtml(charset: Charset?) {
        webFilePicker.cancel()
        previewDownloads.cancelRead()
        previewCharset = charset
        val file = currentFile()
        val script = scriptPreview(file)
        val javascript = hasPreviewPermission(script, HtmlPreviewPermission.JAVASCRIPT)
        val external = hasPreviewPermission(script, HtmlPreviewPermission.EXTERNAL_RESOURCES)
        applyPreviewNetworkPermission(external)
        web.settings.javaScriptEnabled = javascript
        web.settings.domStorageEnabled = javascript
        val url = webviewBaseUrl(script.host) + Uri.encode(file.name) + "?preview=" + ++htmlPreviewVersion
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
        htmlDocument = HtmlDocument(url, file, charset?.name(), headers, script)
        web.loadUrl(url)
    }

    fun renderMarkdown(text: String) {
        lastMarkdown = text
        htmlDocument = null
        applyPreviewNetworkPermission(markdownExternalResources)
        val preserveSoftBreaks = Prefs.markdownSoftBreaks(activity)
        softBreaksMenuItem?.isChecked = preserveSoftBreaks
        val markdown = MarkdownHtml.render(text, preserveSoftBreaks)
        web.settings.domStorageEnabled = false
        // Markdown's CSP permits only the generated table layout script.
        searchScriptEnabled = false
        web.settings.javaScriptEnabled = markdown.hasTableLayout
        web.loadDataWithBaseURL(webviewBaseUrl(), markdown.html, "text/html", "utf-8", null)
    }

    /**
     * A fake origin (no network) + the file's real directory path, composed into the base URL for relative-resource
     * resolution. The path depth must be real — using a fixed root ("https://host/") would make the browser's
     * "../xxx" parse truncate at the root (RFC 3986 remove_dot_segments has nothing left to climb past an empty path),
     * so parent-directory relative references would forever break, and only siblings / sub-dirs work. Laying out
     * the base URL at the real directory depth lets ".." climb up along the real hierarchy.
     */
    private fun webviewBaseUrl(host: String = WEBVIEW_HOST): String {
        val dir = currentFile().parentPath.trim('/')
        val encoded = if (dir.isEmpty()) "" else dir.split('/').joinToString("/") { Uri.encode(it) }
        return if (encoded.isEmpty()) "https://$host/" else "https://$host/$encoded/"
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
        val headers: Map<String, String>,
        val script: ScriptPreview,
    )

    companion object {
        private const val HTML_ENCODING_SAMPLE_BYTES = 8 * 1024
        private const val WEBVIEW_HOST = "twig.local"
        private const val SCRIPT_HOST_PREFIX = "twig-preview-"

        internal fun isScriptHost(host: String?): Boolean =
            host != null && host.startsWith(SCRIPT_HOST_PREFIX, ignoreCase = true) &&
                host.endsWith(".invalid", ignoreCase = true)
        private val PREVIEW_RESOURCE_HEADERS = mapOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
        )

    }
}
