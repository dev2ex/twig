package com.twig.fs.network

import com.twig.core.CopyReadSource
import com.twig.core.StagedUpload
import com.twig.core.UploadProgress
import com.twig.core.FileSystem
import com.twig.core.SizedCopySource
import com.twig.core.FixedLengthUpload
import com.twig.core.FsException
import com.twig.core.NameConflictException
import com.twig.core.renameWithCaseFallback
import com.twig.core.RandomSource
import com.twig.core.ServerSideCopy
import com.twig.core.StorageSpace
import com.twig.core.StorageSpaceSource
import com.twig.core.WriteEntryLookup
import com.twig.core.XFile
import com.twig.core.SourcePresentation
import com.twig.core.SourcePresentationSource
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/** Configuration for a WebDAV endpoint; [baseUrl] is shaped like https://host/dav/subdir. */
data class DavConfig(
    val baseUrl: String,
    val user: String = "",
    val password: String = "",
    val certificateTrust: CertificateTrust? = null,
    /** Only set on dedicated Nextcloud / ownCloud mounts. */
    val chunkedDav: Boolean = false,
)

/**
 * WebDAV filesystem: OkHttp + hand-written PROPFIND/MKCOL/COPY/MOVE (no SDK, to keep
 * the APK size in check).
 *
 * - Listing: PROPFIND Depth:1, parsing DAV: multistatus
 * - Reads: streaming GET; fixed-length uploads: streaming PUT
 * - General output streams: stage to a temp file, PUT on stream close
 * - Directory deletion: recursive DELETE per RFC 4918; rename: MOVE + Destination
 */
