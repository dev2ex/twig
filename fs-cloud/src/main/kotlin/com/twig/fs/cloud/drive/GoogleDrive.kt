package com.twig.fs.cloud.drive

import com.twig.core.FileSystem
import com.twig.core.NameConflictException
import com.twig.core.StagedUpload
import com.twig.core.RandomSource
import com.twig.core.StorageSpace
import com.twig.core.StorageSpaceSource
import com.twig.core.XFile
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.io.*

private val driveHttp = OkHttpClient.Builder().followRedirects(false).build()
private const val api = "https://www.googleapis.com/drive/v3"
private const val folder = "application/vnd.google-apps.folder"

private class DriveNotFound : IOException("Google Drive HTTP 404")

private fun Request.checked(http: OkHttpClient = driveHttp): Response {
    var response = http.newCall(this).execute()
    var retries = 0
    while (method == "GET" && url.host == "www.googleapis.com" && retries < 3 &&
        (response.code == 429 || response.code == 403 &&
            driveReason(response.peekBody(16384).string()) in setOf("rateLimitExceeded", "userRateLimitExceeded"))) {
        val retryAfter = response.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 120) ?: 0L
        response.close()
        val delay = (1000L shl retries++) + kotlin.random.Random.nextLong(1000)
        try {
            Thread.sleep(maxOf(delay, retryAfter * 1000))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
        response = http.newCall(this).execute()
    }
    if (response.code == 416 && header("Range") != null) return response
    if (!response.isSuccessful) {
        response.use {
            if (response.code == 404) throw DriveNotFound()
            val detail = if (url.host == "www.googleapis.com" && response.code == 403) {
                val operation = when {
                    url.queryParameter("alt") == "media" -> "download"
                    method == "GET" && url.pathSegments.last() == "files" -> "list"
                    else -> method
                }
                driveForbiddenDetail(operation, response.peekBody(16384).string())
            } else ""
            throw IOException("Google Drive HTTP ${response.code}$detail")
        }
    }
    return response
}

// Only expose the API reason code. Messages can contain account or file identifiers.
internal fun driveForbiddenDetail(operation: String, body: String): String =
    driveReason(body)?.let { " ($operation, $it)" } ?: " ($operation)"

internal fun driveReason(body: String): String? {
    val error = try {
        JSONObject(body).optJSONObject("error")
    } catch (_: org.json.JSONException) {
        null
    }
    return error?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason")
        ?.takeIf { it.matches(Regex("[a-zA-Z0-9_]{1,80}")) }
}

private fun Request.json(http: OkHttpClient = driveHttp) = checked(http).use { JSONObject(it.body!!.string()) }

class DriveClient(private val clientId: String, private val clientSecret: String, internal val http: OkHttpClient = driveHttp) {
    fun authorize(code: String, redirect: String, verifier: String): Triple<String, String, String> {
        val auth = exchange("code" to code, "redirect_uri" to redirect, "code_verifier" to verifier,
            "grant_type" to "authorization_code")
        val user = Request.Builder().url("$api/about?fields=user(emailAddress,displayName)")
            .header("Authorization", "Bearer " + auth.getString("access_token")).build().json(http)
            .getJSONObject("user")
        return Triple(user.getString("emailAddress"), auth.getString("refresh_token"), user.optString("displayName"))
    }

    internal fun refresh(token: String) = exchange("grant_type" to "refresh_token", "refresh_token" to token)

    private fun exchange(vararg params: Pair<String, String>): JSONObject {
        val form = FormBody.Builder().add("client_id", clientId)
            .add("client_secret", clientSecret)
        for ((key, value) in params) form.add(key, value)
        return Request.Builder().url("https://oauth2.googleapis.com/token").post(form.build()).build().json(http)
    }
}

