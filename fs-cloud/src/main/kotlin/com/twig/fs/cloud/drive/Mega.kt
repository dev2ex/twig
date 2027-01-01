package com.twig.fs.cloud.drive

import com.twig.core.FileSystem
import com.twig.core.StagedUpload
import com.twig.core.UploadProgress
import com.twig.core.RandomSource
import com.twig.core.FixedLengthUpload
import com.twig.core.XFile
import com.twig.core.StorageSpace
import com.twig.core.StorageSpaceSource
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.*
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.params.KeyParameter
import javax.crypto.spec.*

private val megaHttp = OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build()
private val sequence = AtomicLong(System.currentTimeMillis())
private fun ByteArray.encode() = toByteString().base64Url().trimEnd('=')
private fun String.decode() = decodeBase64()?.toByteArray() ?: throw IOException("MEGA: invalid encoding")

private fun api(action: String, sid: String = "", vararg fields: Pair<String, Any>): JSONObject {
    val command = JSONObject().put("a", action)
    for ((key, value) in fields) command.put(key, value)
    val session = if (sid.isEmpty()) "" else "&sid=$sid"
    val request = Request.Builder().url("https://g.api.mega.co.nz/cs?id=${sequence.incrementAndGet()}$session")
        .post(JSONArray().put(command).toString().toRequestBody()).build()
    return megaHttp.newCall(request).execute().use {
        if (!it.isSuccessful) throw IOException("MEGA HTTP ${it.code}")
        val body = it.body!!.string().trim()
        val result = if (body.startsWith("[")) JSONArray(body).get(0) else body
        when {
            result is JSONObject -> result
            result == 0 && action in listOf("m", "a") -> JSONObject()
            else -> throw IOException(if (sid.isEmpty()) "MEGA $result" else "MEGA $result ($action)")
        }
    }
}

private fun aes(key: ByteArray, mode: String, operation: Int, iv: ByteArray? = null) =
    Cipher.getInstance("AES/$mode/NoPadding").apply {
        val secret = SecretKeySpec(key, "AES")
        if (iv == null) init(operation, secret) else init(operation, secret, IvParameterSpec(iv))
    }

private fun decrypt(key: ByteArray, data: String) = aes(key, "ECB", Cipher.DECRYPT_MODE).doFinal(data.decode())

private fun DataInputStream.mpi(): BigInteger {
    val bytes = ByteArray((readUnsignedShort() + 7) / 8)
    readFully(bytes)
    return BigInteger(1, bytes)
}

fun megaAccountName(session: String): String {
    val profile = api("ug", session.substringBefore('.'))
    val fullName = listOf("firstname", "lastname").mapNotNull { field ->
        profile.optString(field).decodeBase64()?.utf8()?.trim()?.takeIf { it.isNotEmpty() }
    }.joinToString(" ")
    return fullName.ifBlank { profile.optString("name").trim() }
}

fun megaLogin(email: String, password: String, otp: String): Pair<String, String> {
    val pre = api("us0", "", "user" to email)
    if (pre.getInt("v") != 2) throw IOException("MEGA: account version 2 required")
    val generator = PKCS5S2ParametersGenerator(SHA512Digest())
    generator.init(password.toByteArray(), pre.getString("s").decode(), 100000)
    val derived = (generator.generateDerivedParameters(256) as KeyParameter).key
    val fields = mutableListOf<Pair<String, Any>>("user" to email,
        "uh" to derived.copyOfRange(16, 32).encode(),
        "sek" to ByteArray(16).also { SecureRandom().nextBytes(it) }.encode())
    if (otp.isNotEmpty()) fields.add("mfa" to otp)
    val auth = api("us", "", *fields.toTypedArray())
    val master = decrypt(derived.copyOf(16), auth.getString("k"))
    val privateKey = DataInputStream(decrypt(master, auth.getString("privk")).inputStream())
    val modulus = privateKey.mpi() * privateKey.mpi()
    val exponent = privateKey.mpi()
    val encrypted = DataInputStream(auth.getString("csid").decode().inputStream()).mpi()
    val plain = encrypted.modPow(exponent, modulus).toByteArray()
    val start = if (plain.first() == 0.toByte()) 1 else 0
    val sid = plain.copyOfRange(start, start + 43).encode()
    val session = "$sid.${master.encode()}"
    return session to megaAccountName(session)
}

private data class MegaNode(val file: XFile, val handle: String, val key: ByteArray, val attributes: JSONObject = JSONObject())

