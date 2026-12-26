package com.twig.app

import android.content.Context
import android.widget.CheckBox
import android.widget.LinearLayout
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.twig.core.FsRegistry
import com.twig.fs.network.SftpFileSystem
import com.twig.fs.network.SftpFileSystem.LoginCancelled
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal object SftpPasswords {
    private val main = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private data class Account(val host: String, val port: Int, val user: String, val fingerprint: String)
    @Volatile private var passwords = mutableMapOf<Account, String>()

    private data class Answer(val password: String, val remember: Boolean)

    fun login(ctx: Context, conn: SavedConnection): (String, (String) -> Unit) -> Unit = { fingerprint, authenticate ->
        if (Looper.myLooper() == Looper.getMainLooper()) throw LoginCancelled()
        val account = Account(conn.host, conn.port, conn.user, fingerprint)
        val session = passwords
        synchronized(session) {
            if (session !== passwords) throw LoginCancelled()
            val cached = session[account]
            val answer = if (cached == null) ask(account) else Answer(cached, false)
            val password = answer.password
            try {
                authenticate(password)
                if (session === passwords) {
                    session[account] = password
                    if (answer.remember) remember(ctx, conn, fingerprint, password)
                }
            } catch (e: LoginCancelled) {
                session.remove(account)
                throw e
            }
        }
    }

    private fun remember(ctx: Context, conn: SavedConnection, fingerprint: String, password: String) {
        synchronized(ConnectionStore) {
            val current = ConnectionStore.all(ctx).firstOrNull { it.label() == conn.label() } ?: return
            if (current.hostKey != fingerprint || current.keyPath.isNotEmpty() ||
                current.password.isNotEmpty() || com.twig.app.secure.Secrets.locked(ctx)) return
            ConnectionStore.save(ctx, current.copy(password = password))
        }
    }

    private fun ask(account: Account): Answer {
        val done = CountDownLatch(1)
        var answer: Answer? = null
        var shown: AlertDialog? = null
        main.post {
            val activity = ServerCertificateTrust.foregroundActivity()
            if (activity == null || activity.isFinishing || activity.isDestroyed ||
                com.twig.app.secure.Secrets.locked(activity)) {
                done.countDown()
                return@post
            }
            val input = EditText(activity).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                isSaveEnabled = false
                setHint(R.string.common_password)
            }
            val remember = CheckBox(activity).apply {
                setText(R.string.sftp_save_pw)
                isChecked = false
                isSaveEnabled = false
            }
            val form = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (20 * resources.displayMetrics.density).toInt()
                setPadding(padding, padding / 2, padding, 0)
                addView(input)
                addView(remember)
            }
            shown = AlertDialog.Builder(activity)
                .setTitle("SFTP · " + activity.getString(R.string.common_password))
                .setMessage("${account.user}@${account.host}:${account.port}")
                .setView(form)
                .setPositiveButton(android.R.string.ok) { _, _ -> answer = Answer(input.text.toString(), remember.isChecked) }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener {
                    input.text.clear()
                    done.countDown()
                }.show()
            dialog = shown
        }
        try {
            if (!done.await(2, TimeUnit.MINUTES)) throw LoginCancelled()
            return answer ?: throw LoginCancelled()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LoginCancelled(e)
        } finally {
            main.post {
                shown?.dismiss()
                if (dialog === shown) dialog = null
            }
        }
    }

    fun dismiss() = dialog?.dismiss()

    fun clear() {
        passwords = mutableMapOf()
        dismiss()
        FsRegistry.all().filterIsInstance<SftpFileSystem>().filter { it.interactiveLogin }.forEach { fs ->
            java.util.concurrent.ForkJoinPool.commonPool().execute { fs.disconnect() }
        }
    }
}
