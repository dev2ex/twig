package com.twig.fs.cloud.drive

import com.twig.core.FileSystem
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
    val response = http.newCall(this).execute()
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
internal fun driveForbiddenDetail(operation: String, body: String): String {
    val error = try {
        JSONObject(body).optJSONObject("error")
    } catch (_: org.json.JSONException) {
        null
    }
    val reason = error?.optJSONArray("errors")?.optJSONObject(0)?.optString("reason")
        ?.takeIf { it.matches(Regex("[a-zA-Z0-9_]{1,80}")) }
    return if (reason == null) " ($operation)" else " ($operation, $reason)"
}

private fun Request.json(http: OkHttpClient = driveHttp) = checked(http).use { JSONObject(it.body!!.string()) }

class DriveClient(private val clientId: String, private val clientSecret: String, internal val http: OkHttpClient = driveHttp) {
    fun authorize(code: String, redirect: String, verifier: String): Pair<String, String> {
        val auth = exchange("code" to code, "redirect_uri" to redirect, "code_verifier" to verifier,
            "grant_type" to "authorization_code")
        val email = Request.Builder().url("$api/about?fields=user(emailAddress)")
            .header("Authorization", "Bearer " + auth.getString("access_token")).build().json(http)
            .getJSONObject("user").getString("emailAddress")
        return email to auth.getString("refresh_token")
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
) : FileSystem {
    private val http = client.http
    override val displayName = "Google Drive"
    override fun root() = XFile(scheme, "/", true)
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
                val time = java.time.Instant.parse(item.getString("modifiedTime"))
                entries += Entry(item.getString("id"), XFile(scheme, path.trimEnd('/') + "/" + name,
                    item.getString("mimeType") == folder, item.optLong("size"), time.toEpochMilli()))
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

    private fun id(file: XFile) = lookup(file.path, true)?.id ?: throw FileNotFoundException(file.path)
    override fun list(dir: XFile) = children(dir.path).map { it.file }
    override fun stat(path: String) = lookup(path, true)?.file
    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    override fun exists(file: XFile) = stat(file.path) != null
    override fun openInput(file: XFile): InputStream {
        fun download(target: String) =
            request("$api/files/$target?alt=media").build().checked(http).body!!.byteStream()

        val target = readId(file.path)
        return try {
            download(target)
        } catch (e: DriveNotFound) {
            invalidate(file.path)
            val current = id(file)
            if (current == target) throw e
            download(current)
        }
    }

    private fun update(url: String, data: JSONObject, method: String) =
        request(url).method(method, data.toString().toRequestBody("application/json".toMediaType())).build().json(http)

    private fun create(parent: XFile, name: String, directory: Boolean): String {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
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

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append)
        val temp = File.createTempFile("cloud", ".tmp", cache)
        return object : FileOutputStream(temp) {
            private var done = false
            override fun close() {
                if (done) return
                done = true
                try {
                    super.close()
                    val target = lookup(file.path, true)?.id ?: create(resolve(file.parentPath), file.path.substringAfterLast('/'), false)
                    request("https://www.googleapis.com/upload/drive/v3/files/$target?uploadType=media")
                        .patch(temp.asRequestBody("application/octet-stream".toMediaType())).build().checked(http).close()
                } finally {
                    temp.delete()
                }
            }
        }
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        update("$api/files/${id(file)}", JSONObject().put("trashed", true), "PATCH")
        invalidate(file.path)
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/" && newName.isNotEmpty() && '/' !in newName && newName !in listOf(".", ".."))
        update("$api/files/${id(file)}", JSONObject().put("name", newName), "PATCH")
        val renamed = file.copy(path = file.parentPath.trimEnd('/') + "/" + newName)
        invalidate(file.path)
        invalidate(renamed.path)
        return renamed
    }
}
