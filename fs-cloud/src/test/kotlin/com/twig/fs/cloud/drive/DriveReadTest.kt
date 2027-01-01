package com.twig.fs.cloud.drive

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.Assert.assertTrue
import java.io.IOException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DriveReadTest {
    private val mutations = mutableListOf<okhttp3.Request>()
    private var beforeList: () -> Unit = {}
    private var lists = 0
    private var quota = """{"limit":"1000","usage":"400","usageInDrive":"123"}"""
    private val metadata = mutableListOf<String>()
    private val ranges = mutableListOf<String>()
    private var ignoreRange = false
    private var current = "original"
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        var status = 200
        var contentRange: String? = null
        val range = request.header("Range")
        val body = when {
            url.host == "oauth2.googleapis.com" -> """{"access_token":"test","expires_in":3600,"refresh_token":"refresh"}"""
            request.method in listOf("POST", "PATCH") -> {
                mutations += request
                """{"id":"new"}"""
            }
            url.pathSegments.last() == "about" -> {
                """{"user":{"emailAddress":"test@example.org","displayName":"Tester"},"storageQuota":$quota}"""
            }
            range != null -> {
                ranges += range
                val start = range.removePrefix("bytes=").substringBefore('-').toInt()
                val end = minOf(range.substringAfter('-').toLong(), current.lastIndex.toLong()).toInt()
                when {
                    ignoreRange -> current
                    start >= current.length -> {
                        status = 416
                        ""
                    }
                    else -> {
                        status = 206
                        contentRange = "bytes $start-$end/${current.length}"
                        current.substring(start, end + 1)
                    }
                }
            }
            url.queryParameter("alt") == "media" -> {
                if (url.pathSegments.last() != current) status = 404
                url.pathSegments.last()
            }
            url.pathSegments.last() != "files" -> {
                val id = url.pathSegments.last()
                metadata += id
                val parent = if (id == "dir") "root" else "dir"
                val name = if (id == "dir") "A" else "B"
                if (id != "dir" && id != "root" && id != current) status = 404
                """{"id":"$id","name":"$name","parents":["$parent"],"mimeType":"text/plain","size":8,"modifiedTime":"2026-01-01T00:00:00Z"}"""
            }
            else -> {
                beforeList()
                lists++
                val root = url.queryParameter("q")!!.startsWith("'root'")
                val id = if (root) "dir" else current
                val name = if (root) "A" else "B"
                val mime = if (root) "application/vnd.google-apps.folder" else "text/plain"
                """{"files":[{"id":"$id","name":"$name","mimeType":"$mime","modifiedTime":"2026-01-01T00:00:00Z"}]}"""
            }
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("OK")
            .apply { contentRange?.let { header("Content-Range", it) } }
            .body(body.toResponseBody()).build()
    }.build()
    private val drive = GoogleDrive(DriveClient("id", "secret", http), "cloud", "refresh", File("."))

    @Test fun newUploadRejectsOccupiedPathsWithoutPatchingOrTrashing() {
        for (size in 0..1) {
            assertThrows(com.twig.core.NameConflictException::class.java) {
                com.twig.core.SafeWrite.replace(drive, drive.resolve("/A"), "B", null) { it.write(ByteArray(size)) }
            }
        }
        assertTrue(mutations.isEmpty())
    }

    @Test fun conflictingMutationsRefreshSiblingsBeforeWriting() {
        val root = drive.root()
        drive.list(root)
        val before = lists
        assertThrows(com.twig.core.NameConflictException::class.java) { drive.mkdir(root, "A") }
        assertThrows(com.twig.core.NameConflictException::class.java) { drive.rename(drive.resolve("/other"), "A") }
        assertEquals(before + 2, lists)
        assertTrue(mutations.isEmpty())
    }

    @Test fun blockedListingDoesNotDelayCachedReads() {
        drive.list(drive.resolve("/A"))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeList = { started.countDown(); release.await(10, TimeUnit.SECONDS) }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val listing = workers.submit { drive.list(drive.root()) }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            val read = workers.submit<String> { drive.openInput(drive.resolve("/A/B")).use { it.readBytes().decodeToString() } }
            assertEquals("original", read.get(3, TimeUnit.SECONDS))
            release.countDown()
            listing.get(3, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun mutationsReadEachParentOnce() {
        drive.mkdir(drive.resolve("/A"), "C")
        assertEquals(2, lists)
        drive.rename(drive.resolve("/A/B"), "C")
        assertEquals(4, lists)
        drive.openNewOutput(drive.resolve("/A/C")).close()
        assertEquals(6, lists)
    }

    @Test fun serverCopyAndMoveUseTheDestinationParent() {
        val src = drive.resolve("/A/B")
        assertTrue(drive.copyToPartial(src, drive.resolve("/tmp"), 0, {}, {}, {}))
        assertTrue(drive.moveWithin(src, drive.resolve("/"), "moved"))
        assertEquals(listOf("POST", "PATCH"), mutations.map { it.method })
        assertTrue(mutations.first().url.encodedPath.endsWith("/original/copy"))
        val body = okio.Buffer()
        mutations.first().body!!.writeTo(body)
        val data = org.json.JSONObject(body.readUtf8())
        assertEquals("tmp", data.getString("name"))
        assertEquals("root", data.getJSONArray("parents").getString(0))
        assertEquals("dir", mutations.last().url.queryParameter("removeParents"))
        assertEquals("root", mutations.last().url.queryParameter("addParents"))
    }

    @Test fun accountNameAndSharedQuota() {
        val account = DriveClient("id", "secret", http).authorize("code", "redirect", "verifier")
        assertEquals(Triple("test@example.org", "refresh", "Tester"), account)
        val root = drive.root()
        val dir = drive.list(root).single()
        assertEquals(600L, drive.knownStorageSpace(root)?.available)
        assertEquals(1000L, drive.knownStorageSpace(root)?.total)
        assertEquals(null, drive.knownStorageSpace(dir))
        quota = """{"usage":"400"}"""
        assertEquals(null, drive.storageSpace(root))
        assertEquals(null, drive.knownStorageSpace(root))
    }

    @Test fun editorMetadataAndSeeksDoNotRelistBrowsedDirectories() {
        val file = drive.list(drive.list(drive.root()).single()).single()
        val original = drive.stat(file.path)!!
        assertEquals(8L, original.size)
        assertEquals(listOf("root", "dir", "original"), metadata)
        drive.openRandom(original).use {
            assertEquals(1, it.readAt(5, ByteArray(1), 0, 1))
            drive.list(drive.root())
            assertEquals(1, it.readAt(1, ByteArray(1), 0, 1))
        }
        assertEquals(3, lists)
    }

    @Test fun jumpsBoundTrafficAndOnlySequentialWindowsGrow() {
        current = "a".repeat(1024 * 1024)
        val file = drive.list(drive.list(drive.root()).single()).single()
        val page = ByteArray(65536)
        drive.openRandom(file.copy(size = current.length.toLong())).use { source ->
            for (position in listOf(0L, 65536L, 524288L, 262144L)) {
                var read = 0
                while (read < page.size) {
                    val count = source.readAt(position + read, page, read, page.size - read)
                    check(count > 0)
                    read += count
                }
            }
        }
        assertEquals(listOf("bytes=0-65535", "bytes=65536-196607",
            "bytes=524288-589823", "bytes=262144-327679"), ranges)
    }

    @Test fun seekUsesRangeAndSequentialReadsShareOneRequest() {
        val file = drive.list(drive.list(drive.root()).single()).single()
        val buffer = ByteArray(4)
        val source = drive.openRandom(file.copy(size = 8))
        source.use {
            assertEquals(2, it.readAt(4, buffer, 1, 2))
            assertEquals("in", String(buffer, 1, 2))
            assertEquals(2, it.readAt(6, buffer, 0, 2))
            assertEquals("al", String(buffer, 0, 2))
            assertEquals(-1, it.readAt(8, buffer, 0, 1))
            assertEquals(0, it.readAt(0, buffer, 0, 0))
            assertEquals(3, it.readAt(0, buffer, 0, 3))
            assertEquals("ori", String(buffer, 0, 3))
        }
        assertEquals(listOf("bytes=4-7", "bytes=0-7"), ranges)
        assertEquals(2, lists)
        assertThrows(IOException::class.java) { source.readAt(0, buffer, 0, 1) }
    }

    @Test fun unknownSizeHandles416AndRejectsIgnoredSeek() {
        val file = drive.list(drive.list(drive.root()).single()).single()
        drive.openRandom(file).use {
            assertEquals(-1, it.readAt(12, ByteArray(1), 0, 1))
            ignoreRange = true
            assertThrows(IOException::class.java) { it.readAt(2, ByteArray(1), 0, 1) }
        }
    }

    @Test fun moveCannotReadOrDeleteAReplacementAfterPreparation() {
        val source = drive.prepareMove(drive.resolve("/A/B"))
        current = "replacement"
        assertThrows(IOException::class.java) { drive.openInput(source).close() }
        assertThrows(IOException::class.java) { drive.delete(source) }
        assertThrows(IOException::class.java) { drive.prepareMove(source) }
        assertTrue(mutations.isEmpty())
    }

    @Test fun missingIdResolvesReplacementOnce() {
        val file = drive.list(drive.list(drive.root()).single()).single()
        current = "replacement"
        assertEquals("replacement", drive.openInput(drive.resolve(file.path)).bufferedReader().use { it.readText() })
        assertEquals(4, lists)
    }

    @Test fun browsingThenReadingReusesIdsAndRefreshReplacesThem() {
        val dir = drive.list(drive.root()).single()
        val file = drive.resolve(drive.list(dir).single().path)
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
