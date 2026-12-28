package com.twig.app

import android.content.Intent
import android.net.Uri
import android.util.Base64
import com.twig.fs.cloud.drive.DriveClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom

internal suspend fun authorizeDrive(
    activity: MainActivity,
    clientId: String,
    clientSecret: String,
    name: String
): SavedConnection = withContext(Dispatchers.IO) {
    val driveClient = DriveClient(clientId, clientSecret)
    fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    val random = SecureRandom()
    val state = encode(random.generateSeed(32))
    val verifier = encode(random.generateSeed(32))
    val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        server.soTimeout = 180000
        val redirect = "http://127.0.0.1:${server.localPort}/"
        val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("scope", "https://www.googleapis.com/auth/drive")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent select_account")
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256").build()
        withContext(Dispatchers.Main) { activity.startActivity(Intent(Intent.ACTION_VIEW, url)) }
        val code = server.accept().use { socket ->
            socket.soTimeout = 5000
            val path = socket.getInputStream().bufferedReader().readLine().split(' ')[1]
            val callback = Uri.parse(redirect + path.removePrefix("/"))
            require(callback.getQueryParameter("state") == state)
            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nTwig".toByteArray())
            requireNotNull(callback.getQueryParameter("code"))
        }
        val (email, refresh) = driveClient.authorize(code, redirect, verifier)
        SavedConnection("cloud", email, name = name, user = clientId, password = clientSecret, apiKey = refresh)
    }
}
