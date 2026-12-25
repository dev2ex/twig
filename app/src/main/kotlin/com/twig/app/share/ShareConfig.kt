package com.twig.app.share

import android.content.Context
import android.os.Build
import com.twig.app.Connections
import com.twig.app.ConnectionStore
import com.twig.core.FsRegistry
import org.json.JSONObject

/**
 * Sharing scope: either the whole [FsRegistry] or a single directory.
 */
sealed class ShareScope {

    /**
     * All sources: the URL top level is each registered FileSystem, and
     * their directory trees hang below. This is the interesting part of
     * the feature — a browser on the computer can download files straight
     * from SMB, or even from inside an archive, because to the server they
     * are all just `openInput()`.
     */
    object AllSources : ShareScope()

    /**
     * A single directory.
     *
     * [connLabel] is the label of the saved connection that corresponds to
     * this scheme (empty for sources that have no connection, such as
     * local / archives). The scheme is computed deterministically from the
     * label by [Connections.schemeOf] and stays the same across restarts,
     * but the **registration** does not auto-restore — storing the label
     * lets the service rebuild the connection itself on a cold start (see
     * [ShareRoot.ensureReady]), without making the user first expand the
     * server manually in the tree.
     */
    data class Dir(
        val scheme: String,
        val path: String,
        val label: String,
        val connLabel: String = "",
    ) : ShareScope()
}

/**
 * The configuration of one WiFi share session.
 *
 * **Read-only by default**: spreading the device's files across the LAN
 * deserves a conservative default; writes require the user to opt in
 * explicitly.
 */
data class ShareConfig(
    val scope: ShareScope,
    val readOnly: Boolean = true,
    val port: Int = DEFAULT_PORT,
    val user: String = "",
    val password: String = "",
    /** Name reported in device discovery; empty falls back to the model name. */
    val deviceName: String = "",
    val lan: Boolean = true,
    val saf: Boolean = false,
    val safReadOnly: Boolean = true,
) {
    /** Empty password = no protection (anyone on the LAN can reach it); non-empty requires Basic auth. */
    val needsAuth: Boolean get() = password.isNotEmpty()

    /** Empty username is allowed (only the password is checked), but WebDAV clients always need to provide a username, so default to "twig". */
    val authUser: String get() = user.ifEmpty { "twig" }

    fun nameOrModel(): String = deviceName.ifEmpty { Build.MODEL ?: "Android" }

    companion object {
        const val DEFAULT_PORT = 8080
    }
}

/**
 * Persistence of share configuration (SharedPreferences + JSON).
 *
 * A separate store rather than seven or eight flat keys in
 * [com.twig.app.Prefs]: the share feature reads and writes this set as a
 * unit, and splitting it would just mean more key names to keep in sync
 * (same reasoning as `compare_options` storing its whole block as one
 * JSON blob).
 */
object ShareStore {
    const val FILE = "twig_share"
    private const val KEY = "config"
    private const val KEY_SEGMENTS = "volsegs"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context): ShareConfig {
        val raw = sp(ctx).getString(KEY, null) ?: return ShareConfig(ShareScope.AllSources)
        return runCatching {
            val o = JSONObject(raw)
            val scope = if (o.optBoolean("all", true)) {
                ShareScope.AllSources
            } else {
                ShareScope.Dir(
                    scheme = o.optString("scheme"),
                    path = o.optString("path"),
                    label = o.optString("label"),
                    connLabel = o.optString("conn"),
                )
            }
            ShareConfig(
                scope = scope,
                readOnly = o.optBoolean("ro", true),
                port = o.optInt("port", ShareConfig.DEFAULT_PORT),
                user = o.optString("user"),
                password = com.twig.app.secure.Secrets.dec(ctx, o.optString("pass")),
                deviceName = o.optString("name"),
                lan = o.optBoolean("lan", true),
                saf = o.optBoolean("saf"),
                safReadOnly = o.optBoolean("safRo", true),
            )
        }.getOrDefault(ShareConfig(ShareScope.AllSources))
    }

    fun save(ctx: Context, cfg: ShareConfig) {
        val o = JSONObject()
        when (val s = cfg.scope) {
            is ShareScope.AllSources -> o.put("all", true)
            is ShareScope.Dir -> {
                o.put("all", false)
                o.put("scheme", s.scheme); o.put("path", s.path)
                o.put("label", s.label); o.put("conn", s.connLabel)
            }
        }
        o.put("ro", cfg.readOnly); o.put("port", cfg.port)
        val pass = try {
            com.twig.app.secure.Secrets.enc(ctx, cfg.password)
        } catch (e: com.twig.app.secure.Secrets.KeyUnavailable) {
            // No key right now: keep the stored ciphertext rather than write the clear text
            runCatching { JSONObject(sp(ctx).getString(KEY, null) ?: "{}").optString("pass") }.getOrDefault("")
        }
        o.put("user", cfg.user); o.put("pass", pass)
        o.put("name", cfg.deviceName)
        o.put("lan", cfg.lan)
        o.put("saf", cfg.saf)
        o.put("safRo", cfg.safReadOnly)
        sp(ctx).edit().putString(KEY, o.toString()).apply()
    }

    /**
     * Which saved connection a given scheme belongs to (used when persisting
     * the scope). Sources with no underlying connection (local / archives)
     * return the empty string.
     */
    fun connLabelOf(ctx: Context, scheme: String): String =
        Connections.ofScheme(scheme)?.label()
            ?: ConnectionStore.all(ctx).firstOrNull { Connections.schemeOf(it) == scheme }?.label()
            ?: ""

    // ---- Removable volume segments ----

    /**
     * Return the volume's reserved segment, assigning a unique one on first use.
     *
     * The segment is the volume's own name ("Sd256", "USB drive"), so a WebDAV client
     * shows that name as the mount point. But the system's description of a volume is
     * **localized** — the same USB drive is "USB drive" in English and "USB-накопитель" in
     * Russian — so a segment derived fresh every time would **move** as soon as the system
     * language changed, and a mount point the user saved would 404. The first segment a
     * volume gets is therefore remembered, keyed by the volume's id (the name of its
     * directory, e.g. the UUID under /storage), and reused from then on.
     */
    fun volumeSegment(ctx: Context, id: String, preferred: String): String = synchronized(sp(ctx)) {
        val map = readSegments(ctx)
        map[id]?.let { return@synchronized it }
        // Reserve addresses even for unplugged volumes. A later card with the same
        // display name must never take over a saved WebDAV mount point.
        var segment = preferred.ifEmpty { id }
        if (segment in map.values) segment = "$segment-$id"
        val base = segment
        var suffix = 2
        while (segment in map.values) segment = "$base-${suffix++}"
        map[id] = segment
        val o = JSONObject()
        map.forEach { (k, v) -> o.put(k, v) }
        sp(ctx).edit().putString(KEY_SEGMENTS, o.toString()).apply()
        segment
    }

    private fun readSegments(ctx: Context): MutableMap<String, String> {
        val raw = sp(ctx).getString(KEY_SEGMENTS, null) ?: return mutableMapOf()
        return runCatching {
            val o = JSONObject(raw)
            val out = mutableMapOf<String, String>()
            o.keys().forEach { k -> o.optString(k).takeIf { it.isNotEmpty() }?.let { out[k] = it } }
            out
        }.getOrDefault(mutableMapOf())
    }
}
