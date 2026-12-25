package com.twig.app.ui.pane

import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.twig.app.Privileged
import com.twig.app.R
import com.twig.app.SavedConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.share.PickerActivity
import com.twig.app.ui.terminal.CmdService
import com.twig.app.ui.terminal.TerminalActivity

internal class PaneCommandDialog(
    private val pane: PaneFragment,
    private val deliverShortcut: (ShortcutInfoCompat) -> Unit,
) {
    /** "Choose script…" backfill target input field (valid for the lifetime of the dialog, same approach as picking a private key). */
    private var scriptTarget: android.widget.EditText? = null
    private var scriptLocal = false

    private val scriptPicker =
        pane.registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
            val path = r.data?.getStringExtra(PickerActivity.EXTRA_PICKED_PATH) ?: return@registerForActivityResult
            val target = scriptTarget ?: return@registerForActivityResult
            // Add an interpreter based on extension: scripts don't necessarily have +x permission, running the path directly is often Permission denied.
            val q = com.twig.app.RemoteCmd.sq(path)
            target.setText(
                when (path.substringAfterLast('.', "").lowercase()) {
                    "sh" -> if (scriptLocal) "sh $q" else "bash $q"
                    "bash" -> "bash $q"
                    "py" -> "python3 $q"
                    else -> q
                },
            )
            target.setSelection(target.text.length)
        }

    /**
     * Configure a remote command: can either "Run now" or "Add to home screen" as a shortcut (see [RemoteCmd]).
     *
     * [scheme] is the scheme registered for that server **in this session**; used only by "Choose script" to expand the pane to that server.
     * If null (entered from the server node, never connected), picking a script has to connect first.
     * The shortcut itself stores the connection label, not the scheme — the scheme changes across launches.
     */
    fun show(
        conn: SavedConnection?,
        scheme: String?,
        workdir: String,
        title: String,
        target: String = com.twig.app.RemoteCmd.TARGET_SSH,
    ) {
        val ctx = pane.requireContext()
        val dp = pane.resources.displayMetrics.density
        // maxLines > 1 fields grow with content: default is still one line tall, long commands grow themselves, then scroll internally once the cap is hit.
        fun field(hint: String, text: String, maxLines: Int = 1) = android.widget.EditText(ctx).apply {
            this.hint = hint
            setText(text)
            textSize = 14f
            if (maxLines == 1) {
                setSingleLine(true)
            } else {
                setSingleLine(false)
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 1
                this.maxLines = maxLines
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
            }
        }

        val etLabel = field(pane.getString(R.string.cmd_label), conn?.shortLabel() ?: title)
        val etCommand = field(pane.getString(R.string.cmd_command), "", maxLines = 4)
        val etWorkdir = field(pane.getString(R.string.cmd_workdir), workdir)
        // Login shell only makes sense for silent execution: the terminal is already an interactive login shell.
        val cbLogin = android.widget.CheckBox(ctx).apply {
            text = pane.getString(R.string.cmd_login_shell)
            textSize = 14f
            visibility = View.GONE
        }
        val cbTerminal = android.widget.CheckBox(ctx).apply {
            text = pane.getString(R.string.cmd_in_terminal)
            isChecked = true // Default is to run visibly; silent is an explicit choice.
            textSize = 14f
            setOnCheckedChangeListener { _, on -> cbLogin.visibility = if (on || conn == null) View.GONE else View.VISIBLE }
        }
        fun updateCommandMode() {
            val hasCommand = etCommand.text.toString().isNotBlank()
            if (!hasCommand) cbTerminal.isChecked = true
            cbTerminal.isEnabled = hasCommand
        }
        etCommand.doAfterTextChanged { updateCommandMode() }
        updateCommandMode()
        val privilegedTarget = com.twig.app.Privileged.commandTarget()
        val cbPrivileged = android.widget.CheckBox(ctx).apply {
            val identity = when (privilegedTarget) {
                com.twig.app.RemoteCmd.TARGET_ROOT -> pane.getString(R.string.priv_mode_root)
                com.twig.app.RemoteCmd.TARGET_SHIZUKU_ROOT -> pane.getString(R.string.priv_state_shizuku_root)
                else -> pane.getString(R.string.priv_mode_shizuku)
            }
            text = pane.getString(R.string.cmd_use_privileged, identity)
            textSize = 14f
            isChecked = false
            visibility = if (conn == null && privilegedTarget != null) View.VISIBLE else View.GONE
        }
        val btnScript = android.widget.Button(ctx).apply {
            text = pane.getString(R.string.cmd_pick_script)
            isAllCaps = false
            setOnClickListener {
                scriptTarget = etCommand
                scriptLocal = scheme == "file"
                if (scheme != null) {
                    launchScriptPicker(scheme, etWorkdir.text.toString(), conn?.shortLabel() ?: title)
                } else if (conn != null) {
                    // Haven't connected to this server yet: connect first, get the scheme, then open the picker.
                    pane.toast(pane.getString(R.string.ftp_connecting))
                    pane.viewLifecycleOwner.lifecycleScope.launch {
                        val s = withContext(Dispatchers.IO) { pane.viewModel.connSchemeBlocking(conn) }
                        if (s == null) pane.toast(pane.getString(R.string.terminal_failed))
                        else launchScriptPicker(s, etWorkdir.text.toString(), conn.shortLabel())
                    }
                }
            }
        }

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
            addView(etLabel)
            addView(etCommand)
            addView(btnScript)
            addView(etWorkdir)
            addView(cbTerminal)
            addView(cbPrivileged)
            addView(cbLogin)
        }

        fun collect(): com.twig.app.RemoteCmd {
            val command = etCommand.text.toString().trim()
            return com.twig.app.RemoteCmd(
                connLabel = conn?.label().orEmpty(),
                target = if (cbPrivileged.isChecked) requireNotNull(privilegedTarget) else target,
                workdir = etWorkdir.text.toString().trim(),
                command = command,
                inTerminal = cbTerminal.isChecked,
                loginShell = cbLogin.isChecked,
                label = etLabel.text.toString().trim().ifEmpty { command.take(24).ifEmpty { conn?.shortLabel() ?: title } },
            )
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(android.widget.ScrollView(ctx).apply { addView(box) })
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(if (pane.host?.shortcutResult != null) R.string.picker_confirm else R.string.cmd_create, null)
        if (pane.host?.shortcutResult == null && conn != null) {
            builder.setNeutralButton(R.string.cmd_run_now) { _, _ -> runCommandNow(conn, scheme, collect()) }
        }
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val cmd = collect()
            if (pane.host?.shortcutResult != null) deliverShortcut(com.twig.app.RemoteCmd.shortcut(ctx, cmd))
            else if (!com.twig.app.RemoteCmd.pin(ctx, cmd)) pane.toast(pane.getString(R.string.cmd_pin_unsupported))
            dialog.dismiss()
        }
    }

    private fun launchScriptPicker(scheme: String, startPath: String, label: String?) {
        scriptPicker.launch(
            PickerActivity.pathIntent(
                pane.requireContext(),
                pane.getString(R.string.cmd_pick_script),
                scheme,
                startPath,
                label,
            ),
        )
    }

    /** Run once immediately (no shortcut): terminal mode needs the scheme, silent mode goes to the foreground service. */
    private fun runCommandNow(conn: SavedConnection, scheme: String?, cmd: com.twig.app.RemoteCmd) {
        val ctx = pane.requireContext()
        if (!cmd.inTerminal) {
            CmdService.start(ctx, cmd)
            pane.toast(pane.getString(R.string.cmd_started, cmd.label))
            return
        }
        if (scheme != null) {
            TerminalActivity.start(ctx, scheme, conn.shortLabel(), cmd.workdir.ifEmpty { null }, cmd.command)
            return
        }
        pane.toast(pane.getString(R.string.ftp_connecting))
        pane.viewLifecycleOwner.lifecycleScope.launch {
            val s = withContext(Dispatchers.IO) { pane.viewModel.connSchemeBlocking(conn) }
            if (s == null) pane.toast(pane.getString(R.string.terminal_failed))
            else TerminalActivity.start(ctx, s, conn.shortLabel(), cmd.workdir.ifEmpty { null }, cmd.command)
        }
    }
}
