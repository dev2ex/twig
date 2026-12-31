package com.twig.fs.network

import com.twig.core.CopyEngine
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.StorageSpace
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class WebDavFileSystemTest {

    private lateinit var server: MockWebServer
    private lateinit var fs: WebDavFileSystem

    @Before
    fun setup() {
        server = MockWebServer()
        server.start()
        fs = WebDavFileSystem(DavConfig(server.url("/dav").toString(), "u", "p"))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun cloudDav() = WebDavFileSystem(DavConfig(
        server.url("/sub/remote.php/dav/files/u").toString(), "u", "p", chunkedDav = true))

    @Test fun directPutReportsBytesDuringOneLargeWrite() {
        server.enqueue(MockResponse().setResponseCode(201))
        val counts = mutableListOf<Long>()
        fs.upload(fs.resolve("/file"), 65539) { out ->
            (out as com.twig.core.UploadProgress).onUpload = { sent, size ->
                assertEquals(65539L, size)
                counts += sent
            }
            out.write(ByteArray(65539))
        }
        assertEquals(listOf(32768L, 65536L, 65539L), counts)
        assertEquals(65539L, server.takeRequest().bodySize)
    }

    @Test fun cloudChunksRetryOnlyTheRejectedPartBeforeAssembly() {
        val mount = cloudDav()
        val size = 8 * 1024 * 1024 + 2
        server.bodyLimit = 16
        for (code in listOf(201, 201, 503, 204, 201)) server.enqueue(MockResponse().setResponseCode(code))
        mount.upload(mount.resolve("/a b"), size.toLong()) {
            it.write(ByteArray(size - 2))
            it.write(42)
            it.write(43)
        }
        val create = server.takeRequest()
        assertEquals("MKCOL", create.method)
        assertTrue(create.path!!.startsWith("/sub/remote.php/dav/uploads/u/"))
        val first = server.takeRequest()
        assertEquals(create.path + "00001", first.path)
        assertEquals(8388608L, first.bodySize)
        repeat(2) {
            val last = server.takeRequest()
            assertEquals(create.path + "00002", last.path)
            assertEquals("PUT", last.method)
            assertEquals(listOf<Byte>(42,43), last.body.readByteArray().toList())
        }
        val move = server.takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals(create.path + ".file", move.path)
        assertEquals(server.url("/sub/remote.php/dav/files/u/a%20b").toString(), move.getHeader("Destination"))
        assertEquals(size.toString(), move.getHeader("OC-Total-Length"))
    }

    @Test fun missingUploadEndpointFallsBackBeforeReadingSource() {
        val mount = cloudDav()
        val size = 8 * 1024 * 1024 + 1
        server.bodyLimit = 16
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(201))
        var reads = 0
        mount.upload(mount.resolve("/test"), size.toLong()) { reads++; it.write(ByteArray(size)) }
        assertEquals(1, reads)
        assertEquals("MKCOL", server.takeRequest().method)
        val put = server.takeRequest()
        assertEquals("/sub/remote.php/dav/files/u/test", put.path)
        assertEquals(size.toLong(), put.bodySize)
    }

    @Test fun failedProducerOnlyCleansItsOwnCollection() {
        val mount = cloudDav()
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(204))
        assertThrows(java.io.IOException::class.java) {
            mount.upload(mount.resolve("/target"), 12000000L) { throw java.io.IOException("cancelled") }
        }
        val session = server.takeRequest()
        val cleanup = server.takeRequest()
        assertEquals("DELETE", cleanup.method)
        assertEquals(session.path, cleanup.path)
        assertEquals(2, server.requestCount)
    }

    @Test fun copyStreamsFromStartOrResumesAtVerifiedOffset() {
        val file = fs.resolve("/sample").copy(size = 6)
        server.enqueue(MockResponse().setBody("abcdef"))
        assertEquals("abcdef", fs.openCopyInput(file, 0).use { it.reader().readText() })
        assertEquals(null, server.takeRequest().getHeader("Range"))
        server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 3-5/6").setBody("def"))
        assertEquals("def", fs.openCopyInput(file, 3).use { it.reader().readText() })
        assertEquals("bytes=3-", server.takeRequest().getHeader("Range"))
        server.enqueue(MockResponse().setBody("abcdef"))
        assertThrows(FsException::class.java) { fs.openCopyInput(file, 3) }
    }

    @Test fun playbackReusesAnOpenEndedRangeUntilSeek() {
        server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-9/10").setBody("0123456789"))
        server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 8-9/10").setBody("89"))
        fs.openStreaming(fs.resolve("/sample").copy(size = 10)).use { source ->
            val buffer = ByteArray(1)
            for (position in listOf(0L, 1L, 8L)) {
                assertEquals(1, source.readAt(position, buffer, 0, 1))
                assertEquals(position, buffer[0].toLong() - 48)
            }
        }
        assertEquals(2, server.requestCount)
        assertEquals("bytes=0-", server.takeRequest().getHeader("Range"))
        assertEquals("bytes=8-", server.takeRequest().getHeader("Range"))
    }

    @Test fun seeksUseBoundedRangesAndRejectWrongOffsets() {
        server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 999999-999999/1000000").setBody("x"))
        server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-0/1000000").setBody("y"))
        server.enqueue(MockResponse().setBody("abcd"))
        fs.openRandom(fs.resolve("/sample").copy(size = 1000000)).use { reader ->
            val buf = ByteArray(1)
            assertEquals(1, reader.readAt(999999, buf, 0, 1))
            assertEquals("bytes=999999-999999", server.takeRequest().getHeader("Range"))
            assertThrows(FsException::class.java) { reader.readAt(12, buf, 0, 1) }
            assertEquals("bytes=12-65547", server.takeRequest().getHeader("Range"))
            assertEquals(1, reader.readAt(2, buf, 0, 1))
            assertEquals(99, buf[0].toInt())
        }
    }

    @Test
    fun sameConnectionCopyStagesAndCommitsWithoutDownloading() {
        FsRegistry.register(fs)
        val methods = mutableListOf<String?>()
        var stage = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                methods.add(request.method)
                return when (request.method) {
                    "PROPFIND" -> lookup(request, stage)
                    "COPY" -> {
                        assertEquals("/dav/a%20b.txt", request.path)
                        assertEquals("F", request.getHeader("Overwrite"))
                        stage = request.getHeader("Destination")!!.substringAfter("/dav")
                        assertTrue(stage.startsWith("/target/twig-") && stage.endsWith(".twigpart"))
                        MockResponse().setResponseCode(201)
                    }
                    "MOVE" -> {
                        assertEquals("/dav$stage", request.path)
                        assertEquals(server.url("/dav/target/a%20b.txt").toString(), request.getHeader("Destination"))
                        assertEquals("F", request.getHeader("Overwrite"))
                        MockResponse().setResponseCode(201)
                    }
                    else -> MockResponse().setResponseCode(500)
                }
            }
        }

        val progress = mutableListOf<String>()
        CopyEngine.transfer(
            listOf(XFile(fs.scheme, "/a b.txt", false, size = 5)),
            XFile(fs.scheme, "/target", true), move = false,
            listener = object : CopyEngine.ProgressListener {
                override fun onFileProgressUnknown() { progress.add("unknown") }
                override fun onFileBytes(copied: Long, size: Long) { progress.add("$copied/$size") }
            },
        )
        assertEquals(listOf("PROPFIND", "COPY", "PROPFIND", "PROPFIND", "MOVE"), methods)
        assertEquals(listOf("unknown", "5/5"), progress)
    }

    @Test
    fun localCopyUploadsFixedLengthBodyToStagingPathBeforeMove() {
        val local = LocalFileSystem()
        FsRegistry.register(local)
        FsRegistry.register(fs)
        val source = File.createTempFile("dav-upload", ".txt").apply { writeText("hello") }
        try {
            var stage = ""
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                    "PROPFIND" -> lookup(request, stage)
                    "PUT" -> {
                        stage = request.path!!.substringAfter("/dav")
                        MockResponse().setResponseCode(201)
                    }
                    "MOVE" -> MockResponse().setResponseCode(201)
                    else -> MockResponse().setResponseCode(500)
                }
            }
            CopyEngine.transfer(listOf(local.resolve(source.path)), XFile(fs.scheme, "/target", true), move = false)

            val requests = List(server.requestCount) { server.takeRequest() }
            assertEquals(listOf("PROPFIND", "PUT", "PROPFIND", "PROPFIND", "MOVE"), requests.map { it.method })
            val put = requests[1]
            assertTrue(put.path!!.startsWith("/dav/target/twig-") && put.path!!.endsWith(".twigpart"))
            assertEquals("5", put.getHeader("Content-Length"))
            assertEquals("hello", put.body.readUtf8())
            assertEquals(put.path, requests.last().path)
            assertEquals(server.url("/dav/target/${source.name}").toString(), requests.last().getHeader("Destination"))
        } finally {
            source.delete()
        }
    }

    @Test
    fun crossConnectionCopyStreamsGetIntoFixedLengthPut() {
        val origin = WebDavFileSystem(DavConfig(server.url("/origin").toString()), scheme = "dav-origin")
        FsRegistry.register(origin)
        FsRegistry.register(fs)
        var stage = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "PROPFIND" -> lookup(request, stage)
                "GET" -> MockResponse().setChunkedBody("hello", 2)
                "PUT" -> {
                    stage = request.path!!.substringAfter("/dav")
                    MockResponse().setResponseCode(201)
                }
                "MOVE" -> MockResponse().setResponseCode(201)
                else -> MockResponse().setResponseCode(500)
            }
        }
        CopyEngine.transfer(
            listOf(XFile(origin.scheme, "/source.txt", false, size = 5)),
            XFile(fs.scheme, "/target", true), move = false,
        )

        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals(listOf("PROPFIND", "GET", "PUT", "PROPFIND", "PROPFIND", "MOVE"), requests.map { it.method })
        assertEquals("/origin/source.txt", requests[1].path)
        val put = requests[2]
        assertEquals("5", put.getHeader("Content-Length"))
        assertEquals("hello", put.body.readUtf8())
        assertTrue(put.path!!.endsWith(".twigpart"))
        assertEquals(put.path, requests.last().path)
    }

    @Test
    fun rejectedLocalUploadDeletesOnlyTheStagingFile() {
        val local = LocalFileSystem()
        FsRegistry.register(local)
        FsRegistry.register(fs)
        val source = File.createTempFile("dav-upload", ".txt").apply { writeText("hello") }
        try {
            server.enqueue(listing().setBody(
                """<d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/target/${source.name}</d:href>
                    <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>3</d:getcontentlength></d:prop>
                      <d:status>HTTP/1.1 200 OK</d:status>
                    </d:propstat>
                  </d:response>
                </d:multistatus>""",
            ))
            server.enqueue(MockResponse().setResponseCode(507))
            server.enqueue(MockResponse().setResponseCode(204))
            assertThrows(FsException::class.java) {
                CopyEngine.transfer(listOf(local.resolve(source.path)), XFile(fs.scheme, "/target", true), move = true)
            }
            val requests = List(server.requestCount) { server.takeRequest() }
            assertEquals(listOf("PROPFIND", "PUT", "DELETE"), requests.map { it.method })
            assertTrue(requests[1].path!!.endsWith(".twigpart"))
            assertEquals(requests[1].path, requests.last().path)
            assertEquals("hello", source.readText())
        } finally {
            source.delete()
        }
    }

    @Test
    fun unsupportedCopyFallsBackToGetAndPut() {
        FsRegistry.register(fs)
        server.enqueue(listing())
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setBody("hello"))
        server.enqueue(MockResponse().setResponseCode(201))

        val progress = mutableListOf<String>()
        CopyEngine.transfer(
            listOf(XFile(fs.scheme, "/source.txt", false, size = 5)),
            XFile(fs.scheme, "/target", true), move = false,
            listener = object : CopyEngine.ProgressListener {
                override fun onFileProgressUnknown() { progress.add("unknown") }
                override fun onFileBytes(copied: Long, size: Long) { progress.add("$copied/$size") }
            },
        )
        assertEquals(listOf("unknown", "0/5", "0/5", "5/5"), progress)
        assertEquals(listOf("PROPFIND", "COPY", "GET"), List(3) { server.takeRequest().method })
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/dav/target/source.txt", put.path)
        assertEquals("hello", put.body.readUtf8())
    }

    @Test
    fun unsupportedStagingMoveFallsBackToGetAndPutForNewFile() {
        FsRegistry.register(fs)
        var stage = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "PROPFIND" -> lookup(request, stage)
                "COPY" -> {
                    stage = request.getHeader("Destination")!!.substringAfter("/dav")
                    MockResponse().setResponseCode(201)
                }
                "MOVE" -> MockResponse().setResponseCode(501)
                "DELETE" -> MockResponse().setResponseCode(204)
                "GET" -> MockResponse().setBody("hello")
                "PUT" -> MockResponse().setResponseCode(201)
                else -> MockResponse().setResponseCode(500)
            }
        }

        CopyEngine.transfer(
            listOf(XFile(fs.scheme, "/source.txt", false, size = 5)),
            XFile(fs.scheme, "/target", true), move = false,
        )

        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals(listOf("PROPFIND", "COPY", "PROPFIND", "PROPFIND", "MOVE", "DELETE", "GET", "PUT"),
            requests.map { it.method })
        assertEquals("/dav$stage", requests[5].path)
        assertEquals("/dav/target/source.txt", requests.last().path)
        assertEquals("hello", requests.last().body.readUtf8())
    }

    @Test
    fun failedDestinationLookupPreventsStagedCommit() {
        FsRegistry.register(fs)
        var stage = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.method) {
                "PROPFIND" -> if (request.path == "/dav/target/source.txt") {
                    MockResponse().setResponseCode(403)
                } else lookup(request, stage)
                "COPY" -> {
                    stage = request.getHeader("Destination")!!.substringAfter("/dav")
                    MockResponse().setResponseCode(201)
                }
                "DELETE" -> MockResponse().setResponseCode(204)
                else -> MockResponse().setResponseCode(500)
            }
        }

        assertThrows(FsException::class.java) {
            CopyEngine.transfer(
                listOf(XFile(fs.scheme, "/source.txt", false, size = 5)),
                XFile(fs.scheme, "/target", true), move = false,
            )
        }

        val requests = List(server.requestCount) { server.takeRequest() }
        assertEquals(listOf("PROPFIND", "COPY", "PROPFIND", "PROPFIND", "DELETE"), requests.map { it.method })
        assertEquals("/dav$stage", requests.last().path)
    }

    private fun lookup(request: RecordedRequest, stage: String): MockResponse = when (request.path) {
        "/dav/target/" -> {
            assertEquals("1", request.getHeader("Depth"))
            listing()
        }
        "/dav$stage" -> {
            assertEquals("0", request.getHeader("Depth"))
            MockResponse().setResponseCode(207).setBody(
                """<d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav$stage</d:href>
                    <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>5</d:getcontentlength></d:prop>
                      <d:status>HTTP/1.1 200 OK</d:status>
                    </d:propstat>
                  </d:response>
                </d:multistatus>""",
            )
        }
        else -> {
            assertEquals("0", request.getHeader("Depth"))
            MockResponse().setResponseCode(404)
        }
    }

    private fun listing(): MockResponse = MockResponse().setResponseCode(207).setBody(
        """<d:multistatus xmlns:d="DAV:">
          <d:response><d:href>/dav/target/</d:href>
            <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
          </d:response>
        </d:multistatus>""",
    )

    @Test
    fun listParsesMultistatus() {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <?xml version="1.0"?>
                <d:multistatus xmlns:d="DAV:">
                  <d:response>
                    <d:href>/dav/</d:href>
                    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
                  </d:response>
                  <d:response>
                    <d:href>/dav/docs/</d:href>
                    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype>
                      <d:getlastmodified>Mon, 29 Jun 2026 10:00:00 GMT</d:getlastmodified>
                    </d:prop></d:propstat>
                  </d:response>
                  <d:response>
                    <d:href>/dav/%E6%8A%A5%E5%91%8A.txt</d:href>
                    <d:propstat><d:prop><d:resourcetype/>
                      <d:getcontentlength>5</d:getcontentlength>
                    </d:prop></d:propstat>
                  </d:response>
                </d:multistatus>
                """.trimIndent(),
            ),
        )

        val items = fs.list(fs.root())
        assertEquals(listOf("docs:true", "报告.txt:false"), items.map { "${it.name}:${it.isDir}" })
        assertEquals(5L, items.first { !it.isDir }.size)
        assertTrue(items.first { it.isDir }.lastModified > 0)

        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("1", req.getHeader("Depth"))
        assertTrue(req.getHeader("Authorization")!!.startsWith("Basic "))
    }

    private fun sourceListing(scope: String = "all-sources", status: Int = 200,
                              namespace: String = TwigDavSources.NAMESPACE,
                              markerOnChild: Boolean = false): String {
        fun marker() = "<t:scope xmlns:t=\"$namespace\">$scope</t:scope>"
        return """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/dav/</d:href><d:propstat><d:prop>
                <d:resourcetype><d:collection/></d:resourcetype>
                ${if (!markerOnChild) marker() else ""}
              </d:prop><d:status>HTTP/1.1 $status Status</d:status></d:propstat></d:response>
              <d:response><d:href>/dav/SMB-NAS-West/</d:href><d:propstat><d:prop>
                <d:resourcetype><d:collection/></d:resourcetype>
                ${if (markerOnChild) marker() else ""}
              </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
    }

    @Test fun sourceNamesRequireSuccessfulScopeOnEndpointAndRetainRealPaths() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(sourceListing()))
        val child = fs.list(fs.root()).single()
        assertEquals("/SMB-NAS-West", child.path)
        assertEquals("SMB-NAS-West", child.name)
        assertEquals(com.twig.core.SourcePresentation("smb", "NAS-West"), fs.sourcePresentation(child))
        assertEquals(null, fs.sourcePresentation(child.copy(path = "/photos/SMB-NAS-West")))
        assertEquals(null, fs.sourcePresentation(child.copy(isDir = false)))
        assertEquals(null, fs.sourcePresentation(child.copy(path = "/Unknown-name")))
        assertTrue(server.takeRequest().body.readUtf8().contains("urn:twig:share"))
        for (body in listOf(sourceListing(scope = "directory"), sourceListing(status = 404),
            sourceListing(namespace = "urn:other"), sourceListing(markerOnChild = true), quotaResponse("1", "2"))) {
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            fs.list(fs.root())
            assertEquals(null, fs.sourcePresentation(child))
        }
    }

    @Test fun sourcePrefixesPreserveNamesAndOnlyRecognizeKnownCompletePrefixes() {
        val cases = mapOf("Internal-Storage" to "internal", "External-SD-card" to "external",
            "Root" to "root", "Apps" to "apps", "Trash" to "trash", "SMB-NAS" to "smb",
            "SFTP-host" to "sftp", "WebDAV-server" to "webdav", "S3-bucket" to "s3")
        cases.forEach { (name, type) -> assertEquals(type, TwigDavSources.parse(name)?.type) }
        assertEquals("SD-card", TwigDavSources.parse("External-SD-card")?.name)
        listOf("SMB-", "SMB", "SMBish-name", "Root-other", "unknown-NAS").forEach {
            assertEquals(null, TwigDavSources.parse(it))
        }
    }

    private fun quotaResponse(available: String, used: String, status: Int = 200): String = """
        <d:multistatus xmlns:d="DAV:">
          <d:response><d:href>/dav/</d:href>
            <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
              <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
            <d:propstat><d:prop><d:quota-available-bytes>$available</d:quota-available-bytes>
              <d:quota-used-bytes>$used</d:quota-used-bytes></d:prop>
              <d:status>HTTP/1.1 $status Status</d:status></d:propstat>
          </d:response>
          <d:response><d:href>/dav/SD+card%2520/</d:href><d:propstat><d:prop>
            <d:resourcetype><d:collection/></d:resourcetype>
            <d:quota-available-bytes>0</d:quota-available-bytes>
            <d:quota-used-bytes>60</d:quota-used-bytes>
          </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        </d:multistatus>
    """.trimIndent()

    @Test
    fun listingCachesRootAndChildQuotasWithoutExtraRequests() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse("40", "60")))
        val child = fs.list(fs.root()).single()
        assertEquals("/SD+card%20", child.path)
        assertEquals(StorageSpace(40, 60), fs.knownStorageSpace(fs.root()))
        assertEquals(StorageSpace(0, 60), fs.knownStorageSpace(child))
        assertEquals(100L, fs.storageSpace(fs.root())!!.total)
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("1", req.getHeader("Depth"))
        val body = req.body.readUtf8()
        assertTrue(body.contains("quota-available-bytes"))
        assertTrue(body.contains("quota-used-bytes"))
    }

    @Test
    fun largeListingsRetainRootCapacityAndStatDoesNotEraseIt() {
        val extra = (1..300).joinToString("") { i -> """
            <d:response><d:href>/dav/dir$i/</d:href><d:propstat><d:prop>
              <d:resourcetype><d:collection/></d:resourcetype>
              <d:quota-available-bytes>1</d:quota-available-bytes>
              <d:quota-used-bytes>1</d:quota-used-bytes>
            </d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        """.trimIndent() }
        server.enqueue(MockResponse().setResponseCode(207).setBody(
            quotaResponse("40", "60").replace("</d:multistatus>", "$extra</d:multistatus>")))
        assertEquals(301, fs.list(fs.root()).size)
        assertEquals(StorageSpace(40, 60), fs.knownStorageSpace(fs.root()))
        server.takeRequest()
        server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse("", "")))
        fs.stat("/dir1")
        assertEquals(StorageSpace(40, 60), fs.knownStorageSpace(fs.root()))
        assertTrue(!server.takeRequest().body.readUtf8().contains("quota-available-bytes"))
    }

    @Test
    fun quotasRejectFailedPropertiesInvalidValuesAndOverflow() {
        for ((available, used, status) in listOf(
            Triple("40", "60", 404), Triple("-1", "60", 200),
            Triple("unlimited", "60", 200), Triple(Long.MAX_VALUE.toString(), "1", 200),
        )) {
            server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse(available, used, status)))
            fs.list(fs.root())
            assertEquals(null, fs.knownStorageSpace(fs.root()))
        }
        server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse("40", "60")))
        fs.list(fs.root())
        assertEquals(StorageSpace(40, 60), fs.knownStorageSpace(fs.root()))
        server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse("", "")))
        fs.list(fs.root())
        assertEquals(null, fs.knownStorageSpace(fs.root()))
    }

    @Test
    fun uncachedQuotaUsesDepthZeroAndUnsupportedQuotaStaysUnknown() {
        server.enqueue(MockResponse().setResponseCode(207).setBody(quotaResponse("", "", 404)))
        assertEquals(null, fs.storageSpace(fs.root()))
        assertEquals(null, fs.storageSpace(fs.root()))
        assertEquals(1, server.requestCount)
        assertEquals("0", server.takeRequest().getHeader("Depth"))
    }

    @Test
    fun readsFileViaGet() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))

        val text = fs.openInput(XFile("dav", "/a.txt", false))
            .bufferedReader().use { it.readText() }
        assertEquals("hello", text)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/dav/a.txt", req.path)
    }

    @Test
    fun closingOutputTwiceUploadsFileOnlyOnce() {
        server.enqueue(MockResponse().setResponseCode(201))

        val output = fs.openOutput(XFile("dav", "/b.txt", false))
        output.use { it.write("data-123".toByteArray()) }
        output.close()
        assertEquals(1, server.requestCount)

        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/dav/b.txt", req.path)
        assertEquals("data-123", req.body.readUtf8())
    }

    @Test
    fun mkdirSendsMkcol() {
        server.enqueue(MockResponse().setResponseCode(201))

        fs.mkdir(fs.root(), "sub")

        val req = server.takeRequest()
        assertEquals("MKCOL", req.method)
        assertEquals("/dav/sub/", req.path)
    }

    @Test
    fun crossDirectoryMoveSendsOneMoveForTheDirectory() {
        FsRegistry.register(fs)
        server.enqueue(listing())
        server.enqueue(MockResponse().setResponseCode(201))

        CopyEngine.transfer(
            listOf(XFile(fs.scheme, "/source", true)),
            XFile(fs.scheme, "/target", true), move = true, plannedBytes = 0,
        )

        assertEquals("PROPFIND", server.takeRequest().method)
        val move = server.takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals("/dav/source/", move.path)
        assertEquals(server.url("/dav/target/source/").toString(), move.getHeader("Destination"))
        assertEquals("F", move.getHeader("Overwrite"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun renameSendsMoveWithDestination() {
        server.enqueue(MockResponse().setResponseCode(201))

        fs.rename(XFile("dav", "/old.txt", false), "new.txt")

        val req = server.takeRequest()
        assertEquals("MOVE", req.method)
        assertEquals("/dav/old.txt", req.path)
        assertTrue(req.getHeader("Destination")!!.endsWith("/dav/new.txt"))
    }

    private fun renameListing(vararg names: String) = MockResponse().setResponseCode(207).setBody(
        names.joinToString("", """<d:multistatus xmlns:d="DAV:">""", "</d:multistatus>") {
            "<d:response><d:href>/dav/$it</d:href></d:response>"
        },
    )

    @Test
    fun caseOnlyRenameRetriesThroughATemporarySibling() {
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))

        assertEquals("/Abc", fs.rename(XFile("dav", "/abc", false), "Abc").path)
        assertEquals("MOVE", server.takeRequest().method)
        val stage = server.takeRequest()
        val finish = server.takeRequest()
        val temporary = stage.getHeader("Destination")!!
        assertTrue(temporary.startsWith(server.url("/dav/twig-").toString()))
        assertEquals(temporary.substringAfter(server.url("/").toString()), finish.path!!.removePrefix("/"))
        assertEquals(server.url("/dav/Abc").toString(), finish.getHeader("Destination"))
        assertEquals("F", stage.getHeader("Overwrite"))
        assertEquals("F", finish.getHeader("Overwrite"))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun caseOnlyRenamePreservesDistinctDestination() {
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(412))
        server.enqueue(MockResponse().setResponseCode(201))

        val error = runCatching { fs.rename(XFile("dav", "/abc", false), "Abc") }.exceptionOrNull()

        assertEquals("Target already exists: Abc", error?.message)
        assertEquals(4, server.requestCount)
        val requests = List(4) { server.takeRequest() }
        assertTrue(requests.all { it.method == "MOVE" && it.getHeader("Overwrite") == "F" })
        assertEquals(requests[2].path, requests[3].path)
        assertEquals(server.url("/dav/abc").toString(), requests[3].getHeader("Destination"))
    }

    @Test
    fun caseOnlyRenameRestoresOriginalNameWhenFinalMoveFails() {
        var temporary = ""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val destination = request.getHeader("Destination")?.substringAfterLast('/')
                return when {
                    request.method == "PROPFIND" -> renameListing(temporary.ifEmpty { "abc" })
                    destination == "Abc" && temporary.isEmpty() -> MockResponse().setResponseCode(412)
                    destination == "Abc" -> MockResponse().setResponseCode(403)
                    destination == "abc" -> MockResponse().setResponseCode(201)
                    else -> {
                        temporary = checkNotNull(destination)
                        MockResponse().setResponseCode(201)
                    }
                }
            }
        }

        val error = assertThrows(FsException::class.java) { fs.rename(XFile("dav", "/abc", false), "Abc") }

        assertEquals("MOVE failed: HTTP 403", error.message)
        assertEquals(5, server.requestCount)
        repeat(4) { server.takeRequest() }
        val rollback = server.takeRequest()
        assertEquals("/dav/$temporary", rollback.path)
        assertEquals(server.url("/dav/abc").toString(), rollback.getHeader("Destination"))
        assertEquals("F", rollback.getHeader("Overwrite"))
    }

    /** stat is a `Depth: 0` PROPFIND, and the entry it describes is the file itself (not filtered out as "self"). */
    @Test
    fun statUsesDepthZeroAndKeepsTheEntry() {
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <?xml version="1.0"?>
                <d:multistatus xmlns:d="DAV:">
                  <d:response>
                    <d:href>/dav/notes.txt</d:href>
                    <d:propstat><d:prop><d:resourcetype/>
                      <d:getcontentlength>17</d:getcontentlength>
                      <d:getlastmodified>Mon, 29 Jun 2026 10:00:00 GMT</d:getlastmodified>
                    </d:prop></d:propstat>
                  </d:response>
                </d:multistatus>
                """.trimIndent(),
            ),
        )
        val got = fs.stat("/notes.txt")!!
        assertEquals("/notes.txt", got.path)
        assertEquals(17L, got.size)
        assertTrue(got.lastModified > 0)

        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("0", req.getHeader("Depth"))
    }

    @Test
    fun statIsNullWhenTheServerSaysNotFound() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(null, fs.stat("/gone.txt"))
    }

    /**
     * XXE: a hostile server's DOCTYPE must not make the client read local files into the
     * listing (2026-09-17 review). Parsing may fail outright — that is fine; what must never
     * happen is the secret showing up as a file name.
     */
    @Test
    fun externalEntitiesAreNotResolved() {
        val secret = java.io.File.createTempFile("twig-xxe", ".txt").apply { writeText("TOPSECRET") }
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <?xml version="1.0"?>
                <!DOCTYPE d:multistatus [<!ENTITY leak SYSTEM "${secret.toURI()}">]>
                <d:multistatus xmlns:d="DAV:">
                  <d:response><d:href>/dav/</d:href>
                    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
                  </d:response>
                  <d:response><d:href>/dav/x&leak;.txt</d:href>
                    <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat>
                  </d:response>
                </d:multistatus>
                """.trimIndent(),
            ),
        )
        val names = runCatching { fs.list(fs.root()).map { it.name } }.getOrDefault(emptyList())
        assertTrue("leaked: $names", names.none { "TOPSECRET" in it })
        secret.delete()
    }
}