class Mega(
    override val scheme: String,
    session: String,
    private val cache: File,
    private val fetchTree: () -> JSONArray = { api("f", session.substringBefore('.'), "c" to 1).getJSONArray("f") }
) : FileSystem, FixedLengthUpload, StorageSpaceSource, com.twig.core.ServerSideCopy, com.twig.core.RevisionCheckedMove {
    @Volatile private var space: StorageSpace? = null

    override fun knownStorageSpace(dir: XFile) = space.takeIf { dir.path == "/" }

    override fun storageSpace(dir: XFile): StorageSpace? {
        val quota = api("uq", sid, "strg" to 1)
        val total = quota.getLong("mstrg")
        val used = quota.getLong("cstrg")
        if (total <= 0 || used < 0) return null
        return StorageSpace((total - used).coerceAtLeast(0), used.coerceAtMost(total)).also { space = it }
    }

    private val sid = session.substringBefore('.')
    private val master = session.substringAfter('.').decode()
    override val displayName = "MEGA"
    override fun root() = XFile(scheme, "/", true)
    override fun resolve(path: String) = XFile(scheme, path, path == "/")

    private class Tree(val trash: String, val paths: Map<String, MegaNode>) : Map<String, MegaNode> by paths {
        fun node(path: String) = get(path) ?: throw FileNotFoundException(path)

        fun verified(file: XFile): MegaNode {
            val node = node(file.path)
            if (file.revision != null && file.revision != node.handle) throw IOException("MEGA source changed: ${file.path}")
            return node
        }

        fun destination(parent: String, name: String): String {
            require(name !in listOf("", ".", "..") && '/' !in name && '\u0000' !in name)
            if (!node(parent).file.isDir) throw IOException("MEGA: invalid parent")
            val path = parent.trimEnd('/') + "/" + name
            if (containsKey(path)) throw IOException("MEGA: duplicate path $path")
            return path
        }
    }

    private var snapshot: Tree? = null
    private var fetchedAt = 0L

    // Share the expensive account tree across thumbnail reads. Explicit root refresh
    // and destination checks always hit the server. Never cache a failed fetch.
    @Synchronized private fun nodes(fresh: Boolean = false): Tree {
        val cached = snapshot
        if (!fresh && cached != null && System.nanoTime() - fetchedAt < 15_000_000_000L) return cached
        snapshot = null
        val items = fetchTree()
        val children = (0 until items.length()).map { items.getJSONObject(it) }.groupBy { it.optString("p") }
        val root = children.values.flatten().first { it.getInt("t") == 2 }
        val result = mutableMapOf("/" to MegaNode(root(), root.getString("h"), byteArrayOf()))
        val queue = java.util.ArrayDeque<MegaNode>()
        queue.add(result.getValue("/"))
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (item in children[parent.handle].orEmpty()) {
                val dir = item.getInt("t") == 1
                val key = decrypt(master, item.getString("k").substringBefore('/').substringAfter(':'))
                val attributes = aes(contentKey(key), "CBC", Cipher.DECRYPT_MODE, ByteArray(16))
                    .doFinal(item.getString("a").decode()).toString(Charsets.UTF_8).trimEnd('\u0000')
                if (!attributes.startsWith("MEGA{")) throw IOException("MEGA: invalid attributes")
                val metadata = JSONObject(attributes.drop(4))
                val name = metadata.getString("n")
                if (name in listOf("", ".", "..") || '/' in name) throw IOException("MEGA: invalid name")
                val path = parent.file.path.trimEnd('/') + "/" + name
                val file = XFile(scheme, path, dir, item.optLong("s"), item.optLong("ts") * 1000, revision = item.getString("h"))
                val node = MegaNode(file, item.getString("h"), key, metadata)
                if (result.put(path, node) != null) throw IOException("MEGA: duplicate path $path")
                if (dir) queue.add(node)
            }
        }
        val trash = children.values.flatten().first { it.getInt("t") == 4 }
        return Tree(trash.getString("h"), result).also {
            snapshot = it
            fetchedAt = System.nanoTime()
        }
    }

    override fun list(dir: XFile): List<XFile> {
        val tree = nodes(fresh = dir.path == "/")
        if (tree[dir.path]?.file?.isDir != true) throw FileNotFoundException(dir.path)
        if (dir.path == "/") runCatching { storageSpace(dir) }
        return tree.values.map { it.file }.filter { it.path != "/" && it.parentPath == dir.path }
    }

    override fun prepareMove(file: XFile) = nodes(fresh = true).verified(file).file

    override fun stat(path: String) = nodes()[path]?.file
    override fun exists(file: XFile) = nodes(fresh = true)[file.path] != null

    private fun downloadNode(file: XFile): MegaNode {
        val node = (nodes().takeIf { file.path in it } ?: nodes(fresh = true)).verified(file)
        if (node.file.isDir) throw IOException("MEGA: directory")
        return node
    }

    private fun download(node: MegaNode) = MegaDownload(node.file.size, node.key, megaHttp) {
        api("g", sid, "g" to 1, "n" to node.handle, "ssl" to 2).getString("g")
    }

    override fun openInput(file: XFile): InputStream = download(downloadNode(file)).input()

    override fun randomAccessEfficient() = true

    override fun openRandom(file: XFile): RandomSource = download(downloadNode(file)).random()

    override fun openStreaming(file: XFile): RandomSource = download(downloadNode(file)).playback()

    private fun wrap(key: ByteArray) = aes(master, "ECB", Cipher.ENCRYPT_MODE).doFinal(key).encode()

    private fun attributes(key: ByteArray, metadata: JSONObject): String {
        val bytes = "MEGA$metadata".toByteArray()
        val padded = bytes.copyOf((bytes.size + 15) and -16)
        return aes(contentKey(key), "CBC", Cipher.ENCRYPT_MODE, ByteArray(16)).doFinal(padded).encode()
    }

    private fun mutate(action: String, vararg fields: Pair<String, Any>): JSONObject {
        try {
            return api(action, sid, *fields)
        } finally {
            synchronized(this) { snapshot = null }
            space = null
        }
    }

    private fun put(parent: String, name: String, key: ByteArray, handle: String, previous: String? = null,
        metadata: JSONObject = JSONObject()) {
        val node = JSONObject().put("h", handle).put("t", if (key.size == 16) 1 else 0)
            .put("a", attributes(key, metadata.put("n", name))).put("k", wrap(key))
        if (previous != null) node.put("ov", previous)
        val created = mutate("p", "t" to parent, "n" to JSONArray().put(node)).getJSONArray("f")
        if (created.length() != 1 || created.getJSONObject(0).optString("h").isBlank()) {
            throw IOException("MEGA: missing node")
        }
    }

    override fun mkdir(parent: XFile, name: String): XFile {
        val tree = nodes(fresh = true)
        val path = tree.destination(parent.path, name)
        put(tree.node(parent.path).handle, name, randomBytes(16), "xxxxxxxx")
        return XFile(scheme, path, true)
    }

    override fun delete(file: XFile) {
        require(file.path != "/")
        val tree = nodes(fresh = true)
        mutate("m", "n" to tree.verified(file).handle, "t" to tree.trash)
    }

    override fun rename(file: XFile, newName: String): XFile {
        require(file.path != "/")
        val tree = nodes(fresh = true)
        val node = tree.verified(file)
        if (newName == node.file.name) return node.file
        val path = tree.destination(file.parentPath, newName)
        val updated = attributes(node.key, JSONObject(node.attributes.toString()).put("n", newName))
        mutate("a", "n" to node.handle, "attr" to updated, "k" to wrap(node.key))
        return node.file.copy(path = path)
    }

    override fun copyToPartial(source: XFile, partial: XFile, offset: Long,
        checkCancelled: () -> Unit, onIndeterminate: () -> Unit, onBytes: (Long) -> Unit): Boolean {
        if (offset != 0L || source.isDir || source.scheme != scheme || partial.scheme != scheme) return false
        val tree = nodes(fresh = true)
        val original = tree.verified(source)
        if (original.file.isDir) return false
        tree.destination(partial.parentPath, partial.name)
        val parent = tree.node(partial.parentPath)
        checkCancelled()
        onIndeterminate()
        // A node handle can replace an upload handle in putnodes for an in-account copy.
        put(parent.handle, partial.name, original.key, original.handle,
            metadata = JSONObject(original.attributes.toString()))
        return true
    }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        require(src.path != "/")
        if (src.parentPath == destDir.path) {
            rename(src, newName)
            return true
        }
        if (newName != src.name) return false
        if (destDir.path == src.path || destDir.path.startsWith(src.path + "/")) {
            throw IOException("MEGA: recursive move")
        }
        val tree = nodes(fresh = true)
        tree.destination(destDir.path, newName)
        mutate("m", "n" to tree.verified(src).handle, "t" to tree.node(destDir.path).handle)
        return true
    }

    override fun openOutput(file: XFile, append: Boolean): OutputStream {
        require(!append && file.path != "/")
        val temp = File.createTempFile("mega", ".tmp", cache)
        return StagedUpload(temp) { staged, progress ->
            uploadFile(file, staged.length(), progress) { out -> staged.inputStream().use { it.copyTo(out) } }
        }
    }

    override fun upload(file: XFile, size: Long, write: (OutputStream) -> Unit) =
        uploadFile(file, size, null, write)

    private fun uploadFile(file: XFile, size: Long, progress: ((Long) -> Unit)?, write: (OutputStream) -> Unit) {
        require(size >= 0 && file.path != "/")
        val tree = nodes(fresh = true)
        val parent = tree.node(file.parentPath)
        val previous = tree[file.path]
        if (previous == null) tree.destination(file.parentPath, file.name)
        else if (previous.file.isDir) throw IOException("MEGA: directory")
        val url = api("u", sid, "s" to size, "ssl" to 2).getString("p")
        if (!url.startsWith("https://")) throw IOException("MEGA: HTTPS required")
        lateinit var output: MegaOutput
        output = MegaOutput(size) { offset, bytes, length ->
            val request = Request.Builder().url("$url/$offset").post(
                bytes.toRequestBody(null, 0, length).metered(offset, progress ?: output.onUpload?.let { report ->
                    { position -> report(position, size) }
                })).build()
            sendMegaChunk(request, megaHttp)
        }
        write(output)
        val (handle, key) = output.finish()
        val current = nodes(fresh = true)
        if (current.node(file.parentPath).handle != parent.handle || current[file.path]?.handle != previous?.handle) {
            throw IOException("MEGA: destination changed")
        }
        put(parent.handle, file.name, key, handle, previous?.handle)
    }
}

