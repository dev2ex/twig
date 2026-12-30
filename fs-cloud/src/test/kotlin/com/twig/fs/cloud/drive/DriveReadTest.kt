package com.twig.fs.cloud.drive

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class DriveReadTest {
    private var lists = 0
    private var current = "original"
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        var status = 200
        val body = when {
            url.host == "oauth2.googleapis.com" -> """{"access_token":"test","expires_in":3600}"""
            url.queryParameter("alt") == "media" -> {
                if (url.pathSegments.last() != current) status = 404
                url.pathSegments.last()
            }
            else -> {
                lists++
                val root = url.queryParameter("q")!!.startsWith("'root'")
                val id = if (root) "dir" else current
                val name = if (root) "A" else "B"
                val mime = if (root) "application/vnd.google-apps.folder" else "text/plain"
                """{"files":[{"id":"$id","name":"$name","mimeType":"$mime","modifiedTime":"2026-01-01T00:00:00Z"}]}"""
            }
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("OK")
            .body(body.toResponseBody()).build()
    }.build()
    private val drive = GoogleDrive(DriveClient("id", "secret", http), "cloud", "refresh", File("."))

    @Test fun missingIdResolvesReplacementOnce() {
        val file = drive.list(drive.list(drive.root()).single()).single()
        current = "replacement"
        assertEquals("replacement", drive.openInput(file).bufferedReader().use { it.readText() })
        assertEquals(4, lists)
    }

    @Test fun browsingThenReadingReusesIdsAndRefreshReplacesThem() {
        val dir = drive.list(drive.root()).single()
        val file = drive.list(dir).single()
        repeat(3) {
            assertEquals("original", drive.openInput(file).bufferedReader().use { it.readText() })
        }
        assertEquals(2, lists)
        current = "replacement"
        drive.list(dir)
        assertEquals("replacement", drive.openInput(file).bufferedReader().use { it.readText() })
        assertEquals(3, lists)
    }
}
