package com.twig.fs.cloud.drive

import com.twig.core.CaseInsensitiveNames
import com.twig.core.ExclusiveCreate
import com.twig.core.FileSystem
import com.twig.core.StagedUpload
import com.twig.core.XFile
import com.twig.core.StorageSpace
import com.twig.core.StorageSpaceSource
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.*
import java.time.Instant

private val http = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
private val binary = "application/octet-stream".toMediaType()

private fun execute(request: Request, metadata: Boolean = false, transport: OkHttpClient = http): Response {
    val response = if (metadata || request.url.encodedPath.contains("/files/list_folder")) {
        transport.readWithBackoff(request)
    } else transport.newCall(request).execute()
    if (response.isSuccessful) return response
    response.use {
        if (metadata && it.code == 409) {
            val error = JSONObject(it.body!!.string()).optString("error_summary")
            if (error.startsWith("path/not_found/")) throw FileNotFoundException()
        }
        throw IOException("Dropbox HTTP ${it.code}")
    }
}

private fun rpc(token: String, method: String, args: JSONObject? = null, transport: OkHttpClient = http): JSONObject {
    val request = Request.Builder().url("https://api.dropboxapi.com/2/$method")
        .header("Authorization", "Bearer $token")
        .post((args?.toString() ?: "null").toRequestBody("application/json".toMediaType())).build()
    return execute(request, method == "files/get_metadata", transport).use { JSONObject(it.body!!.string()) }
}

class DropboxClient(private val key: String, internal val transport: OkHttpClient = http) {
    private fun exchange(grant: String, vararg fields: Pair<String, String>): JSONObject {
        val form = FormBody.Builder().add("client_id", key).add("grant_type", grant)
        for ((name, value) in fields) form.add(name, value)
        val request = Request.Builder().url("https://api.dropboxapi.com/oauth2/token").post(form.build()).build()
        return execute(request, transport = transport).use { JSONObject(it.body!!.string()) }
    }

    fun authorize(code: String, redirect: String, verifier: String): Triple<String, String, String> {
        val auth = exchange("authorization_code", "code" to code, "redirect_uri" to redirect, "code_verifier" to verifier)
        val account = rpc(auth.getString("access_token"), "users/get_current_account")
        return Triple(account.getString("email"), auth.getString("refresh_token"),
            account.optJSONObject("name")?.optString("display_name").orEmpty())
    }

    internal fun refresh(token: String) = exchange("refresh_token", "refresh_token" to token)
}