// Only the private upload URL and the exact same encrypted offset are replayable.
// Publishing the node is a separate mutation and must never be replayed.
internal fun sendMegaChunk(request: Request, http: OkHttpClient, wait: (Int, String?) -> Unit = ::backoff): ByteArray {
    for (attempt in 0..3) {
        val response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            if (attempt == 3 || Thread.currentThread().isInterrupted) throw e
            wait(attempt, null)
            continue
        }
        response.use {
            if (it.isSuccessful) return it.body!!.bytes()
            if (attempt == 3 || it.code != 429 && it.code !in 500..599) throw IOException("MEGA HTTP ${it.code}")
            wait(attempt, it.header("Retry-After"))
        }
    }
    throw IOException("MEGA upload retry limit reached")
}

private fun contentKey(key: ByteArray): ByteArray {
    if (key.size == 16) return key
    require(key.size == 32)
    return ByteArray(16) { (key[it].toInt() xor key[it + 16].toInt()).toByte() }
}

/** A short-lived download URL belongs to one open node, including all of its seeks. */
internal class MegaDownload(
    private val size: Long,
    private val key: ByteArray,
    private val http: OkHttpClient,
    private val link: () -> String,
) {
    private var url: String? = null

    private fun encrypted(start: Long, end: Long): InputStream {
        val reuse = url != null
        for (attempt in 0..1) {
            val base = url ?: link().also {
                if (!it.startsWith("https://")) throw IOException("MEGA: HTTPS required")
                url = it
            }
            val request = Request.Builder().url("$base/$start-$end").header("Accept-Encoding", "identity").build()
            val response = http.readWithBackoff(request)
            if (reuse && attempt == 0 && response.code in listOf(401, 403, 404, 410)) {
                response.close()
                url = null
            } else {
                val body = response.body!!
                val length = body.contentLength()
                val range = response.header("Content-Range")
                if (response.code !in setOf(200, 206) || (length >= 0 && length != end - start + 1) ||
                    (range != null && range != "bytes $start-$end/$size")) {
                    response.close()
                    throw IOException("MEGA HTTP ${response.code}: invalid download range")
                }
                return body.byteStream()
            }
        }
        throw IOException("MEGA: expired link")
    }

    private fun decryptAt(start: Long): Cipher {
        // The high half is the file nonce. The low half counts 16-byte blocks, big-endian.
        val iv = java.nio.ByteBuffer.allocate(16).put(key, 16, 8).putLong(start / 16).array()
        return aes(contentKey(key), "CTR", Cipher.DECRYPT_MODE, iv)
    }

    fun input(): InputStream {
        if (size == 0L) return ByteArrayInputStream(byteArrayOf())
        val cipher = decryptAt(0)
        return MegaInput(CipherInputStream(encrypted(0, size - 1), cipher), key, size)
    }

    fun playback(): RandomSource = object : RandomSource {
        private var stream: InputStream? = null
        private var cursor = 0L
        private var closed = false

        override fun length() = size

        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("Source is closed")
            require(position >= 0 && offset >= 0 && length >= 0 && offset <= buffer.size - length)
            if (length == 0) return 0
            if (position >= size) return -1
            if (stream == null || cursor != position) {
                release()
                val start = position - position % 16
                val input = if (position == 0L) input()
                    else CipherInputStream(encrypted(start, size - 1), decryptAt(start))
                stream = input
                cursor = start
            }
            try {
                while (cursor < position) {
                    if (stream!!.read() < 0) throw IOException("MEGA: truncated seek")
                    cursor++
                }
                val count = stream!!.read(buffer, offset, length)
                if (count < 0 && cursor < size) throw IOException("MEGA: truncated stream")
                if (count > 0) cursor += count
                return count
            } catch (e: IOException) {
                release()
                throw e
            }
        }

        private fun release() {
            val previous = stream
            stream = null
            previous?.close()
        }

        @Synchronized override fun close() {
            closed = true
            release()
        }
    }

    fun random(): RandomSource = object : RandomSource {
        private var page = ByteArray(0)
        private var begin = 0L
        private var end = 0L
        private var window = 64 * 1024
        private var closed = false
        private var verifier: MegaVerifier? = null

        override fun length() = size

        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("Source is closed")
            require(position >= 0 && offset >= 0 && length >= 0 && offset <= buffer.size - length)
            if (length == 0) return 0
            if (position >= size) return -1
            if (position !in begin until end) load(position)
            val count = minOf(length.toLong(), end - position).toInt()
            val from = (position - begin).toInt()
            page.copyInto(buffer, offset, from, from + count)
            return count
        }

        private fun load(position: Long) {
            // Preserve MAC verification for uninterrupted reads starting at zero.
            // A disjoint range alone cannot authenticate the file-wide MAC.
            if (position == 0L) verifier = MegaVerifier(key)
            else if (position != end) verifier = null
            val check = verifier
            window = check?.nextSize() ?: if (position == end && end > 0)
                minOf(1024 * 1024, window * 2) else 64 * 1024
            val start = position - position % 16
            val count = minOf(size - start, window.toLong()).toInt()
            val next = start + count
            val cipher = decryptAt(start)
            // Drop the old window before filling so a failed read cannot expose partial bytes.
            begin = 0
            end = 0
            val padded = (count + 15) and -16
            if (page.size < padded) page = ByteArray(padded)
            encrypted(start, next - 1).use { DataInputStream(it).readFully(page, 0, count) }
            if (cipher.doFinal(page, 0, count, page, 0) != count) throw IOException("MEGA: short range")
            check?.verify(page, count, next == size)
            begin = start
            end = next
        }

        @Synchronized override fun close() {
            closed = true
            page = ByteArray(0)
            verifier = null
        }
    }
}

