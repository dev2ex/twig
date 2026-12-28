package com.twig.app.share

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.twig.core.StorageSpace
import com.twig.core.FsRegistry
import com.twig.fs.local.LocalFileSystem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket

/**
 * An end-to-end run over a real socket: bring up [HttpServer] + [ShareHandler], send real
 * HTTP/WebDAV messages with a plain TCP client, and assert on status codes and body.
 *
 * Why it is worth testing this way: bugs at the HTTP layer sit almost entirely on
 * **message boundaries** — a Range miscounted by one byte, a keep-alive body not drained
 * cleanly and bleeding into the next request, a write method the read-only mode forgot to
 * block. On the UI these show up as "the downloaded file is corrupt" or "it was deleted
 * even though it's read-only", extremely hard to root-cause after the fact, while sending
 * one message here pins it down immediately.
 *
 * Note: the literal Chinese strings used as file/directory names below
 * (`我的 文件+A.txt`, `我的 文件夹`, `子 文件.txt`) are deliberately left
 * untranslated — they are fixture data verifying that non-ASCII names round-trip
 * correctly through percent-encoded URLs and hrefs.
 */
@RunWith(RobolectricTestRunner::class)
class ShareServerTest {

    private lateinit var dir: File
    private var server: HttpServer? = null
    private var port = 0

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "twig-share-${System.nanoTime()}")
        dir.mkdirs()
        File(dir, "hello.txt").writeText("hello world")
        File(dir, "sub").mkdirs()
        File(dir, "sub/nested.bin").writeBytes(ByteArray(1000) { (it % 256).toByte() })
        FsRegistry.register(LocalFileSystem())
    }

    @After
    fun tearDown() {
        server?.stop()
        dir.deleteRecursively()
    }

    /** Starts the server; [readOnly] decides whether write methods pass or get 403. */
    private fun start(readOnly: Boolean = true, password: String = "", scopeDir: File = dir,
                      space: ((String) -> StorageSpace?)? = null) {
        port = ServerSocket(0).use { it.localPort } // borrow a free port number
        val cfg = ShareConfig(
            scope = ShareScope.Dir("file", scopeDir.path, "share"),
            readOnly = readOnly,
            port = port,
            password = password,
        )
        val root = if (space == null) ShareRoot(app, cfg.scope) else ShareRoot(app, cfg.scope, localSpace = space)
        val auth = if (cfg.needsAuth) HttpServer.BasicAuth(cfg.authUser, cfg.password) else null
        server = HttpServer(port, auth, ShareHandler(app, cfg, root)).also { it.start() }
    }

    private val CSRF = "${ShareHandler.CSRF_HEADER}: 1"

    private class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    /** Sends one request and receives one response (opens a new connection each time - simplest when not testing keep-alive). */
    private fun request(
        method: String,
        path: String,
        headers: List<String> = emptyList(),
        body: ByteArray? = null,
    ): Reply {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            val head = StringBuilder()
            head.append("$method $path HTTP/1.1\r\n")
            if (headers.none { it.startsWith("Host:", ignoreCase = true) }) head.append("Host: 127.0.0.1:$port\r\n")
            headers.forEach { head.append(it).append("\r\n") }
            head.append("Content-Length: ${body?.size ?: 0}\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            body?.let { out.write(it) }
            out.flush()

            val input = BufferedInputStream(sock.getInputStream())
            val statusLine = HttpServer.readLine(input) ?: error("no status line")
            val status = statusLine.split(' ')[1].toInt()
            val hdrs = HashMap<String, String>()
            while (true) {
                val h = HttpServer.readLine(input) ?: break
                if (h.isEmpty()) break
                val i = h.indexOf(':')
                if (i > 0) hdrs[h.substring(0, i).lowercase()] = h.substring(i + 1).trim()
            }
            val buf = ByteArrayOutputStream()
            val len = hdrs["content-length"]?.toIntOrNull()
            if (len != null) {
                val data = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(data, read, len - read)
                    if (n < 0) break
                    read += n
                }
                buf.write(data, 0, read)
            } else {
                input.copyTo(buf)
            }
            return Reply(status, hdrs, buf.toByteArray())
        }
    }

    // ---- Reads ----

    @Test
    fun browserInvitationExpiresWithServer() {
        start(password = "secret")
        val path = requireNotNull(server?.inviteUrl(""))
        assertTrue(Regex("/[?]invite=[A-Za-z0-9_-]{12}").matches(path))
        assertEquals(401, request("GET", "/").status)
        assertEquals(401, request("GET", path + "x").status)
        val login = request("GET", path)
        assertEquals(303, login.status)
        assertEquals("/", login.headers["location"])
        val cookie = login.headers.getValue("set-cookie").substringBefore(';')
        val session = cookie.removePrefix("twig_share=")
        assertTrue(Regex("[A-Za-z0-9_-]{22}").matches(session))
        val headers = listOf("Cookie: other=1; $cookie")
        assertEquals(200, request("GET", "/", headers).status)
        assertEquals("hello world", request("GET", "/hello.txt", headers).text)
        assertEquals(401, request("DELETE", "/hello.txt", headers).status)

        server?.stop()
        start(password = "secret")
        assertEquals(401, request("GET", path).status)
        assertEquals(401, request("GET", "/", headers).status)
    }

    @Test
    fun `the directory listing page opens`() {
        start()
        val r = request("GET", "/")
        assertEquals(200, r.status)
        assertTrue(r.headers["content-type"]!!.startsWith("text/html"))
        assertTrue("hello.txt should be in the listing", r.text.contains("hello.txt"))
        assertTrue("the subdirectory should be in the listing", r.text.contains("sub"))
    }

    @Test
    fun `a downloaded file's content and length are both correct`() {
        start()
        val r = request("GET", "/hello.txt")
        assertEquals(200, r.status)
        assertEquals("hello world", r.text)
        assertEquals("11", r.headers["content-length"])
    }

    @Test
    fun `a file name must be percent-encoded to be fetched`() {
        File(dir, "我的 文件+A.txt").writeText("cn")
        start()
        assertEquals("cn", request("GET", "/" + HttpServer.encodeSegment("我的 文件+A.txt")).text)
    }

    @Test
    fun `a directory missing its trailing slash gets redirected`() {
        start()
        val r = request("GET", "/sub")
        assertEquals(301, r.status)
        assertEquals("/sub/", r.headers["location"])
    }

    @Test
    fun `path traversal cannot reach anything outside the shared directory`() {
        File(dir.parentFile, "outside.txt").writeText("secret")
        start()
        assertEquals(404, request("GET", "/../outside.txt").status)
        assertEquals(404, request("GET", "/sub/../../outside.txt").status)
    }

    /**
     * ★ The app's own data directory is never served, whatever the scope — it holds key
     * material and the local shell's rc files, and a visitor writing there could plant code
     * the app runs later (2026-09-17 review).
     */
    @Test
    fun `the app's private directory is neither listed nor served nor writable`() {
        val data = app.dataDir
        val secret = File(data, "files/secret.txt").apply { parentFile!!.mkdirs(); writeText("key") }
        val parent = data.canonicalFile.parentFile!!
        start(readOnly = false, scopeDir = parent)
        val name = HttpServer.encodeSegment(data.canonicalFile.name)

        assertFalse(request("PROPFIND", "/", listOf("Depth: 1")).text.contains("<D:displayname>${data.canonicalFile.name}<"))
        assertEquals(404, request("GET", "/$name/files/secret.txt").status)
        assertEquals(404, request("GET", "/$name/").status)
        assertEquals(409, request("PUT", "/$name/files/planted.txt", body = "x".toByteArray()).status)
        assertFalse(File(data, "files/planted.txt").exists())
        assertEquals(404, request("DELETE", "/$name/files/secret.txt").status)
        assertTrue(secret.exists())
    }

    @Test
    fun `a nonexistent path is 404`() {
        start()
        assertEquals(404, request("GET", "/nope.txt").status)
    }

    /**
     * Links to a directory containing Chinese characters/spaces must be clickable all the
     * way down.
     *
     * This is the root cause of "internal storage won't open" on a real device: the first
     * version took the **decoded** request path as the prefix and re-encoded the child
     * item's name, producing a half-baked URL like `/我的 文件夹/%E5%AD%90.txt`, which the
     * browser would 404 on the spot. This test does not hardcode the expected URL; instead
     * it **requests exactly the href the page provides** — any mismatch between the prefix
     * and suffix encoding is guaranteed to fail.
     */
    @Test
    fun `links for a Chinese-named directory can be clicked all the way through`() {
        File(dir, "我的 文件夹").mkdirs()
        File(dir, "我的 文件夹/子 文件.txt").writeText("nested")
        start()

        val home = request("GET", "/")
        val dirHref = hrefOf(home.text, "我的 文件夹")
        assertNotNull("the directory link should appear on the page", dirHref)

        val page = request("GET", dirHref!!)
        assertEquals(200, page.status)
        val fileHref = hrefOf(page.text, "子 文件.txt")
        assertNotNull("the file link should appear on the page", fileHref)

        val r = request("GET", fileHref!!)
        assertEquals(200, r.status)
        assertEquals("nested", r.text)
    }

    /** Digs the href for a given display name out of the HTML. */
    private fun hrefOf(html: String, displayName: String): String? {
        val esc = ShareHandler.xml(displayName)
        val i = html.indexOf(">$esc</a>")
        if (i < 0) return null
        val hrefEnd = html.lastIndexOf('"', i)
        val hrefStart = html.lastIndexOf('"', hrefEnd - 1)
        return html.substring(hrefStart + 1, hrefEnd)
    }

    // ---- Range ----

    @Test
    fun `Range fetches a middle segment`() {
        start()
        val r = request("GET", "/hello.txt", listOf("Range: bytes=6-10"))
        assertEquals(206, r.status)
        assertEquals("world", r.text)
        assertEquals("bytes 6-10/11", r.headers["content-range"])
    }

    @Test
    fun `an open-ended Range fetches to the end of the file`() {
        start()
        val r = request("GET", "/hello.txt", listOf("Range: bytes=6-"))
        assertEquals(206, r.status)
        assertEquals("world", r.text)
    }

    @Test
    fun `Range fetches the last N bytes`() {
        start()
        val r = request("GET", "/hello.txt", listOf("Range: bytes=-5"))
        assertEquals(206, r.status)
        assertEquals("world", r.text)
    }

    @Test
    fun `an out-of-range Range answers 416`() {
        start()
        assertEquals(416, request("GET", "/hello.txt", listOf("Range: bytes=999-")).status)
    }

    @Test
    fun `a large file reassembled from segments matches the original`() {
        start()
        val whole = ByteArrayOutputStream()
        var pos = 0
        while (pos < 1000) {
            val end = minOf(pos + 249, 999)
            val r = request("GET", "/sub/nested.bin", listOf("Range: bytes=$pos-$end"))
            assertEquals(206, r.status)
            whole.write(r.body)
            pos = end + 1
        }
        assertTrue(whole.toByteArray().contentEquals(File(dir, "sub/nested.bin").readBytes()))
    }

    // ---- Read-only ----

    @Test
    fun `read-only mode blocks every write method`() {
        start(readOnly = true)
        for (m in listOf("PUT", "DELETE", "MKCOL", "MOVE", "COPY", "POST", "PROPPATCH", "LOCK")) {
            assertEquals("$m should be rejected", 403, request(m, "/hello.txt").status)
        }
        assertTrue("the file must still be there in read-only mode", File(dir, "hello.txt").exists())
    }

    @Test
    fun `the read-only page does not render the upload area`() {
        start(readOnly = true)
        val r = request("GET", "/")
        assertFalse(r.text.contains("id=\"drop\""))
    }

    // ---- WebDAV ----

    @Test
    fun `OPTIONS declares DAV class 2`() {
        start()
        val r = request("OPTIONS", "/")
        assertEquals(200, r.status)
        assertTrue("Finder/Explorer will only write once they see class 2", r.headers["dav"]!!.contains("2"))
        assertTrue(r.headers["allow"]!!.contains("PROPFIND"))
    }

    private fun propfindBody(properties: String) =
        "<d:propfind xmlns:d=\"DAV:\">$properties</d:propfind>".toByteArray()

    @Test
    fun `quotas are opt in and unknown properties get their own 404 propstat`() {
        var calls = 0
        start(space = { calls++; StorageSpace(40, 60) })
        val default = request("PROPFIND", "/", listOf("Depth: 0"))
        assertFalse(default.text.contains("quota-available-bytes"))
        assertEquals(0, calls)
        val r = request("PROPFIND", "/", listOf("Depth: 0"), propfindBody("""
            <d:prop><d:quota-available-bytes/><d:quota-used-bytes/>
              <x:quota-used-bytes xmlns:x="urn:other"/><plain/></d:prop>
        """.trimIndent()))
        assertEquals(207, r.status)
        assertTrue(r.text.contains("<D:quota-available-bytes>40</D:quota-available-bytes>"))
        assertTrue(r.text.contains("<D:quota-used-bytes>60</D:quota-used-bytes>"))
        assertTrue(r.text.contains("HTTP/1.1 404 Not Found"))
        assertFalse(r.text.contains("displayname"))
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(r.body.inputStream())
        assertEquals(2, doc.getElementsByTagNameNS("DAV:", "propstat").length)
        assertEquals("", doc.getElementsByTagNameNS("urn:other", "quota-used-bytes").item(0).textContent)
        assertEquals(1, doc.getElementsByTagNameNS("", "plain").length)
        request("PROPFIND", "/", listOf("Depth: 0"), propfindBody("<d:prop><d:quota-used-bytes/></d:prop>"))
        assertEquals("repeat quota reads use the short cache", 1, calls)
    }

    @Test
    fun `allprop excludes quotas but include and propname expose them`() {
        var calls = 0
        start(space = { calls++; StorageSpace(0, 100) })
        val all = request("PROPFIND", "/", listOf("Depth: 0"), propfindBody("<d:allprop/>"))
        assertTrue(all.text.contains("displayname"))
        assertFalse(all.text.contains("quota-used-bytes"))
        assertEquals(0, calls)
        val included = request("PROPFIND", "/", listOf("Depth: 0"), propfindBody(
            "<d:allprop/><d:include><d:quota-available-bytes/></d:include>"))
        assertTrue(included.text.contains("<D:quota-available-bytes>0</D:quota-available-bytes>"))
        assertTrue(included.text.contains("displayname"))
        assertFalse(included.text.contains("quota-used-bytes"))
        val names = request("PROPFIND", "/", listOf("Depth: 0"), propfindBody("<d:propname/>"))
        assertTrue(names.text.contains("<D:quota-used-bytes></D:quota-used-bytes>"))
        assertFalse(names.text.contains(">100<"))
    }

    @Test
    fun `unknown capacity is a property 404 and never a zero`() {
        start(space = { null })
        val r = request("PROPFIND", "/", listOf("Depth: 0"), propfindBody(
            "<d:prop><d:displayname/><d:quota-available-bytes/><d:quota-used-bytes/></d:prop>"))
        assertEquals(207, r.status)
        assertTrue(r.text.contains("HTTP/1.1 200 OK"))
        assertTrue(r.text.contains("HTTP/1.1 404 Not Found"))
        assertFalse(r.text.contains(">0<"))
    }

    @Test
    fun `propfind rejects malformed oversized and entity-bearing XML`() {
        start()
        for (body in listOf("<broken", "x".repeat(65_537), """
            <!DOCTYPE d:propfind [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <d:propfind xmlns:d="DAV:"><d:prop>&x;</d:prop></d:propfind>
        """.trimIndent())) {
            assertEquals(400, request("PROPFIND", "/", body = body.toByteArray()).status)
        }
        assertEquals(207, request("PROPFIND", "/").status)
    }

    @Test
    fun `PROPFIND with Depth 1 lists the children`() {
        start()
        val r = request("PROPFIND", "/", listOf("Depth: 1"))
        assertEquals(207, r.status)
        assertTrue(r.text.contains("<D:href>/hello.txt</D:href>"))
        assertTrue("a directory href must carry a trailing slash", r.text.contains("<D:href>/sub/</D:href>"))
        assertTrue(r.text.contains("<D:getcontentlength>11</D:getcontentlength>"))
        assertTrue(r.text.contains("<D:collection/>"))
    }

    @Test
    fun `PROPFIND with Depth 0 describes only itself`() {
        start()
        val r = request("PROPFIND", "/sub/", listOf("Depth: 0"))
        assertEquals(207, r.status)
        assertFalse("Depth 0 must not bring in children", r.text.contains("nested.bin"))
    }

    @Test
    fun `special characters are escaped in PROPFIND's XML`() {
        File(dir, "a&b<c>.txt").writeText("x")
        start()
        val r = request("PROPFIND", "/", listOf("Depth: 1"))
        assertTrue(r.text.contains("a&amp;b&lt;c&gt;.txt"))
    }

    @Test
    fun `PUT for create vs overwrite are 201 and 204 respectively`() {
        start(readOnly = false)
        assertEquals(201, request("PUT", "/new.txt", body = "one".toByteArray()).status)
        assertEquals("one", File(dir, "new.txt").readText())
        assertEquals(204, request("PUT", "/new.txt", body = "two".toByteArray()).status)
        assertEquals("two", File(dir, "new.txt").readText())
    }

    @Test
    fun `MKCOL creates a directory, creating it again answers 405`() {
        start(readOnly = false)
        assertEquals(201, request("MKCOL", "/fresh/").status)
        assertTrue(File(dir, "fresh").isDirectory)
        assertEquals(405, request("MKCOL", "/fresh/").status)
    }

    @Test
    fun `DELETE removes a file`() {
        start(readOnly = false)
        assertEquals(204, request("DELETE", "/hello.txt").status)
        assertFalse(File(dir, "hello.txt").exists())
    }

    @Test
    fun `DELETE cannot remove the share root itself`() {
        start(readOnly = false)
        assertEquals(403, request("DELETE", "/").status)
        assertTrue(dir.exists())
    }

    @Test
    fun `MOVE renames within the same directory`() {
        start(readOnly = false)
        val r = request("MOVE", "/hello.txt", listOf("Destination: http://127.0.0.1:$port/renamed.txt"))
        assertTrue(r.status in listOf(201, 204))
        assertFalse(File(dir, "hello.txt").exists())
        assertEquals("hello world", File(dir, "renamed.txt").readText())
    }

    @Test
    fun `MOVE across directories`() {
        start(readOnly = false)
        val r = request("MOVE", "/hello.txt", listOf("Destination: http://127.0.0.1:$port/sub/moved.txt"))
        assertTrue(r.status in listOf(201, 204))
        assertEquals("hello world", File(dir, "sub/moved.txt").readText())
    }

    @Test
    fun `MOVE with Overwrite F answers 412 when the target already exists`() {
        File(dir, "taken.txt").writeText("keep me")
        start(readOnly = false)
        val r = request(
            "MOVE", "/hello.txt",
            listOf("Destination: http://127.0.0.1:$port/taken.txt", "Overwrite: F"),
        )
        assertEquals(412, r.status)
        assertEquals("keep me", File(dir, "taken.txt").readText())
        assertTrue("a rejected MOVE must not touch the source file", File(dir, "hello.txt").exists())
    }

    @Test
    fun `COPY leaves the source file behind`() {
        start(readOnly = false)
        val r = request("COPY", "/hello.txt", listOf("Destination: http://127.0.0.1:$port/copy.txt"))
        assertTrue(r.status in listOf(201, 204))
        assertTrue(File(dir, "hello.txt").exists())
        assertEquals("hello world", File(dir, "copy.txt").readText())
    }

    /** Copying a directory must copy its contents along with it, and the source directory stays intact. */
    @Test
    fun `COPY an entire directory`() {
        start(readOnly = false)
        val r = request("COPY", "/sub/", listOf("Destination: http://127.0.0.1:$port/sub2/"))
        assertTrue(r.status in listOf(201, 204))
        assertTrue(File(dir, "sub/nested.bin").exists())
        assertTrue(
            File(dir, "sub2/nested.bin").readBytes().contentEquals(File(dir, "sub/nested.bin").readBytes()),
        )
    }

    /** `MOVE /sub/x → /sub` used to delete the existing `/sub` — the source's own parent — first. */
    @Test
    fun `MOVE onto its own parent is refused and touches nothing`() {
        start(readOnly = false)
        val r = request("MOVE", "/sub/nested.bin", listOf("Destination: http://127.0.0.1:$port/sub"))
        assertEquals(409, r.status)
        assertEquals(1000L, File(dir, "sub/nested.bin").length())
    }

    @Test
    fun `COPY into its own subtree is refused`() {
        start(readOnly = false)
        val r = request("COPY", "/sub/", listOf("Destination: http://127.0.0.1:$port/sub/inner/"))
        assertEquals(409, r.status)
        assertFalse(File(dir, "sub/inner").exists())
    }

    /** Overwriting sets the old destination aside and drops it only after success — nothing left over. */
    @Test
    fun `MOVE over an existing file replaces it and leaves no set-aside copy`() {
        File(dir, "target.txt").writeText("old")
        start(readOnly = false)
        val r = request("MOVE", "/hello.txt", listOf("Destination: http://127.0.0.1:$port/target.txt"))
        assertEquals(204, r.status)
        assertEquals("hello world", File(dir, "target.txt").readText())
        assertFalse(File(dir, "hello.txt").exists())
        assertEquals(setOf("sub", "target.txt"), dir.list()!!.toSet())
    }

    @Test
    fun `COPY over an existing directory replaces it`() {
        File(dir, "sub2").mkdirs()
        File(dir, "sub2/stale.txt").writeText("stale")
        start(readOnly = false)
        val r = request("COPY", "/sub/", listOf("Destination: http://127.0.0.1:$port/sub2/"))
        assertEquals(204, r.status)
        assertTrue(File(dir, "sub2/nested.bin").exists())
        assertFalse(File(dir, "sub2/stale.txt").exists())
        assertFalse(dir.list()!!.any { it.endsWith(".twigold") })
    }

    /**
     * ★ A client that drops mid-upload must not cost the file it was replacing: the body
     * used to end "normally" at the disconnect, and PUT saved the fragment over the original
     * (2026-09-17 review). Both body framings are covered.
     */
    @Test
    fun `a PUT cut off mid-body leaves the existing file intact`() {
        start(readOnly = false)
        sendAndHangUp("PUT /hello.txt", "Content-Length: 100000", "partial".toByteArray())
        assertEquals("hello world", File(dir, "hello.txt").readText())
        assertFalse(dir.list()!!.any { it.endsWith(".twigpart") })
    }

    @Test
    fun `a chunked PUT cut off mid-chunk leaves the existing file intact`() {
        start(readOnly = false)
        sendAndHangUp("PUT /hello.txt", "Transfer-Encoding: chunked", "400\r\nonly a little".toByteArray())
        assertEquals("hello world", File(dir, "hello.txt").readText())
        assertFalse(dir.list()!!.any { it.endsWith(".twigpart") })
    }

    @Test
    fun `a browser upload cut off mid-file leaves the existing file intact`() {
        start(readOnly = false)
        val b = "----twigCut"
        val part = "--$b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"hello.txt\"\r\n\r\nnew content that never finishes"
        sendAndHangUp("POST /?op=upload", "Content-Type: multipart/form-data; boundary=$b\r\n$CSRF\r\nContent-Length: 100000", part.toByteArray())
        assertEquals("hello world", File(dir, "hello.txt").readText())
        assertFalse(dir.list()!!.any { it.endsWith(".twigpart") })
    }

    /** Sends a request whose body stops short, closes the sending side, and waits until the server has hung up. */
    private fun sendAndHangUp(requestLine: String, header: String, partialBody: ByteArray) {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            out.write("$requestLine HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n$header\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.write(partialBody)
            out.flush()
            sock.shutdownOutput()
            // The server closes the connection once the handler has given up; reading to EOF
            // is the "it is done" signal (it answers nothing, or at most an error).
            runCatching { sock.getInputStream().readBytes() }
        }
    }

    /** Source and destination are the same path: must not muddle a "copy" into deleting the source. */
    @Test
    fun `COPY to itself is rejected`() {
        start(readOnly = false)
        val r = request("COPY", "/hello.txt", listOf("Destination: http://127.0.0.1:$port/hello.txt"))
        assertEquals(403, r.status)
        assertEquals("hello world", File(dir, "hello.txt").readText())
    }

    // ---- Browser upload ----

    @Test
    fun `browser folder upload merges and needs approval to replace an existing file`() {
        val sub = File(dir, "sub")
        File(sub, "keep.txt").writeText("keep")
        val target = File(sub, "已有 +.txt").apply { writeText("old") }
        start(readOnly = false)

        fun post(url: String, body: String = "") =
            request("POST", url, listOf(CSRF), body.toByteArray()).status

        assertEquals(204, post("/?op=merge-folder&name=sub"))
        assertEquals(204, post("/sub/?op=merge-folder&name=empty"))
        val upload = "/sub/?op=upload-file&name=" + HttpServer.encodeSegment(target.name)
        assertEquals(412, post("$upload&check=1"))
        assertEquals(412, post(upload, "new"))
        assertEquals("old", target.readText())
        val numbered = File(sub, "已有 + (1).txt").apply { writeText("numbered") }
        assertEquals(204, post("$upload&rename=1", "renamed"))
        assertEquals("renamed", File(sub, "已有 + (2).txt").readText())
        assertEquals("numbered", numbered.readText())
        assertEquals("old", target.readText())
        val partial = File(sub, target.name + ".twigpart").apply { writeText("keep partial") }
        assertEquals(409, post("$upload&overwrite=1", "new"))
        assertEquals("keep partial", partial.readText())
        assertEquals("old", target.readText())
        assertTrue(partial.delete())
        assertEquals(204, post("$upload&overwrite=1", "new"))
        assertEquals("new", target.readText())
        assertEquals("keep", File(sub, "keep.txt").readText())
        assertTrue(File(sub, "empty").isDirectory)
        assertEquals(409, post("/sub/?op=upload-file&name=empty&overwrite=1", "file"))
        assertEquals(400, post("/sub/?op=merge-folder&name=..%2Fescape"))
    }

    @Test
    fun `a multipart upload lands on disk`() {
        start(readOnly = false)
        val b = "----twigtest"
        val payload = ByteArray(70_000) { (it % 97).toByte() }
        val body = ByteArrayOutputStream().apply {
            write("--$b\r\n".toByteArray())
            write("Content-Disposition: form-data; name=\"f\"; filename=\"up.bin\"\r\n\r\n".toByteArray())
            write(payload)
            write("\r\n--$b--\r\n".toByteArray())
        }.toByteArray()
        val r = request(
            "POST", "/?op=upload",
            listOf("Content-Type: multipart/form-data; boundary=$b", CSRF),
            body,
        )
        assertEquals(200, r.status)
        assertTrue(File(dir, "up.bin").readBytes().contentEquals(payload))
    }

    /** A cross-site page can send a multipart POST but not a custom header — so the header is required. */
    @Test
    fun `a POST without the page's header is refused`() {
        start(readOnly = false)
        val b = "----twigtest"
        val body = "--$b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"x.txt\"\r\n\r\nx\r\n--$b--\r\n"
        val r = request("POST", "/?op=upload", listOf("Content-Type: multipart/form-data; boundary=$b"), body.toByteArray())
        assertEquals(403, r.status)
        assertFalse(File(dir, "x.txt").exists())
    }

    /** DNS rebinding: a page on a public name pointed at the device must be turned away. */
    @Test
    fun `a request for a public host name is refused`() {
        start()
        assertEquals(403, request("GET", "/hello.txt", listOf("Host: evil.example.com")).status)
    }

    @Test
    fun `served files carry nosniff, and scriptable ones a sandbox`() {
        File(dir, "page.html").writeText("<script>alert(1)</script>")
        start()
        val html = request("GET", "/page.html")
        assertEquals("nosniff", html.headers["x-content-type-options"])
        assertEquals("sandbox", html.headers["content-security-policy"])
        val txt = request("GET", "/hello.txt")
        assertEquals("nosniff", txt.headers["x-content-type-options"])
        assertEquals(null, txt.headers["content-security-policy"])
    }

    @Test
    fun `an uploaded file's name cannot carry a path`() {
        start(readOnly = false)
        val b = "----twigtest"
        val body = ByteArrayOutputStream().apply {
            write("--$b\r\n".toByteArray())
            write(
                ("Content-Disposition: form-data; name=\"f\"; " +
                    "filename=\"../../escaped.txt\"\r\n\r\n").toByteArray(),
            )
            write("pwned".toByteArray())
            write("\r\n--$b--\r\n".toByteArray())
        }.toByteArray()
        request("POST", "/?op=upload", listOf("Content-Type: multipart/form-data; boundary=$b", CSRF), body)
        assertFalse("must not be able to write outside the shared directory", File(dir.parentFile, "escaped.txt").exists())
        assertEquals("pwned", File(dir, "escaped.txt").readText())
    }

    // ---- Authentication ----

    @Test
    fun `once a password is set, Basic auth is required`() {
        start(password = "s3cret")
        val no = request("GET", "/hello.txt")
        assertEquals(401, no.status)
        assertTrue(no.headers["www-authenticate"]!!.contains("Basic"))

        val bad = basicAuthGet("twig", "wrong")
        assertEquals(401, bad.status)

        val ok = basicAuthGet("twig", "s3cret")
        assertEquals(200, ok.status)
        assertEquals("hello world", ok.text)
    }

    private fun basicAuthGet(user: String, pass: String): Reply {
        val token = android.util.Base64.encodeToString(
            "$user:$pass".toByteArray(), android.util.Base64.NO_WRAP,
        )
        return request("GET", "/hello.txt", listOf("Authorization: Basic $token"))
    }

    // ---- Connection reuse ----

    /**
     * Two requests sent back to back on the same connection. What this actually guards
     * against is "the previous response's body length was computed wrong" — which would
     * make the second response start parsing from the wrong offset, showing up as random
     * download corruption.
     */
    @Test
    fun `two requests sent back to back on keep-alive are both correct`() {
        start()
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5000
            val out = sock.getOutputStream()
            repeat(2) {
                out.write(
                    "GET /hello.txt HTTP/1.1\r\nHost: h\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
                )
            }
            out.flush()
            val input = BufferedInputStream(sock.getInputStream())
            repeat(2) { i ->
                val status = HttpServer.readLine(input)!!.split(' ')[1].toInt()
                assertEquals("response #${i + 1}", 200, status)
                var len = -1
                while (true) {
                    val h = HttpServer.readLine(input) ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("Content-Length:", true)) {
                        len = h.substringAfter(':').trim().toInt()
                    }
                }
                assertEquals(11, len)
                val data = ByteArray(len)
                var read = 0
                while (read < len) {
                    val n = input.read(data, read, len - read)
                    if (n < 0) break
                    read += n
                }
                assertEquals("hello world", String(data))
            }
        }
    }

    // ---- All-sources mode ----

    /** Starts an "all sources" server (differs from [start] only in scope). */
    private fun startAll(space: ((String) -> StorageSpace?)? = null,
                         volumes: List<com.twig.app.RemovableVolume> = emptyList()) {
        port = ServerSocket(0).use { it.localPort }
        val cfg = ShareConfig(scope = ShareScope.AllSources, readOnly = true, port = port)
        val root = if (space == null) ShareRoot(app, cfg.scope)
            else ShareRoot(app, cfg.scope, localSpace = space, volumes = { volumes })
        server = HttpServer(port, null, ShareHandler(app, cfg, root)).also { it.start() }
    }

    @Test
    fun `Twig client reads distinct shared volume capacities without an aggregate virtual root`() {
        val card = File(dir, "card").apply { mkdirs() }
        val usb = File(dir, "usb").apply { mkdirs() }
        val reads = mutableListOf<String>()
        startAll(space = { path ->
            reads += path
            when (path) {
                card.path -> StorageSpace(40, 60)
                usb.path -> StorageSpace(0, 200)
                "/" -> StorageSpace(30, 70)
                android.os.Environment.getExternalStorageDirectory().absolutePath -> StorageSpace(20, 80)
                else -> null
            }
        }, volumes = listOf(com.twig.app.RemovableVolume(card.path, "SDCARD"),
            com.twig.app.RemovableVolume(usb.path, "USB")))
        val client = com.twig.fs.network.WebDavFileSystem(
            com.twig.fs.network.DavConfig("http://127.0.0.1:$port"))
        val entries = client.list(client.root()).associateBy { it.name }
        assertEquals(null, client.knownStorageSpace(client.root()))
        assertEquals(StorageSpace(20, 80), client.knownStorageSpace(entries.getValue("Internal-Storage")))
        assertEquals(StorageSpace(30, 70), client.knownStorageSpace(entries.getValue("Root")))
        assertEquals("internal", client.sourcePresentation(entries.getValue("Internal-Storage"))?.type)
        assertEquals("root", client.sourcePresentation(entries.getValue("Root"))?.type)
        assertEquals("SDCARD", client.sourcePresentation(entries.getValue("External-SDCARD"))?.name)
        assertEquals(StorageSpace(40, 60), client.knownStorageSpace(entries.getValue("External-SDCARD")))
        assertEquals(StorageSpace(0, 200), client.knownStorageSpace(entries.getValue("External-USB")))
        assertTrue(reads.contains(card.path))
        assertTrue(reads.contains(usb.path))
        client.list(client.root())
        assertEquals("each source has its own cached sample", 1, reads.count { it == card.path })
    }

    @Test
    fun `scope marker belongs only to the all-sources virtual root`() {
        startAll()
        val body = """<d:propfind xmlns:d="DAV:" xmlns:t="urn:twig:share"><d:prop><t:scope/></d:prop></d:propfind>""".toByteArray()
        val root = request("PROPFIND", "/", listOf("Depth: 0"), body)
        assertEquals(207, root.status)
        assertTrue(root.text.contains(">all-sources</P:scope>"))
        assertTrue(root.text.contains("HTTP/1.1 200 OK"))
        val child = request("PROPFIND", "/Internal-Storage/", listOf("Depth: 0"), body)
        assertFalse(child.text.contains(">all-sources</P:scope>"))
        assertTrue(child.text.contains("HTTP/1.1 404 Not Found"))
    }

    @Test
    fun `single directory shares do not enable source presentation`() {
        File(dir, "SMB-NAS").mkdirs()
        start()
        val client = com.twig.fs.network.WebDavFileSystem(
            com.twig.fs.network.DavConfig("http://127.0.0.1:$port"))
        val child = client.list(client.root()).first { it.name == "SMB-NAS" }
        assertEquals(null, client.sourcePresentation(child))
    }

    @Test
    fun `the all-sources home page lists each source`() {
        startAll()
        val r = request("GET", "/")
        assertEquals(200, r.status)
        assertTrue("internal storage should be present", r.text.contains("href=\"/Internal-Storage/\""))
        assertTrue("the root directory should be present", r.text.contains("href=\"/Root/\""))
    }

    @Test
    fun `all-sources mode can enter a specific source`() {
        startAll()
        val r = request("GET", "/storage/")
        assertEquals(200, r.status)
        // failing to list should not be a 500 either, but a page carrying a reason (on a
        // real device "won't open" is ruined precisely by giving no reason)
        assertTrue(r.headers["content-type"]!!.startsWith("text/html"))
    }

    @Test
    fun `all-sources PROPFIND lists each source`() {
        startAll()
        val r = request("PROPFIND", "/", listOf("Depth: 1"))
        assertEquals(207, r.status)
        assertTrue(r.text.contains("<D:href>/Internal-Storage/</D:href>"))
        assertTrue(r.text.contains("<D:href>/Root/</D:href>"))
    }

    @Test
    fun `an unknown source in all-sources mode is 404`() {
        startAll()
        assertEquals(404, request("GET", "/nosuchsource/").status)
    }

    @Test
    fun `HEAD returns only headers, no body`() {
        start()
        val r = request("HEAD", "/hello.txt")
        assertEquals(200, r.status)
        assertEquals("11", r.headers["content-length"])
        assertEquals(0, r.body.size)
    }
}
