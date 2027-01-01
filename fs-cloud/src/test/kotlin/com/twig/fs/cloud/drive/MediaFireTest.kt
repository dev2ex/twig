package com.twig.fs.cloud.drive

import com.twig.core.NameConflictException
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaFireTest {
    @get:Rule val cache = TemporaryFolder()

    private fun changingFile(metadata: () -> Pair<String, String>): MediaFire {
        val http = fakeCloud { req, res ->
            check(req.url.encodedPath.endsWith("folder/get_content.php"))
            val (key, hash) = metadata()
            val file = """{"filename":"doc","quickkey":"$key","size":"6","hash":"$hash"}"""
            res.body("""{"response":{"result":"Success","folder_content":{"folders":[],"files":[$file]}}}""".toResponseBody())
        }
        return MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, http)
    }

    @Test fun conflictingCreateNeverDeletesAnotherWritersEntry() {
        var deletes = 0
        val http = fakeCloud { req, res ->
            if (req.url.encodedPath.endsWith("delete.php")) deletes++
            val listing = """{"folders":[{"name":"report.twigpart","folderkey":"existing"}],"files":[]}"""
            res.body("""{"response":{"result":"Success","folder_content":$listing}}""".toResponseBody())
        }
        val fs = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, http)
        assertThrows(NameConflictException::class.java) {
            com.twig.core.SafeWrite.replace(fs, fs.root(), "report.twigpart", null) { it.write(1) }
        }
        assertEquals(0, deletes)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun moveRejectsReplacedSourceBeforeReadingAndBeforeDeleting() {
        var key = "original"
        val fs = changingFile { key to "hash" }
        val listed = fs.stat("/doc")!!
        key = "replacement"
        assertThrows(java.io.IOException::class.java) { fs.prepareMove(listed) }
        val source = fs.prepareMove(fs.resolve("/doc"))
        assertEquals("replacement:hash", source.revision)
        key = "third"
        assertThrows(java.io.IOException::class.java) { fs.delete(source) }
    }

    @Test fun editorDetectsSameSizeChangesAndReplacements() {
        var metadata = "key" to "first"
        val fs = changingFile { metadata }
        com.twig.core.edit.RemoteEditFile(fs, fs.resolve("/doc"), cache.root).use { remote ->
            metadata = "key" to "second"
            assertNotEquals(remote.openingStamp, remote.stamp())
            metadata = "other" to "first"
            assertNotEquals(remote.openingStamp, remote.stamp())
        }
    }

    @Test fun rootRefreshesQuotaAndKeepsListingWhenQuotaFails() {
        var queries = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = when (request.url.encodedPath.substringAfter("/1.5/")) {
                "folder/get_content.php" -> """"folder_content":{"folders":[],"files":[],"more_chunks":"no"}"""
                "user/get_info.php" -> {
                    if (++queries > 1) throw java.io.IOException("Quota unavailable")
                    """"user_info":{"email":"test@example.com","display_name":"Twig User","storage_limit":"10737418240","used_storage_size":"2147483648"}"""
                }
                else -> error("Unexpected MediaFire method")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"result":"Success",$result}}""".toResponseBody()).build()
        }.build()
        val drive = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        val root = drive.root()
        drive.list(root)
        val space = requireNotNull(drive.knownStorageSpace(root))
        assertEquals("Twig User", drive.accountName)
        assertEquals(8L shl 30, space.available)
        assertEquals(10L shl 30, space.total)
        assertTrue(drive.list(root).isEmpty())
        assertEquals(2, queries)
        assertEquals(space, drive.knownStorageSpace(root))
    }

    @Test fun directRangesReuseLinkAndHandleIgnoredRange() {
        var links = 0
        val client = fakeCloud { req, res ->
            if (req.url.host == "download.mediafire.com") {
                assertNull(req.header("Cookie"))
                when (req.header("Range")) {
                    "bytes=3-5" -> res.code(206).header("Content-Range", "bytes 3-5/6").body("def".toResponseBody())
                    "bytes=1-5" -> res.body("abcdef".toResponseBody())
                    else -> fail()
                }
            } else {
                val result = when (req.url.encodedPath.substringAfter("/1.5/")) {
                    "folder/get_content.php" -> {
                        val form = req.body as FormBody
                        val type = (0 until form.size).associate { form.name(it) to form.value(it) }.getValue("content_type")
                        val item = if (type == "files") """{"filename":"pic","quickkey":"id","size":"6"}""" else ""
                        """"folder_content":{"$type":[$item],"more_chunks":"no"}"""
                    }
                    "file/get_links.php" -> {
                        links++
                        """"links":[{"direct_download":"https://download.mediafire.com/pic"}]"""
                    }
                    else -> error("Unexpected request")
                }
                res.body("""{"response":{"result":"Success",$result}}""".toResponseBody())
            }
        }
        val drive = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        val buf = ByteArray(1)
        drive.openRandom(drive.resolve("/pic").copy(size = 6)).use {
            assertEquals(1, it.readAt(3, buf, 0, 1))
            assertEquals(100, buf[0].toInt())
            assertTrue(drive.randomAccessEfficient())
            assertEquals(1, it.readAt(1, buf, 0, 1))
            assertEquals(98, buf[0].toInt())
            assertFalse(drive.randomAccessEfficient())
        }
        assertEquals(1, links)
    }

    @Test fun serverCopyUsesTheSourceHashWithoutDownloading() {
        val hash = "ab".repeat(32)
        var copied = false
        val client = fakeCloud { req, res ->
            val result = when (req.url.encodedPath.substringAfter("/1.5/")) {
                "folder/get_content.php" -> {
                    val form = req.body as FormBody
                    val type = (0 until form.size).associate { form.name(it) to form.value(it) }.getValue("content_type")
                    val files = if (copied) listOf("source", "tmp") else listOf("source")
                    val items = if (type == "folders") "" else files.joinToString(",") {
                        """{"filename":"$it","quickkey":"$it","size":"18","hash":"$hash"}"""
                    }
                    """"folder_content":{"$type":[$items],"more_chunks":"no"}"""
                }
                "user/get_action_token.php" -> """"action_token":"test""""
                "upload/instant.php" -> {
                    val form = req.body as FormBody
                    val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
                    assertEquals(hash, fields["hash"])
                    assertEquals("tmp", fields["filename"])
                    copied = true
                    """"quickkey":"tmp""""
                }
                else -> error("Unexpected request")
            }
            res.body("""{"response":{"result":"Success",$result}}""".toResponseBody())
        }
        val fs = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        assertTrue(fs.copyToPartial(fs.resolve("/source"), fs.resolve("/tmp"), 0, {}, {}, {}))
        assertTrue(copied)
    }

    @Test fun lostReplyChecksBitmapBeforeSendingAnotherUnit() = upload("key", true)

    @Test fun uploadSkipsCompletedUnitsAndChecksDestination() = upload("key")

    @Test fun firstUploadGetsPollKeyFromUnitResponse() = upload(null)

    private fun upload(initialKey: String?, loseReply: Boolean = false) {
        var checks = 0
        val keyField = initialKey?.let { "\"upload_key\":\"$it\"," }.orEmpty()
        val sent = mutableListOf<Int>()
        var complete = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val result = when (request.url.encodedPath.substringAfter("/1.5/")) {
                "folder/get_content.php" -> {
                    val form = request.body as FormBody
                    val type = (0 until form.size).associate { form.name(it) to form.value(it) }.getValue("content_type")
                    val items = if (complete && type == "files")
                        """{"filename":"sample","quickkey":"new","size":"18"}""" else ""
                    """"folder_content":{"$type":[$items],"more_chunks":"no"}"""
                }
                "user/get_action_token.php" -> """"action_token":"test""""
                "upload/check.php" -> {
                    val bitmap = if (++checks == 1) "65534" else "65535"
                    """"resumable_upload":{${keyField}"unit_size":"1",
                    "number_of_units":"18","bitmap":{"words":["$bitmap","1"]}}"""
                }
                "upload/resumable.php" -> {
                    assertEquals(initialKey.orEmpty(), request.url.queryParameter("key"))
                    val index = request.header("x-unit-id")!!.toInt()
                    sent.add(index)
                    if (loseReply && sent.size == 1) throw java.io.IOException("lost")
                    val buffer = Buffer()
                    request.body!!.writeTo(buffer)
                    assertEquals(index, buffer.readByte().toInt())
                    """"doupload":{"key":"poll"}"""
                }
                "upload/poll_upload.php" -> {
                    val poll = request.body as FormBody
                    assertEquals("poll", (0 until poll.size).associate { poll.name(it) to poll.value(it) }["key"])
                    complete = true
                    """"doupload":{"quickkey":"new"}"""
                }
                else -> error("Unexpected MediaFire method")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"result":"Success",$result}}""".toResponseBody()).build()
        }.build()
        val drive = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        val target = drive.resolve("/sample")
        assertEquals(0, checks)
        drive.openOutput(target).use { it.write(ByteArray(18) { index -> index.toByte() }) }
        assertEquals(listOf(0, 17), sent)
        assertEquals(if (loseReply) 2 else 1, checks)
        assertThrows(NameConflictException::class.java) { drive.mkdir(drive.root(), "sample") }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun sameContentInAnotherFolderCreatesAnIndependentEntry() {
        var created = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val form = request.body as FormBody
            val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
            val result = when (request.url.encodedPath.substringAfter("/1.5/")) {
                "folder/get_content.php" -> {
                    val type = fields.getValue("content_type")
                    val items = when (fields["folder_key"] to type) {
                        "myfiles" to "folders" -> """{"name":"B","folderkey":"dest"}"""
                        "dest" to "files" -> if (created)
                            """{"filename":"sample","quickkey":"copy","size":"3"}""" else ""
                        else -> ""
                    }
                    """"folder_content":{"$type":[$items],"more_chunks":"no"}"""
                }
                "user/get_action_token.php" -> """"action_token":"test""""
                "upload/check.php" -> """"hash_exists":"yes","in_account":"yes","file_exists":"no""""
                "upload/instant.php" -> {
                    assertFalse(created)
                    assertEquals("dest", fields["folder_key"])
                    assertEquals("sample", fields["filename"])
                    assertEquals("skip", fields["action_on_duplicate"])
                    assertEquals("3", fields["size"])
                    assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", fields["hash"])
                    created = true
                    """"quickkey":"copy""""
                }
                else -> error("Unexpected MediaFire method")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"result":"Success",$result}}""".toResponseBody()).build()
        }.build()
        val drive = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        drive.openOutput(drive.resolve("/B/sample")).use { it.write("abc".toByteArray()) }
        assertTrue(created)
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun nestedMutationsReadOnlyFoldersOnAncestorsAndCheckBothKindsAtLeaf() {
        val calls = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val form = request.body as FormBody
            val fields = (0 until form.size).associate { form.name(it) to form.value(it) }
            val method = request.url.encodedPath.substringAfter("/1.5/")
            val result = if (method == "folder/get_content.php") {
                val folder = fields.getValue("folder_key")
                val type = fields.getValue("content_type")
                calls.add("$folder/$type")
                val items = when ("$folder/$type") {
                    "myfiles/folders" -> """{"name":"A","folderkey":"a"}"""
                    "a/folders" -> """{"name":"B","folderkey":"b"}"""
                    "b/folders" -> """{"name":"taken","folderkey":"other"}"""
                    "b/files" -> """{"filename":"sample","quickkey":"source","size":"1"}"""
                    else -> error("Redundant listing")
                }
                ""","folder_content":{"$type":[$items],"more_chunks":"no"}"""
            } else {
                assertEquals("source", fields["quick_key"])
                calls.add(method)
                ""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"response":{"result":"Success"$result}}""".toResponseBody()).build()
        }.build()
        val drive = MediaFire("test", """{"cookies":"test","session":"test","agent":"test"}""", cache.root, client)
        val source = drive.resolve("/A/B/sample")
        val listing = listOf("myfiles/folders", "a/folders", "b/folders", "b/files")
        assertThrows(NameConflictException::class.java) { drive.rename(source, "taken") }
        assertEquals(listing, calls)
        calls.clear()
        drive.rename(source, "renamed")
        assertEquals(listing + "file/update.php", calls)
        calls.clear()
        drive.delete(source)
        assertEquals(listing + "file/delete.php", calls)
    }
}
