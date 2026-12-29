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

    @Test fun uploadSkipsCompletedUnitsAndChecksDestination() = upload("key")

    @Test fun firstUploadGetsPollKeyFromUnitResponse() = upload(null)

    private fun upload(initialKey: String?) {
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
                "upload/check.php" -> """"resumable_upload":{${keyField}"unit_size":"1",
                    "number_of_units":"18","bitmap":{"words":["65534","1"]}}"""
                "upload/resumable.php" -> {
                    assertEquals(initialKey.orEmpty(), request.url.queryParameter("key"))
                    val index = request.header("x-unit-id")!!.toInt()
                    sent.add(index)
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
        drive.openOutput(target).use { it.write(ByteArray(18) { index -> index.toByte() }) }
        assertEquals(listOf(0, 17), sent)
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