// MEGA authenticates growing chunks (128 KiB through 1 MiB), then folds their MACs.
private class MegaVerifier(key: ByteArray) {
    private val verifier = MegaMac(contentKey(key), key.copyOfRange(16, 24))
    private val expected = key.copyOfRange(24, 32)
    private var chunkSize = 0

    fun nextSize() = minOf(1024 * 1024, chunkSize + 128 * 1024)

    fun verify(chunk: ByteArray, length: Int, last: Boolean) {
        chunkSize = nextSize()
        verifier.update(chunk, length)
        if (last && !java.security.MessageDigest.isEqual(expected, verifier.digest())) {
            throw IOException("MEGA: MAC mismatch")
        }
    }
}

internal class MegaInput(private val source: InputStream, key: ByteArray, private var remaining: Long) : InputStream() {
    private val verifier = MegaVerifier(key)
    private val chunk = ByteArray(1024 * 1024)
    private var position = 0
    private var limit = 0

    private fun availableChunk(): Boolean {
        if (position < limit) return true
        if (remaining == 0L) return false
        limit = minOf(remaining, verifier.nextSize().toLong()).toInt()
        DataInputStream(source).readFully(chunk, 0, limit)
        remaining -= limit
        position = limit
        verifier.verify(chunk, limit, remaining == 0L)
        position = 0
        return true
    }

