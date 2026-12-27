package com.twig.app.ui

import android.app.Activity
import android.net.Uri
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ImageView
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebResourceRequest
import android.webkit.WebView
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.Toolbar
import androidx.core.view.descendants
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.FileSystem
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import com.twig.app.ui.share.PickerActivity
import com.twig.app.ui.website.PreviewDownloads
import com.twig.app.ui.website.WebsiteWebView

/** Exercise the actual preview client: a blocked request must never return null (network fallback). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewResourcesTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var activity: TextViewerActivity
    private lateinit var web: WebView

    private fun showPreview(show: Boolean) {
        org.robolectric.util.ReflectionHelpers.setField(activity, "previewMode", show)
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(activity, "updateEncodingActions")
    }

    private fun menuItem(title: Int): MenuItem {
        val menu = activity.findViewById<Toolbar>(R.id.toolbar).menu
        return (0 until menu.size()).map { menu.getItem(it) }
            .first { it.title == activity.getString(title) }
    }

    private fun resourceItem() = menuItem(R.string.viewer_load_external_resources)

    private fun loadResources() {
        val menu = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
        assertTrue(menu.performItemAction(resourceItem(), 0))
    }

    private fun toggleJavascript() {
        val menu = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
        assertTrue(menu.performItemAction(menuItem(R.string.viewer_enable_javascript), 0))
    }

    @Before
    fun setUp() {
        FsRegistry.register(LocalFileSystem())
        val file = temp.newFile("README.md")
        file.writeText("# Preview")
        open(file)
    }

    private fun open(file: File, scheme: String = "file") {
        activity = Robolectric.buildActivity(
            TextViewerActivity::class.java,
            Intent(org.robolectric.RuntimeEnvironment.getApplication(), TextViewerActivity::class.java)
                .putExtra("scheme", scheme)
                .putExtra("path", file.path)
                .putExtra("name", file.name)
                .putExtra("size", file.length())
                .putExtra("modified", file.lastModified())
                .putExtra("preview", true),
        ).setup().visible().get()
        web = activity.findViewById(R.id.webview)
        await { web.visibility == View.VISIBLE }
    }

    @After
    fun cleanup() {
        FsRegistry.unregister("html-preview-test")
    }

    private fun await(condition: () -> Boolean) {
        repeat(400) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(5)
        }
        assertTrue("Preview operation did not finish", condition())
    }

    private fun request(value: String, mainFrame: Boolean = false) = object : WebResourceRequest {
        override fun getUrl() = Uri.parse(value)
        override fun isForMainFrame() = mainFrame
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders() = emptyMap<String, String>()
    }

    @Test
    fun `large HTML streams first and opens bounded editor windows only on pencil click`() {
        val page = temp.newFile("large.html")
        val head = "<!doctype html><p>".padEnd(8 * 1024 - 1, 'x')
        val html = head + "中文" + "x".repeat(1024 * 1024) + "</p>"
        page.writeText(html)
        val local = LocalFileSystem()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val stats = java.util.concurrent.atomic.AtomicInteger()
        val filesystem = object : FileSystem by local {
            override val scheme = "html-preview-test"
            override fun openInput(file: XFile) = page.inputStream().also { opens.incrementAndGet() }
            override fun stat(path: String): XFile {
                stats.incrementAndGet()
                return XFile(scheme, path, false, size = page.length())
            }
            override fun openRandom(file: XFile) = local.openRandom(file.copy(scheme = "file"))
        }
        FsRegistry.register(filesystem)
        open(page, filesystem.scheme)
        assertEquals(0, opens.get())
        assertEquals(0, stats.get())
        val response = web.webViewClient.shouldInterceptRequest(web,
            request(shadowOf(web).lastLoadedUrl, mainFrame = true))!!
        assertEquals("UTF-8", response.encoding)
        assertEquals(html, response.data.bufferedReader().use { it.readText() })
        assertEquals(1, opens.get())
        assertEquals(0, stats.get())

        val menu = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
        assertTrue(menu.performIdentifierAction(R.id.viewer_edit, 0))
        await { web.visibility == View.GONE && activity.editor.currentWindow != null }
        assertTrue(stats.get() > 0)
        assertTrue(activity.editor.editable)
        assertTrue(activity.editor.currentWindow!!.text.length < html.length)
    }

    @Test
    fun `HTML data download uses the shared Save As destination picker`() {
        open(temp.newFile("export.html"))
        toggleJavascript()
        val started = shadowOf(web).downloadListener
        started.onDownloadStart("data:application/octet-stream;base64,AP8r", "",
            "attachment; filename=export.bin", "application/octet-stream", 3)
        await { ShadowDialog.getLatestDialog()?.isShowing == true }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val input = (dialog.window!!.decorView as android.view.ViewGroup).descendants
            .filterIsInstance<EditText>().single()
        input.setText("export.bin")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        val intent = shadowOf(activity).nextStartedActivityForResult.intent
        val destination = temp.newFolder("export")
        assertEquals(PickerActivity::class.java.name, intent.component!!.className)
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent()
            .putExtra(PickerActivity.EXTRA_PICKED_SCHEME, "file")
            .putExtra(PickerActivity.EXTRA_PICKED_PATH, destination.path))
        val exported = destination.resolve("export.bin")
        await { exported.length() == 3L }
        assertArrayEquals(byteArrayOf(0, -1, 43), exported.readBytes())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `opening HTML caches its favicon and updates a row that was waiting for it`() {
        val directory = temp.newFolder("first")
        val page = directory.resolve("index.html").apply { writeText("<link rel='icon' href='favicon.ico'>") }
        val ico = directory.resolve("favicon.ico").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        open(page)
        val file = XFile("file", page.path, false, page.length(), page.lastModified())
        val other = file.copy(path = temp.newFolder("second").resolve("index.html").path)
        val row = ImageView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(26, 26)
            setPadding(2, 2, 2, 2)
        }
        Thumbs.bind(row, file, growPx = 96)
        assertFalse(Thumbs.canThumb(file))
        assertNull(Thumbs.cached(file))
        assertNull(row.drawable)

        val origin = "https://" + Uri.parse(shadowOf(web).lastLoadedUrl).authority
        val iconResponse = web.webViewClient.shouldInterceptRequest(web, request(origin + ico.path))!!
        assertEquals("image/x-icon", iconResponse.mimeType)
        assertArrayEquals(ico.readBytes(), iconResponse.data.use { it.readBytes() })
        val external = request("https://example.org/favicon.ico")
        assertEquals("", web.webViewClient.shouldInterceptRequest(web, external)!!.data.bufferedReader().use { it.readText() })

        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        web.webChromeClient!!.onReceivedIcon(web, bitmap)
        await { row.drawable is BitmapDrawable }
        assertEquals(26, row.layoutParams.width)
        assertEquals(26, row.layoutParams.height)
        assertEquals(2, row.paddingLeft)
        assertEquals(ImageView.ScaleType.FIT_CENTER, row.scaleType)
        assertNotNull(Thumbs.cached(file))
        assertNull(Thumbs.cached(other))
        assertNull(Thumbs.cached(file.copy(lastModified = file.lastModified + 1)))
        assertTrue(File(activity.cacheDir, "thumbs").listFiles().orEmpty().any { it.length() > 0 })
    }

    @Test
    fun `HTML leaves inline images to WebView while blocking data navigations and remote icons`() {
        open(temp.newFile("inline-icon.html"))
        for (url in listOf(
            "data:image/svg+xml,%3Csvg%2F%3E",
            "data:image/png;base64,iVBORw0KGgo=",
        )) {
            assertNull(web.webViewClient.shouldInterceptRequest(web, request(url)))
            assertNotNull(web.webViewClient.shouldInterceptRequest(web, request(url, mainFrame = true)))
        }
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, request("data:text/html,test")))
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, request("https://example.org/favicon.png")))
        assertTrue(web.settings.blockNetworkLoads)
    }

    @Test
    fun `HTML enables scripts and local storage without broadening resource access`() {
        val directory = temp.newFolder("site")
        val page = directory.resolve("index.html").apply { writeText("<script src='app.js'></script>") }
        val script = directory.resolve("app.js").apply { writeText("document.title = 'ready';") }
        val stylesheet = directory.resolve("theme.css").apply { writeText("body { color: red; }") }
        val image = directory.resolve("image.avif").apply { writeText("image bytes") }
        val outside = temp.newFile("outside.js").apply { writeText("outside") }
        val data = directory.resolve("private.json").apply { writeText("{\"private\":true}") }
        val text = directory.resolve("notes.txt").apply { writeText("private notes") }
        val font = directory.resolve("font.woff2").apply { writeText("font bytes") }
        val symlink = directory.resolve("link.js")
        Files.createSymbolicLink(symlink.toPath(), outside.toPath())
        open(page)
        showPreview(true)

        toggleJavascript()
        assertTrue(web.settings.javaScriptEnabled)
        assertTrue(web.settings.domStorageEnabled)
        assertTrue(web.settings.blockNetworkLoads)
        assertFalse(web.settings.allowFileAccess)
        assertFalse(web.settings.allowContentAccess)

        val url = shadowOf(web).lastLoadedUrl
        val origin = "https://" + Uri.parse(url).authority
        val document = web.webViewClient.shouldInterceptRequest(web, request(url, mainFrame = true))!!
        assertEquals("text/html", document.mimeType)
        assertTrue(document.data.bufferedReader().use { it.readText() }.contains("app.js"))
        val policy = document.responseHeaders.getValue("Content-Security-Policy")
        assertFalse(policy.contains("https:"))
        assertTrue(policy.split("; ").contains("default-src 'none'"))
        assertTrue(policy.split("; ").contains("connect-src blob:"))
        for ((file, mime) in mapOf(script to "text/javascript", stylesheet to "text/css", image to "image/avif")) {
            val response = web.webViewClient.shouldInterceptRequest(web, request(origin + file.path))!!
            assertEquals(mime, response.mimeType)
            assertEquals("nosniff", response.responseHeaders["X-Content-Type-Options"])
            assertEquals(file.readText(), response.data.bufferedReader().use { it.readText() })
        }
        for (blocked in listOf(outside.path, directory.path + "/%2e%2e/outside.js", symlink.path,
            data.path, text.path, font.path, page.path)) {
            val blockedResponse = web.webViewClient.shouldInterceptRequest(web, request(origin + blocked))!!
            assertEquals("", blockedResponse.data.bufferedReader().use { it.readText() })
        }
        val external = request("https://example.org/app.js")
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, external))
        loadResources()
        assertTrue(web.settings.javaScriptEnabled)
        assertNull(web.webViewClient.shouldInterceptRequest(web, external))
        val reloadedUrl = shadowOf(web).lastLoadedUrl
        val reloaded = web.webViewClient.shouldInterceptRequest(web, request(reloadedUrl, mainFrame = true))!!
        reloaded.data.close()
        val allowedPolicy = reloaded.responseHeaders.getValue("Content-Security-Policy").split("; ")
        assertTrue(allowedPolicy.contains("connect-src blob:"))
        assertTrue(allowedPolicy.any { it.startsWith("script-src ") && it.endsWith(" http: https:") })
    }

    @Test
    fun `HTML remembers the JavaScript choice for only that file`() {
        val page = temp.newFile("one.html")
        val other = temp.newFile("two.html")
        open(page)
        val origin = Uri.parse(shadowOf(web).lastLoadedUrl).host
        assertTrue(TextPreview.isScriptHost(origin))
        assertFalse(web.settings.javaScriptEnabled)
        assertFalse(menuItem(R.string.viewer_enable_javascript).isChecked)
        val disabledPage = web.webViewClient.shouldInterceptRequest(
            web, request(shadowOf(web).lastLoadedUrl, mainFrame = true),
        )!!
        disabledPage.data.close()
        assertTrue(disabledPage.responseHeaders.getValue("Content-Security-Policy").contains("script-src 'none'"))
        toggleJavascript()
        assertTrue(menuItem(R.string.viewer_enable_javascript).isChecked)

        open(page)
        assertEquals(origin, Uri.parse(shadowOf(web).lastLoadedUrl).host)
        assertTrue(web.settings.javaScriptEnabled)
        assertTrue(web.settings.domStorageEnabled)
        assertTrue(web.settings.blockNetworkLoads)

        open(other)
        val otherUrl = shadowOf(web).lastLoadedUrl
        assertNotEquals(origin, Uri.parse(otherUrl).host)
        assertFalse(web.settings.javaScriptEnabled)
        assertFalse(web.settings.domStorageEnabled)
        loadResources()
        val foreignRequest = request(Uri.parse(otherUrl).buildUpon().authority(origin).build().toString())
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, foreignRequest))

        open(page)
        toggleJavascript()
        assertFalse(web.settings.javaScriptEnabled)
        open(page)
        assertFalse(menuItem(R.string.viewer_enable_javascript).isChecked)
        assertFalse(web.settings.javaScriptEnabled)
        assertEquals(origin, Uri.parse(shadowOf(web).lastLoadedUrl).host)
    }

    @Test
    fun `HTML remembers and revokes external resources independently of JavaScript`() {
        val page = temp.newFile("network.html")
        val other = temp.newFile("offline.html")
        val external = request("https://example.org/picture.png")

        open(page)
        assertTrue(resourceItem().isCheckable)
        assertFalse(resourceItem().isChecked)
        loadResources()
        assertTrue(resourceItem().isChecked)
        assertFalse(web.settings.javaScriptEnabled)
        assertNull(web.webViewClient.shouldInterceptRequest(web, external))

        open(other)
        assertFalse(resourceItem().isChecked)
        assertTrue(web.settings.blockNetworkLoads)
        open(page)
        assertTrue(resourceItem().isChecked)
        assertFalse(web.settings.blockNetworkLoads)
        assertFalse(web.settings.javaScriptEnabled)

        toggleJavascript()
        assertTrue(resourceItem().isChecked)
        loadResources()
        assertFalse(resourceItem().isChecked)
        assertTrue(web.settings.javaScriptEnabled)
        assertTrue(web.settings.blockNetworkLoads)
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, external))
        val document = web.webViewClient.shouldInterceptRequest(web,
            request(shadowOf(web).lastLoadedUrl, mainFrame = true))!!
        document.data.close()
        assertFalse(document.responseHeaders.getValue("Content-Security-Policy").contains("https:"))

        open(page)
        assertFalse(resourceItem().isChecked)
        assertTrue(web.settings.blockNetworkLoads)
        assertTrue(web.settings.javaScriptEnabled)
    }

    @Test
    fun `HTML file inputs use the Twig picker even with JavaScript off`() {
        open(temp.newFile("index.html").apply { writeText("<input type='file'>") })
        showPreview(true)
        val params = object : FileChooserParams() {
            override fun getMode() = MODE_OPEN
            override fun getAcceptTypes() = arrayOf("text/plain")
            override fun isCaptureEnabled() = false
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent() = Intent(Intent.ACTION_GET_CONTENT).setType("text/plain")
        }
        val results = mutableListOf<Array<Uri>?>()
        val callback = ValueCallback<Array<Uri>> { results.add(it) }
        web.webChromeClient!!.onShowFileChooser(web, callback, params)
        val intent = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(PickerActivity::class.java.name, intent.component!!.className)
        val selected = Uri.parse("content://twig/selected")
        shadowOf(activity).receiveResult(intent, Activity.RESULT_OK, Intent().setData(selected))
        assertArrayEquals(arrayOf(selected), results.last())
    }

    @Test
    fun `data downloads decode binary and base64 bytes without treating plus as a space`() {
        assertArrayEquals(byteArrayOf(0, -1, 43), PreviewDownloads.decodeData("data:,%00%FF+"))
        assertArrayEquals(byteArrayOf(0, -1, 43), PreviewDownloads.decodeData("data:;base64,AP8r"))
        assertNull(PreviewDownloads.decodeData("data:,%GG"))
    }

    private fun searchControl(name: String): View =
        org.robolectric.util.ReflectionHelpers.getField(activity, name)

    @Test
    fun `Markdown search hides source options and quotes exact searches in both directions`() {
        val menu = activity.findViewById<Toolbar>(R.id.toolbar).menu as MenuBuilder
        assertTrue(menu.performItemAction(menuItem(R.string.editor_search), 0))
        assertEquals(View.GONE, searchControl("scopeButton").visibility)
        assertEquals(View.GONE, searchControl("modeButton").visibility)
        val matchCase = searchControl("caseButton") as android.widget.CheckBox
        assertTrue(matchCase.isShown)
        assertFalse(matchCase.isChecked)
        val query = "Test\"')"
        activity.findField.setText(query)
        matchCase.performClick()
        assertEquals("window.find(${org.json.JSONObject.quote(query)}, true, false, true)",
            shadowOf(web).lastEvaluatedJavascript)
        val previous = (activity.window.decorView as ViewGroup).descendants.first {
            it.contentDescription == activity.getString(R.string.editor_find_previous)
        }
        previous.performClick()
        assertTrue(shadowOf(web).lastEvaluatedJavascript.endsWith(", true, true, true)"))
        activity.findField.setText("")
        assertFalse(web.settings.javaScriptEnabled)
        showPreview(false)
        assertEquals(View.VISIBLE, searchControl("scopeButton").visibility)
        assertEquals(View.VISIBLE, searchControl("modeButton").visibility)
        assertFalse(matchCase.isChecked)
    }

    @Test
    fun `HTML search respects script permission even before opening the source`() {
        open(temp.newFile("find.html"))
        val matchCase = searchControl("caseButton") as android.widget.CheckBox
        assertEquals(View.GONE, matchCase.visibility)
        toggleJavascript()
        assertEquals(View.VISIBLE, matchCase.visibility)
        activity.findField.setText("Hello")
        matchCase.performClick()
        assertTrue(shadowOf(web).lastEvaluatedJavascript.contains("window.find"))
        toggleJavascript()
        assertEquals(View.GONE, matchCase.visibility)
        assertFalse(matchCase.isChecked)
        assertFalse(web.settings.javaScriptEnabled)
    }

    @Test
    fun `preview uses website scroll handling without website shortcuts or refresh`() {
        fun checkToolbar() {
            val preview = web as WebsiteWebView
            assertNotNull(preview.slidingToolbar)
            assertFalse(preview.pullToRefresh)
            assertFalse(preview.doubleTapToolbar)
            assertFalse(preview.lockScrollAxis)
            assertFalse(preview.settings.javaScriptEnabled)
        }
        checkToolbar()
        open(temp.newFile("nested.html"))
        checkToolbar()
    }

    @Test
    fun `Markdown without tables keeps JavaScript and DOM storage disabled`() {
        showPreview(true)
        assertFalse(web.settings.javaScriptEnabled)
        assertFalse(web.settings.domStorageEnabled)
    }

    @Test
    fun `Markdown table layout runs with DOM storage disabled and network blocked`() {
        val file = temp.newFile("table.md")
        file.writeText("| Name | Note |\n| --- | --- |\n| A | B |")
        open(file)
        assertTrue(web.settings.javaScriptEnabled)
        assertFalse(web.settings.domStorageEnabled)
        assertTrue(web.settings.blockNetworkLoads)
    }

    @Test
    fun `external images CSS and fonts never fall through to the network loader`() {
        assertTrue(web.settings.blockNetworkLoads)
        for (url in listOf(
            "https://example.org/pixel.png", "http://example.org/badge.svg",
            "https://example.org/theme.css", "https://example.org/font.woff2",
        )) {
            val response = web.webViewClient.shouldInterceptRequest(web, request(url))
            assertNotNull(url, response)
            assertEquals(url, "", response!!.data.bufferedReader().use { it.readText() })
        }
    }

    @Test
    fun `relative resources still read through the document filesystem`() {
        val image = temp.newFile("image.svg")
        image.writeText("<svg></svg>")
        val response = web.webViewClient.shouldInterceptRequest(
            web, request("https://twig.local${image.path}"),
        )!!
        assertEquals("<svg></svg>", response.data.bufferedReader().use { it.readText() })
    }

    @Test
    fun `a missing relative resource cannot fall back to DNS for the fake host`() {
        val response = web.webViewClient.shouldInterceptRequest(
            web, request("https://twig.local${temp.root.path}/missing.png"),
        )
        assertNotNull(response)
        assertEquals("", response!!.data.bufferedReader().use { it.readText() })
    }

    @Test
    fun `external links still open in the browser`() {
        val url = "https://example.org/docs"
        assertTrue(web.webViewClient.shouldOverrideUrlLoading(web, request(url)))
        assertEquals(url, org.robolectric.Shadows.shadowOf(activity).nextStartedActivity.data.toString())
    }

    @Test
    fun `Markdown retains the session only external resource action`() {
        showPreview(true)
        assertTrue(resourceItem().isVisible)
        assertFalse(resourceItem().isCheckable)
        loadResources()
        assertFalse(resourceItem().isChecked)
        assertFalse(web.settings.blockNetworkLoads)
        assertFalse(web.settings.javaScriptEnabled)
        assertNull(web.webViewClient.shouldInterceptRequest(web, request("https://example.org/image.png")))
        assertNull(web.webViewClient.shouldInterceptRequest(web, request("http://example.org/theme.css")))
        assertNotNull(web.webViewClient.shouldInterceptRequest(web, request("content://example.org/private")))

        loadResources() // Repeating the action reloads; it does not turn permission off.
        assertFalse(resourceItem().isChecked)
        assertFalse(web.settings.blockNetworkLoads)
        assertNull(web.webViewClient.shouldInterceptRequest(web, request("https://example.org/image.png")))
        showPreview(false)
        assertFalse(resourceItem().isVisible)
    }

    @Test
    fun `loading external resources reloads in-memory content and restores the previous scroll position`() {
        showPreview(true)
        val marker = "Only in memory"
        org.robolectric.util.ReflectionHelpers.getField<TextPreview>(activity, "preview").renderMarkdown(marker)
        web.scrollTo(12, 240)
        loadResources()
        assertTrue(shadowOf(web).lastLoadDataWithBaseURL.data.contains(marker))
        web.scrollTo(0, 0) // Simulate the page reload resetting its position.
        web.webViewClient.onPageFinished(web, "https://twig.local/")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(12, web.scrollX)
        assertEquals(240, web.scrollY)
    }

    @Test
    fun `opening Markdown again does not remember permission to load external resources`() {
        showPreview(true)
        loadResources()
        val next = Robolectric.buildActivity(TextViewerActivity::class.java, activity.intent).create().get()
        val nextWeb = next.findViewById<WebView>(R.id.webview)
        assertTrue(nextWeb.settings.blockNetworkLoads)
        assertNotNull(nextWeb.webViewClient.shouldInterceptRequest(nextWeb, request("https://example.org/pixel.png")))
    }
}
