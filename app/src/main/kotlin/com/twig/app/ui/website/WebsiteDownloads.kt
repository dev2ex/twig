package com.twig.app.ui.website

import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.TwigApp
import com.twig.app.Website
import com.twig.core.CopyEngine
import com.twig.core.XFile
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.twig.app.ui.FileIcons
import com.twig.app.ui.SaveAsDialog
import com.twig.app.ui.Session
import com.twig.app.ui.TextPreview
import com.twig.app.ui.TransferBox
import com.twig.app.ui.Transfers
import com.twig.app.ui.share.PickerActivity

/** Website download confirmation and Twig's own destination picker. */
internal class WebsiteDownloads(private val activity: AppCompatActivity) {
    private class Draft(val site: Website?, val url: String, val agent: String, var name: String, val size: Long) {
        var destination = WebsiteDownloadTask.defaultDirectory()
    }
    private var draft: Draft? = null
    private var confirmation: AlertDialog? = null
    private var transfer: TransferBox? = null
    private val picker = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val current = draft ?: return@registerForActivityResult
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val scheme = data?.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME)
            val path = data?.getStringExtra(PickerActivity.EXTRA_PICKED_PATH)
            if (scheme != null && path != null) current.destination = XFile(scheme, path, true,
                displayName = data.getStringExtra(PickerActivity.EXTRA_PICKED_NAME))
        }
        showConfirmation(current)
    }

    fun offer(site: Website?, url: String, agent: String, disposition: String?, mime: String?, size: Long) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (com.twig.app.WebsiteStore.normalizeUrl(url) != url) {
            Toast.makeText(activity, R.string.website_download_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        if (Transfers.active != null) {
            Toast.makeText(activity, R.string.transfer_busy, Toast.LENGTH_LONG).show()
            return
        }
        val current = Draft(site, url, agent, WebsiteDownloadTask.suggestedName(url, disposition, mime), size)
        draft = current
        showConfirmation(current)
    }

    private fun showConfirmation(current: Draft) {
        if (activity.isFinishing || activity.isDestroyed) return
        confirmation?.dismiss()
        val padding = (20 * activity.resources.displayMetrics.density).toInt()
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, 0, padding, 0)
        }
        val name = EditText(activity).apply {
            tag = R.string.website_download_name
            hint = activity.getString(R.string.website_download_name)
            setSingleLine()
            setText(current.name)
        }
        form.addView(name)
        if (current.size > 0) form.addView(TextView(activity).apply { text = Format.size(current.size) })
        form.addView(TextView(activity).apply {
            tag = R.string.compress_save_to
            text = activity.getString(R.string.compress_save_to) + "\n" + Format.pathLabel(current.destination)
            setPadding(0, padding / 2, 0, padding / 2)
        })
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.share_web_download)
            .setView(form)
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> draft = null }
            .setNeutralButton(R.string.website_download_location, null)
            .setPositiveButton(R.string.share_web_download, null)
            .create()
        dialog.setOnCancelListener { draft = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                current.name = name.text.toString()
                dialog.dismiss()
                picker.launch(PickerActivity.dirIntent(activity, activity.getString(R.string.website_download_location)))
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val filename = name.text.toString().trim()
                if (!WebsiteDownloadTask.validName(filename)) {
                    name.error = activity.getString(R.string.website_download_invalid_name)
                    return@setOnClickListener
                }
                current.name = filename
                if (start(current)) {
                    draft = null
                    dialog.dismiss()
                }
            }
        }
        confirmation = dialog
        dialog.show()
    }

    private fun start(current: Draft): Boolean {
        TwigApp.registerBaseFs(activity)
        val task = WebsiteDownloadTask(current.site, current.url, current.agent, current.name, current.size)
        val session = Transfers.Session(Transfers.Work.Download(task, current.destination),
            R.string.share_web_download, current.destination.path, FileIcons.sourceIconRes(current.destination.scheme),
            CopyEngine.Plan(current.size.coerceAtLeast(0), 1, 0))
        val started = runCatching { Transfers.start(activity.applicationContext, session) }.getOrElse {
            Toast.makeText(activity, it.message?.takeIf { message -> message.isNotBlank() } ?: activity.getString(R.string.err_failed), Toast.LENGTH_LONG).show()
            return false
        }
        if (!started) {
            Toast.makeText(activity, R.string.transfer_busy, Toast.LENGTH_LONG).show()
            return false
        }
        transfer = TransferBox(activity, activity.layoutInflater, session,
            alive = { !activity.isFinishing && !activity.isDestroyed },
            onBackground = { requestNotifications() },
            onDetach = { transfer = null },
            onFinished = { finished ->
                if (!finished.cancelled.get()) Toast.makeText(activity,
                    if (finished.finished?.isSuccess == true) activity.getString(R.string.transfer_done)
                    else finished.finished?.exceptionOrNull()?.message ?: activity.getString(R.string.transfer_failed),
                    Toast.LENGTH_LONG).show()
            })
        return true
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    fun stop() { transfer?.detach() }
    fun destroy() {
        stop()
        confirmation?.dismiss()
        confirmation = null
        draft = null
    }
}

/** Saves browser-generated downloads without giving the page a native file API. */
internal class PreviewDownloads(private val activity: AppCompatActivity, private val saveAs: SaveAsDialog) {
    private val network = WebsiteDownloads(activity)
    private val handler = Handler(Looper.getMainLooper())
    private var decoding: Job? = null
    private var port: WebMessagePort? = null
    private val timeout = Runnable { fail() }

