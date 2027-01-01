package com.twig.fs.cloud.drive

import com.twig.core.TransferWait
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

private const val graph = "https://graph.microsoft.com/v1.0/me/drive"
private const val login = "https://login.microsoftonline.com/common/oauth2/v2.0"

private fun execute(request: Request, transport: OkHttpClient = http): Response {
    val response = if (request.method == "GET") transport.readWithBackoff(request) else transport.newCall(request).execute()
    if (response.isSuccessful) return response
    response.close()
    if (response.code == 404) throw FileNotFoundException("OneDrive HTTP 404")
    throw IOException("OneDrive HTTP ${response.code}")
}

private fun Response.json() = use { JSONObject(it.body!!.string()) }

class OneDriveClient(private val id: String, internal val transport: OkHttpClient = http) {
    private fun exchange(grant: String, vararg fields: Pair<String, String>): JSONObject {
        val form = FormBody.Builder().add("client_id", id).add("grant_type", grant)
        for ((key, value) in fields) form.add(key, value)
        return execute(Request.Builder().url("$login/token").post(form.build()).build(), transport).json()
    }

    fun authorize(code: String, redirect: String, verifier: String): Triple<String, String, String> {
        val auth = exchange("authorization_code", "code" to code, "redirect_uri" to redirect, "code_verifier" to verifier)
        val drive = execute(Request.Builder().url(graph)
            .header("Authorization", "Bearer " + auth.getString("access_token")).build()).json()
        return Triple(drive.getString("id"), auth.getString("refresh_token"),
            drive.optJSONObject("owner")?.optJSONObject("user")?.optString("displayName").orEmpty())
    }

    internal fun refresh(token: String) = exchange("refresh_token", "refresh_token" to token)
}

