package com.twig.app.ui

import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.twig.app.OpenFiles
import com.twig.app.TwigActivity
import com.twig.core.XFile
import com.twig.core.FsRegistry

/** Rendered preview only. Text editing lives in the shared native editor. */
internal class TextPreview(private val activity: TwigActivity, private val currentFile: () -> XFile,
    private val onFind: (Int, Int) -> Unit) {
    val web = WebView(activity)
    var loadExternalResources = false
        set(value) {
            previewScrollToRestore = web.scrollX to web.scrollY
            field = value; web.settings.blockNetworkLoads = !value
            render(lastText, lastHtml)
        }
    private var previewScrollToRestore: Pair<Int, Int>? = null
    private var lastText = ""
    private var lastHtml = false
    private val WEBVIEW_HOST = "twig.local"
    init { setupWebView() }
    private fun setupWebView() {
        web.settings.javaScriptEnabled = false
        web.settings.blockNetworkLoads = true
        web.settings.setSupportZoom(true)
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                fun emptyResponse() = WebResourceResponse("text/plain", "utf-8", "".byteInputStream())
                if (request.url.scheme != "https" || request.url.host != WEBVIEW_HOST) {
                    val network = request.url.scheme == "http" || request.url.scheme == "https"
                    return if (loadExternalResources && network) null else emptyResponse()
                }
                return runCatching {
                    // Uri.path is already decoded, and the base URL itself is the file's real directory
                    // (see webviewBaseUrl()), so when the browser resolves "../" it climbs along the real directory
                    // depth, not getting truncated at a "fake root" earlier — parent-directory relative refs just work.
                    val abs = normalizePath(request.url.path.orEmpty().ifEmpty { return emptyResponse() })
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
                if (url.scheme == "http" || url.scheme == "https") {
                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, url)) }
                }
                return true
            }
        }
        // Hit counter for preview-mode search (see runPreviewSearch). Only the final callback of a
        // pass carries the real total — the interim ones stream partial counts as the page is walked.
        web.setFindListener { active, count, done ->
            if (!done) return@setFindListener
            onFind(active, count)
        }
    }

    fun render(text: String, html: Boolean) {
        lastText = text; lastHtml = html
        web.loadDataWithBaseURL(webviewBaseUrl(), if (html) text else MarkdownHtml.render(text), "text/html", "utf-8", null)
    }

    /**
     * A fake origin (no network) + the file's real directory path, composed into the base URL for relative-resource
     * resolution. The path depth must be real — using a fixed root ("https://host/") would make the browser's
     * "../xxx" parse truncate at the root (RFC 3986 remove_dot_segments has nothing left to climb past an empty path),
     * so parent-directory relative references would forever break, and only siblings / sub-dirs work. Laying out
     * the base URL at the real directory depth lets ".." climb up along the real hierarchy.
     */
    private fun normalizePath(path: String): String {
        val stack = ArrayList<String>()
        for (part in path.split('/')) when (part) {
            "", "." -> Unit
            ".." -> if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else Unit
            else -> stack.add(part)
        }
        return "/" + stack.joinToString("/")
    }
    private fun webviewBaseUrl(): String {
        val dir = currentFile().parentPath.trim('/')
        val encoded = if (dir.isEmpty()) "" else dir.split('/').joinToString("/") { Uri.encode(it) }
        return "https://$WEBVIEW_HOST/$encoded/"
    }

}
