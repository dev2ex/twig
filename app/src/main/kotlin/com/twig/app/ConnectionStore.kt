package com.twig.app

import android.content.Context
import com.twig.app.secure.Secrets
import com.twig.app.index.FileIndexSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object DavCloud {
    const val DOMAIN = "nextcloud"

    fun serverRoot(input: String): String? {
        val url = input.trim().toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || "remote.php" in url.pathSegments
        ) return null
        return url.toString().trimEnd('/')
    }

    fun endpoint(host: String, user: String): String {
        require(validUser(user))
        return requireNotNull(serverRoot(host)?.toHttpUrlOrNull()).newBuilder()
            .addPathSegments("remote.php/dav/files").addPathSegment(user).build().toString()
    }

    fun validUser(user: String) = user.isNotBlank() && user != "." && user != ".." &&
        '/' !in user && '\\' !in user
}

/** A saved remote connection (FTP / SMB / SFTP / WebDAV / S3 / Jellyfin / Emby). */
data class SavedConnection(
    val type: String,            // "ftp" | "smb" | "sftp" | "webdav" | "s3" | "jellyfin" | "emby"
    val host: String,            // full URL for webdav / s3 / jellyfin / emby (s3 is endpoint)
    val port: Int = 21,
    /**
     * **Where a connection is rooted** — one field for every type, because "which share /
     * bucket" and "which directory inside it" are one question:
     * - SMB: `Public`, `Public/Photos`, or empty = list every share on the server;
     * - S3: `bucket`, `bucket/prefix`, or empty = list every bucket;
     * - FTP / SFTP: a directory (`pub/photos`), empty = the server root;
     * - WebDAV needs nothing here — its [host] is a full URL, so a path written into
     *   that URL already roots the connection.
     *
     * It is part of [label], so the same server saved at two directories is two
     * connections (they must not share a scheme, or one would reuse the other's root).
     * The field keeps the name `share` for the sake of already-stored configs.
     */
    val share: String = "",
    val user: String = "",
    val password: String = "",
    val domain: String = "",
    /** User-defined display name (nullable); when set, shown in the tree. */
    val name: String = "",
    /** SFTP private key file path (nullable); non-empty means key auth, password acts as passphrase. */
    val keyPath: String = "",
    /**
     * SFTP remembered host key fingerprint (TOFU, see `SftpFileSystem.hostKeyVerifier`).
     * Empty = never connected; filled on first successful connect, after which a change is rejected.
     * When the user confirms the server really did rotate its key, clear this via the server's
     * long-press menu's "Forget host key".
     */
    val hostKey: String = "",
    /** S3 region; needed for signing, a wrong value gets rejected by the server (the error message names the correct one). */
    val region: String = "us-east-1",
    /**
     * S3 addressing style: true = `endpoint/bucket/key` (typical for self-hosted MinIO),
     * false = `bucket.endpoint/key` (AWS canonical).
     */
    val pathStyle: Boolean = true,
    /**
     * Jellyfin / Emby API key (the kind generated in the server's admin backend). Non-empty
     * authenticates with it instead of user/password; in that case [user] is only used to
     * locate an identity in the server's user list — "Continue watching" and playback
     * progress are per-user, and the API key itself does not carry one.
     */
    val apiKey: String = "",
    /**
     * Jellyfin / Emby access token obtained from the last login, to skip logging in again
     * every connection. When it expires (server restart / session revoke), `JellyfinFileSystem`
     * automatically re-authenticates on receiving a 401 and writes it back.
     */
    val token: String = "",
    /** Jellyfin / Emby userId resolved on the last login, to skip a `/Users` round-trip. */
    val userId: String = "",
    /** Explicit legacy SMB1 connection; the default backend remains libsmb2 (SMB2/3). */
    val smb1: Boolean = false,
    val nfsVersion: Int = 3,
    val nfsUid: Int = 65534,
    val nfsGid: Int = 65534,
    /** Independent of [port], which early NFS records saved as the unused FTP default. */
    val nfsPort: Int = 2049,
    val accountName: String = "",
) {
    /** Whether it is a media server (Jellyfin / Emby): these two types behave identically everywhere, judgement centralised here. */
    fun isMediaServer(): Boolean = type == "jellyfin" || type == "emby"

    // Keep identity/backup formatting available even when the backend is not compiled in.
    private fun nfsAuthority(): String {
        val address = if (':' in host) "[$host]" else host
        return if (nfsPort == 2049) address else "$address:$nfsPort"
    }

    /** Unique identifier for deduplication and persistence keys; for display use [displayLabel]. */
    fun label(): String = when (type) {
        "nfs" -> "nfs://${nfsAuthority()}/${share.trim('/')}?version=$nfsVersion&uid=$nfsUid&gid=$nfsGid"
        "smb" -> "smb://$host/$share"
        "sftp" -> "sftp://${user.ifEmpty { "root" }}@$host:$port" + rootSuffix()
        "webdav" -> host
        "cloud" -> if (isDavCloud || domain in listOf("dropbox", "onedrive", "mega", "mediafire")) "cloud://$domain/$host/$user" else "cloud://$host"
        // Different buckets on the same endpoint are independent connections, the bucket name must be in the identifier
        "s3" -> "s3://${host.substringAfter("://").trimEnd('/')}/$share"
        // Different users on the same server see entirely different "Continue watching", so they are independent connections
        "jellyfin", "emby" -> "$type://${user.ifEmpty { "-" }}@${host.substringAfter("://").trimEnd('/')}"
        else -> "ftp://${user.ifEmpty { "anonymous" }}@$host:$port" + rootSuffix()
    }

    /** `/sub/dir` when the connection is rooted below the top, otherwise nothing. */
    internal val displayScheme: String
        get() = if (type == "cloud") domain.ifEmpty { "google-drive" } else type

    internal fun sourceName(): String = when (displayScheme) {
        "google-drive" -> "Google Drive"
        "onedrive" -> "OneDrive"
        "dropbox" -> "Dropbox"
        "mega" -> "MEGA"
        "mediafire" -> "MediaFire"
        "nextcloud" -> "Nextcloud"
        "owncloud" -> "ownCloud"
        else -> type
    }

    internal val isDavCloud: Boolean
        get() = type == "cloud" && (domain == DavCloud.DOMAIN || domain == "owncloud")

    private fun rootSuffix(): String = if (share.isEmpty()) "" else "/${share.trim('/')}"

    /** Name shown in the tree: custom name preferred, otherwise [label]. */
    fun displayLabel(): String = name.ifEmpty { cloudName() ?: label() }

    private fun cloudName(): String? =
        if (isDavCloud) "$user@${host.substringAfter("://")}"
        else if (type == "cloud" && domain == "mediafire") accountName.ifBlank { "MediaFire · $host" }
        else if (type == "cloud" && domain == "mega") accountName.ifBlank { "MEGA · $host" }
        else if (type == "cloud" && domain == "onedrive") accountName.ifBlank { "OneDrive" }
        else if (type == "cloud" && domain.isEmpty()) accountName.ifBlank { host }
        else if (type == "cloud" && domain == "dropbox") accountName.ifBlank { "Dropbox" } else null

    /**
     * Short server name used in the path bar / recent locations: custom name preferred,
     * otherwise only the address itself — these places already have a type prefix in
     * front (`sftp://…`), so repeating [label]'s scheme header would be redundant.
     */
    fun shortLabel(): String = name.ifEmpty { rawShortLabel() }

    /**
     * Same as [shortLabel] but always returns the real address regardless of custom alias —
     * used in "path" rather than "name" contexts (e.g. the full path under a favourite row,
     * "show the two directories' paths" in a saved comparison): a path should be a directly
     * locatable raw address, and the alias belongs on the name side; mixing the two means
     * you can't tell which server a given line points at.
     */
    fun rawShortLabel(): String = cloudName() ?: when (type) {
        "nfs" -> "${nfsAuthority()}/${share.trim('/')}"
        "smb" -> if (share.isEmpty()) host else "$host/$share"
        "webdav" -> host.substringAfter("://").trimEnd('/')
        "s3" -> host.substringAfter("://").trimEnd('/') + if (share.isEmpty()) "" else "/$share"
        "jellyfin", "emby" -> host.substringAfter("://").trimEnd('/')
        "sftp" -> (if (port == 22) host else "$host:$port") + rootSuffix()
        else -> (if (port == 21) host else "$host:$port") + rootSuffix()
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("type", type); put("host", host); put("port", port)
        put("share", share); put("user", user); put("password", password); put("domain", domain)
        put("name", name); put("keyPath", keyPath); put("hostKey", hostKey)
        put("region", region); put("pathStyle", pathStyle)
        if (accountName.isNotEmpty()) put("accountName", accountName)
        put("apiKey", apiKey); put("token", token); put("userId", userId)
        put("smb1", smb1)
        if (type == "nfs") {
            put("nfsVersion", nfsVersion); put("nfsUid", nfsUid); put("nfsGid", nfsGid)
            put("nfsPort", nfsPort)
        }
    }

    companion object {
        fun fromJson(o: JSONObject) = SavedConnection(
            type = o.getString("type"),
            host = o.getString("host"),
            port = o.optInt("port", 21),
            share = o.optString("share", ""),
            user = o.optString("user", ""),
            password = o.optString("password", ""),
            // Preserve the historical default for older records without a domain field.
            domain = o.optString("domain", "WORKGROUP"),
            name = o.optString("name", ""),
            keyPath = o.optString("keyPath", ""),
            hostKey = o.optString("hostKey", ""),
            region = o.optString("region", "us-east-1"),
            pathStyle = o.optBoolean("pathStyle", true),
            apiKey = o.optString("apiKey", ""),
            token = o.optString("token", ""),
            accountName = o.optString("accountName", ""),
            userId = o.optString("userId", ""),
            smb1 = o.optBoolean("smb1", false),
            nfsVersion = o.optInt("nfsVersion", 3),
            nfsUid = o.optInt("nfsUid", 65534),
            nfsGid = o.optInt("nfsGid", 65534),
            nfsPort = o.optInt("nfsPort", 2049),
        )
    }
}