class Dropbox(
    private val client: DropboxClient,
    override val scheme: String,
    private val refresh: String,
    private val cache: File
) : FileSystem, StorageSpaceSource, com.twig.core.ServerSideCopy, CaseInsensitiveNames, ExclusiveCreate {
    @Volatile private var space: StorageSpace? = null

    override fun knownStorageSpace(dir: XFile) = space.takeIf { dir.path == "/" }

    override fun storageSpace(dir: XFile): StorageSpace? {
        val usage = rpc(token(), "users/get_space_usage")
        val allocation = usage.getJSONObject("allocation")
        val team = allocation.getString(".tag") == "team"
        val used = if (team) allocation.getLong("used") else usage.getLong("used")
        val total = allocation.getLong("allocated")
        if (total <= 0 || used < 0) return null
        return StorageSpace((total - used).coerceAtLeast(0), used.coerceAtMost(total)).also { space = it }
    }

    override val displayName = "Dropbox"
    override fun root() = XFile(scheme, "/", true)
    private var access = ""
    private var expires = 0L

    @Synchronized private fun token(): String {
        if (System.currentTimeMillis() >= expires) {
            val auth = client.refresh(refresh)
            access = auth.getString("access_token")
            expires = System.currentTimeMillis() + (auth.getLong("expires_in") - 60) * 1000
        }
        return access
    }

    private fun entry(item: JSONObject, parent: String): XFile {
        val name = item.getString("name")
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
        val directory = item.getString(".tag") == "folder"
        val modified = if (directory) 0L else Instant.parse(item.getString("server_modified")).toEpochMilli()
        return XFile(scheme, parent.trimEnd('/') + "/" + name, directory, item.optLong("size"), modified)
    }

    private fun args(path: String) = JSONObject().put("path", path)

    override fun list(dir: XFile): List<XFile> {
        val files = mutableListOf<XFile>()
        var page = rpc(token(), "files/list_folder", args(dir.path.trimEnd('/')))
        while (true) {
            val entries = page.getJSONArray("entries")
            for (i in 0 until entries.length()) files += entry(entries.getJSONObject(i), dir.path)
            if (!page.getBoolean("has_more")) break
            page = rpc(token(), "files/list_folder/continue", JSONObject().put("cursor", page.getString("cursor")))
        }
        // Quota failures must not invalidate a successful directory listing.
        if (dir.path == "/") runCatching { storageSpace(dir) }
        return files
    }

    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    override fun exists(file: XFile) = stat(file.path) != null
    override fun stat(path: String): XFile? {
        if (path == "/") return root()
        return try {
            entry(rpc(token(), "files/get_metadata", args(path)), path.substringBeforeLast('/'))
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private fun contentRequest(method: String, data: JSONObject, body: RequestBody): Request {
        val header = buildString {
            for (c in data.toString()) {
                if (c.code in 32..126) append(c)
                else append("\\u").append(c.code.toString(16).padStart(4, '0'))
            }
        }
        return Request.Builder().url("https://content.dropboxapi.com/2/files/$method")
            .header("Authorization", "Bearer " + token()).header("Dropbox-API-Arg", header).post(body).build()
    }

    private fun download(file: XFile, range: String? = null): Response {
        val builder = contentRequest("download", args(file.path), ByteArray(0).toRequestBody()).newBuilder()
        if (range != null) builder.header("Range", range).header("Accept-Encoding", "identity")
        val response = client.transport.readWithBackoff(builder.build())
        if (response.isSuccessful || range != null && response.code == 416) return response
        response.close()
        throw IOException("Dropbox download HTTP ${response.code}")
    }

    override fun openInput(file: XFile) = download(file).body!!.byteStream()

    override fun randomAccessEfficient() = true

    override fun openRandom(file: XFile): com.twig.core.RandomSource = rangeSource(file, false)

    override fun openStreaming(file: XFile): com.twig.core.RandomSource = rangeSource(file, true)

    private fun rangeSource(file: XFile, playback: Boolean): com.twig.core.RandomSource = CloudRangeSource(file.size, displayName, playback = playback) { download(file, it) }

    override fun mkdir(parent: XFile, name: String): XFile {
        val path = child(parent.path, name)
        rpc(token(), "files/create_folder_v2", args(path))
        return XFile(scheme, path, true)
    }

    private fun child(parent: String, name: String): String {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
        return parent.trimEnd('/') + "/" + name
    }

    private fun relocate(method: String, source: String, target: String) {
        val data = JSONObject().put("from_path", source).put("to_path", target).put("autorename", false)
        rpc(token(), "files/$method", data, client.transport)
    }

    override fun copyToPartial(source: XFile, partial: XFile, offset: Long,
        checkCancelled: () -> Unit, onIndeterminate: () -> Unit, onBytes: (Long) -> Unit): Boolean {
        if (offset != 0L || source.isDir || source.scheme != scheme || partial.scheme != scheme) return false
        checkCancelled()
        onIndeterminate()
        relocate("copy_v2", source.path, partial.path)
        return true
    }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme || src.path == "/") return false
        relocate("move_v2", src.path, child(destDir.path, newName))
        return true
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/")
        val path = child(file.parentPath, newName)
        relocate("move_v2", file.path, path)
        return file.copy(path = path)
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        rpc(token(), "files/delete_v2", args(file.path))
    }

    override fun openNewOutput(file: XFile) = stagedOutput(file, replace = false)

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append)
        return stagedOutput(file, replace = true)
    }

    private fun stagedOutput(file: XFile, replace: Boolean): OutputStream {
        require(file.path != "/")
        val temp = File.createTempFile("dropbox", ".tmp", cache)
        return StagedUpload(temp, "$replace:${file.toUri()}") { staged, progress, state ->
            upload(staged, file.path, replace, progress, state)
        }
    }

    private fun upload(temp: File, path: String, replace: Boolean, progress: (Long) -> Unit, state: com.twig.core.UploadSession) {
        val commit = args(path).put("mode", if (replace) "overwrite" else "add")
            .put("autorename", false).put("strict_conflict", !replace)
        val chunk = 8 * 1024 * 1024
        if (temp.length() <= chunk) {
            execute(contentRequest("upload", commit, temp.asRequestBody(binary).metered(0, progress)), transport = client.transport).close()
            return
        }
        val empty = ByteArray(0).toRequestBody(binary)
        val start = contentRequest("upload_session/start", JSONObject(), empty)
        fun append(): JSONObject {
            val session = state.token ?: execute(start, transport = client.transport).use {
                JSONObject(it.body!!.string()).getString("session_id").also { id -> state.token = id }
            }
            val cursor = JSONObject().put("session_id", session)
            appendDropboxChunks(temp, client.transport, progress = progress, state = state) { offset, body ->
                val data = JSONObject().put("cursor", cursor.put("offset", offset))
                contentRequest("upload_session/append_v2", data, body)
            }
            return cursor
        }
        val cursor = try {
            append()
        } catch (_: ExpiredDropboxSession) {
            state.reset()
            append()
        }
        // Only finish publishes a file. Never replay it after an ambiguous response.
        val finish = JSONObject().put("cursor", cursor.put("offset", temp.length())).put("commit", commit)
        state.reset()
        execute(contentRequest("upload_session/finish", finish, empty), transport = client.transport).close()
    }
}