class WebDavFileSystem(
    private val config: DavConfig,
    override val scheme: String = SCHEME,
) : FileSystem, CopyReadSource, StorageSpaceSource, SourcePresentationSource, ServerSideCopy, WriteEntryLookup, FixedLengthUpload, SizedCopySource {

    @Volatile private var allSources = false
    override val hasSharedSources: Boolean get() = allSources

    override fun sourcePresentation(file: XFile): SourcePresentation? {
        if (!allSources || !file.isDir || file.scheme != scheme || file.parentPath != "/" || file.path == "/") return null
        return TwigDavSources.parse(file.path.trimEnd('/').substringAfterLast('/'))
    }

    override val displayName: String = "WebDAV (${config.baseUrl})"

    /**
     * OkHttp's default timeout is 10 seconds for connect/read/write — too tight
     * for file transfers:
     * - **read** is the gap between two reads; on a slow link where the server
     *   spends more than 10 seconds assembling the next packet, the connection drops;
     * - **write** works the same way, and [openOutput] PUTs the entire file at
     *   once, so weak links sending large files easily hit it;
     * - **callTimeout** defaults to 0 (unlimited), but we write it out explicitly
     *   so nobody quietly adds a value later.
     * Connect timeout stays short (failure to connect should fail fast); read
     * and write are relaxed.
     */
    private val http = ServerTls.configure(OkHttpClient.Builder(), config.certificateTrust)
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    // Redirects can change the request method or the authority while retaining Destination.
    private val mutationHttp by lazy { http.newBuilder().followRedirects(false).retryOnConnectionFailure(false).build() }

    override fun root(): XFile = XFile(scheme, "/", isDir = true)

    override fun resolve(path: String): XFile = XFile(scheme, path, isDir = true)

    private data class SpaceSample(val value: StorageSpace?, val at: Long = System.nanoTime())
    private val spaces = object : LinkedHashMap<String, SpaceSample>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SpaceSample>?) = size > 256
    }

    override fun knownStorageSpace(dir: XFile): StorageSpace? = synchronized(spaces) {
        spaces[dir.path.trimEnd('/')]?.value
    }

    override fun storageSpace(dir: XFile): StorageSpace? {
        synchronized(spaces) {
            spaces[dir.path.trimEnd('/')]?.let {
                if (System.nanoTime() - it.at < 10_000_000_000L) return it.value
            }
        }
        val url = urlOf(dir.path, dir = true)
        val req = request(url)
            .method("PROPFIND", SPACE_BODY.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .header("Depth", "0").build()
        http.newCall(req).execute().use {
            if (it.code != 207) return null
            val bytes = it.body?.bytes() ?: return null
            parseMultistatus(bytes.inputStream(), dir.path, URI(url).path, cacheSpace = true)
        }
        return knownStorageSpace(dir)
    }

    private fun readSpace(response: Element): StorageSpace? {
        val values = HashMap<String, Long>()
        val stats = response.getElementsByTagNameNS(DAV_NS, "propstat")
        for (i in 0 until stats.length) {
            val stat = stats.item(i) as Element
            if (textOf(stat, "status")?.split(' ')?.getOrNull(1) != "200") continue
            for (name in listOf("quota-available-bytes", "quota-used-bytes")) {
                textOf(stat, name)?.toLongOrNull()?.takeIf { it >= 0 }?.let { values[name] = it }
            }
        }
        val available = values["quota-available-bytes"] ?: return null
        val used = values["quota-used-bytes"] ?: return null
        return if (available <= Long.MAX_VALUE - used) StorageSpace(available, used) else null
    }

    override fun list(dir: XFile): List<XFile> {
        val url = urlOf(dir.path, dir = true)
        val req = request(url)
            .method("PROPFIND", LIST_BODY.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .header("Depth", "1")
            .build()
        val resp = try {
            http.newCall(req).execute()
        } catch (e: Exception) {
            throw FsException("PROPFIND failed @ $url: ${e::class.simpleName}: ${e.message}", e)
        }
        resp.use {
            if (it.code != 207) throw FsException("PROPFIND failed: HTTP ${it.code} @ $url")
            val body = it.body ?: throw FsException("PROPFIND returned no body @ $url")
            // ★ First read the whole body into memory before handing it to the XML parser;
            // do not feed the socket stream in directly. When parsing as we read,
            // a truncated-body exception surfaces from inside the parser, and the
            // UI is left with only a bare "unexpected end of stream" — you cannot
            // tell which request it was, nor whether the server refused or simply
            // closed mid-stream. On 2026-08-04 while debugging "WebDAV cannot
            // expand", the investigation stalled on this exact case (the real
            // cause was a broken mount under the server's root that mod_dav
            // walked into and aborted on, leaving the chunked stream unfinished).
            // The multistatus body is a directory listing with a manageable size;
            // the DOM that parseMultistatus builds afterwards is already much
            // larger than the raw bytes, so caching one extra copy costs nothing.
            val bytes = try {
                body.bytes()
            } catch (e: Exception) {
                throw FsException(
                    "PROPFIND response truncated @ $url (server closed before sending it all)\n" +
                        "${e::class.simpleName}: ${e.message}",
                    e,
                )
            }
            return parseMultistatus(bytes.inputStream(), dir.path, selfPath = URI(url).path, cacheSpace = true, readScope = true)
        }
    }

    override fun openInput(file: XFile): InputStream = openCopyInput(file, 0L)

    override fun openCopyInput(file: XFile, offset: Long): InputStream {
        val get = request(urlOf(file.path)).header("Accept-Encoding", "identity")
        if (offset > 0) get.header("Range", "bytes=$offset-")
        val started = System.nanoTime()
        val resp = http.newCall(get.get().build()).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw FsException("GET failed: HTTP ${resp.code}")
        }
        if (offset > 0 && (resp.code != 206 || resp.header("Content-Range")?.startsWith("bytes $offset-") != true)) {
            resp.close()
            throw FsException("WebDAV did not resume at byte $offset")
        }
        val body = resp.body ?: run { resp.close(); throw FsException("GET returned no body") }
        return object : FilterInputStream(body.byteStream()) {
            private var logged = false

            private fun recordEnd() {
                if (logged) return
                logged = true
                logRequest("GET", resp.code, started)
            }

            override fun read(): Int = super.read().also { if (it < 0) recordEnd() }

            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, len).also { if (it < 0) recordEnd() }

            override fun close() {
                try { super.close() } finally {
                    resp.close()
                    recordEnd()
                }
            }
        }
    }

    override fun randomAccessEfficient(): Boolean = true // HTTP Range positioned reads

    override fun openStreaming(file: XFile): RandomSource = HttpRangeSource(file.size) { position ->
        http.newCall(request(urlOf(file.path)).header("Range", "bytes=$position-")
            .header("Accept-Encoding", "identity").get().build()).execute()
    }

    override fun openRandom(file: XFile): RandomSource = HttpRangeSource(file.size) { position, end ->
        http.newCall(
            request(urlOf(file.path)).header("Range", "bytes=$position-$end").header("Accept-Encoding", "identity").get().build(),
        ).execute()
    }

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        if (append) throw FsException("WebDAV does not support append")
        val tmp = File.createTempFile("twigdav", null)
        return StagedUpload(tmp) { staged, report ->
            upload(file, staged.length()) { out ->
                if (out is UploadProgress) out.onUpload = { sent, _ -> report(sent) }
                staged.inputStream().use { it.copyTo(out, 32 * 1024) }
            }
        }
    }

    override fun upload(file: XFile, size: Long, write: (OutputStream) -> Unit) {
        if (chunkUpload(urlOf(file.path), size, write)) return
        val body = object : RequestBody() {
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength() = size
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val stream = object : OutputStream(), UploadProgress {
                    override var onUpload: ((Long, Long) -> Unit)? = null
                    private var sent = 0L
                    override fun write(b: Int) {
                        sink.writeByte(b)
                        sent++
                        onUpload?.invoke(sent, size)
                    }
                    override fun write(bytes: ByteArray, off: Int, len: Int) {
                        require(off >= 0 && len >= 0 && off <= bytes.size - len)
                        var at = off
                        while (at < off + len) {
                            val n = minOf(off + len - at, 32 * 1024)
                            sink.write(bytes, at, n)
                            at += n
                            sent += n
                            onUpload?.invoke(sent, size)
                        }
                    }
                }
                write(stream)
            }
        }
        val started = System.nanoTime()
        mutationHttp.newCall(request(urlOf(file.path)).put(body).build()).execute().use {
            logRequest("PUT", it.code, started)
            if (!it.isSuccessful) throw FsException("PUT failed: HTTP ${it.code}")
        }
    }

    private fun chunkUpload(destination: String, size: Long, write: (OutputStream) -> Unit): Boolean {
        if (!config.chunkedDav || size <= DAV_CHUNK || size > DAV_CHUNK * 10000L) return false
        val base = config.baseUrl.trimEnd('/')
        val files = "/remote.php/dav/files/"
        val user = base.substringAfterLast(files, "")
        if (user.isEmpty() || '/' in user) return false
        val session = base.substringBeforeLast(files) + "/remote.php/dav/uploads/$user/" + java.util.UUID.randomUUID()
        fun part(path: String) = request("$session/$path")
            .header("Destination", destination).header("OC-Total-Length", size.toString())
        mutationHttp.newCall(part("").method("MKCOL", null).build()).execute().use {
            // Fall back only before consuming any input and without touching an existing collection.
            if (it.code in listOf(404, 405, 501)) return false
            if (it.code != 201) throw FsException("Upload MKCOL failed: HTTP ${it.code}")
        }
        try {
            lateinit var stream: DavChunks
            stream = DavChunks(size) { number, bytes, count ->
                val name = number.toString().padStart(5, '0')
                val body = uploadBody(bytes, count, (number - 1L) * DAV_CHUNK, size, stream.onUpload)
                val put = part(name).put(body).build()
                putChunk(put)
            }
            write(stream)
            stream.finish()
            // MOVE publishes the assembled file. The server may have committed a lost reply.
            mutationHttp.newCall(part(".file").method("MOVE", null).build()).execute().use {
                if (it.code !in 201..204) throw FsException("Upload MOVE failed: HTTP ${it.code}")
            }
            return true
        } catch (failure: Throwable) {
            runCatching { mutationHttp.newCall(request("$session/").delete().build()).execute().close() }
            throw failure
        }
    }

    private fun putChunk(put: Request) {
        var retries = 0
        while (true) {
            val response = try {
                mutationHttp.newCall(put).execute()
            } catch (e: java.io.IOException) {
                if (retries >= 3 || Thread.currentThread().isInterrupted) throw e
                null
            }
            val delay = response?.use {
                if (it.code == 201 || it.code == 204) return
                if (retries >= 3 || it.code != 429 && it.code !in 500..599)
                    throw FsException("Upload chunk PUT failed: HTTP ${it.code}")
                it.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 120)
            } ?: 0L
            try {
                Thread.sleep(maxOf(delay * 1000, (1000L shl retries++) + kotlin.random.Random.nextLong(1000)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException()
            }
        }
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        val path = join(parent.path, name)
        http.newCall(request(urlOf(path, dir = true)).method("MKCOL", null).build()).execute().use {
            if (!it.isSuccessful) throw FsException("MKCOL failed: HTTP ${it.code}")
        }
        return XFile(scheme, path, isDir = true)
    }

    override fun delete(file: XFile) {
        http.newCall(request(urlOf(file.path, dir = file.isDir)).delete().build()).execute().use {
            if (!it.isSuccessful && it.code != 204) throw FsException("DELETE failed: HTTP ${it.code}")
        }
    }

    override fun copyToPartial(
        source: XFile,
        partial: XFile,
        offset: Long,
        checkCancelled: () -> Unit,
        onIndeterminate: () -> Unit,
        onBytes: (Long) -> Unit,
    ): Boolean {
        if (offset != 0L) return false
        checkCancelled()
        val req = request(urlOf(source.path))
            .method("COPY", null)
            .header("Destination", urlOf(partial.path))
            .header("Overwrite", "F")
            .build()
        var code: Int? = null
        onIndeterminate()
        try {
            val started = System.nanoTime()
            code = mutationHttp.newCall(req).execute().use { it.code }
            logRequest("COPY", code, started)
            when (code) {
                201, 204 -> return true
                405, 501 -> return false
                else -> throw FsException("COPY failed: HTTP $code")
            }
        } catch (t: Exception) {
            // A 412 collision names an entry this request did not create.
            if (code != 412) runCatching { delete(partial) }
            throw t
        }
    }

    override fun rename(file: XFile, newName: String): XFile =
        renameWithCaseFallback(file, newName) { source, name ->
            val to = join(source.parentPath, name)
            requestMove(source, to, name, allowUnsupported = false)
            source.copy(path = to)
        }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme) return false
        val to = join(destDir.path, newName)
        if (src.path.trimEnd('/') == to.trimEnd('/')) throw FsException("Source and destination are the same: $newName")
        return requestMove(src, to, newName, allowUnsupported = true)
    }

    private fun requestMove(source: XFile, to: String, newName: String, allowUnsupported: Boolean): Boolean {
        val req = request(urlOf(source.path, dir = source.isDir))
            .method("MOVE", null)
            .header("Destination", urlOf(to, dir = source.isDir))
            .header("Overwrite", "F")
            .build()
        val started = System.nanoTime()
        return mutationHttp.newCall(req).execute().use {
            val code = it.code
            logRequest("MOVE", code, started)
            when {
                code == 412 -> throw NameConflictException(newName)
                code in 200..299 && code != 207 -> true
                allowUnsupported && (code == 405 || code == 501) -> false
                else -> throw FsException("MOVE failed: HTTP $code")
            }
        }
    }

    override fun exists(file: XFile): Boolean = runCatching {
        val req = request(urlOf(file.path, dir = file.isDir))
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .header("Depth", "0")
            .build()
        http.newCall(req).execute().use { it.code == 207 }
    }.getOrDefault(false)

    private fun logRequest(method: String, code: Int, started: Long) {
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        Logger.getLogger("TwigWebDAV").info("$method HTTP $code after ${elapsed}ms")
    }

    // ---- internals ----

    private fun request(url: String): Request.Builder {
        val rb = Request.Builder().url(url)
        if (config.user.isNotEmpty()) {
            rb.header("Authorization", Credentials.basic(config.user, config.password))
        }
        return rb
    }

    /** Maps an internal path to a full URL; directory URLs end with '/' (for strict servers). */
    private fun urlOf(path: String, dir: Boolean = false): String {
        val base = config.baseUrl.trimEnd('/')
        val enc = path.trim('/').split('/').filter { it.isNotEmpty() }
            .joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val u = if (enc.isEmpty()) base else "$base/$enc"
        return if (dir) "$u/" else u
    }

    /** One Depth: 0 PROPFIND for the named resource. */
    override fun stat(path: String): XFile? = runCatching { statEntry(path) }.getOrNull()

    override fun findWriteEntries(directory: XFile, names: Set<String>): List<XFile> =
        names.mapNotNull { statEntry(join(directory.path, it), strict = true) }

    private fun statEntry(path: String, strict: Boolean = false): XFile? {
        val url = urlOf(path)
        val req = request(url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .header("Depth", "0")
            .build()
        return http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            if (resp.code != 207) throw FsException("PROPFIND failed: HTTP ${resp.code} @ $url")
            val bytes = resp.body?.bytes() ?: throw FsException("PROPFIND returned no body @ $url")
            val entries = parseMultistatus(bytes.inputStream(), path.substringBeforeLast('/', "").ifEmpty { "/" },
                selfPath = null, requireEntryProperties = strict)
            if (!strict) return entries.firstOrNull()?.copy(path = path)
            entries.singleOrNull()?.takeIf { it.path == path }
                ?: throw FsException("PROPFIND did not describe the requested entry @ $url")
        }
    }

    /** [selfPath] is the request's own URL path, whose entry is dropped (a listing must not contain the directory itself); null keeps everything. */
    private fun parseMultistatus(
        input: InputStream,
        dirPath: String,
        selfPath: String?,
        cacheSpace: Boolean = false,
        readScope: Boolean = false,
        requireEntryProperties: Boolean = false,
    ): List<XFile> {
        val doc = SafeXml.parse(input, namespaceAware = true)
        val selfNorm = selfPath?.trimEnd('/')

        val out = ArrayList<XFile>()
        var ownSpace: SpaceSample? = null
        val responses = doc.getElementsByTagNameNS(DAV_NS, "response")
        // Only the endpoint's own successful property may enable source-name interpretation.
        if (readScope && selfPath != null && dirPath == "/") {
            allSources = (0 until responses.length).any { i ->
                val response = responses.item(i) as Element
                val href = textOf(response, "href") ?: return@any false
                val path = runCatching { URI(href).path }.getOrNull() ?: return@any false
                if (path.trimEnd('/') != selfNorm) return@any false
                val stats = response.getElementsByTagNameNS(DAV_NS, "propstat")
                (0 until stats.length).any { j ->
                    val stat = stats.item(j) as Element
                    val values = stat.getElementsByTagNameNS(TwigDavSources.NAMESPACE, TwigDavSources.PROPERTY)
                    textOf(stat, "status")?.split(' ')?.getOrNull(1) == "200" &&
                        values.length == 1 && values.item(0).textContent.trim() == TwigDavSources.ALL
                }
            }
        }
        for (i in 0 until responses.length) {
            val resp = responses.item(i) as Element
            val hrefRaw = textOf(resp, "href") ?: continue
            // Some servers return full URLs; always take the path part and decode it
            val hrefPath = runCatching { URI(hrefRaw).path ?: hrefRaw }.getOrDefault(hrefRaw)
            val decoded = hrefPath.trimEnd('/')
            val own = selfNorm != null && decoded == selfNorm
            val entryPath = if (own) dirPath else join(dirPath, decoded.substringAfterLast('/'))
            if (cacheSpace) {
                val space = readSpace(resp)
                if (own) ownSpace = SpaceSample(space)
                else synchronized(spaces) {
                    if (space == null) spaces.remove(entryPath.trimEnd('/'))
                    else spaces[entryPath.trimEnd('/')] = SpaceSample(space)
                }
            }
            if (own) continue // Keep the self capacity, but omit the directory from its listing.

            val name = decoded.substringAfterLast('/')
            if (name.isEmpty()) continue
            if (requireEntryProperties) {
                val stats = resp.getElementsByTagNameNS(DAV_NS, "propstat")
                val hasType = (0 until stats.length).any { j ->
                    val stat = stats.item(j) as Element
                    textOf(stat, "status")?.split(' ')?.getOrNull(1) == "200" &&
                        stat.getElementsByTagNameNS(DAV_NS, "resourcetype").length > 0
                }
                if (!hasType) throw FsException("PROPFIND returned no resource type for $entryPath")
            }
            val isDir = resp.getElementsByTagNameNS(DAV_NS, "collection").length > 0
            val size = textOf(resp, "getcontentlength")?.toLongOrNull() ?: 0L
            val time = textOf(resp, "getlastmodified")?.let { parseHttpDate(it) } ?: 0L

            out.add(
                XFile(
                    scheme = scheme,
                    path = join(dirPath, name),
                    isDir = isDir,
                    size = if (isDir) 0L else size,
                    lastModified = time,
                ),
            )
        }
        // Keep the current mount's sample even when a large listing fills the bounded cache.
        ownSpace?.let { sample -> synchronized(spaces) { spaces[dirPath.trimEnd('/')] = sample } }
        out.sortWith(compareByDescending<XFile> { it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    private fun textOf(el: Element, tag: String): String? {
        val nodes = el.getElementsByTagNameNS(DAV_NS, tag)
        return if (nodes.length > 0) nodes.item(0).textContent?.trim() else null
    }

    private fun parseHttpDate(s: String): Long = runCatching {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(s)?.time ?: 0L
    }.getOrDefault(0L)

    private fun join(dir: String, name: String): String =
        if (dir.endsWith("/")) "$dir$name" else "$dir/$name"

    companion object {
        const val SCHEME = "dav"
        private const val DAV_NS = "DAV:"
        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:getlastmodified/>
              </d:prop>
            </d:propfind>
        """.trimIndent()
        private val SPACE_BODY = """
            <d:propfind xmlns:d="DAV:"><d:prop>
              <d:quota-available-bytes/><d:quota-used-bytes/>
            </d:prop></d:propfind>
        """.trimIndent()
        private val LIST_BODY = PROPFIND_BODY.replace("<d:resourcetype/>",
            "<d:resourcetype/><d:quota-available-bytes/><d:quota-used-bytes/>" +
                "<t:scope xmlns:t=\"${TwigDavSources.NAMESPACE}\"/>")
    }
}


private const val DAV_CHUNK = 8 * 1024 * 1024

/** Buffer one replayable part. Only a successful producer may request assembly. */
private class DavChunks(
    private val size: Long,
    private val send: (Int, ByteArray, Int) -> Unit,
) : OutputStream(), UploadProgress {
    override var onUpload: ((Long, Long) -> Unit)? = null
    private val buffer = ByteArray(DAV_CHUNK)
    private var used = 0
    private var received = 0L
    private var number = 1

    override fun write(value: Int) {
        if (received >= size) throw FsException("Excess WebDAV upload data")
        buffer[used++] = value.toByte()
        received++
        if (used == buffer.size) flushPart()
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        require(off >= 0 && len >= 0 && off <= bytes.size - len)
        if (len > size - received) throw FsException("Excess WebDAV upload data")
        var position = off
        while (position < off + len) {
            val count = minOf(buffer.size - used, off + len - position)
            bytes.copyInto(buffer, used, position, position + count)
            position += count
            used += count
            received += count
            if (used == buffer.size) flushPart()
        }
    }

    private fun flushPart() {
        send(number++, buffer, used)
        used = 0
    }

    fun finish() {
        if (received != size) throw FsException("Incomplete WebDAV upload")
        if (used > 0) flushPart()
    }
}
