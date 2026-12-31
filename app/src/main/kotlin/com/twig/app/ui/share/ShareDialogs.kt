package com.twig.app.ui.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.R
import com.twig.app.SavedConnection
import com.twig.app.formatLocationPath
import com.twig.app.databinding.DialogShareBinding
import com.twig.app.share.Discovery
import com.twig.app.share.ShareConfig
import com.twig.app.share.ShareScope
import com.twig.app.share.ShareStore
import com.twig.app.share.WebShare
import com.twig.core.XFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.ClosableDialogTitle

/**
 * The two dialogs for WiFi sharing: configuration/status, and "scan nearby Twig
 * devices".
 *
 * There is no dedicated page for this feature — once enabled, the only thing you
 * actually want to see is one line of address, which is already pinned to the
 * notification shade ([com.twig.app.share.ShareService]); spinning up another
 * Activity for it would be just another shell.
 */
object ShareDialogs {

    /**
     * Configuration / status dialog.
     *
     * @param dir the directory to share — what the caller passes is exactly the
     *   currently green-highlighted directory
     *   ([com.twig.app.ui.pane.PaneViewModel.currentDir]), or the directory picked from
     *   the long-press menu. When null (nothing selected in the tree) only
     *   "all sources" remains.
     */
    fun show(act: AppCompatActivity, dir: XFile? = null) {
        val ctx = act
        val saved = ShareStore.load(ctx)
        val running = WebShare.session

        val b = DialogShareBinding.inflate(act.layoutInflater)

        // "Specify directory" is whatever the caller passed (the current green highlight
        // / the long-press menu's directory); when that's absent, fall back to the
        // last saved one.
        // **Do not build another directory picker inside the dialog**: the entry point
        // is already attached to the file tree, the user has already chosen the location
        // with the green highlight before opening the dialog, and making them walk the
        // tree again in a small dialog is one extra step too many.
        val dirScope: ShareScope.Dir? = when {
            dir != null -> scopeOf(ctx, dir)
            else -> saved.scope as? ShareScope.Dir
        }

        if (running != null) {
            b.boxRunning.visibility = View.VISIBLE
            b.boxForm.visibility = View.GONE
            val urls = running.urls()
            val saf = running.safLabel(ctx)
            b.tvAddress.text = if (running.cfg.lan) urls.firstOrNull() ?: running.primaryUrl() else saf
            running.server?.let { server ->
                val address = b.tvAddress.text.toString()
                val invite = server.inviteUrl(address)
                val code = QRCodeWriter().encode(invite ?: address, BarcodeFormat.QR_CODE, 0, 0)
                val pixels = IntArray(code.width * code.height) { i ->
                    if (code[i % code.width, i / code.width]) 0xff000000.toInt() else -1
                }
                val bitmap = Bitmap.createBitmap(pixels, code.width, code.height, Bitmap.Config.ARGB_8888)
                b.inviteQr.setImageBitmap(bitmap)
                b.inviteQr.drawable.isFilterBitmap = false
                b.inviteQr.visibility = View.VISIBLE
                if (invite != null) {
                    b.btnInvite.visibility = View.VISIBLE
                    b.btnInvite.setOnClickListener { copyToClipboard(ctx, invite, sensitive = true) }
                }
            }
            if (urls.size > 1) {
                b.tvAddressMore.visibility = View.VISIBLE
                b.tvAddressMore.text = ctx.getString(
                    R.string.share_address_more, urls.drop(1).joinToString("  "),
                )
            }
            val mode = ctx.getString(
                if (running.cfg.readOnly) R.string.share_mode_readonly else R.string.share_mode_writable,
            )
            val auth = ctx.getString(
                if (running.cfg.needsAuth) {
                    R.string.share_auth_on
                } else {
                    R.string.share_auth_off
                },
            )
            b.tvStatus.text = if (running.cfg.lan) {
                ctx.getString(R.string.share_status, running.scopeLabel, mode, auth) +
                    if (running.cfg.saf) "\n$saf" else ""
            } else running.scopeLabel
            if (running.cfg.lan && !com.twig.app.share.Net.onWifi()) {
                b.tvWarn.visibility = View.VISIBLE
                b.tvWarn.text = ctx.getString(R.string.share_no_wifi)
            }
            b.btnBattery.visibility = if (batteryOptimized(ctx)) View.VISIBLE else View.GONE
            b.btnBattery.setOnClickListener { openBatterySettings(ctx) }
        } else {
            b.boxRunning.visibility = View.GONE
            b.boxForm.visibility = View.VISIBLE
            b.etPort.setText(saved.port.toString())
            b.etUser.setText(saved.user)
            b.etPass.setText(saved.password)
            b.etName.setText(saved.deviceName)
            b.swReadonly.isChecked = saved.readOnly
            b.swSafReadonly.isChecked = saved.safReadOnly
            b.cbSaf.visibility = if (Build.VERSION.SDK_INT >= 26) View.VISIBLE else View.GONE
            b.cbSaf.isChecked = Build.VERSION.SDK_INT >= 26 && saved.saf
            b.cbLan.isChecked = saved.lan

            if (dirScope == null) {
                b.rbDir.visibility = View.GONE
                b.tvDirPath.visibility = View.GONE
                b.rbAll.isChecked = true
            } else {
                b.rbDir.visibility = View.VISIBLE
                b.tvDirPath.visibility = View.VISIBLE
                b.tvDirPath.text = scopePath(ctx, dirScope)
                // Tapping the path line also selects this radio entry — visually it is the
                // same row's second line.
                b.tvDirPath.setOnClickListener { b.rbDir.isChecked = true }
                // Coming in with a directory, default to sharing it; only when not
                // provided (restored from the previous config) do we follow the
                // previous choice.
                val useDir = dir != null || saved.scope is ShareScope.Dir
                b.rbDir.isChecked = useDir
                b.rbAll.isChecked = !useDir
            }
        }

        val closeIcon = if (running != null) R.drawable.ic_chevron_down else R.drawable.ic_close
        val title = ClosableDialogTitle(ctx, R.string.share_title, closeIcon)
        val dialog = AlertDialog.Builder(ctx)
            .setCustomTitle(title)
            .setView(b.root)
            .setPositiveButton(
                if (running != null) R.string.share_stop else R.string.share_start,
                null, // We take over the click ourselves, so a validation failure doesn't still dismiss the dialog.
            )
            .setNeutralButton(
                if (running != null) R.string.share_copy_address else R.string.share_scan,
                null,
            )
            .create()

        title.closeDialogOnClick(dialog)
        dialog.setOnShowListener {
            if (running == null) {
                fun updateOutputs() {
                    b.boxSaf.visibility = if (b.cbSaf.isChecked) View.VISIBLE else View.GONE
                    b.boxLan.visibility = if (b.cbLan.isChecked) View.VISIBLE else View.GONE
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = b.cbLan.isChecked || b.cbSaf.isChecked
                }
                b.cbLan.setOnCheckedChangeListener { _, _ -> updateOutputs() }
                b.cbSaf.setOnCheckedChangeListener { _, _ -> updateOutputs() }
                updateOutputs()
            } else if (!running.cfg.lan) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).visibility = View.GONE
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (running != null) {
                    WebShare.stop(ctx)
                    dialog.dismiss()
                    Toast.makeText(ctx, R.string.share_stopped, Toast.LENGTH_SHORT).show()
                } else {
                    val cfg = readForm(ctx, b, saved, dirScope) ?: return@setOnClickListener
                    dialog.dismiss()
                    startShare(act, cfg, dir)
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                if (running != null) {
                    copyToClipboard(ctx, running.primaryUrl())
                } else {
                    dialog.dismiss()
                    scanAndAdd(act)
                }
            }
        }
        dialog.show()
    }

    /**
     * Path shown on the "specify directory" row, written the same way as the recent
     * location / path bar (`scheme://server name/path`, see [formatLocationPath]);
     * for local it's just the absolute path.
     *
     * We use the alias version rather than `formatRawLocationPath`: this row tells
     * humans "what am I sharing", and the user-set server name reads better than
     * an IP; the raw address that can be navigated to directly is the favorites
     * row's use case.
     */
    private fun scopePath(ctx: Context, s: ShareScope.Dir): String {
        val conn = if (s.connLabel.isEmpty()) null else Connections.find(ctx, s.connLabel)
        return formatLocationPath(s.connLabel, s.path, conn)
    }

    private fun scopeOf(ctx: Context, dir: XFile) = ShareScope.Dir(
        scheme = dir.scheme,
        path = dir.path,
        label = dir.name.ifEmpty { dir.path },
        connLabel = ShareStore.connLabelOf(ctx, dir.scheme),
    )

    /** Read the form; if the port is invalid, show a toast right here and return null (so the caller knows not to close the dialog). */
    private fun readForm(
        ctx: Context,
        b: DialogShareBinding,
        saved: ShareConfig,
        dirScope: ShareScope.Dir?,
    ): ShareConfig? {
        val port = if (b.cbLan.isChecked) b.etPort.text.toString().trim().toIntOrNull() else saved.port
        if (port == null || port < 1024 || port > 65535) {
            // Below 1024 is privileged; a non-root app process cannot bind there. Rather
            // than letting the bind fail and report an opaque "Permission denied", say so
            // right here.
            Toast.makeText(ctx, R.string.share_bad_port, Toast.LENGTH_LONG).show()
            return null
        }
        val scope = if (b.rbDir.isChecked && dirScope != null) dirScope else ShareScope.AllSources
        return saved.copy(
            scope = scope,
            lan = b.cbLan.isChecked,
            saf = b.cbSaf.isChecked,
            safReadOnly = b.swSafReadonly.isChecked,
            readOnly = b.swReadonly.isChecked,
            port = port,
            user = b.etUser.text.toString().trim(),
            password = b.etPass.text.toString(),
            deviceName = b.etName.text.toString().trim(),
        )
    }

    /** Long-press shortcut: stop an active share, otherwise start with saved options without a dialog. */
    fun toggleBackground(act: AppCompatActivity, dir: XFile?) {
        if (WebShare.session != null) {
            WebShare.stop(act.applicationContext)
            Toast.makeText(act, R.string.share_stopped, Toast.LENGTH_SHORT).show()
            return
        }
        val saved = ShareStore.load(act)
        val scope = dir?.let { scopeOf(act, it) } ?: saved.scope
        startShare(act, saved.copy(scope = scope), dir, background = true)
    }

    private fun startShare(act: AppCompatActivity, cfg: ShareConfig, dir: XFile?, background: Boolean = false) {
        val ctx = act.applicationContext
        val label = when (val s = cfg.scope) {
            is ShareScope.Dir -> s.label
            ShareScope.AllSources -> act.getString(R.string.share_scope_all)
        }
        ShareStore.save(ctx, cfg)
        act.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { WebShare.start(ctx, cfg, label) }
            }
            result.onSuccess {
                // Re-open: this shows the "Sharing" face, with the address right at the top.
                if (background) Toast.makeText(act, WebShare.session?.title(act).orEmpty(), Toast.LENGTH_SHORT).show()
                else show(act, dir)
            }.onFailure {
                AlertDialog.Builder(act)
                    .setTitle(R.string.share_title)
                    .setMessage(act.getString(R.string.share_failed, it.message ?: it::class.java.simpleName))
                    .setPositiveButton(R.string.dialog_ok, null)
                    .show()
            }
        }
    }

    // ---- Scan ----

    /**
     * Scan for Twig instances sharing over the LAN, and save the chosen one as a
     * WebDAV connection.
     *
     * Saved as WebDAV rather than inventing a new connection type: the server speaks
     * WebDAV natively, the existing [com.twig.fs.network.WebDavFileSystem] already
     * reads and writes it, and not a single line in the tree, copy engine or player
     * needs to change.
     */
    fun scanAndAdd(act: AppCompatActivity, onAdded: () -> Unit = {}) {
        val progress = AlertDialog.Builder(act)
            .setTitle(R.string.share_scan)
            .setMessage(R.string.share_scanning)
            .setCancelable(true)
            .show()
        act.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { Discovery.scan(act.applicationContext) }
            progress.dismiss()
            if (found.isEmpty()) {
                AlertDialog.Builder(act)
                    .setTitle(R.string.share_scan)
                    .setMessage(R.string.share_scan_none)
                    .setPositiveButton(R.string.dialog_ok, null)
                    .show()
                return@launch
            }
            val labels = found.map { f ->
                val mode = act.getString(
                    if (f.readOnly) R.string.share_mode_readonly else R.string.share_mode_writable,
                )
                "${f.name}\n${f.host}:${f.port} · ${f.scope} · $mode"
            }.toTypedArray()
            AlertDialog.Builder(act)
                .setTitle(R.string.share_scan_found)
                .setItems(labels) { _, w -> addFound(act, found[w], onAdded) }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        }
    }

    private fun addFound(act: AppCompatActivity, f: Discovery.Found, onAdded: () -> Unit) {
        if (!f.needsAuth) {
            saveFound(act, f, "", "")
            onAdded()
            return
        }
        // The other side set a password: ask now and persist into the connection, so
        // future expansions don't need to re-enter it.
        val box = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, 0)
        }
        val etUser = android.widget.EditText(act).apply {
            hint = act.getString(R.string.share_user)
            setSingleLine()
            setText("twig") // This is the default the server uses when its user is left empty.
        }
        val etPass = android.widget.EditText(act).apply {
            hint = act.getString(R.string.share_password)
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(etUser)
        box.addView(etPass)
        AlertDialog.Builder(act)
            .setTitle(f.name)
            .setView(box)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                saveFound(act, f, etUser.text.toString().trim(), etPass.text.toString())
                onAdded()
            }
            .show()
    }

    private fun saveFound(act: AppCompatActivity, f: Discovery.Found, user: String, pass: String) {
        ConnectionStore.save(
            act,
            SavedConnection(
                type = "webdav",
                host = f.url(),
                user = user,
                password = pass,
                name = f.name,
            ),
        )
        Toast.makeText(act, act.getString(R.string.share_scan_added, f.name), Toast.LENGTH_SHORT).show()
    }

    // ---- Misc ----

    private fun copyToClipboard(ctx: Context, text: String, sensitive: Boolean = false) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("twig", text)
        if (sensitive && Build.VERSION.SDK_INT >= 24) {
            clip.description.extras = android.os.PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", true)
            }
        }
        cm.setPrimaryClip(clip)
        Toast.makeText(ctx, R.string.share_copied, Toast.LENGTH_SHORT).show()
    }

    /**
     * Whether we're still under battery optimization. A foreground service can keep
     * us out of most reaping, but vendor ROMs' "battery saver" strategies are often
     * harsher (freezing background processes after the screen is off for a while),
     * so getting onto the whitelist is what makes this steady.
     */
    private fun batteryOptimized(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return !pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /**
     * Open the battery optimization list and let the user set Twig to "don't optimize".
     *
     * Deliberately **don't** use the one-shot dialog at
     * `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`: that path requires the
     * `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` permission, which on Google Play is
     * restricted (needs a separate declaration), and the listing risk isn't worth
     * carrying just to keep an optional keep-alive prompt alive.
     */
    private fun openBatterySettings(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            runCatching {
                ctx.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