class OneDrive(
    private val client: OneDriveClient,
    override val scheme: String,
    private var refresh: String,
    private val cache: File,
    private val onRefreshToken: (previous: String, next: String) -> Unit = { _, _ -> },
) : FileSystem, StorageSpaceSource, com.twig.core.ServerSideCopy, CaseInsensitiveNames, ExclusiveCreate {
    @Volatile private var space: StorageSpace? = null
    override fun knownStorageSpace(dir: XFile) = space.takeIf { dir.path == "/" }

    override fun storageSpace(dir: XFile): StorageSpace? {
        val quota = request(graph).json().optJSONObject("quota") ?: return null
        val total = quota.optLong("total")
        val remaining = quota.optLong("remaining", -1)
        if (total <= 0 || remaining !in 0..total) return null
        return StorageSpace(remaining, total - remaining).also { space = it }
    }

    override val displayName = "OneDrive"
    override fun root() = XFile(scheme, "/", true)
    private var access = ""
    private var expires = 0L

    @Synchronized private fun token(): String {
        if (System.currentTimeMillis() >= expires) {
            val auth = client.refresh(refresh)
            val next = auth.optString("refresh_token")
            if (next.isNotBlank() && next != refresh) {
                val previous = refresh
                refresh = next
                onRefreshToken(previous, next)
            }
            access = auth.getString("access_token")
            expires = System.currentTimeMillis() + (auth.getLong("expires_in") - 60) * 1000
        }
        return access
    }

    private fun request(url: String, method: String = "GET", data: JSONObject? = null): Response {
        require(url.startsWith("https://graph.microsoft.com/"))
        return execute(Request.Builder().url(url).header("Authorization", "Bearer " + token())
            .method(method, data?.toString()?.toRequestBody("application/json".toMediaType())).build(), client.transport)
    }

    private fun item(path: String, action: String = ""): String {
        require(path.startsWith('/'))
        if (path == "/") return "$graph/root$action"
        val encoded = path.drop(1).split('/').joinToString("/") {
            require(it.isNotEmpty() && it != "." && it != "..")
            java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return "$graph/root:/$encoded" + if (action.isEmpty()) "" else ":$action"
    }

    private fun entry(data: JSONObject, parent: String): XFile {
        val directory = data.has("folder") || data.has("package")
        return XFile(scheme, child(parent, data.getString("name")), directory, data.optLong("size"),
            Instant.parse(data.getString("lastModifiedDateTime")).toEpochMilli())
    }

    override fun list(dir: XFile): List<XFile> {
        val files = mutableListOf<XFile>()
        var url = item(dir.path, "/children")
        while (url.isNotEmpty()) {
            val page = request(url).json()
            val entries = page.getJSONArray("value")
            for (i in 0 until entries.length()) files += entry(entries.getJSONObject(i), dir.path)
            url = page.optString("@odata.nextLink")
        }
        if (dir.path == "/") runCatching { storageSpace(dir) }
        return files
    }

    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    override fun exists(file: XFile) = stat(file.path) != null
    override fun stat(path: String): XFile? {
        if (path == "/") return root()
        return try {
            entry(request(item(path)).json(), path.substringBeforeLast('/'))
        } catch (_: FileNotFoundException) {
            null
        }
    }

    private fun downloadUrl(file: XFile): String {
        val url = request(item(file.path)).json().getString("@microsoft.graph.downloadUrl")
        require(url.startsWith("https://"))
        return url
    }

    override fun openInput(file: XFile): InputStream =
        execute(Request.Builder().url(downloadUrl(file)).build(), client.transport).body!!.byteStream()

    override fun randomAccessEfficient() = true

    override fun openRandom(file: XFile): com.twig.core.RandomSource = rangeSource(file, false)

    override fun openStreaming(file: XFile): com.twig.core.RandomSource = rangeSource(file, true)

    private fun rangeSource(file: XFile, playback: Boolean): com.twig.core.RandomSource {
        var link: String? = null
        return CloudRangeSource(file.size, displayName, playback = playback) { range ->
            fun fetch(url: String): Response = client.transport.readWithBackoff(Request.Builder().url(url)
                .header("Range", range).header("Accept-Encoding", "identity").build())
            // Preauthenticated links are short lived and must never receive the Graph bearer token.
            val result = fetch(link ?: downloadUrl(file).also { link = it })
            if (result.code in listOf(401, 403, 404)) {
                result.close()
                fetch(downloadUrl(file).also { link = it })
            } else result
        }
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        child(parent.path, name)
        val data = JSONObject().put("name", name).put("folder", JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail")
        return entry(request(item(parent.path, "/children"), "POST", data).json(), parent.path)
    }

    private fun child(parent: String, name: String): String {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
        return parent.trimEnd('/') + "/" + name
    }

    private fun destination(parent: String, name: String): JSONObject {
        child(parent, name)
        val parentId = request(item(parent) + "?\$select=id").json().getString("id")
        return JSONObject().put("name", name).put("parentReference", JSONObject().put("id", parentId))
    }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme || src.path == "/") return false
        val data = if (src.parentPath == destDir.path) {
            child(destDir.path, newName)
            JSONObject().put("name", newName)
        } else destination(destDir.path, newName)
        request(item(src.path), "PATCH", data).close()
        return true
    }

    override fun copyToPartial(source: XFile, partial: XFile, offset: Long,
        checkCancelled: () -> Unit, onIndeterminate: () -> Unit, onBytes: (Long) -> Unit): Boolean {
        if (offset != 0L || source.isDir || source.scheme != scheme || partial.scheme != scheme) return false
        val data = destination(partial.parentPath, partial.name)
        checkCancelled()
        onIndeterminate()
        val location = request(item(source.path, "/copy"), "POST", data).use {
            if (it.code != 202) throw IOException("OneDrive: unexpected copy response")
            it.header("Location") ?: throw IOException("OneDrive: missing copy monitor")
        }
        // The monitor is a preauthenticated URL. Never forward the Graph bearer token.
        val monitor = Request.Builder().url(location).build()
        require(monitor.url.isHttps)
        repeat(600) {
            checkCancelled()
            val response = TransferWait.withCancellation(checkCancelled) { client.transport.readWithBackoff(monitor) }
            val delay = response.use { response ->
                if (response.code == 303) return true
                if (!response.isSuccessful) throw IOException("OneDrive copy HTTP ${response.code}")
                when (JSONObject(response.body!!.string()).getString("status")) {
                    "completed" -> return true
                    "notStarted", "inProgress", "waiting", "updating", "running" -> Unit
                    else -> throw IOException("OneDrive copy failed")
                }
                response.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 30) ?: 1L
            }
            TransferWait.withCancellation(checkCancelled) { TransferWait.pause(delay * 1000) }
        }
        throw IOException("OneDrive copy timed out")
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/")
        val path = child(file.parentPath, newName)
        request(item(file.path), "PATCH", JSONObject().put("name", newName)).close()
        return file.copy(path = path)
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        request(item(file.path), "DELETE").close()
    }

    override fun openNewOutput(file: XFile) = stagedOutput(file, replace = false)

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append)
        return stagedOutput(file, replace = true)
    }

    private fun stagedOutput(file: XFile, replace: Boolean): OutputStream {
        require(file.path != "/")
        val temp = File.createTempFile("onedrive", ".tmp", cache)
        return StagedUpload(temp, "$replace:${file.toUri()}") { staged, progress, state ->
            upload(staged, file.path, replace, progress, state)
        }
    }

    private fun upload(temp: File, path: String, replace: Boolean, progress: (Long) -> Unit, state: com.twig.core.UploadSession) {
        val chunk = 10 * 1024 * 1024
        if (temp.length() <= chunk) {
            val url = item(path, "/content") + if (replace) "" else "?@microsoft.graph.conflictBehavior=fail"
            execute(Request.Builder().url(url).header("Authorization", "Bearer " + token())
                .put(temp.asRequestBody(binary).metered(0, progress)).build(), client.transport).close()
            return
        }
        state.token?.let { previous ->
            try {
                uploadOneDriveSession(temp, previous, client.transport, progress = progress, resume = true)
                return
            } catch (_: ExpiredOneDriveSession) {
                state.reset()
            }
        }
        val data = JSONObject().put("item", JSONObject().put("@microsoft.graph.conflictBehavior", if (replace) "replace" else "fail"))
        val url = request(item(path, "/createUploadSession"), "POST", data).json().getString("uploadUrl")
        require(url.startsWith("https://"))
        state.token = url
        uploadOneDriveSession(temp, url, client.transport, progress = progress)
    }
}

