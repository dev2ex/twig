package com.twig.fs.network

import com.twig.core.FsException
import com.twig.core.edit.ByteDocument
import com.twig.core.edit.EditSpool
import com.twig.core.edit.RemoteEditFile
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI

class RemoteWebDavEditorTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun rangeReadPutMoveAndUndoUseRealHttpBackend() {
        val original = "row 中文😀\r\n".repeat(10000).toByteArray()
        val files = linkedMapOf("/source.txt" to original)
        val methods = mutableListOf<String>()
        var failCommit = false
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = URI(request.path!!).path.removePrefix("/dav").ifEmpty { "/" }
                synchronized(files) {
                    methods.add(request.method!!)
                    return when (request.method) {
                        "PROPFIND" -> {
                            val rows = if (path == "/") files.entries.toList() else files.entries.filter { it.key == path }
                            if (path != "/" && rows.isEmpty()) return MockResponse().setResponseCode(404)
                            val root = if (path == "/") "<d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>" else ""
                            val body = rows.joinToString("") { (name, bytes) ->
                                "<d:response><d:href>/dav$name</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${bytes.size}</d:getcontentlength><d:getlastmodified>Mon, 29 Jun 2026 10:00:00 GMT</d:getlastmodified></d:prop></d:propstat></d:response>"
                            }
                            MockResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\">$root$body</d:multistatus>")
                        }
                        "GET" -> {
                            val bytes = files[path] ?: return MockResponse().setResponseCode(404)
                            val start = request.getHeader("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $start-${bytes.lastIndex}/${bytes.size}")
                                .setBody(Buffer().write(bytes, start, bytes.size - start))
                        }
                        "PUT" -> { files[path] = request.body.readByteArray(); MockResponse().setResponseCode(201) }
                        "MOVE" -> {
                            assertEquals("F", request.getHeader("Overwrite"))
                            val dest = URI(request.getHeader("Destination")!!).path.removePrefix("/dav")
                            if (failCommit && path.endsWith("twigpart")) MockResponse().setResponseCode(503)
                            else if (dest in files) MockResponse().setResponseCode(412)
                            else { files[dest] = files.remove(path) ?: return MockResponse().setResponseCode(404); MockResponse().setResponseCode(201) }
                        }
                        "DELETE" -> { files.remove(path); MockResponse().setResponseCode(204) }
                        else -> MockResponse().setResponseCode(405)
                    }
                }
            }
        }
        server.start()
        try {
            val fs = WebDavFileSystem(DavConfig(server.url("/dav").toString()))
            RemoteEditFile(fs, fs.list(fs.root()).single(), temp.root).use { remote ->
                EditSpool(temp.root).use { additions ->
                    val doc = ByteDocument(remote, additions)
                    doc.replace(0, 0, "header\n".toByteArray())
                    assertNull(remote.replace(doc.snapshot(), remote.stamp()))
                    assertArrayEquals("header\n".toByteArray() + original, files.getValue("/source.txt"))
                    assertTrue(doc.undo())
                    assertNull(remote.replace(doc.snapshot(), remote.stamp()))
                    assertArrayEquals(original, files.getValue("/source.txt"))
                    assertTrue(methods.containsAll(listOf("GET", "PUT", "MOVE", "DELETE")))
                    assertEquals(1, files.size)
                    doc.replace(0, 0, byteArrayOf(1)); failCommit = true
                    assertThrows(FsException::class.java) { remote.replace(doc.snapshot(), remote.stamp()) }
                    assertArrayEquals(original, files.getValue("/source.txt"))
                    assertTrue(files.keys.any { it.endsWith("twigpart") })
                }
            }
        } finally { server.shutdown() }
    }
}
