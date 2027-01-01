package com.twig.fs.cloud.drive

import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

internal fun fakeCloud(reply: (Request, Response.Builder) -> Unit) = OkHttpClient.Builder()
    .followRedirects(false).addInterceptor { chain ->
        val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(200).message("test").body("".toResponseBody())
        reply(chain.request(), response)
        response.build()
    }.build()

class OneDriveTest {
    @Test(timeout = 3000) fun cancellationStopsMonitorBackoffWithoutRetrying() {
        var polls = 0
        val http = fakeCloud { req, res ->
            when (req.url.host) {
                "login.microsoftonline.com" -> res.body("""{"access_token":"test","expires_in":3600}""".toResponseBody())
                "graph.microsoft.com" -> if (req.method == "GET") res.body("""{"id":"root"}""".toResponseBody())
                    else res.code(202).header("Location", "https://monitor.test/job")
                else -> { polls++; res.code(429).header("Retry-After", "120") }
            }
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "token", File("."))
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            fs.copyToPartial(fs.resolve("/a"), fs.resolve("/b"), 0,
                { if (polls > 0) throw java.util.concurrent.CancellationException() }, {}, {})
        }
        assertEquals(1, polls)
    }

    @Test fun refreshRotationReportsOnlyNewTokensAndUsesThemOnSubsequentRequests() {
        val rotations = mutableListOf<Pair<String, String>>()
        val used = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            if (req.url.host == "login.microsoftonline.com") {
                val body = req.body as FormBody
                used += body.value((0 until body.size).first { body.name(it) == "refresh_token" })
                res.body("""{"access_token":"access","refresh_token":"new","expires_in":30}""".toResponseBody())
            } else res.body("{}".toResponseBody())
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "old", File(".")) { old, new -> rotations += old to new }
        repeat(2) { fs.storageSpace(fs.root()) }
        assertEquals(listOf("old", "new"), used)
        assertEquals(listOf("old" to "new"), rotations)
    }

    @Test fun rejectedCreateDoesNotOverwriteOrDeleteRacingFile() {
        val calls = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            if (req.url.encodedPath.endsWith("/token")) {
                res.body("""{"access_token":"mock","expires_in":3600}""".toResponseBody())
            } else {
                calls += req.method
                assertEquals("fail", req.url.queryParameter("@microsoft.graph.conflictBehavior"))
                res.code(409)
            }
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "refresh", File("."))
        assertThrows(IOException::class.java) {
            com.twig.core.SafeWrite.replace(fs, fs.root(), "report", null) { it.write(1) }
        }
        assertEquals(listOf("PUT"), calls)
    }

    @Test fun copyWaitsForCompletionAndMoveUsesTheActualRootId() {
        val methods = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            when (req.url.host) {
                "login.microsoftonline.com" -> res.body("""{"access_token":"test","expires_in":3600}""".toResponseBody())
                "graph.microsoft.com" -> if (req.method == "GET") {
                    res.body("""{"id":"root-id"}""".toResponseBody())
                } else {
                    val body = okio.Buffer()
                    req.body!!.writeTo(body)
                    val data = org.json.JSONObject(body.readUtf8())
                    assertEquals("root-id", data.getJSONObject("parentReference").getString("id"))
                    methods += req.method
                    if (req.method == "POST") res.code(202).header("Location", "https://monitor.test/job")
                }
                else -> {
                    assertNull(req.header("Authorization"))
                    methods += "poll"
                    res.body("""{"status":"completed"}""".toResponseBody())
                }
            }
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "refresh", File("."))
        val src = fs.resolve("/folder/a")
        assertTrue(fs.copyToPartial(src, fs.resolve("/tmp"), 0, {}, {}, {}))
        assertTrue(fs.moveWithin(src, fs.resolve("/"), "b"))
        assertEquals(listOf("POST", "poll", "PATCH"), methods)
    }

    @Test fun seeksReuseLinkAndRefreshExpiredLinkWithoutCredentials() {
        var links = 0
        val ranges = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            when (req.url.host) {
                "login.microsoftonline.com" -> res.body("""{"access_token":"test","expires_in":3600}""".toResponseBody())
                "graph.microsoft.com" -> res.body("""{"@microsoft.graph.downloadUrl":"https://download.test/${++links}"}""".toResponseBody())
                else -> {
                    assertNull(req.header("Authorization"))
                    ranges += req.header("Range")!!
                    if (ranges.size == 2) res.code(403)
                    else {
                        val start = ranges.last().substringAfter('=').substringBefore('-')
                        res.code(206).header("Content-Range", "bytes $start-$start/1000000").body("x".toResponseBody())
                    }
                }
            }
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "refresh", File("."))
        fs.openRandom(fs.resolve("/a")).use {
            for (pos in listOf(500000L, 10L)) assertEquals(1, it.readAt(pos, ByteArray(1), 0, 1))
        }
        assertEquals(2, links)
        assertEquals(listOf("bytes=500000-565535", "bytes=10-65545", "bytes=10-65545"), ranges)
    }

    @Test fun playbackKeepsOneResponseUntilSeek() {
        val ranges = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            when (req.url.host) {
                "login.microsoftonline.com" -> res.body("""{"access_token":"test","expires_in":3600}""".toResponseBody())
                "graph.microsoft.com" -> res.body("""{"@microsoft.graph.downloadUrl":"https://download.test/file"}""".toResponseBody())
                else -> {
                    val range = req.header("Range")!!
                    ranges += range
                    val start = range.substringAfter('=').substringBefore('-').toInt()
                    res.code(206).header("Content-Range", "bytes $start-9/10")
                        .body("0123456789".substring(start).toResponseBody())
                }
            }
        }
        val fs = OneDrive(OneDriveClient("id", http), "one", "refresh", File("."))
        fs.openStreaming(fs.resolve("/a").copy(size = 10)).use { reader ->
            val buffer = ByteArray(1)
            for (pos in listOf(0L, 1L, 8L)) {
                assertEquals(1, reader.readAt(pos, buffer, 0, 1))
                assertEquals(pos, buffer[0].toLong() - 48)
            }
        }
        assertEquals(listOf("bytes=0-", "bytes=8-"), ranges)
    }

    @Test fun manualRetryCanSkipMultipleConfirmedChunks() {
        val file = File.createTempFile("retry", ".tmp")
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(20971521L) }
            val sent = mutableListOf<String>()
            val http = fakeCloud { req, res ->
                sent += req.header("Content-Range") ?: req.method
                if (req.method == "GET") res.body("""{"nextExpectedRanges":["20971520-"]}""".toResponseBody())
                else res.code(201)
            }
            uploadOneDriveSession(file, "https://upload.test/session", http, resume = true)
            assertEquals(listOf("GET", "bytes 20971520-20971520/20971521"), sent)
        } finally { file.delete() }
    }

    @Test fun lostChunkReplyChecksServerBeforeContinuing() {
        val file = File.createTempFile("one", ".tmp")
        try {
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            val sent = mutableListOf<String>()
            val http = fakeCloud { req, res ->
                sent += req.header("Content-Range") ?: req.method
                when (sent.size) {
                    1 -> throw IOException("lost")
                    2 -> res.body("""{"nextExpectedRanges":["2-"]}""".toResponseBody())
                    3 -> res.code(201)
                    else -> fail()
                }
            }
            uploadOneDriveSession(file, "https://upload.test/session", http) { _, _ -> }
            assertEquals(listOf("bytes 0-3/4", "GET", "bytes 2-3/4"), sent)
        } finally { file.delete() }
    }
}