/**
 * Persistence for saved connections (SharedPreferences + JSON).
 *
 * **Password / apiKey / token are encrypted via [Secrets] before going to disk**;
 * [SavedConnection] in memory is always plaintext. The encryption hooks sit on the single
 * [all] / [persist] read-write pair, so callers (the connection dialog, Jellyfin writing
 * back a token, SFTP remembering a host key) don't change at all.
 *
 * [SavedConnection.toJson] deliberately stays plaintext — it is also the serialisation
 * path for exported backups, and those need plaintext (the local ciphertext was encrypted
 * with a Keystore key that simply cannot be decrypted on another device).
 */
object ConnectionStore {
    const val FILE = "twig_connections"
    private const val KEY = "list"
    private const val INDEX_PENDING_REMOVAL = "index_pending_removal"
    private val indexRevisions = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal fun indexRevision(label: String): Long = indexRevisions[label] ?: 0L

    /** Access-changing edits invalidate cached observations without changing source identity. */
    internal fun indexAccess(conn: SavedConnection): SavedConnection = conn.copy(
        name = "", hostKey = "", token = "", userId = "",
    )

    @Synchronized internal fun indexConnectionCurrent(ctx: Context, conn: SavedConnection): Boolean {
        val current = all(ctx).firstOrNull { it.label() == conn.label() } ?: return false
        return indexAccess(current) == indexAccess(conn) && current.hostKey == conn.hostKey
    }

