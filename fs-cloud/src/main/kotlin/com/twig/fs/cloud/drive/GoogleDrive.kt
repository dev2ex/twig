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

private fun Request.checked(): Response {
    val response = driveHttp.newCall(this).execute()
    if (!response.isSuccessful) {
        response.close()
        throw IOException("Google Drive HTTP ${response.code}")
    }
    return response
}

private fun Request.json() = checked().use { JSONObject(it.body!!.string()) }

class DriveClient(private val clientId: String, private val clientSecret: String) {
    fun authorize(code: String, redirect: String, verifier: String): Pair<String, String> {
        val auth = exchange("code" to code, "redirect_uri" to redirect, "code_verifier" to verifier,
            "grant_type" to "authorization_code")
        val email = Request.Builder().url("$api/about?fields=user(emailAddress)")
            .header("Authorization", "Bearer " + auth.getString("access_token")).build().json()
            .getJSONObject("user").getString("emailAddress")
        return email to auth.getString("refresh_token")
    }

    internal fun refresh(token: String) = exchange("grant_type" to "refresh_token", "refresh_token" to token)

    private fun exchange(vararg params: Pair<String, String>): JSONObject {
        val form = FormBody.Builder().add("client_id", clientId)
            .add("client_secret", clientSecret)
        for ((key, value) in params) form.add(key, value)
        return Request.Builder().url("https://oauth2.googleapis.com/token").post(form.build()).build().json()
    }
}

class GoogleDrive(
    private val client: DriveClient,
    override val scheme: String,
    private val refresh: String,
    private val cache: File
) : FileSystem {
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
    private fun children(path: String): List<Entry> {
        val parent = lookup(path)?.id ?: throw FileNotFoundException(path)
        val entries = mutableListOf<Entry>()
        var page = ""
        do {
            val url = "$api/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", "'$parent' in parents and trashed=false")
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,modifiedTime)")
                .addQueryParameter("pageSize", "1000")
            if (page.isNotEmpty()) url.addQueryParameter("pageToken", page)
            val result = request(url.build().toString()).build().json()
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
        return entries
    }

    private fun lookup(path: String): Entry? {
        if (path == "/") return Entry("root", root())
        val parent = path.substringBeforeLast('/').ifEmpty { "/" }
        return children(parent).find { it.file.path == path }
    }

    private fun id(file: XFile) = lookup(file.path)?.id ?: throw FileNotFoundException(file.path)
    override fun list(dir: XFile) = children(dir.path).map { it.file }
    override fun stat(path: String) = lookup(path)?.file
    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    override fun exists(file: XFile) = stat(file.path) != null
    override fun openInput(file: XFile) =
        request("$api/files/${id(file)}?alt=media").build().checked().body!!.byteStream()

    private fun update(url: String, data: JSONObject, method: String) =
        request(url).method(method, data.toString().toRequestBody("application/json".toMediaType())).build().json()

    private fun create(parent: XFile, name: String, directory: Boolean): String {
        require(name.isNotEmpty() && '/' !in name && name != "." && name != "..")
        val data = JSONObject().put("name", name).put("parents", org.json.JSONArray().put(id(parent)))
        if (directory) data.put("mimeType", folder)
        return update("$api/files", data, "POST").getString("id")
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
                    val target = lookup(file.path)?.id ?: create(resolve(file.parentPath), file.path.substringAfterLast('/'), false)
                    request("https://www.googleapis.com/upload/drive/v3/files/$target?uploadType=media")
                        .patch(temp.asRequestBody("application/octet-stream".toMediaType())).build().checked().close()
                } finally {
                    temp.delete()
                }
            }
        }
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        update("$api/files/${id(file)}", JSONObject().put("trashed", true), "PATCH")
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/" && newName.isNotEmpty() && '/' !in newName && newName !in listOf(".", ".."))
        update("$api/files/${id(file)}", JSONObject().put("name", newName), "PATCH")
        return file.copy(path = file.parentPath.trimEnd('/') + "/" + newName)
    }
}
