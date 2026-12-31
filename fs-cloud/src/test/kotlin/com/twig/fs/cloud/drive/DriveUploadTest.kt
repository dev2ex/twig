package com.twig.fs.cloud.drive

import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class DriveUploadTest {
    private val url = "https://www.googleapis.com/upload/drive/v3/files"
    private val sent = mutableListOf<String>()
    private val progress = mutableListOf<Long>()
    private val waits = mutableListOf<Long>()

    private fun upload(state: com.twig.core.UploadSession = com.twig.core.UploadSession(), reply: (Request, Response.Builder) -> Unit) {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            sent += req.header("Content-Range") ?: "start"
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .message("test").code(200).body("".toResponseBody())
            reply(req, response)
            response.build()
        }.build()
        val temp = File.createTempFile("drive", ".tmp")
        try {
            temp.writeBytes(ByteArray(8 * 1024 * 1024 + 3) { it.toByte() })
            DriveUpload(http, { Request.Builder().url(it) }, { waits.add(it) }).send(temp, { progress += it }, state) {
                Request.Builder().url(url).post("{}".toRequestBody()).build()
            }
        } finally {
            temp.delete()
        }
    }

    @Test fun manualRetryProbesPreviousSessionBeforeSendingTheTail() {
        val state = com.twig.core.UploadSession()
        assertThrows(IOException::class.java) {
            upload(state) { req, res ->
                if (req.method == "POST") res.header("Location", "$url?session=1")
                else res.code(503)
            }
        }
        sent.clear()
        upload(state) { req, res ->
            assertEquals("1", req.url.queryParameter("session"))
            if (req.header("Content-Range")!!.startsWith("bytes *"))
                res.code(308).header("Range", "bytes=0-8388607")
        }
        assertEquals(listOf("bytes */8388611", "bytes 8388608-8388610/8388611"), sent)
    }

    @Test fun progressAdvancesWithinTheActualNetworkBodyAcrossChunks() {
        upload { req, response ->
            when (sent.size) {
                1 -> {
                    assertTrue(progress.isEmpty())
                    response.header("Location", "$url?upload_id=test")
                }
                2 -> {
                    req.body!!.writeTo(Buffer())
                    assertTrue(progress.size > 1)
                    assertEquals(8388608L, progress.last())
                    response.code(308).header("Range", "bytes=0-8388607")
                }
                3 -> req.body!!.writeTo(Buffer())
                else -> fail()
            }
        }
        assertEquals(8388611L, progress.last())
        assertTrue(progress.zipWithNext().all { (a, b) -> b > a && b - a <= 32768 })
    }

    @Test fun rateLimitThenLostReplyResumesFromConfirmedOffset() {
        upload { req, response ->
            when (sent.size) {
                1 -> response.code(403).body("""{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}""".toResponseBody())
                2 -> response.header("Location", "$url?upload_id=test")
                3 -> throw IOException("lost reply")
                4 -> response.code(308).header("Range", "bytes=0-8388607")
                5 -> {
                    val buffer = Buffer()
                    req.body!!.writeTo(buffer)
                    assertArrayEquals(byteArrayOf(0, 1, 2), buffer.readByteArray())
                }
                else -> fail()
            }
        }
        assertEquals(listOf("start", "start", "bytes 0-8388607/8388611", "bytes */8388611",
            "bytes 8388608-8388610/8388611"), sent)
        assertEquals(2, waits.size)
    }

    @Test fun throttledFinalChunkProbesBeforeRetrying() {
        upload { _, response ->
            when (sent.size) {
                1 -> response.header("Location", "$url?upload_id=test")
                2, 4 -> response.code(308).header("Range", "bytes=0-8388607")
                3 -> response.code(403).header("Retry-After", "5")
                    .body("""{"error":{"errors":[{"reason":"rateLimitExceeded"}]}}""".toResponseBody())
                5 -> response.code(201)
                else -> fail()
            }
        }
        assertEquals("bytes */8388611", sent[3])
        assertEquals("bytes 8388608-8388610/8388611", sent[4])
        assertEquals(listOf(5000L), waits)
    }

    @Test fun expiredSessionStartsOverOnce() {
        upload { _, response ->
            when (sent.size) {
                1, 3 -> response.header("Location", "$url?upload_id=${sent.size}")
                2 -> response.code(404)
                4 -> response.code(308).header("Range", "bytes=0-8388607")
                5 -> response.code(201)
                else -> fail()
            }
        }
        assertEquals("start", sent[2])
        assertEquals(sent[1], sent[3])
    }

    @Test fun permissionDeniedStopsImmediately() {
        assertThrows(IOException::class.java) {
            upload { _, response ->
                response.code(403).body("""{"error":{"errors":[{"reason":"insufficientFilePermissions"}]}}""".toResponseBody())
            }
        }
        assertEquals(listOf("start"), sent)
    }
}