    @Synchronized internal fun pendingIndexRemovals(ctx: Context): Set<FileIndexSource> {
        return sp(ctx).getStringSet(INDEX_PENDING_REMOVAL, emptySet())!!.mapNotNullTo(HashSet()) {
            runCatching { FileIndexSource.stored(it) }.getOrNull()
        }
    }

    @Synchronized internal fun indexRemoved(ctx: Context, source: FileIndexSource) {
        val pending = sp(ctx).getStringSet(INDEX_PENDING_REMOVAL, emptySet())!!.toMutableSet()
        if (pending.remove(source.id)) sp(ctx).edit().putStringSet(INDEX_PENDING_REMOVAL, pending).apply()
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * For persisting: replace sensitive fields with ciphertext. When no key is available
     * ([Secrets.KeyUnavailable] — locked, or the keystore is down) a field keeps what is
     * already on disk for this connection ([stored]); a value with nothing stored is not
     * saved at all rather than saved in the clear.
     */
    private fun SavedConnection.sealed(ctx: Context, stored: SavedConnection?) = copy(
        password = seal(ctx, password, stored?.password),
        apiKey = seal(ctx, apiKey, stored?.apiKey),
        token = seal(ctx, token, stored?.token),
    )

    private fun seal(ctx: Context, plain: String, stored: String?): String =
        try {
            Secrets.enc(ctx, plain)
        } catch (e: Secrets.KeyUnavailable) {
            stored.orEmpty()
        }

    /** The table exactly as stored (sensitive fields still sealed), keyed by label. */
    private fun storedByLabel(ctx: Context): Map<String, SavedConnection> {
        val raw = sp(ctx).getString(KEY, null) ?: return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { SavedConnection.fromJson(arr.getJSONObject(it)) }
                .associateBy { it.label() }
        }.getOrDefault(emptyMap())
    }

    /** For reading back: restore sensitive fields to plaintext (old plaintext without the `enc1:` prefix passes through unchanged). */
    private fun SavedConnection.opened(ctx: Context) = copy(
        password = Secrets.dec(ctx, password),
        apiKey = Secrets.dec(ctx, apiKey),
        token = Secrets.dec(ctx, token),
    )

