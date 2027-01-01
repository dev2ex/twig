package com.twig.fs.cloud.drive

import com.twig.core.FileSystem
import com.twig.core.StagedUpload
import com.twig.core.XFile
import com.twig.core.NameConflictException
import com.twig.core.StorageSpace
import com.twig.core.StorageSpaceSource
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.IOException

private val mediaHttp = OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).build()

class MediaFire(
    override val scheme: String,
    credentials: String,
    private val cache: File,
    private val client: OkHttpClient = mediaHttp,
    private val waitForRetry: (Int, String?) -> Unit = ::backoff
) : FileSystem, StorageSpaceSource, com.twig.core.ServerSideCopy {
    companion object {
        private const val SITE = "https://www.mediafire.com"

        fun webSession(cookies: String, agent: String): String {
            if (cookies.isBlank()) throw IOException("MediaFire: missing login cookies")
            val request = Request.Builder().url("$SITE/application/get_session_token.php")
                .header("Origin", SITE).header("Referer", "$SITE/")
                .header("Cookie", cookies).header("User-Agent", agent)
                .post(FormBody.Builder().build()).build()
            return mediaHttp.newCall(request).execute().use {
                if (!it.isSuccessful) throw IOException("MediaFire session HTTP ${it.code}")
                val reply = JSONObject(it.body!!.string()).getJSONObject("response")
                val token = reply.optString("session_token")
                if (token.isBlank()) throw IOException("MediaFire session: ${reply.optString("error")}")
                JSONObject().put("session", token).put("cookies", cookies).put("agent", agent).toString()
            }
        }
    }

    private val downloads = client.newBuilder().followRedirects(true).followSslRedirects(false).build()
    private val auth = JSONObject(credentials)
    private val cookies = auth.getString("cookies")
    private val agent = auth.getString("agent")
    @Volatile private var session = auth.getString("session")

    override val displayName = "MediaFire"
    override fun root() = XFile(scheme, "/", true)
    override fun resolve(path: String) = XFile(scheme, path, path == "/")
    @Volatile private var space: StorageSpace? = null
    override fun knownStorageSpace(dir: XFile) = space.takeIf { dir.path == "/" }

    @Volatile var accountName = ""
        private set

    fun accountEmail(): String {
        val info = api("user/get_info").getJSONObject("user_info")
        val email = info.getString("email").trim().also { require(it.isNotBlank()) }
        accountName = info.optString("display_name").trim().ifBlank {
            listOf(info.optString("first_name"), info.optString("last_name"))
                .map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        }
        space = quota(info)
        return email
    }

    override fun storageSpace(dir: XFile): StorageSpace? {
        accountEmail()
        return space
    }

    private fun quota(info: JSONObject): StorageSpace? {
        val total = info.optLong("storage_limit", -1)
        val used = info.optLong("used_storage_size", -1)
        if (total <= 0 || used < 0) return null
        return StorageSpace((total - used).coerceAtLeast(0), used.coerceAtMost(total))
    }

    private fun api(method: String, vararg fields: Pair<String, String>): JSONObject {
        val token = session
        val reply = request(method, token, fields)
        if (reply.optInt("error") != 105) return checked(method, reply)
        // Multiple pane reads can encounter the same expired token simultaneously.
        val renewed = synchronized(this) {
            if (session == token) {
                val fresh = JSONObject(webSession(cookies, agent)).getString("session")
                session = fresh
            }
            session
        }
        return checked(method, request(method, renewed, fields))
    }

    private fun checked(method: String, reply: JSONObject): JSONObject {
        if (reply.optString("result") != "Success")
            throw IOException("MediaFire $method: ${reply.optString("error")} ${reply.optString("message")}")
        return reply
    }

    private fun request(method: String, token: String, fields: Array<out Pair<String, String>>): JSONObject {
        val form = FormBody.Builder().add("response_format", "json").add("session_token", token)
        for ((name, value) in fields) form.add(name, value)
        val url = "$SITE/api/1.5/$method.php".toHttpUrl()
        val builder = Request.Builder().header("Cookie", cookies).header("User-Agent", agent)
            .header("Origin", "https://app.mediafire.com").header("Referer", "https://app.mediafire.com/")
        if (method == "file/get_links") {
            val query = url.newBuilder()
            val body = form.build()
            for (i in 0 until body.size) query.addQueryParameter(body.name(i), body.value(i))
            builder.url(query.build())
        } else {
            builder.url(url).post(form.build())
        }
        return execute(builder.build(), method)
    }

    private fun execute(request: Request, method: String): JSONObject {
        return client.newCall(request).execute().use {
            if (method == "upload/resumable" && (it.code == 429 || it.code in 500..599)) {
                throw IOException("MediaFire upload HTTP ${it.code}")
            }
            val reply = try {
                JSONObject(it.body!!.string()).getJSONObject("response")
            } catch (e: org.json.JSONException) {
                throw IOException("MediaFire $method HTTP ${it.code}", e)
            }
            if (!it.isSuccessful && !reply.has("error")) throw IOException("MediaFire $method HTTP ${it.code}")
            reply
        }
    }

    private data class Entry(val file: XFile, val id: String, val hash: String = "")

    private fun children(parent: Entry, foldersOnly: Boolean = false): List<Entry> {
        if (!parent.file.isDir) throw IOException("Expected folder")
        val entries = mutableListOf<Entry>()
        val names = mutableSetOf<String>()
        for (type in listOf("folders", "files")) {
            if (foldersOnly && type == "files") break
            val folder = type == "folders"
            var chunk = 1
            do {
                val page = api("folder/get_content", "details" to "yes", "chunk_size" to "100",
                    "folder_key" to parent.id, "content_type" to type, "chunk" to chunk.toString())
                    .getJSONObject("folder_content")
                val items = page.getJSONArray(type)
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val name = item.getString(if (folder) "name" else "filename")
                    if (name.isEmpty() || name in listOf(".", "..") || '/' in name || !names.add(name))
                        throw IOException("Invalid or duplicate MediaFire name")
                    val path = parent.file.path.trimEnd('/') + "/" + name
                    val size = if (folder) 0L else item.getLong("size")
                    val id = item.getString(if (folder) "folderkey" else "quickkey")
                    val hash = item.optString("hash")
                    entries.add(Entry(XFile(scheme, path, folder, size, revision = "$id:$hash"), id, hash))
                }
                chunk++
            } while (page.optString("more_chunks") == "yes")
        }
        return entries
    }

    // Retain only recently listed keys. Opening a child should not re-list every ancestor.
    private val recent = object : LinkedHashMap<String, Entry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaFire.Entry>) = size > 2048
    }

    private fun lookup(path: String, cached: Boolean = true, directory: Boolean = false): Entry? {
        if (cached) synchronized(recent) { recent[path]?.let { return it } }
        var entry = Entry(root(), "myfiles")
        val parts = path.split('/').filter { it.isNotEmpty() }
        for ((index, part) in parts.withIndex()) {
            val foldersOnly = directory || index < parts.lastIndex
            entry = children(entry, foldersOnly).find { it.file.name == part } ?: return null
        }
        return entry
    }

    override fun list(dir: XFile) = children(lookup(dir.path) ?: throw java.io.FileNotFoundException())
        .also { entries ->
            if (dir.path == "/") runCatching { storageSpace(dir) }
            synchronized(recent) {
                recent.keys.removeAll { it.substringBeforeLast('/').ifEmpty { "/" } == dir.path }
                for (entry in entries) recent[entry.file.path] = entry
            }
        }.map { it.file }
    override fun stat(path: String) = lookup(path, cached = false)?.file
    override fun exists(file: XFile) = stat(file.path) != null

    private fun required(path: String): Entry = lookup(path, cached = false)
        ?: throw java.io.FileNotFoundException(path)

    private fun directory(path: String) = lookup(path, cached = false, directory = true)
        ?: throw java.io.FileNotFoundException(path)

    private fun destination(parent: XFile, name: String, siblings: List<Entry>): String {
        require(name.isNotBlank() && name != "." && name != ".." && '/' !in name && '\u0000' !in name)
        val path = parent.path.trimEnd('/') + "/" + name
        if (siblings.any { it.file.name == name }) throw NameConflictException(name)
        return path
    }

    private fun changed() {
        synchronized(recent) { recent.clear() }
        space = null
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        val folder = directory(parent.path)
        val path = destination(parent, name, children(folder))
        api("folder/create", "parent_key" to folder.id, "foldername" to name)
        changed()
        return XFile(scheme, path, true)
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/")
        val parent = directory(requireNotNull(parentOf(file)).path)
        val siblings = children(parent)
        val source = siblings.find { it.file.path == file.path } ?: throw java.io.FileNotFoundException(file.path)
        if (file.name == newName) return source.file
        val path = destination(parent.file, newName, siblings)
        if (source.file.isDir) api("folder/update", "folder_key" to source.id, "foldername" to newName)
        else api("file/update", "quick_key" to source.id, "filename" to newName)
        changed()
        return source.file.copy(path = path)
    }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme || src.path == "/") return false
        if (parentOf(src)?.path == destDir.path) {
            rename(src, newName)
            return true
        }
        if (src.name != newName) return false
        require(destDir.path != src.path && !destDir.path.startsWith(src.path + "/"))
        val target = directory(destDir.path)
        destination(destDir, newName, children(target))
        val source = required(src.path)
        if (source.file.isDir) api("folder/move", "folder_key_src" to source.id, "folder_key_dst" to target.id)
        else api("file/move", "quick_key" to source.id, "folder_key" to target.id)
        changed()
        return true
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        val source = required(file.path)
        if (source.file.isDir) api("folder/delete", "folder_key" to source.id)
        else api("file/delete", "quick_key" to source.id)
        changed()
    }

    private fun directLink(file: XFile): okhttp3.HttpUrl {
        val entry = lookup(file.path) ?: throw java.io.FileNotFoundException()
        val link = api("file/get_links", "quick_key" to entry.id,
            "link_type" to "direct_download").getJSONArray("links").getJSONObject(0)
            .getString("direct_download").toHttpUrl()
        if (!link.isHttps || !link.host.endsWith(".mediafire.com")) throw IOException("Invalid MediaFire link")
        return link
    }

    private fun download(link: okhttp3.HttpUrl, range: String? = null): okhttp3.Response {
        val request = Request.Builder().url(link).header("User-Agent", agent)
            .header("Referer", "https://app.mediafire.com/").header("Origin", "https://app.mediafire.com")
        if (range != null) request.header("Range", range).header("Accept-Encoding", "identity")
        return downloads.readWithBackoff(request.build())
    }

    override fun openInput(file: XFile): java.io.InputStream {
        val response = download(directLink(file))
        if (!response.isSuccessful || response.body!!.contentType()?.subtype == "html") {
            response.close()
            throw IOException("MediaFire download HTTP ${response.code}")
        }
        return response.body!!.byteStream()
    }

    @Volatile private var rangesConfirmed = false
    override fun randomAccessEfficient() = rangesConfirmed

    override fun openRandom(file: XFile): com.twig.core.RandomSource = rangeSource(file, false)

    override fun openStreaming(file: XFile): com.twig.core.RandomSource = rangeSource(file, true)

    private fun rangeSource(file: XFile, playback: Boolean): com.twig.core.RandomSource {
        var link: okhttp3.HttpUrl? = null
        return CloudRangeSource(file.size, displayName, allowSequentialFallback = true, playback = playback) { range ->
            var response = download(link ?: directLink(file).also { link = it }, range)
            if (response.code in listOf(401, 403, 404) || response.body!!.contentType()?.subtype == "html") {
                response.close()
                response = download(directLink(file).also { link = it }, range)
            }
            if (response.body!!.contentType()?.subtype == "html") {
                response.close()
                throw IOException("MediaFire: invalid download")
            }
            rangesConfirmed = response.code == 206 && response.header("Content-Range")
                ?.startsWith("bytes ${range.substringAfter('=').substringBefore('-')}-") == true
            response
        }
    }

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append && file.path != "/" && !file.isDir)
        val temp = File.createTempFile("mediafire", ".tmp", cache)
        return StagedUpload(temp) { staged, progress ->
            upload(staged, file, progress)
        }
    }

    private fun ByteArray.sha256(count: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(this, 0, count)
        return digest.digest().hex()
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    override fun copyToPartial(source: XFile, partial: XFile, offset: Long,
        checkCancelled: () -> Unit, onIndeterminate: () -> Unit, onBytes: (Long) -> Unit): Boolean {
        if (offset != 0L || source.isDir || source.scheme != scheme || partial.scheme != scheme) return false
        val entry = required(source.path)
        if (entry.file.isDir || entry.hash.length != 64) return false
        val parent = directory(partial.parentPath)
        destination(parent.file, partial.name, children(parent))
        checkCancelled()
        onIndeterminate()
        instantCopy(parent, partial, entry.hash, entry.file.size, uploadToken())
        return true
    }

    private fun uploadToken() = api("user/get_action_token", "type" to "upload", "lifespan" to "1440")
        .getString("action_token")

    private fun instantCopy(parent: Entry, file: XFile, hash: String, size: Long, action: String) {
        val instant = checked("upload/instant", request("upload/instant", action, arrayOf(
            "folder_key" to parent.id, "filename" to file.name, "hash" to hash,
            "size" to size.toString(), "action_on_duplicate" to "skip"
        )))
        verifyUpload(parent, file, hash, size, instant.getString("quickkey"))
    }

    private fun verifyUpload(parent: Entry, file: XFile, hash: String, size: Long, id: String) {
        changed()
        val stored = children(parent).find { it.file.path == file.path }
            ?: throw java.io.FileNotFoundException(file.path)
        if (id.isBlank() || stored.id != id || stored.file.isDir || stored.file.size != size ||
            (stored.hash.isNotBlank() && !stored.hash.equals(hash, true)))
            throw IOException("MediaFire upload mismatch")
    }

    private fun upload(temp: File, file: XFile, progress: (Long) -> Unit) {
        val parent = directory(requireNotNull(parentOf(file)).path)
        destination(parent.file, file.name, children(parent))
        val digest = MessageDigest.getInstance("SHA-256")
        temp.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val hash = digest.digest().hex()
        val size = temp.length()
        val action = uploadToken()
        fun checkUpload() = checked("upload/check", request("upload/check", action, arrayOf(
            "filename" to file.name, "size" to size.toString(), "hash" to hash,
            "folder_key" to parent.id, "resumable" to "yes"
        )))
        val check = checkUpload()
        if (check.optString("hash_exists") == "yes" && check.optString("in_account") == "yes") {
            val existing = children(parent).find { it.file.path == file.path }
            if (existing != null) {
                if (existing.file.isDir || existing.file.size != size || !existing.hash.equals(hash, true))
                    throw NameConflictException(file.name)
                changed()
                return
            }
            // A matching hash elsewhere still needs a separate entry in this folder.
            instantCopy(parent, file, hash, size, action)
            return
        }
        // A new upload can have only the unit layout. The server issues its key on POST.
        var pollKey = ""
        fun sendMissing(state: JSONObject, attempt: Int): Boolean {
            val layout = state.getJSONObject("resumable_upload")
            val key = layout.optString("upload_key").takeUnless { it == "null" }.orEmpty()
            if (key.isNotBlank()) pollKey = key
            if (layout.optString("all_units_ready") != "yes") {
                val unit = layout.getInt("unit_size")
                val count = layout.getInt("number_of_units")
                if (unit !in 1..(32 * 1024 * 1024) || count < 0 ||
                    (size == 0L && count > 1) || (size > 0 && count.toLong() != (size - 1) / unit + 1))
                    throw IOException("Invalid MediaFire upload units")
                val words = layout.optJSONObject("bitmap")?.optJSONArray("words")
                val bytes = ByteArray(minOf(unit.toLong(), size).toInt())
                RandomAccessFile(temp, "r").use { input ->
                    for (index in 0 until count) {
                        val word = words?.optLong(index / 16) ?: 0L
                        if ((word ushr (index % 16)) and 1L != 0L) continue
                        val offset = index.toLong() * unit
                        val length = minOf(unit.toLong(), size - offset).toInt()
                        input.seek(offset)
                        input.readFully(bytes, 0, length)
                        val url = "$SITE/api/1.5/upload/resumable.php".toHttpUrl().newBuilder()
                            .addQueryParameter("session_token", action).addQueryParameter("key", key)
                            .addQueryParameter("folder_key", parent.id).addQueryParameter("response_format", "json")
                            .build()
                        val request = Request.Builder().url(url)
                            .header("User-Agent", agent).header("Cookie", cookies)
                            .header("x-filehash", hash).header("x-filesize", size.toString())
                            .header("x-unit-id", index.toString()).header("x-unit-size", length.toString())
                            .header("x-unit-hash", bytes.sha256(length))
                            .header("x-filename", java.net.URLEncoder.encode(file.name, "UTF-8").replace("+", "%20"))
                            .post(bytes.toRequestBody("application/octet-stream".toMediaType(), 0, length).metered(offset, progress)).build()
                        val reply = try {
                            execute(request, "upload/resumable")
                        } catch (e: IOException) {
                            if (attempt >= 3 || Thread.currentThread().isInterrupted) throw e
                            waitForRetry(attempt, null)
                            return false
                        }
                        val result = checked("upload/resumable", reply)
                        pollKey = result.getJSONObject("doupload").optString("key").ifBlank { pollKey }
                    }
                }
            }
            return true
        }
        var state = check
        var attempt = 0
        while (!sendMissing(state, attempt++)) {
            // A lost reply may already have set the unit bit. Recheck before sending more.
            state = checkUpload()
            if (state.optString("hash_exists") == "yes" && state.optString("in_account") == "yes") {
                val stored = children(parent).find { it.file.path == file.path }
                if (stored != null && stored.hash.equals(hash, true)) {
                    verifyUpload(parent, file, hash, size, stored.id)
                    return
                }
            }
        }
        if (pollKey.isBlank() || pollKey == "null") {
            val stored = children(parent).find { it.file.path == file.path }
            if (stored != null && !stored.file.isDir && stored.file.size == size && stored.hash.equals(hash, true)) {
                changed()
                return
            }
            throw IOException("MediaFire upload: missing poll key after upload/check or upload/resumable")
        }
        repeat(60) {
            val poll = checked("upload/poll_upload", request("upload/poll_upload", action, arrayOf("key" to pollKey)))
                .getJSONObject("doupload")
            if (poll.optInt("error") != 0) throw IOException("MediaFire upload: ${poll.optString("error")}")
            val id = poll.optString("quickkey")
            if (id.isNotBlank()) {
                verifyUpload(parent, file, hash, size, id)
                return
            }
            if (it < 59) Thread.sleep(if (it == 0) 250L else 1000L)
        }
        throw IOException("MediaFire upload timeout")
    }
}
