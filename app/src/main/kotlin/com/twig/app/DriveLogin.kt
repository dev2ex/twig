package com.twig.app

import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.twig.fs.cloud.drive.DriveClient
import com.twig.fs.cloud.drive.DropboxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

// Accessed on the main thread across activity recreation.
internal var pendingLoopbackLogin: Job? = null

private val internalCallbacks = mutableMapOf<String, CompletableDeferred<Uri>>()

// Only consume a main-frame redirect belonging to a live login.
internal fun completeDriveLogin(url: Uri): Boolean {
    if (url.scheme != "http" || url.host != "127.0.0.1" || url.encodedPath != "/") return false
    val state = url.getQueryParameter("state") ?: return false
    return internalCallbacks["http://127.0.0.1:${url.port}/$state"]?.complete(url) == true
}

internal suspend fun authorizeDrive(
    activity: MainActivity,
    clientId: String,
    clientSecret: String,
    name: String,
    dropbox: Boolean, oneDrive: Boolean
): SavedConnection = withContext(Dispatchers.IO) {
    val endpoint = if (oneDrive) "https://login.microsoftonline.com/common/oauth2/v2.0/authorize" else if (dropbox) "https://www.dropbox.com/oauth2/authorize" else "https://accounts.google.com/o/oauth2/v2/auth"
    fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    val random = SecureRandom()
    val state = encode(random.generateSeed(32))
    val verifier = encode(random.generateSeed(32))
    val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    ServerSocket().use { server ->
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), if (dropbox || oneDrive) 53682 else 0), 1)
        val redirect = "http://127.0.0.1:${server.localPort}/"
        val url = Uri.parse(endpoint).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirect)
            .apply {
                if (oneDrive) appendQueryParameter("scope", "offline_access Files.ReadWrite")
                else if (dropbox) appendQueryParameter("token_access_type", "offline")
                else appendQueryParameter("scope", "https://www.googleapis.com/auth/drive")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent select_account")
            }
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256").build()
        val internal = CompletableDeferred<Uri>()
        val key = redirect + state
        val code = try {
            withContext(Dispatchers.Main) {
                internalCallbacks[key] = internal
                // Dropbox can open a second browser window for Google sign-in.
                activity.startActivity(Intent(Intent.ACTION_VIEW, url))
            }
            // A blocking accept cannot observe lifecycle cancellation until it returns.
            server.soTimeout = 250
            val deadline = android.os.SystemClock.elapsedRealtime() + 180_000
            fun awaitCallback(): java.net.Socket? {
                val context = this@withContext.coroutineContext
                while (true) {
                    context.ensureActive()
                    if (internal.isCompleted) return null
                    try {
                        return server.accept()
                    } catch (timeout: SocketTimeoutException) {
                        if (android.os.SystemClock.elapsedRealtime() >= deadline) throw timeout
                    }
                }
            }
            val result = awaitCallback()?.use { socket ->
                socket.soTimeout = 5000
                val path = socket.getInputStream().bufferedReader().readLine().split(' ')[1]
                val callback = Uri.parse(redirect + path.removePrefix("/"))
                require(callback.getQueryParameter("state") == state)
                val result = callback.getQueryParameter("code")?.takeIf { it.isNotBlank() }
                val page = callbackPage(activity, dropbox, oneDrive, result != null)
                socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n$page").toByteArray())
                result
            } ?: if (internal.isCompleted) internal.await().getQueryParameter("code") else null
            requireNotNull(result?.takeIf { it.isNotBlank() }) { activity.getString(R.string.cloud_canceled) }
        } finally {
            withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) { internalCallbacks.remove(key) }
        }
        val (email, refresh, accountName) = if (oneDrive) com.twig.fs.cloud.drive.OneDriveClient(clientId).authorize(code, redirect, verifier)
            else if (dropbox) DropboxClient(clientId).authorize(code, redirect, verifier)
            else DriveClient(clientId, clientSecret).authorize(code, redirect, verifier)
        SavedConnection("cloud", email, name = name, user = clientId, password = clientSecret, apiKey = refresh,
            accountName = accountName, domain = if (oneDrive) "onedrive" else if (dropbox) "dropbox" else "")
    }
}

// The browser has handed off the code. Token exchange may still fail in Twig.
private fun callbackPage(activity: MainActivity, dropbox: Boolean, oneDrive: Boolean, received: Boolean): String {
    fun label(id: Int) = android.text.TextUtils.htmlEncode(activity.getString(id))
    fun css(color: Int) = "#%06X".format(color and 0xFFFFFF)
    val background = activity.getColor(R.color.bg)
    val accent = activity.getColor(R.color.action_text)
    val buttonText = if (android.graphics.Color.luminance(accent) > 0.18f) "black" else "white"
    val provider = label(if (oneDrive) R.string.onedrive else if (dropbox) R.string.dropbox else R.string.google_drive)
    val status = label(if (received) R.string.cloud_received else R.string.cloud_canceled)
    val link = "intent://return#Intent;scheme=twig;package=${activity.packageName};launchFlags=0x30000000;end"
    return """
        <!doctype html>
        <html dir="auto"><head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; base-uri 'none'">
        <title>Twig · $provider</title>
        <style>
        :root{--paper:${css(background)};--ink:${css(activity.getColor(R.color.text_primary))};--accent:${css(accent)}}
        body{margin:0;background:var(--paper);color:var(--ink);font:1rem/1.55 system-ui,sans-serif;
             display:grid;place-items:center;min-height:100vh;min-height:100svh}
        main{width:min(85%,22rem);text-align:center;padding:2rem 0}
        header{font-size:1.25rem;font-weight:650;color:var(--accent)}
        section{margin:3.5rem 0 2.5rem}
        h1{font-size:clamp(1.6rem,7vw,2rem);line-height:1.25;margin:.55rem 0}
        a{display:block;background:var(--accent);color:$buttonText;padding:.9rem;border-radius:1rem;
          font-weight:650;text-decoration:none}
        a:focus-visible{outline:3px solid var(--ink);outline-offset:4px}
        </style></head>
        <body><main>
        <header>Twig</header>
        <section><bdi>$provider</bdi><h1 dir="auto">$status</h1></section>
        <a dir="auto" href="$link">${label(R.string.cloud_return)}</a>
        </main><script>history.replaceState(null,'','/');window.close()</script></body></html>
    """.trimIndent()
}