    fun all(ctx: Context): List<SavedConnection> {
        val raw = sp(ctx).getString(KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { SavedConnection.fromJson(arr.getJSONObject(it)).opened(ctx) }
        }.getOrDefault(emptyList())
    }

    /** A late refresh must never recreate a removed account or replace a newer authorization. */
    @Synchronized
    internal fun rotateOneDriveToken(ctx: Context, label: String, previous: String, next: String) {
        val current = all(ctx).firstOrNull { it.label() == label } ?: return
        if (current.type != "cloud" || current.domain != "onedrive" || current.apiKey != previous) return
        save(ctx, current.copy(apiKey = next))
    }

    /**
     * Save (dedup by [SavedConnection.label]; the latter overwrites).
     *
     * ★ **An existing entry keeps its slot in the list** — the stored order is the order
     * the sidebar shows servers in, and this method is also called from background writes
     * the user never asked for (SFTP recording a host key, Jellyfin writing back a token
     * on first connect). Appending instead of replacing in place made simply expanding a
     * server jump it to the bottom of its group, which was most visible right after
     * importing a backup — the backup strips `hostKey` / `token`, so the first expansion
     * of every server rewrote it and reshuffled the whole list.
     */
    @Synchronized
    fun save(ctx: Context, conn: SavedConnection) {
        val list = all(ctx).toMutableList()
        val at = list.indexOfFirst { it.label() == conn.label() }
        if (at >= 0) list[at] = conn else list += conn
        persist(ctx, list)
    }

    /**
     * Replace [old] with [conn] **in place** (used when editing a server): editing may
     * change the label — host, port, root directory are all part of it — so this cannot go
     * through [save], which matches on the new label and would append. Any other entry
     * that collides with the new label is dropped, and when [old] is gone the connection
     * is simply appended.
     */
    @Synchronized
    fun replace(ctx: Context, old: SavedConnection, conn: SavedConnection) {
        val list = all(ctx).toMutableList()
        val at = list.indexOfFirst { it.label() == old.label() }
        if (at < 0) {
            save(ctx, conn)
            return
        }
        // A token can rotate while the connection name dialog is open.
        val replacement = if (old.type == "cloud" && old.domain == "onedrive" && conn == old.copy(name = conn.name))
            list[at].copy(name = conn.name) else conn
        list[at] = replacement
        // A collision can only be with a *different* slot: the edited one now holds conn itself.
        list.removeAll { it !== replacement && it.label() == replacement.label() }
        persist(ctx, list)
    }

    @Synchronized
    fun remove(ctx: Context, conn: SavedConnection) {
        persist(ctx, all(ctx).filter { it.label() != conn.label() })
    }

    @Synchronized
    fun reorder(ctx: Context, labels: List<String>) =
        reorderSavedItems(sp(ctx), KEY, labels) { SavedConnection.fromJson(it).label() }

    /** Replace the whole table (used by backup import): the caller passes plaintext, which is uniformly encrypted before persisting. */
    @Synchronized
    fun replaceAll(ctx: Context, list: List<SavedConnection>) = persist(ctx, list, resetIndexes = true)

    private fun persist(ctx: Context, list: List<SavedConnection>, resetIndexes: Boolean = false) {
        val arr = JSONArray()
        val stored = storedByLabel(ctx)
        // Compare access in memory; sealed ciphertext may change on every write.
        val before = stored.mapValues { it.value.opened(ctx) }
        val retired = HashSet<String>()
        for (conn in list) {
            val old = before[conn.label()]
            val sameTrust = old != null && (old.hostKey.isEmpty() || old.hostKey == conn.hostKey)
            if (resetIndexes || old != null && (indexAccess(old) != indexAccess(conn) || !sameTrust)) retired += conn.label()
            arr.put(conn.sealed(ctx, stored[conn.label()]).toJson())
        }
        val labels = list.mapTo(HashSet()) { it.label() }
        retired += before.keys - labels
        retired.forEach { label -> indexRevisions.merge(label, 1L, Long::plus) }
        val sources = retired.map { FileIndexSource.connection(it) }
        val pending = sp(ctx).getStringSet(INDEX_PENDING_REMOVAL, emptySet())!!.toMutableSet()
        pending.addAll(sources.map { it.id })
        // Revoke in-flight observers before publishing changed access configuration.
        runCatching { com.twig.app.index.FileIndexes.retireSources(ctx, sources) }
            .onFailure { android.util.Log.w("twig-index", "Could not schedule retired index removal", it) }
        sp(ctx).edit().putString(KEY, arr.toString()).putStringSet(INDEX_PENDING_REMOVAL, pending).apply()
    }
}
