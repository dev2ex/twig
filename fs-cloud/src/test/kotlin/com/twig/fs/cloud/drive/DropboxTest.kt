package com.twig.fs.cloud.drive

import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class DropboxTest {
    @Test fun rejectedCreateDoesNotOverwriteOrDeleteRacingFile() {
        val calls = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            if (req.url.encodedPath.endsWith("/token")) {
                res.body("""{"access_token":"mock","expires_in":3600}""".toResponseBody())
            } else {
                calls += req.method
                val args = org.json.JSONObject(req.header("Dropbox-API-Arg")!!)
                assertEquals("add", args.getString("mode"))
                assertTrue(args.getBoolean("strict_conflict"))
                assertFalse(args.getBoolean("autorename"))
                res.code(409)
            }
        }
        val fs = Dropbox(DropboxClient("key", http), "dropbox", "token", File("."))
        assertThrows(IOException::class.java) {
            com.twig.core.SafeWrite.replace(fs, fs.root(), "report", null) { it.write(1) }
        }
        assertEquals(listOf("POST"), calls)
    }

    @Test fun serverCopyAndMoveUseExactPathsWithoutAutoRename() {
        val calls = mutableListOf<String>()
        val http = fakeCloud { req, res ->
            if (req.url.encodedPath.endsWith("/token")) {
                res.body("""{"access_token":"mock","expires_in":3600}""".toResponseBody())
            } else {
                val body = okio.Buffer()
                req.body!!.writeTo(body)
                val args = org.json.JSONObject(body.readUtf8())
                assertFalse(args.getBoolean("autorename"))
                calls += req.url.pathSegments.last() + ":" + args.getString("from_path") + ":" + args.getString("to_path")
                res.body("{}".toResponseBody())
            }
        }
        val fs = Dropbox(DropboxClient("key", http), "dropbox", "token", File("."))
        assertTrue(fs.copyToPartial(fs.resolve("/a"), fs.resolve("/b/tmp"), 0, {}, {}, {}))
        assertTrue(fs.moveWithin(fs.resolve("/b/tmp"), fs.resolve("/b"), "a"))
        assertEquals(listOf("copy_v2:/a:/b/tmp", "move_v2:/b/tmp:/b/a"), calls)
    }

    @Test fun downloadStartsAtRequestedByte() {
        val http = fakeCloud { request, response ->
            if (request.url.host == "api.dropboxapi.com") {
                response.body("""{"access_token":"mock","expires_in":3600}""".toResponseBody())
            } else {
                assertEquals("/2/files/download", request.url.encodedPath)
                assertEquals("bytes=900000-965535", request.header("Range"))
                response.code(206).header("Content-Range", "bytes 900000-900000/1000000").body("X".toResponseBody())
            }
        }
        val fs = Dropbox(DropboxClient("key", http), "dropbox", "token", File("."))
        val data = ByteArray(1)
        fs.openRandom(fs.resolve("/test")).use { assertEquals(1, it.readAt(900000, data, 0, 1)) }
        assertEquals(88, data[0].toInt())
    }

    @Test fun retryStartsAtLastSuccessfulAppend() {
        val file = java.io.File.createTempFile("dropbox", ".tmp")
        try {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(8388609) }
            val state = com.twig.core.UploadSession()
            val sent = mutableListOf<Long>()
            val http = fakeCloud { _, response -> if (sent.size == 2) response.code(400) }
            fun send() = appendDropboxChunks(file, http, state = state) { offset, body ->
                sent += offset
                okhttp3.Request.Builder().url("https://upload.test/append").post(body).build()
            }
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { send() }
            send()
            assertEquals(listOf(0L, 8388608L, 8388608L), sent)
        } finally { file.delete() }
    }

    @Test fun interruptedAppendUsesConfirmedCursor() {
        val file = File.createTempFile("dropbox", ".tmp")
        try {
            file.writeText("abcd")
            val sent = mutableListOf<Long>()
            val http = fakeCloud { req, response ->
                when (sent.size) {
                    1 -> throw IOException("lost")
                    2 -> response.code(409).body("""{"error":{".tag":"incorrect_offset","correct_offset":2}}""".toResponseBody())
                    3 -> assertEquals(2L, req.body!!.contentLength())
                    else -> fail()
                }
            }
            appendDropboxChunks(file, http, { _, _ -> }) { offset, body ->
                sent.add(offset)
                Request.Builder().url("https://upload.test/").post(body).build()
            }
            assertEquals(listOf(0L, 0L, 2L), sent)
        } finally { file.delete() }
    }
}
