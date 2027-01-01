package com.twig.fs.cloud.drive

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class MegaTest {
    @Test fun serverCopyRejectsForeignAndResumedTargetsBeforeLoadingTree() {
        val fs = Mega("mega", "sid.AAAAAAAAAAAAAAAAAAAAAA", File(".")) { error("unexpected tree request") }
        val src = fs.resolve("/source")
        val partial = fs.resolve("/partial")
        assertFalse(fs.copyToPartial(src, partial.copy(scheme = "other"), 0, {}, {}, {}))
        assertFalse(fs.copyToPartial(src, partial, 1, {}, {}, {}))
    }

    @Test fun metadataSharesTreeAndExplicitChecksRefreshIt() {
        var requests = 0
        val fs = Mega("mega", "sid.AAAAAAAAAAAAAAAAAAAAAA", File(".")) {
            requests++
            JSONArray("""[{"h":"root","t":2},{"h":"trash","t":4}]""")
        }
        repeat(5) { assertTrue(fs.stat("/")!!.isDir) }
        assertEquals(1, requests)
        assertTrue(fs.exists(fs.root()))
        assertEquals(2, requests)
        assertThrows(IOException::class.java) { fs.prepareMove(fs.root().copy(revision = "old")) }
        assertEquals(3, requests)
    }

    @Test fun transientChunkFailureReusesIdenticalCiphertext() {
        val request = Request.Builder().url("https://upload.test/131072").post(byteArrayOf(5).toRequestBody()).build()
        var calls = 0
        val http = fakeCloud { req, response ->
            assertSame(request, req)
            when (++calls) {
                1 -> throw IOException("connection lost")
                2 -> response.code(503)
                else -> response.body("ok".toResponseBody())
            }
        }
        assertEquals("ok", sendMegaChunk(request, http) { _, _ -> }.decodeToString())
        assertEquals(3, calls)
    }
}