class GoogleDrive(
    private val client: DriveClient,
    override val scheme: String,
    private val refresh: String,
    private val cache: File
) : FileSystem, StorageSpaceSource, com.twig.core.ServerSideCopy, com.twig.core.RevisionCheckedMove, com.twig.core.ExclusiveCreate {
    @Volatile private var space: StorageSpace? = null

    override fun knownStorageSpace(dir: XFile) = space.takeIf { dir.path == "/" }

    override fun storageSpace(dir: XFile): StorageSpace? {
        val quota = request("$api/about?fields=storageQuota(limit,usage)").build().json(http)
            .optJSONObject("storageQuota")
        val total = quota?.optLong("limit", -1) ?: -1L
        val used = quota?.optLong("usage", -1) ?: -1L
        // Drive, Gmail and Photos share the quota. Unlimited accounts omit the limit.
        space = if (total > 0 && used >= 0) {
            StorageSpace((total - used).coerceAtLeast(0), used.coerceAtMost(total))
        } else null
        return space
    }

    private val http = client.http
    override val displayName = "Google Drive"
    override fun root() = XFile(scheme, "/", true)
    private var rootId: String? = null
    private var token = ""
    private var expires = 0L

    @Synchronized private fun request(url: String): Request.Builder {
        if (System.currentTimeMillis() >= expires) {
            val auth = client.refresh(refresh)
            token = auth.getString("access_token")
            expires = System.currentTimeMillis() + (auth.getLong("expires_in") - 60) * 1000
        }
        return Request.Builder().url(url).header("Authorization", "Bearer $token")
    }

    private data class Entry(val id: String, val file: XFile)
    // Keep only IDs for reads. Metadata checks and mutations resolve against fresh listings.
    private val indexLock = Any()
    private class ReadId(val id: String, val listedAt: Long)
    private val readIds = object : LinkedHashMap<String, ReadId>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReadId>) = size > 8192
    }

    private fun invalidate(path: String, includeSelf: Boolean = true) = synchronized(indexLock) {
        val prefix = path.trimEnd('/') + "/"
        val iterator = readIds.keys.iterator()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if ((includeSelf && key == path) || key.startsWith(prefix)) iterator.remove()
        }
    }

    private fun readId(path: String): String = synchronized(indexLock) {
        if (path == "/") return "root"
        val cached = readIds[path]
        if (cached != null && System.nanoTime() - cached.listedAt < 60_000_000_000L) return cached.id
        return lookup(path)?.id ?: throw FileNotFoundException(path)
    }

    private fun entry(path: String, item: JSONObject): Entry {
        val time = java.time.Instant.parse(item.getString("modifiedTime"))
        return Entry(item.getString("id"), XFile(scheme, path, item.getString("mimeType") == folder,
            item.optLong("size"), time.toEpochMilli(), revision = item.getString("id")))
    }

    private fun children(path: String, fresh: Boolean = false): List<Entry> = synchronized(indexLock) {
        val parent = if (fresh) lookup(path, true)?.id ?: throw FileNotFoundException(path) else readId(path)
        val entries = mutableListOf<Entry>()
        var page = ""
        do {
            val url = "$api/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", "'$parent' in parents and trashed=false")
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,modifiedTime)")
                .addQueryParameter("pageSize", "1000")
            if (page.isNotEmpty()) url.addQueryParameter("pageToken", page)
            val result = request(url.build().toString()).build().json(http)
            val files = result.getJSONArray("files")
            for (i in 0 until files.length()) {
                val item = files.getJSONObject(i)
                val name = item.getString("name")
                require(name !in listOf("", ".", "..") && '/' !in name) { "Google Drive: $name" }
                entries += entry(path.trimEnd('/') + "/" + name, item)
            }
            page = result.optString("nextPageToken")
        } while (page.isNotEmpty())
        if (entries.distinctBy { it.file.path }.size != entries.size) throw IOException("Google Drive: $path")
        invalidate(path, includeSelf = false)
        val now = System.nanoTime()
        for (entry in entries) readIds[entry.file.path] = ReadId(entry.id, now)
        return entries
    }

    private fun lookup(path: String, fresh: Boolean = false): Entry? {
        if (path == "/") return Entry("root", root())
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        return children(parent, fresh).find { it.file.path == path }
    }

    private fun verified(file: XFile): Entry {
        val entry = lookup(file.path, true) ?: throw FileNotFoundException(file.path)
        if (file.revision != null && file.revision != entry.id) throw IOException("Drive source changed: ${file.path}")
        return entry
    }

    override fun prepareMove(file: XFile) = verified(file).file

    private fun id(file: XFile) = verified(file).id
    override fun list(dir: XFile): List<XFile> {
        val files = children(dir.path).map { it.file }
        if (dir.path == "/") runCatching { storageSpace(dir) }
        return files
    }
    // Editor conflict checks need fresh metadata. Verify each cached path component
    // by ID so a remote move or rename cannot make an old path look valid.
    override fun stat(path: String): XFile? = synchronized(indexLock) {
        if (path == "/") return root()
        val chain = mutableListOf<Pair<String, String>>()
        var key = path
        while (key.isNotEmpty() && key != "/") {
            val cached = readIds[key] ?: return lookup(path, true)?.file
            chain += key to cached.id
            key = key.substringBeforeLast('/', "")
        }
        var parent = rootId ?: request("$api/files/root?fields=id").build().json(http)
            .getString("id").also { rootId = it }
        var result: XFile? = null
        for ((part, target) in chain.asReversed()) {
            val item = try {
                request("$api/files/$target?fields=id,name,parents,trashed,mimeType,size,modifiedTime")
                    .build().json(http)
            } catch (_: DriveNotFound) {
                null
            }
            if (item == null || item.optBoolean("trashed") || item.getString("name") != part.substringAfterLast('/') ||
                item.optJSONArray("parents")?.optString(0) != parent) {
                invalidate(part)
                return lookup(path, true)?.file
            }
            result = entry(part, item).file
            readIds[part] = ReadId(target, System.nanoTime())
            parent = target
        }
        result
    }
    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    override fun exists(file: XFile) = stat(file.path) != null
    private fun download(file: XFile, range: String? = null, pinned: String? = null): Response {
        fun fetch(target: String): Response {
            val builder = request("$api/files/$target?alt=media")
            if (range != null) builder.header("Range", range).header("Accept-Encoding", "identity")
            return builder.build().checked(http)
        }

        if (pinned != null) return fetch(pinned)
        file.revision?.let { return fetch(it) }
        val target = readId(file.path)
        return try {
            fetch(target)
        } catch (e: DriveNotFound) {
            invalidate(file.path)
            val current = id(file)
            if (current == target) throw e
            fetch(current)
        }
    }

    override fun openInput(file: XFile) = download(file).body!!.byteStream()

    override fun randomAccessEfficient() = true

    override fun openRandom(file: XFile): RandomSource = rangeSource(file, false)

    override fun openStreaming(file: XFile): RandomSource = rangeSource(file, true)

    private fun rangeSource(file: XFile, playback: Boolean): RandomSource {
        var targetId: String? = null
        return CloudRangeSource(file.size, displayName, playback = playback) { range ->
            download(file, range, targetId).also {
                if (it.code == 206) targetId = it.request.url.pathSegments.last()
            }
        }
    }

    private fun update(url: String, data: JSONObject, method: String) =
        request(url).method(method, data.toString().toRequestBody("application/json".toMediaType())).build().json(http)

    private fun requireFree(parent: String, name: String) {
        if (children(parent, fresh = true).any { it.file.name == name }) throw NameConflictException(name)
    }

    private fun create(parent: XFile, name: String, directory: Boolean): String {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
        requireFree(parent.path, name)
        val data = JSONObject().put("name", name).put("parents", org.json.JSONArray().put(id(parent)))
        if (directory) data.put("mimeType", folder)
        val created = update("$api/files", data, "POST").getString("id")
        invalidate(parent.path.trimEnd('/') + "/" + name)
        return created
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        create(parent, name, true)
        return XFile(scheme, parent.path.trimEnd('/') + "/" + name, true)
    }

    override fun openNewOutput(file: XFile) = stagedOutput(file, replace = false)

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append)
        return stagedOutput(file, replace = true)
    }

    private fun stagedOutput(file: XFile, replace: Boolean): OutputStream {
        require(file.path != "/")
        val temp = File.createTempFile("cloud", ".tmp", cache)
        return StagedUpload(temp, "$replace:${file.toUri()}") { staged, progress, state ->
            val existing = lookup(file.path, true)?.id
            if (!replace && existing != null) throw NameConflictException(file.name)
            val upload = "https://www.googleapis.com/upload/drive/v3/files"
            if (staged.length() == 0L) {
                val target = existing ?: create(resolve(file.parentPath), file.name, false)
                request("$upload/$target?uploadType=media")
                    .patch(staged.asRequestBody("application/octet-stream".toMediaType())).build().checked(http).close()
            } else {
                val metadata = JSONObject()
                if (existing == null) {
                    require(file.name.isNotEmpty() && file.name !in listOf(".", ".."))
                    metadata.put("name", file.name).put("parents", org.json.JSONArray().put(id(resolve(file.parentPath))))
                }
                val url = if (existing == null) upload else "$upload/$existing"
                val method = if (existing == null) "POST" else "PATCH"
                val body = metadata.toString().toRequestBody("application/json".toMediaType())
                DriveUpload(http, ::request).send(staged, progress, state) {
                    request("$url?uploadType=resumable").method(method, body)
                        .header("X-Upload-Content-Type", "application/octet-stream")
                        .header("X-Upload-Content-Length", staged.length().toString()).build()
                }
            }
            invalidate(file.path)
        }
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        update("$api/files/${id(file)}", JSONObject().put("trashed", true), "PATCH")
        invalidate(file.path)
    }

    override fun copyToPartial(source: XFile, partial: XFile, offset: Long,
        checkCancelled: () -> Unit, onIndeterminate: () -> Unit, onBytes: (Long) -> Unit): Boolean {
        if (offset != 0L || source.isDir || source.scheme != scheme || partial.scheme != scheme) return false
        val sourceId = id(source)
        val data = JSONObject().put("name", partial.name)
            .put("parents", org.json.JSONArray().put(id(resolve(partial.parentPath))))
        checkCancelled()
        onIndeterminate()
        try {
            update("$api/files/$sourceId/copy", data, "POST").getString("id")
        } finally {
            invalidate(partial.path)
        }
        return true
    }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme || src.path == "/") return false
        require(newName.isNotEmpty() && '/' !in newName && newName !in listOf(".", ".."))
        val target = destDir.path.trimEnd('/') + "/" + newName
        requireFree(destDir.path, newName)
        val sourceId = id(src)
        val url = "$api/files/$sourceId".toHttpUrl().newBuilder()
        if (src.parentPath != destDir.path) {
            val from = request("$api/files/$sourceId?fields=parents").build().json(http)
                .getJSONArray("parents").getString(0)
            url.addQueryParameter("removeParents", from).addQueryParameter("addParents", id(destDir))
        }
        try {
            update(url.build().toString(), JSONObject().put("name", newName), "PATCH")
        } finally {
            invalidate(src.path)
            invalidate(target)
        }
        return true
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/" && newName.isNotEmpty() && '/' !in newName && newName !in listOf(".", ".."))
        requireFree(file.parentPath, newName)
        update("$api/files/${id(file)}", JSONObject().put("name", newName), "PATCH")
        val renamed = file.copy(path = file.parentPath.trimEnd('/') + "/" + newName)
        invalidate(file.path)
        invalidate(renamed.path)
        return renamed
    }
}