private class ExpiredDropboxSession : IOException("Dropbox session expired")

internal fun appendDropboxChunks(file: File, transport: OkHttpClient, wait: (Int, String?) -> Unit = ::backoff,
    progress: ((Long) -> Unit)? = null, state: com.twig.core.UploadSession = com.twig.core.UploadSession(),
    build: (Long, RequestBody) -> Request) {
    val bytes = ByteArray(8 * 1024 * 1024)
    val size = file.length()
    var offset = state.offset
    if (offset > 0) progress?.invoke(offset)
    var retries = 0
    RandomAccessFile(file, "r").use { input ->
        while (offset < size) {
            val count = minOf(bytes.size.toLong(), size - offset).toInt()
            input.seek(offset)
            input.readFully(bytes, 0, count)
            val request = build(offset, bytes.toRequestBody(binary, 0, count).metered(offset, progress))
            val response = try {
                transport.newCall(request).execute()
            } catch (e: IOException) {
                if (retries >= 4 || Thread.currentThread().isInterrupted) throw e
                wait(retries++, null)
                continue
            }
            response.use chunk@{
                when {
                    it.isSuccessful -> offset += count
                    it.code == 409 -> {
                        val error = JSONObject(it.body!!.string()).getJSONObject("error")
                        if (error.optString(".tag") in listOf("not_found", "closed")) throw ExpiredDropboxSession()
                        if (error.optString(".tag") != "incorrect_offset") throw IOException("Dropbox upload conflict")
                        val next = error.optJSONObject("incorrect_offset")?.optLong("correct_offset", -1)
                            ?: error.optLong("correct_offset", -1)
                        if (next <= offset || next > offset + count) throw IOException("Invalid Dropbox upload offset")
                        offset = next
                    }
                    (it.code == 429 || it.code in 500..599) && retries < 4 -> {
                        wait(retries++, it.header("Retry-After"))
                        return@chunk
                    }
                    else -> throw IOException("Dropbox upload HTTP ${it.code}")
                }
                state.offset = offset
                retries = 0
            }
        }
    }
}
