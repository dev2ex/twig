package com.twig.fs.cloud.drive

import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class DropboxTest {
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