private class ExpiredOneDriveSession : IOException("OneDrive upload session expired")

internal fun uploadOneDriveSession(file: File, url: String, transport: OkHttpClient, progress: ((Long) -> Unit)? = null,
    resume: Boolean = false, wait: (Int, String?) -> Unit = ::backoff) {
    val size = file.length()
    val bytes = ByteArray(10 * 1024 * 1024)
    var offset = 0L
    var probe = resume
    var retries = 0
    RandomAccessFile(file, "r").use { input ->
        while (offset < size) {
            val builder = Request.Builder().url(url)
            val count = minOf(size - offset, bytes.size.toLong()).toInt()
            if (!probe) {
                input.seek(offset)
                input.readFully(bytes, 0, count)
                builder.header("Content-Range", "bytes $offset-${offset + count - 1}/$size")
                    .put(bytes.toRequestBody(binary, 0, count).metered(offset, progress))
            }
            val response = try {
                transport.newCall(builder.build()).execute()
            } catch (e: IOException) {
                if (retries >= 4 || Thread.currentThread().isInterrupted) throw e
                wait(retries++, null)
                probe = true
                continue
            }
            response.use {
                when {
                    it.code == 404 || it.code == 410 -> throw ExpiredOneDriveSession()
                    it.code == 429 || it.code in 500..599 || (!probe && it.code == 416) -> {
                        if (retries >= 4) throw IOException("OneDrive upload HTTP ${it.code}")
                        wait(retries++, it.header("Retry-After"))
                        probe = true
                    }
                    !probe && it.code in 200..201 -> {
                        if (offset + count != size) throw IOException("Unexpected OneDrive completion")
                        return
                    }
                    it.code == 202 || probe && it.code == 200 -> {
                        val ranges = JSONObject(it.body!!.string()).getJSONArray("nextExpectedRanges")
                        val next = ranges.getString(0).substringBefore('-').toLong()
                        if (next !in offset until size || (!probe && next > offset + count)) throw IOException("Invalid OneDrive upload offset")
                        if (next > offset) retries = 0
                        else if (!probe) {
                            if (retries >= 4) throw IOException("OneDrive upload stalled")
                            wait(retries++, null)
                        }
                        if (probe) progress?.invoke(next)
                        offset = next
                        probe = false
                    }
                    else -> throw IOException("OneDrive upload HTTP ${it.code}")
                }
            }
        }
    }
}