    override fun read() = if (availableChunk()) chunk[position++].toInt() and 255 else -1

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!availableChunk()) return -1
        val count = minOf(length, limit - position)
        chunk.copyInto(buffer, offset, position, position + count)
        position += count
        return count
    }

    override fun close() = source.close()
}

private fun randomBytes(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }

private class MegaMac(secret: ByteArray, private val nonce: ByteArray) {
    private val cipher = aes(secret, "CBC", Cipher.ENCRYPT_MODE, ByteArray(16))
    private val aggregate = ByteArray(16)

    fun update(chunk: ByteArray, length: Int) {
        val padded = (length + 15) and -16
        chunk.fill(0, length, padded)
        val initial = chunk.copyOfRange(0, 16)
        for (i in initial.indices) chunk[i] = (chunk[i].toInt() xor nonce[i % 8].toInt()).toByte()
        val mac = cipher.doFinal(chunk, 0, padded)
        initial.copyInto(chunk)
        val block = ByteArray(16) { (mac[mac.size - 16 + it].toInt() xor aggregate[it].toInt()).toByte() }
        cipher.doFinal(block, 0, 16, aggregate)
    }

    fun digest() = ByteArray(8) {
        val index = it + (it / 4) * 4
        (aggregate[index].toInt() xor aggregate[index + 4].toInt()).toByte()
    }
}