    fun offer(view: WebView, origin: String, externalAllowed: Boolean, url: String, agent: String,
        disposition: String?, mime: String?, size: Long) {
        if (port != null || decoding?.isActive == true || saveAs.isBusy) {
            Toast.makeText(activity, R.string.transfer_busy, Toast.LENGTH_SHORT).show()
            return
        }
        val name = WebsiteDownloadTask.suggestedName(if (url.startsWith("data:")) "" else url, disposition, mime)
        when {
            url.startsWith("data:") -> {
                decoding = activity.lifecycleScope.launch {
                    val data = withContext(Dispatchers.Default) { decodeData(url) }
                    if (data != null) saveAs.offerBytes(name, data)
                    else Toast.makeText(activity, R.string.transfer_failed, Toast.LENGTH_LONG).show()
                }
            }
            url.startsWith("blob:$origin/") -> {
                if (size > MAX_BYTES) {
                    Toast.makeText(activity, R.string.transfer_failed, Toast.LENGTH_LONG).show()
                    return
                }
                read(view, origin, url, name)
            }
            externalAllowed && (url.startsWith("http://") || url.startsWith("https://")) &&
                !TextPreview.isScriptHost(Uri.parse(url).host) ->
                network.offer(null, url, agent, disposition, mime, size)
            else -> Toast.makeText(activity, R.string.transfer_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun read(view: WebView, origin: String, url: String, name: String) {
        val channel = view.createWebMessageChannel()
        val receiver = channel[0]
        val sender = channel[1]
        port = receiver
        val data = ByteArrayOutputStream()
        val token = UUID.randomUUID().toString()
        handler.postDelayed(timeout, 15_000L)
        receiver.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                if (this@PreviewDownloads.port !== port) return
                val value = message.data.orEmpty()
                if (value == "done") {
                    cancelRead()
                    saveAs.offerBytes(name, data.toByteArray())
                    return
                }
                val chunk = if (value.length in 1..MAX_ENCODED_CHUNK && value != "error") {
                    runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrNull()
                } else null
                if (chunk == null || chunk.size > MAX_BYTES - data.size()) {
                    fail()
                } else {
                    data.write(chunk)
                }
            }
        })
        // Transfer the port only to the current preview origin. The page can supply bytes,
        // but only the native Save As dialog and directory picker can authorize a write.
        view.evaluateJavascript(
            """
            (() => {
                function start(event) {
                    if (event.data !== ${JSONObject.quote(token)} || !event.ports.length) return;
                    window.removeEventListener('message', start);
                    const port = event.ports[0];
                    (async () => {
                        const response = await fetch(${JSONObject.quote(url)});
                        if (!response.ok) throw new Error();
                        const blob = await response.blob();
                        if (blob.size > $MAX_BYTES) throw new Error();
                        for (let offset = 0; offset < blob.size; offset += 32768) {
                            const bytes = new Uint8Array(await blob.slice(offset, offset + 32768).arrayBuffer());
                            let binary = '';
                            for (const byte of bytes) binary += String.fromCharCode(byte);
                            port.postMessage(btoa(binary));
                        }
                        port.postMessage('done');
                    })().catch(() => port.postMessage('error'));
                }
                window.addEventListener('message', start);
            })();
            """.trimIndent().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        ) {
            if (port === receiver) {
                view.postWebMessage(WebMessage(token, arrayOf(sender)), Uri.parse(origin))
            } else {
                sender.close()
            }
        }
    }

    fun cancelRead() {
        decoding?.cancel()
        decoding = null
        val current = port
        port = null
        handler.removeCallbacks(timeout)
        current?.close()
    }

    private fun fail() {
        cancelRead()
        if (!activity.isFinishing && !activity.isDestroyed) {
            Toast.makeText(activity, R.string.transfer_failed, Toast.LENGTH_LONG).show()
        }
    }

    fun stop() = network.stop()

    fun destroy() {
        cancelRead()
        network.destroy()
    }

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_ENCODED_CHUNK = 44_000

        internal fun decodeData(url: String): ByteArray? {
            val comma = url.indexOf(',')
            if (!url.startsWith("data:") || comma < 0) return null
            val base64 = url.substring(0, comma).endsWith(";base64", ignoreCase = true)
            val limit = if (base64) (MAX_BYTES + 2) / 3 * 4 else MAX_BYTES
            if (url.length - comma - 1 > limit * 3) return null
            val bytes = ByteArrayOutputStream()
            var index = comma + 1
            while (index < url.length) {
                if (bytes.size() >= limit) return null
                val char = url[index++]
                if (char == '%') {
                    if (index + 1 >= url.length) return null
                    val high = url[index++].digitToIntOrNull(16) ?: return null
                    val low = url[index++].digitToIntOrNull(16) ?: return null
                    bytes.write(high * 16 + low)
                } else {
                    if (char.code > 127) return null
                    bytes.write(char.code)
                }
            }
            val raw = bytes.toByteArray()
            val decoded = if (base64) runCatching { Base64.decode(raw, Base64.DEFAULT) }.getOrNull() else raw
            return decoded?.takeIf { it.size <= MAX_BYTES }
        }
    }
}