private const val MAX_UPLOAD_BATCH = 8 * 1024 * 1024

internal class MegaOutput(
    private val size: Long,
    private val send: (Long, ByteArray, Int) -> ByteArray
) : OutputStream(), UploadProgress {
    override var onUpload: ((Long, Long) -> Unit)? = null
    private val secret = randomBytes(16)
    private val nonce = randomBytes(8)
    private val mac = MegaMac(secret, nonce)
    private val cipher = aes(secret, "CTR", Cipher.ENCRYPT_MODE, nonce.copyOf(16))
    // MAC boundaries are fixed by MEGA. The HTTP request can carry multiple complete chunks.
    // The last MAC pads its input to a full AES block, even for a one-byte file.
    private val buffer = ByteArray((minOf(size, 1024L * 1024).toInt() + 15) and -16)
    private val batch = ByteArray(minOf(size, MAX_UPLOAD_BATCH.toLong()).toInt())
    private var limit = 128 * 1024
    private var used = 0
    private var pending = 0
    private var offset = 0L
    private var handle: String? = null

    override fun write(value: Int) {
        if (size - offset - pending <= used) throw IOException("MEGA: excess data")
        buffer[used++] = value.toByte()
        if (used == limit || offset + pending + used == size) encryptChunk()
    }

    override fun write(bytes: ByteArray, off: Int, len: Int) {
        require(off >= 0 && len >= 0 && off <= bytes.size - len)
        if (len > size - offset - pending - used) throw IOException("MEGA: excess data")
        var copied = 0
        while (copied < len) {
            val count = minOf(limit - used, len - copied)
            bytes.copyInto(buffer, used, off + copied, off + copied + count)
            used += count
            copied += count
            if (used == limit || offset + pending + used == size) encryptChunk()
        }
    }

    private fun encryptChunk() {
        val last = offset + pending + used == size
        mac.update(buffer, used)
        val written = if (last) {
            cipher.doFinal(buffer, 0, used, batch, pending)
        } else {
            cipher.update(buffer, 0, used, batch, pending)
        }
        if (written != used) throw IOException("MEGA: incomplete encrypted chunk")
        pending += written
        used = 0
        limit = minOf(1024 * 1024, limit + 128 * 1024)
        val next = minOf(size - offset - pending, limit.toLong())
        if (last || next > batch.size - pending) sendBatch(last)
    }

    private fun sendBatch(last: Boolean) {
        val response = send(offset, batch, pending)
        if (last && response.size == 36) {
            // Legacy upload servers return an already encoded handle.
            val token = response.toString(Charsets.US_ASCII)
            handle = if (token.matches(Regex("[A-Za-z0-9_-]{36}"))) token else response.encode()
        } else if (last || response.isNotEmpty()) {
            throw IOException("MEGA: invalid upload response")
        }
        offset += pending
        pending = 0
    }

    fun finish(): Pair<String, ByteArray> {
        if (size == 0L && handle == null) sendBatch(last = true)
        val completion = handle ?: throw EOFException("MEGA: incomplete upload")
        val tail = nonce + mac.digest()
        val head = ByteArray(16) { (secret[it].toInt() xor tail[it].toInt()).toByte() }
        return completion to (head + tail)
    }
}
