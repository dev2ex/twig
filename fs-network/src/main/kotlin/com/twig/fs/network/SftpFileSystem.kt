package com.twig.fs.network

import com.twig.core.FileSystem
import com.twig.core.UploadProgress
import com.twig.core.SizedCopySource
import com.twig.core.DirectoryCountSource
import com.twig.core.ChildCounts
import com.twig.core.CopyReadSource
import com.twig.core.FsException
import com.twig.core.NameConflictException
import com.twig.core.PositionedPartialWrite
import com.twig.core.renameWithCaseFallback
import com.twig.core.RandomSource
import com.twig.core.ServerSideCopy
import com.twig.core.UnixMetadata
import com.twig.core.UnixMetadataSource
import com.twig.core.UnixMetadataWrite
import com.twig.core.TransferAttributes
import com.twig.core.MetadataResult
import com.twig.core.XFile
import com.hierynomus.sshj.sftp.RemoteResourceSelector
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Configuration for an SFTP connection; when [keyPath] is non-empty, public-key
 * authentication is used ([password] doubles as the private-key passphrase).
 *
 * [knownHostKey] / [onLearnHostKey] handle host-key TOFU (see
 * [SftpFileSystem.hostKeyVerifier]): empty means "not remembered yet" — the
 * fingerprint is handed to [onLearnHostKey] on first connect so the layer above
 * can persist it; non-empty means it must match, otherwise the connection is
 * refused.
 */
data class SftpConfig(
    val host: String,
    val port: Int = 22,
    val user: String,
    val password: String = "",
    val keyPath: String = "",
    val knownHostKey: String = "",
    val onLearnHostKey: (String) -> Unit = {},
    /**
     * Optional directory the connection is rooted at ("/srv/media" or "srv/media");
     * empty = the server root. Every path the UI sees is relative to it, and
     * [SftpFileSystem.serverPath] translates back.
     */
    val path: String = "",
    val sessionLogin: ((String, (String) -> Unit) -> Unit)? = null,
)

/**
 * SFTP filesystem, based on SSHJ.
 *
 * Connection model: SSH handshake is expensive, so we keep a single persistent
 * connection and lazy-connect on the first operation; SFTP multiplexes requests
 * by ID over one channel, so streaming reads/writes coexist with discrete
 * operations. Host key verification follows TOFU (trust on first use, then
 * reject on change), see [hostKeyVerifier].
 */
class SftpFileSystem(
    private val config: SftpConfig,
    override val scheme: String = SCHEME,
) : FileSystem, com.twig.core.RandomWrite, PositionedPartialWrite, CopyReadSource, DirectoryCountSource, UnixMetadataSource, UnixMetadataWrite, ServerSideCopy, SizedCopySource {

    /** [SftpConfig.path] without the surrounding slashes; "" = rooted at the server root. */
    val interactiveLogin = config.password.isEmpty() && config.keyPath.isEmpty() && config.sessionLogin != null

    private val base = config.path.trim('/')
    override val ownershipDomain = "sftp:${config.host.lowercase()}:${config.port}:${config.user}"

    override val displayName: String =
        "SFTP (${config.host}" + (if (base.isEmpty()) "" else "/$base") + ")"

    /**
     * Visible path → the absolute path on the server. **Every SFTP request argument goes
     * through here**, while everything that builds an [XFile] keeps the visible path.
     *
     * ★ It is `public` because SFTP paths escape this class: the git viewer runs
     * `git -C <path>`, the terminal `cd`s into the current directory and remote commands
     * get a workdir — all of them shell out over the same SSH connection and need the
     * **real** path, not the one on screen. Anything that hands a path to a command must
     * call this, or it will land in the wrong directory.
     */
    fun serverPath(visible: String): String {
        if (base.isEmpty()) return visible
        val rel = visible.trim('/')
        return if (rel.isEmpty()) "/$base" else "/$base/$rel"
    }

    /**
     * The inverse of [serverPath]: an absolute path on the server → the path the UI sees;
     * null when it falls **outside** the connection root and so cannot be shown at all.
     *
     * Needed because paths also travel the other way: a command's output can name
     * directories on the server (`git worktree list` prints absolute paths), and turning
     * one back into an [XFile] means stripping the root again — without it the git
     * viewer's worktree list has the right count and expands into nothing.
     */
    fun visiblePath(server: String): String? {
        if (base.isEmpty()) return server
        val rel = server.trim('/')
        if (rel == base) return "/"
        return if (rel.startsWith("$base/")) "/" + rel.removePrefix("$base/") else null
    }

    @Volatile private var client: SFTPClient? = null
    @Volatile private var ssh: SSHClient? = null

    /**
     * Host-key verification (TOFU: trust on first use).
     *
     * Previously this used SSHJ's `PromiscuousVerifier` — which accepts any host
     * key. The comment said "in a file manager, availability comes first", but
     * the cost is that a man-in-the-middle on the LAN can silently hijack every
     * SFTP connection, on which the user's password auth, file transfers and
     * remote command execution all run.
     *
     * Now: the fingerprint is remembered on first connect (passed to
     * [SftpConfig.onLearnHostKey] for persistence), and on every subsequent
     * connect it must match; mismatch throws [HostKeyChanged], and the layer
     * above surfaces both fingerprints so the user can decide — this is exactly
     * the moment where a host-key change *should* interrupt the user (either
     * the server was reinstalled, or someone is hijacking the connection;
     * either way the user needs to know).
     *
     * There is no interactive "do you trust this?" dialog: that requires
     * splitting a blocking IO into two halves to wait for a UI answer, and
     * :fs-network is a pure JVM module that cannot reach the UI. When the user
     * confirms the server did legitimately change its key, the "Forget host key"
     * entry in the server's long-press menu resets the state.
     */
    class HostKeyChanged(val expected: String, val actual: String) :
        RuntimeException("host key changed: expected $expected, got $actual")

    // Cannot be written as a SAM lambda: HostKeyVerifier has two methods (verify + findExistingAlgorithms)
    private fun hostKeyVerifier(verified: (String) -> Unit) = object : net.schmizz.sshj.transport.verification.HostKeyVerifier {
        override fun verify(hostname: String?, port: Int, key: java.security.PublicKey): Boolean {
            val fp = fingerprintOf(key)
            verified(fp)
            val known = config.knownHostKey
            return when {
                known.isEmpty() -> { config.onLearnHostKey(fp); true } // first encounter: remember it
                known == fp -> true
                else -> throw HostKeyChanged(known, fp)
            }
        }

        /** Do not constrain algorithms (returning an empty list = "no known preference"); let SSHJ negotiate. */
        override fun findExistingAlgorithms(hostname: String?, port: Int): List<String> = emptyList()
    }

    /**
     * SHA-256 fingerprint matching `ssh-keygen -lf` (SSH wire format → SHA-256 →
     * base64 → drop the '=' padding), so users can paste it next to the one
     * their server prints and compare directly.
     * When the SSH wire format cannot be obtained, falls back to hex of the
     * X.509 encoding — it is only compared against our own stored value, so
     * this is good enough.
     */
    private fun fingerprintOf(key: java.security.PublicKey): String = runCatching {
        val wire = net.schmizz.sshj.common.Buffer.PlainBuffer().putPublicKey(key).compactData
        "SHA256:" + b64(java.security.MessageDigest.getInstance("SHA-256").digest(wire))
    }.getOrElse {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(key.encoded)
        "X509:" + d.joinToString("") { b -> "%02x".format(b) }
    }

    /**
     * Standard base64 encoding without '=' padding (this is exactly the form
     * ssh-keygen uses for fingerprints).
     * Hand-rolled: this is a pure JVM module, no `android.util.Base64`;
     * `java.util.Base64` needs API 26, minSdk is 24 — the same pitfall that
     * `ResticCrypto.base64` sidesteps.
     */
    private fun b64(data: ByteArray): String {
        val alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xff
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xff else -1
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xff else -1
            sb.append(alpha[b0 shr 2])
            sb.append(alpha[((b0 and 0x03) shl 4) or (if (b1 < 0) 0 else b1 shr 4)])
            if (b1 >= 0) sb.append(alpha[((b1 and 0x0f) shl 2) or (if (b2 < 0) 0 else b2 shr 6)])
            if (b2 >= 0) sb.append(alpha[b2 and 0x3f])
            i += 3
        }
        return sb.toString()
    }

    /** Creates and authenticates a new SSH connection (not reused); used independently by SFTP and the terminal. */
    class LoginCancelled(cause: Throwable? = null) : FsException("SFTP login failed or cancelled", cause)

    private fun newAuthedClient(): SSHClient {
        // Keepalive: mobile networks / NATs silently kill idle connections after a few minutes, especially when
        // the app goes background; periodic keepalives keep the connection alive and let us detect a real
        // disconnect faster.
        //
        // ★ **The interval has to be armed before `connect()`.** sshj starts the keepalive thread inside
        // `connect()` — `onConnect()` does `if (keepAlive.isEnabled()) keepAlive.start()`, and `isEnabled()` is
        // just `interval > 0`, which is 0 until someone sets it. Setting the interval afterwards leaves the field
        // set, `isEnabled()` true, and the thread **never started** — a connection that sends nothing at all,
        // which is exactly how it was until 2026-09-20 (verified against sshj 0.38 and 0.50: set after connect, the process
        // has an `sshj-Reader` thread and no `sshj-KeepAliveRunner`; set before, both are there).
        //
        // KEEP_ALIVE rather than the default HEARTBEAT: HEARTBEAT sends SSH_MSG_IGNORE, which keeps a NAT entry
        // warm but is never answered, so a connection that died while we were away still looks alive until
        // something is typed into it. KEEP_ALIVE sends keepalive@openssh.com with want-reply and gives up after
        // `maxAliveCount` (5) unanswered ones, which surfaces as a dropped connection the terminal reconnects from.
        val cfg = DefaultConfig().apply { keepAliveProvider = KeepAliveProvider.KEEP_ALIVE }
        val s = SSHClient(cfg)
        s.connection.keepAlive.keepAliveInterval = KEEPALIVE_SECONDS
        var fingerprint = ""
        s.addHostKeyVerifier(hostKeyVerifier { fingerprint = it })
        try {
            s.connect(config.host, config.port)
            if (config.keyPath.isNotEmpty()) {
                val keys = if (config.password.isNotEmpty()) {
                    s.loadKeys(config.keyPath, config.password.toCharArray())
                } else {
                    s.loadKeys(config.keyPath)
                }
                s.authPublickey(config.user, keys)
            } else if (interactiveLogin) {
                checkNotNull(config.sessionLogin).invoke(fingerprint) { password ->
                    try {
                        s.authPassword(config.user, password)
                    } catch (e: net.schmizz.sshj.userauth.UserAuthException) {
                        throw LoginCancelled(e)
                    }
                }
            } else {
                s.authPassword(config.user, config.password)
            }
        } catch (e: Exception) {
            runCatching { s.disconnect() }
            // A changed host key must be reported separately — this is not a
            // "connection failed", it is a security event, and the user must
            // see both fingerprints
            generateSequence(e as Throwable) { it.cause }.filterIsInstance<HostKeyChanged>()
                .firstOrNull()?.let {
                    throw FsException(
                        "Host key differs from the one remembered; connection refused.\n" +
                            "The server may have been reinstalled, or someone may be " +
                            "intercepting the connection. If you are sure it is fine, " +
                            "choose \"Forget host key\" in the server long-press menu.\n" +
                            "Remembered: ${it.expected}\nActual: ${it.actual}",
                        it,
                    )
                }
            if (e is LoginCancelled) throw e
            e.printStackTrace() // logcat W/System.err:twig — debug connection failures with empty e.message
            throw FsException("SFTP connection failed: ${e::class.simpleName}: ${e.message}", e)
        }
        return s
    }

    @Synchronized
    private fun cli(): SFTPClient {
        client?.let { if (ssh?.isConnected == true) return it }
        disconnect()
        val s = newAuthedClient()
        ssh = s
        return SFTPClient(CopyDataEngine(s).apply { init() }).also { client = it }
    }

    /**
     * Auto-reconnect and retry once after a disconnect (screen-off / network sleep can drop
     * the persistent connection). For reads only — see [mutate] for writes.
     *
     * ★ A server's answer ([SFTPException]: no such file, permission denied, …) is final and
     * is reported without retrying, using its status when its description is blank.
     * Treating it like a dropped connection tore the session down and
     * asked again, doubling the latency of every failure for the same answer.
     */
    private fun <T> retry(op: (SFTPClient) -> T): T = try {
        op(cli())
    } catch (e: Exception) {
        if (e is LoginCancelled) throw e
        if (e.isServerAnswer()) throw e.reportSftpFailure()
        disconnect()
        try {
            op(cli())
        } catch (retry: Exception) {
            throw retry.reportSftpFailure(e)
        }
    }

    /**
     * Whether this is the server's reply rather than a failed connection. SSHJ wraps a dropped
     * transport in [SFTPException] too (status UNKNOWN, cause TransportException), so the
     * type alone does not tell them apart — the status code does.
     */
    private fun Exception.isServerAnswer(): Boolean =
        this is SFTPException && statusCode !in CONNECTION_STATUSES

    private fun Exception.reportSftpFailure(previous: Exception? = null): Exception {
        // SSHJ uses the server's description verbatim, even when only a status was sent.
        val reported = if (this is SFTPException && message.isNullOrBlank()) {
            SFTPException(statusCode, "SFTP operation failed: $statusCode").apply {
                initCause(this@reportSftpFailure)
            }
        } else this
        if (previous != null && previous !== reported) reported.addSuppressed(previous)
        return reported
    }

    /**
     * A write (mkdir / rm / rename) with the same reconnect as [retry], plus one question
     * before repeating it: did the first attempt land after all? A connection that drops
     * after the request went out but before the reply came back leaves exactly that state,
     * and blindly repeating turns a success into "already exists" / "no such file"
     * (2026-09-17 review). [landed] checks the intended end state on the new connection.
     */
    private fun mutate(op: (SFTPClient) -> Unit, landed: (SFTPClient) -> Boolean) {
        try {
            op(cli())
        } catch (e: Exception) {
            if (e is LoginCancelled) throw e
            if (e.isServerAnswer()) throw e.reportSftpFailure()
            disconnect()
            try {
                val c = cli()
                if (runCatching { landed(c) }.getOrDefault(false)) return
                op(c)
            } catch (retry: Exception) {
                throw retry.reportSftpFailure(e)
            }
        }
    }

    /**
     * Runs a command on the server, returning stdout; returns null on non-zero
     * exit / failure.
     * Reuses the SFTP persistent SSH connection (one exec session per command);
     * auto-reconnects once on disconnect.
     * Used by the layer above to run remote git and similar server-side operations.
     */
    fun exec(cmd: String): ByteArray? {
        repeat(2) { attempt ->
            try {
                synchronized(this) { cli() } // ensure we are connected
                val session = ssh?.startSession() ?: return null
                try {
                    val c = session.exec(cmd)
                    val out = c.inputStream.readBytes()
                    c.join(30, java.util.concurrent.TimeUnit.SECONDS)
                    return if (c.exitStatus == 0) out else null
                } finally {
                    runCatching { session.close() }
                }
            } catch (e: Exception) {
                if (attempt == 1) return null
                synchronized(this) { disconnect() } // reconnect and try again
            }
        }
        return null
    }

    /** Complete result of a remote command (exit code + both output streams). */
    class ExecResult(val code: Int, val stdout: String, val stderr: String) {
        val ok: Boolean get() = code == 0
    }

    /**
     * Runs a command and brings back the exit code along with stdout and stderr —
     * [exec] only returns stdout on success, which is enough for capability
     * detection but not for user-facing script execution where the failure
     * reason must be visible.
     *
     * Two differences from [exec]:
     * - **Uses a dedicated connection** (same as [openShell]): user scripts may
     *   run for a long time, so they must not occupy the shared connection used
     *   for browsing files, nor stall each other when large files are being moved.
     * - **Reads stdout and stderr on separate threads**: with a single thread
     *   reading stdout first then stderr, the server can fill its stderr buffer
     *   and both sides deadlock.
     */
    fun execFull(cmd: String, timeoutSec: Long = 900): ExecResult {
        val c = newAuthedClient()
        try {
            val session = c.startSession()
            try {
                val cmdCh = session.exec(cmd)
                val out = java.io.ByteArrayOutputStream()
                val err = java.io.ByteArrayOutputStream()
                val t1 = Thread({ runCatching { cmdCh.inputStream.copyTo(out) } }, "twig-exec-out")
                val t2 = Thread({ runCatching { cmdCh.errorStream.copyTo(err) } }, "twig-exec-err")
                t1.start(); t2.start()
                runCatching { cmdCh.join(timeoutSec, java.util.concurrent.TimeUnit.SECONDS) }
                t1.join(3000); t2.join(3000)
                return ExecResult(
                    cmdCh.exitStatus ?: -1,
                    out.toString(Charsets.UTF_8.name()),
                    err.toString(Charsets.UTF_8.name()),
                )
            } finally {
                runCatching { session.close() }
            }
        } finally {
            runCatching { c.disconnect() }
        }
    }

    /**
     * One interactive shell session (with PTY, dedicated SSH connection), for the
     * SSH terminal.
     * All outbound operations (stdin data / window-size changes) are serialized
     * through the same lock: concurrent writes scramble the cipher stream
     * counters, the server's MAC check fails, and the TCP connection is dropped
     * (raw EOF).
     */
    class ShellSession internal constructor(
        private val ownClient: SSHClient,
        private val session: net.schmizz.sshj.connection.channel.direct.Session,
        private val shell: net.schmizz.sshj.connection.channel.direct.Session.Shell,
    ) : java.io.Closeable {
        private val writeLock = Any()
        private var lastCols = -1
        private var lastRows = -1

        val stdout: InputStream get() = shell.inputStream

        /** Writes to remote stdin (serialized). */
        fun write(buf: ByteArray, off: Int, len: Int) {
            synchronized(writeLock) {
                shell.outputStream.write(buf, off, len)
                shell.outputStream.flush()
            }
        }

        /**
         * Synchronizes the remote PTY size (serialized; no-op when the size
         * is unchanged). Returns whether a window-change was actually sent.
         * ★ Must not be called from the Android main thread: SSHJ advances
         * packet sequence / cipher-stream state before writing to the socket,
         * so once NetworkOnMainThreadException is thrown the connection is
         * "poisoned" and the next packet is guaranteed to fail.
         * Failures are not silenced — historically swallowing this exception
         * sent the root-cause investigation on a wild goose chase twice over.
         */
        fun resize(cols: Int, rows: Int): Boolean {
            synchronized(writeLock) {
                if (cols == lastCols && rows == lastRows) return false
                lastCols = cols; lastRows = rows
                return try {
                    shell.changeWindowDimensions(cols, rows, 0, 0)
                    true
                } catch (e: Exception) {
                    System.err.println("twig: window-change failed: $e") // logcat W/System.err
                    false
                }
            }
        }

        val isOpen: Boolean get() = shell.isOpen

        /**
         * Exit code of the remote shell; null = no exit-status received.
         * `getExitStatus()` is declared on `Session.Command`, not on `Session`,
         * but the implementation class `SessionChannel` implements
         * Session/Command/Shell simultaneously, so a cast reaches it.
         */
        val exitStatus: Int? get() = runCatching {
            (session as? net.schmizz.sshj.connection.channel.direct.Session.Command)?.exitStatus
        }.getOrNull()

        /**
         * Whether the remote shell **exited on its own** (`exit` / Ctrl+D), as
         * opposed to the connection being dropped — both look like EOF on stdout,
         * so we must rely on the SSH protocol layer to tell them apart; otherwise
         * a clean exit would also trigger the disconnect auto-reconnect.
         *
         * Two criteria; either one means "clean":
         * - We received `exit-status` (the server sends this on normal channel close);
         * - The transport is still up — channel gone but TCP/SSH transport alive
         *   can only mean the remote end closed this shell; a real disconnect
         *   would take the transport with it.
         *
         * stdout's EOF may arrive before `exit-status`, so wait for the channel
         * to actually close (up to [waitMs]) before drawing a conclusion.
         */
        fun exitedCleanly(waitMs: Long = 2000): Boolean {
            runCatching { session.join(waitMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
            return exitStatus != null || ownClient.isConnected
        }

        override fun close() {
            runCatching { shell.close() }
            runCatching { session.close() }
            runCatching { ownClient.disconnect() }
        }
    }

    /**
     * Opens an interactive shell (xterm-256color PTY). Uses a **dedicated SSH
     * connection**, isolated from SFTP file transfer — sharing one transport
     * makes terminal input trigger "Broken transport EOF" (the server kicks
     * concurrent channel reads/writes) and large file transfers can stall the
     * terminal.
     */
    fun openShell(cols: Int, rows: Int, command: String? = null): ShellSession {
        val c = newAuthedClient()
        return try {
            val s = c.startSession()
            s.allocatePTY("xterm-256color", cols, rows, 0, 0, emptyMap())
            // ★ With a [command], the channel *runs* it instead of starting a bare shell — the way to
            // open a session somewhere other than the home directory without **typing** anything into
            // the shell. Typed input is echoed and lands in that server's history file, which is the
            // user's, not ours; a command on the channel is executed by sshd through the login shell
            // and leaves no trace. The caller ends it with `exec $SHELL`, so what the user gets is
            // still their own interactive shell, not a subshell.
            //
            // The cast is what makes window-change still work: `exec` is typed as `Session.Command`,
            // but sshj answers both that and `Session.Shell` with the same `SessionChannel`, and
            // resizing needs the latter (checked against sshj 0.38 and 0.50 rather than assumed).
            val channel = if (command == null) {
                s.startShell()
            } else {
                s.exec(command) as? net.schmizz.sshj.connection.channel.direct.Session.Shell
                    ?: error("this sshj cannot resize an exec channel")
            }
            ShellSession(c, s, channel)
        } catch (e: Exception) {
            runCatching { c.disconnect() }
            throw FsException("Could not open terminal: ${e.message}", e)
        }
    }

    override fun root(): XFile = XFile(scheme, "/", isDir = true)

    override fun resolve(path: String): XFile = XFile(scheme, path, isDir = true)

    override fun list(dir: XFile): List<XFile> =
        retry { it.ls(serverPath(dir.path)) }
            .map { info ->
                toXFile(join(dir.path, info.name), info.attributes)
            }
            .sortedWith(compareByDescending<XFile> { it.isDir }.thenBy { it.name.lowercase() })

    override fun countChildren(dir: XFile, limit: Int, keepGoing: () -> Boolean): ChildCounts? {
        require(limit > 0)
        if (!keepGoing()) return null
        return retry { c ->
            // Reset on reconnect: a partial traversal must not be counted twice.
            var directories = 0
            var files = 0
            var visibleDirectories = 0
            var visibleFiles = 0
            if (!keepGoing()) return@retry null
            // SSHJ closes the directory handle; BREAK also avoids further READDIR requests.
            c.ls(serverPath(dir.path), RemoteResourceSelector { info ->
                if (!keepGoing()) return@RemoteResourceSelector RemoteResourceSelector.Result.BREAK
                val isDir = if (info.attributes.type == FileMode.Type.SYMLINK) {
                    runCatching { c.stat(serverPath(join(dir.path, info.name))).type }
                        .getOrNull() == FileMode.Type.DIRECTORY
                } else info.attributes.type == FileMode.Type.DIRECTORY
                if (isDir) directories = (directories + 1).coerceAtMost(limit)
                else files = (files + 1).coerceAtMost(limit)
                if (!info.name.startsWith('.')) {
                    if (isDir) visibleDirectories = (visibleDirectories + 1).coerceAtMost(limit)
                    else visibleFiles = (visibleFiles + 1).coerceAtMost(limit)
                }
                if (visibleDirectories >= limit && visibleFiles >= limit) RemoteResourceSelector.Result.BREAK
                else RemoteResourceSelector.Result.CONTINUE
            })
            if (keepGoing()) ChildCounts(directories, files, visibleDirectories, visibleFiles) else null
        }
    }

    /** Read the entry itself; only links need a separate stat for their stream metadata. */
    override fun stat(path: String): XFile? {
        val attrs = runCatching { retry { it.lstat(serverPath(path)) } }.getOrNull() ?: return null
        return toXFile(path, attrs)
    }

    override fun unixMetadata(file: XFile, includeContext: Boolean): UnixMetadata? {
        val attrs = retry { it.lstat(serverPath(file.path)) }
        if (listOf(FileAttributes.Flag.MODE, FileAttributes.Flag.UIDGID,
                FileAttributes.Flag.SIZE, FileAttributes.Flag.ACMODTIME).any { !attrs.has(it) }) return null
        return UnixMetadata(attrs.mode.mask, attrs.uid.toLong() and 0xFFFFFFFFL,
            attrs.gid.toLong() and 0xFFFFFFFFL, attrs.size, attrs.mtime * 1000L,
            attrs.atime * 1000L, changed = null) // SFTP v3 has no inode change time.
    }

    override fun linkTarget(file: XFile): String? =
        file.linkTarget ?: retry { it.readlink(serverPath(file.path)) }

    private fun toXFile(path: String, attrs: FileAttributes): XFile {
        val link = attrs.type == FileMode.Type.SYMLINK
        val sp = serverPath(path)
        val followed = if (link) runCatching { retry { it.stat(sp) } }.getOrNull() else attrs
        val directory = followed?.type == FileMode.Type.DIRECTORY
        return XFile(
            scheme = scheme,
            path = path,
            isDir = directory,
            // Reads follow links; link length is not the size of the stream being copied.
            size = if (directory) 0L else followed?.size ?: -1L,
            lastModified = (followed ?: attrs).mtime * 1000L,
            isSymbolicLink = link,
            linkTarget = if (link) runCatching { retry { it.readlink(sp) } }.getOrNull() else null,
            unixMode = attrs.takeIf { it.has(FileAttributes.Flag.MODE) }?.mode?.mask,
            unixUid = attrs.takeIf { it.has(FileAttributes.Flag.UIDGID) }?.uid?.let { it.toLong() and 0xFFFFFFFFL },
            unixGid = attrs.takeIf { it.has(FileAttributes.Flag.UIDGID) }?.gid?.let { it.toLong() and 0xFFFFFFFFL },
        )
    }

    /** Unlike statExistence, a dangling link still exists. Other server errors must propagate. */
    private fun entryExists(client: SFTPClient, serverPath: String): Boolean =
        entryAttributes(client, serverPath) != null

    override fun openInput(file: XFile): InputStream {
        val rf = retry { it.open(serverPath(file.path)) }
        return object : FilterInputStream(rf.RemoteFileInputStream()) {
            override fun close() {
                try { super.close() } finally { runCatching { rf.close() } }
            }
        }
    }

    override fun openCopyInput(file: XFile, offset: Long): InputStream {
        var chunk = 0
        val rf = retry { client ->
            chunk = minOf(client.sftpEngine.subsystem.localMaxPacketSize, 32 * 1024)
            client.open(serverPath(file.path))
        }
        val limit = chunk
        val input = rf.ReadAheadRemoteFileInputStream(DOWNLOAD_READ_WINDOW, offset)
        return object : InputStream() {
            override fun read(): Int = input.read()

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                return input.read(b, off, minOf(len, limit))
            }

            override fun close() {
                try { input.close() } finally { runCatching { rf.close() } }
            }
        }
    }

    // SFTP supports positioned reads (RemoteFile.read(offset,...)), not O(position) reopen-and-skip,
    // so thumbnails for MKV/mp4 can take the "parse the container precisely + download
    // only the necessary fragments" path (otherwise degrading to time 0 = a black frame).
    override fun randomAccessEfficient(): Boolean = true

    override fun openRandom(file: XFile): RandomSource {
        val rf = retry { it.open(serverPath(file.path)) }
        return object : RandomSource {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int =
                rf.read(position, buffer, offset, length) // SSHJ: returns bytes read, EOF returns -1
            override fun length(): Long = file.size
            override fun close() { runCatching { rf.close() } }
        }
    }

    override fun openRandomWrite(file: XFile): com.twig.core.RandomWriteHandle = retry { client ->
        openSftpRandomWrite(client, serverPath(file.path)) { remote -> writeChunk(client, remote) }
    }

    private class CopyDataEngine(ssh: SSHClient) : SFTPEngine(ssh) {
        // SSHJ 0.38's public extension lookup only supports names containing '@'.
        val supportsCopyData get() = serverExtensions["copy-data"] == "1"
        val supportsHardLink get() = getServerExtensionData("hardlink", "openssh.com") == "1"

        fun makePrivateDirectory(path: String) {
            val req = newRequest(PacketType.MKDIR)
                .putString(path, subsystem.remoteCharset)
                .putFileAttributes(FileAttributes.Builder().withPermissions(0x1C0).build()) // 0700
            request(req).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
        }

        fun hardLink(source: String, link: String) {
            val req = newExtendedRequest("hardlink@openssh.com")
                .putString(source, subsystem.remoteCharset).putString(link, subsystem.remoteCharset)
            request(req).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
        }

        fun renameWithoutOverwrite(source: String, target: String) {
            // SFTP v3 RENAME refuses an existing target. The OpenSSH POSIX extension
            // allows replacement, so it cannot be used for this transfer fast path.
            val req = newRequest(PacketType.RENAME)
                .putString(source, subsystem.remoteCharset).putString(target, subsystem.remoteCharset)
            request(req).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
        }

        class CopyHandle(engine: SFTPEngine, path: String, id: ByteArray) : RemoteFile(engine, path, id) {
            val id get() = handle
        }

        fun openForCopy(path: String, modes: Set<OpenMode>): CopyHandle {
            val req = newRequest(PacketType.OPEN)
                .putString(path, subsystem.remoteCharset)
                .putUInt32(OpenMode.toMask(modes).toLong())
                .putFileAttributes(FileAttributes.EMPTY)
            val reply = request(req).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            return CopyHandle(this, path, reply.ensurePacketTypeIs(PacketType.HANDLE).readBytes())
        }

        fun copyData(source: CopyHandle, target: CopyHandle, offset: Long, length: Long) {
            val req = newExtendedRequest("copy-data")
                .putBytes(source.id).putUInt64(offset).putUInt64(length)
                .putBytes(target.id).putUInt64(offset)
            request(req).retrieve(timeoutMs.toLong(), TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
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
        val engine = cli().sftpEngine as CopyDataEngine
        if (offset == source.size) return false
        checkCancelled()
        if (engine.supportsCopyData && copyData(engine, source, partial, offset, checkCancelled, onBytes)) return true
        if (offset != 0L || !engine.supportsHardLink) return false
        return copyWithCommand(engine, source, partial, checkCancelled, onIndeterminate, onBytes)
    }

    private fun copyData(
        engine: CopyDataEngine,
        source: XFile,
        partial: XFile,
        offset: Long,
        checkCancelled: () -> Unit,
        onBytes: (Long) -> Unit,
    ): Boolean {
        try {
            engine.openForCopy(serverPath(source.path), EnumSet.of(OpenMode.READ)).use { input ->
                val attributes = input.fetchAttributes()
                if (attributes.type != FileMode.Type.REGULAR || attributes.size != source.size) return false
                val modes = if (offset == 0L) EnumSet.of(OpenMode.WRITE, OpenMode.CREAT) else EnumSet.of(OpenMode.WRITE)
                engine.openForCopy(serverPath(partial.path), modes).use { output ->
                    var position = offset
                    while (position < source.size) {
                        checkCancelled()
                        val length = minOf(16L * 1024 * 1024, source.size - position)
                        try {
                            engine.copyData(input, output, position, length)
                        } catch (e: SFTPException) {
                            if (position == offset && e.statusCode == Response.StatusCode.OP_UNSUPPORTED) return false
                            throw e
                        }
                        position += length
                        onBytes(length)
                    }
                }
            }
        } catch (e: SFTPException) {
            throw e.reportSftpFailure()
        }
        checkCancelled()
        return true
    }

    private fun copyWithCommand(
        engine: CopyDataEngine,
        source: XFile,
        partial: XFile,
        checkCancelled: () -> Unit,
        onIndeterminate: () -> Unit,
        onBytes: (Long) -> Unit,
    ): Boolean {
        val sourcePath = serverPath(source.path)
        val partialPath = serverPath(partial.path)
        val directory = join(serverPath(partial.parentPath), ".twig-copy-${UUID.randomUUID()}")
        val input = join(directory, "source")
        val output = join(directory, "output")
        var created = false
        var promoting = false
        try {
            val attributes = engine.lstat(sourcePath)
            if (attributes.type != FileMode.Type.REGULAR || attributes.size != source.size) return false
            engine.makePrivateDirectory(directory)
            created = true
            // Use the unique SFTP-created hard link as the command's source. A shell in a
            // different path namespace cannot accidentally copy another same-named file.
            engine.hardLink(sourcePath, input)
            val linked = engine.lstat(input)
            if (linked.type != FileMode.Type.REGULAR || linked.size != source.size) return false
            engine.open(output, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).close()
            checkCancelled()
            onIndeterminate()
            if (!runCopyCommand(input, output, checkCancelled)) return false
            checkCancelled()
            val copied = engine.lstat(output)
            if (copied.type != FileMode.Type.REGULAR || copied.size != source.size) return false
            // A rejected copy-data request can leave an empty staging file behind.
            val existing = cli().statExistence(partialPath)
            if (existing != null) {
                if (existing.type != FileMode.Type.REGULAR || existing.size != 0L) return false
                engine.remove(partialPath)
            }
            promoting = true
            mutate(
                { it.rename(output, partialPath) },
                { !entryExists(it, output) && entryExists(it, partialPath) },
            )
            onBytes(copied.size)
            checkCancelled()
            return true
        } catch (e: IOException) {
            if (promoting) throw e
            // The command only writes inside its private directory. The transfer can
            // safely fall back to streaming even if the exec channel was interrupted.
            checkCancelled()
            return false
        } finally {
            if (created) {
                for (path in listOf(output, input, directory)) {
                    runCatching {
                        mutate({ client ->
                            if (entryExists(client, path)) {
                                if (path == directory) client.rmdir(path) else client.rm(path)
                            }
                        }, { !entryExists(it, path) })
                    }.onFailure { System.err.println("twig: SFTP copy cleanup failed: ${it.message}") }
                }
            }
        }
    }

    private fun runCopyCommand(input: String, output: String, checkCancelled: () -> Unit): Boolean {
        fun quote(path: String) = "'${path.replace("'", "'\"'\"'")}'"
        val from = quote(input)
        val to = quote(output)
        val ssh = synchronized(this) { ssh } ?: return false
        ssh.startSession().use { session ->
            val command = session.exec(
                "exec </dev/null >/dev/null 2>&1; umask 077; [ -f $from ] && [ ! -L $from ] && exec cp $from $to",
            )
            while (command.isOpen && command.exitStatus == null) {
                checkCancelled()
                Thread.sleep(100)
            }
            return command.exitStatus == 0
        }
    }

    override fun appendPartial(file: XFile): OutputStream = openOutput(file, true)

    override fun openOutput(file: XFile, append: Boolean): OutputStream =
        openOutputAt(file, 0, append)

    override fun openPartialAt(file: XFile, offset: Long): OutputStream =
        openOutputAt(file, offset, append = false)

    private fun openOutputAt(file: XFile, offset: Long, append: Boolean): OutputStream {
        val modes = when {
            append -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.APPEND)
            offset > 0 -> EnumSet.of(OpenMode.WRITE)
            else -> EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)
        }
        var chunk = FALLBACK_WRITE_CHUNK
        val rf = retry { c -> c.open(serverPath(file.path), modes).also { chunk = writeChunk(c, it) } }
        val limit = chunk
        val maxUnconfirmedWrites = if (append) 0 else UPLOAD_WRITE_WINDOW
        return object : FilterOutputStream(rf.RemoteFileOutputStream(offset, maxUnconfirmedWrites)), UploadProgress {
            override var onUpload: ((Long, Long) -> Unit)? = null
            private var sent = offset

            override fun write(b: ByteArray, off: Int, len: Int) {
                var pos = off
                var left = len
                while (left > 0) {
                    val n = minOf(left, limit)
                    out.write(b, pos, n)
                    sent += n
                    onUpload?.invoke(sent, 0)
                    pos += n
                    left -= n
                }
            }
            override fun close() {
                rf.use { super.close() }
            }
        }
    }

    /**
     * How much data one SFTP WRITE can carry.
     *
     * ★ We must chunk ourselves: SSHJ's `RemoteFileOutputStream.write(buf,off,len)`
     * stuffs the whole `len` into **one** SFTP WRITE packet (unlike reads, which
     * naturally short-read), while OpenSSH `sftp-server`'s `SFTP_MAX_MSG_LENGTH`
     * is 256 KB — exceeding it doesn't return an error code, it just does
     * `error("bad message") + exit(11)` — the subsystem process is gone, and
     * the next read on the client reports `EOF while reading packet`, which
     * looks exactly like a disconnect. After `CopyEngine.pipe`'s buffer was
     * raised from 64 KB to 1 MB in 0.21.1 (to speed up SMB), any file larger
     * than 1 MB copied to SFTP would reliably fail; small files were fine.
     *
     * The chosen value mirrors SSHJ's official uploader (`SFTPFileTransfer.Uploader`):
     * channel-negotiated remote max packet size minus the SFTP request header
     * overhead; OpenSSH is usually 32 KB. Upper and lower bounds guard against
     * servers reporting nonsense values.
     */
    private fun writeChunk(c: SFTPClient, rf: net.schmizz.sshj.sftp.RemoteFile): Int = runCatching {
        (c.sftpEngine.subsystem.remoteMaxPacketSize - rf.outgoingPacketOverhead)
            .coerceIn(8 * 1024, 128 * 1024)
    }.getOrDefault(FALLBACK_WRITE_CHUNK)

    override fun mkdir(parent: XFile, name: String): XFile {
        val path = join(parent.path, name)
        val sp = serverPath(path)
        mutate({ it.mkdir(sp) }, { it.statExistence(sp)?.type == FileMode.Type.DIRECTORY })
        return XFile(scheme, path, isDir = true)
    }

    override fun delete(file: XFile) {
        // Directory links are browsable, but deletion must never recurse into their targets.
        val link = retry { it.lstat(serverPath(file.path)) }.type == FileMode.Type.SYMLINK
        if (file.isDir && !link) {
            for (child in list(file)) delete(child)
            val sp = serverPath(file.path)
            mutate({ it.rmdir(sp) }, { !entryExists(it, sp) })
        } else {
            val sp = serverPath(file.path)
            mutate({ it.rm(sp) }, { !entryExists(it, sp) })
        }
    }

    override fun rename(file: XFile, newName: String): XFile =
        renameWithCaseFallback(file, newName) { source, name ->
            val to = join(source.parentPath, name)
            val from = serverPath(source.path)
            val dest = serverPath(to)
            try {
                mutate({ it.rename(from, dest) }, { !entryExists(it, from) && entryExists(it, dest) })
            } catch (failure: SFTPException) {
                if (failure.statusCode == Response.StatusCode.FILE_ALREADY_EXISTS) throw NameConflictException(name)
                // Some SFTP v3 servers report a case collision as generic FAILURE.
                if (failure.statusCode == Response.StatusCode.FAILURE &&
                    source.name != name && source.name.equals(name, ignoreCase = true)
                ) {
                    val caseAlias = try {
                        retry { client ->
                            val original = entryAttributes(client, from)
                            val destination = entryAttributes(client, dest)
                            original != null && destination?.sameMoveEntry(original) == true &&
                                client.ls(serverPath(source.parentPath)).singleOrNull {
                                    it.name.equals(name, ignoreCase = true)
                                }?.name == source.name
                        }
                    } catch (probe: Exception) {
                        failure.addSuppressed(probe)
                        false
                    }
                    if (caseAlias) throw NameConflictException(name)
                }
                throw failure
            }
            source.copy(path = to)
        }

    override fun moveWithin(src: XFile, destDir: XFile, newName: String): Boolean {
        if (src.scheme != scheme || destDir.scheme != scheme) return false
        val from = serverPath(src.path)
        val to = serverPath(join(destDir.path, newName))
        if (from == to) throw FsException("Source and destination are the same: $newName")
        val engine = cli().sftpEngine as CopyDataEngine
        val original = engine.lstat(from)
        try {
            engine.renameWithoutOverwrite(from, to)
            return true
        } catch (e: IOException) {
            if (e.isServerAnswer()) {
                val status = (e as SFTPException).statusCode
                // SFTP v3 has no EXDEV status. A server can report a cross-filesystem
                // rename as FAILURE, so only decline when both paths confirm no move.
                if (status in setOf(Response.StatusCode.FAILURE, Response.StatusCode.OP_UNSUPPORTED)) {
                    val current = retry { entryAttributes(it, from) }
                    if (current?.sameMoveEntry(original) == true && !retry { entryExists(it, to) }) return false
                }
                throw e.reportSftpFailure()
            }

            disconnect()
            try {
                val landed = retry { client ->
                    !entryExists(client, from) && entryAttributes(client, to)?.sameMoveEntry(original) == true
                }
                if (landed) return true
            } catch (probe: Exception) {
                e.addSuppressed(probe)
            }
            throw FsException("Could not confirm SFTP move of ${src.name}: ${e.message}", e)
        }
    }

    private fun entryAttributes(client: SFTPClient, path: String): FileAttributes? = try {
        client.lstat(path)
    } catch (e: SFTPException) {
        if (e.statusCode == Response.StatusCode.NO_SUCH_FILE) null else throw e
    }

    private fun FileAttributes.sameMoveEntry(other: FileAttributes): Boolean =
        type == other.type && size == other.size && mtime == other.mtime && mode.mask == other.mode.mask &&
            uid == other.uid && gid == other.gid

    override fun exists(file: XFile): Boolean =
        runCatching { retry { entryExists(it, serverPath(file.path)) } }.getOrDefault(false)

    override fun createSymbolicLink(parent: XFile, name: String, target: String): XFile {
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name)
        val path = join(parent.path, name)
        val sp = serverPath(path)
        mutate({ it.symlink(target, sp) }, { it.lstat(sp).type == FileMode.Type.SYMLINK && it.readlink(sp) == target })
        return XFile(scheme, path, false, isSymbolicLink = true, linkTarget = target)
    }

    // SETSTAT sends UID and GID together, so independent edits must read and write the pair in order.
    private val metadataLock = Any()

    override fun applyMetadata(file: XFile, attributes: TransferAttributes): MetadataResult = synchronized(metadataLock) {
        if (attributes.mode == null && attributes.uid == null && attributes.gid == null && attributes.modified == null)
            return@synchronized MetadataResult(true)
        val sp = serverPath(file.path)
        val current = retry { it.lstat(sp) }
        val ownerChange = (attributes.uid != null && attributes.uid != (current.uid.toLong() and 0xFFFFFFFFL)) ||
            (attributes.gid != null && attributes.gid != (current.gid.toLong() and 0xFFFFFFFFL))
        // SFTP v3 SETSTAT follows symlinks; never use it to change the link's target.
        if (current.type == FileMode.Type.SYMLINK) return@synchronized MetadataResult(!ownerChange)
        fun set(owner: Boolean) {
            val builder = FileAttributes.Builder()
            if (owner) builder.withUIDGID(attributes.uid?.toInt() ?: current.uid, attributes.gid?.toInt() ?: current.gid)
            attributes.mode?.let {
                val mode = it and 0xFFF
                if (owner || current.mode.mask and 0xFFF != mode) builder.withPermissions(mode)
            }
            attributes.modified?.let { builder.withAtimeMtime(current.atime, it / 1000) }
            retry { it.setattr(sp, builder.build()) }
        }
        var complete = true
        try { set(ownerChange) } catch (error: SFTPException) {
            if (!ownerChange || error.statusCode != Response.StatusCode.PERMISSION_DENIED) throw error
            // An unprivileged account may set mode/time even when chown is refused.
            set(false)
            complete = false
        }
        // Servers may clear setuid/setgid during chown; set them in a later request.
        if (ownerChange && attributes.mode != null && attributes.mode!! and 0xC00 != 0) {
            retry { it.setattr(sp, FileAttributes.Builder().withPermissions(attributes.mode!! and 0xFFF).build()) }
        }
        MetadataResult(complete, attributes.modified != null, attributes.modified?.let { it / 1000 * 1000 })
    }

    override fun setModifiedTime(file: XFile, time: Long): Boolean = runCatching {
        val current = retry { it.lstat(serverPath(file.path)) }
        if (current.type == FileMode.Type.SYMLINK) return false
        val sec = time / 1000
        // SFTPv3's atime/mtime come as a pair, and the protocol has no notion of
        // "change mtime only"; with no better source for atime, just move it
        // along with mtime
        retry { it.setattr(serverPath(file.path), net.schmizz.sshj.sftp.FileAttributes.Builder().withAtimeMtime(sec, sec).build()) }
        true
    }.getOrDefault(false)

    fun disconnect() {
        runCatching { client?.close() }
        runCatching { ssh?.disconnect() }
        client = null
        ssh = null
    }

    private fun join(dir: String, name: String): String =
        if (dir.endsWith("/")) "$dir$name" else "$dir/$name"

    companion object {
        const val SCHEME = "sftp"

        /**
         * Seconds between keepalives. Short enough for the most impatient carrier NAT (some recycle an idle
         * TCP entry after a minute), and with sshj's default `maxAliveCount` of 5 it also means a connection
         * that died while the screen was off is noticed about 75 seconds in, instead of on the next key press.
         */
        private const val KEEPALIVE_SECONDS = 15

        /** SFTP statuses that describe the connection, not the file ([isServerAnswer]). */
        private val CONNECTION_STATUSES = setOf(
            Response.StatusCode.UNKNOWN,
            Response.StatusCode.NO_CONNECTION,
            Response.StatusCode.CONNECITON_LOST,
        )

        /** Conservative chunk size when the negotiated value is unavailable (OpenSSH's channel packet limit is 32 KB). */
        private const val FALLBACK_WRITE_CHUNK = 32 * 1024 - 1024
        // Match SSHJ's uploader while keeping the per-request payload bounded.
        private const val UPLOAD_WRITE_WINDOW = 16
        private const val DOWNLOAD_READ_WINDOW = 16

        init {
            ensureFullBouncyCastle()
        }

        /**
         * The "BC" bundled with Android is a stripped-down build (missing X25519/EdDSA
         * etc.), so once SSHJ detects it, it stops registering the full BouncyCastle
         * shipped in our dependencies, and the curve25519-sha256 handshake fails with
         * "no such algorithm x25519". Here we evict the fake system BC and replace it
         * with the full version (append-registered, not stealing the preferred-provider
         * slot for TLS and other algorithms).
         */
        private fun ensureFullBouncyCastle() {
            runCatching {
                val full = org.bouncycastle.jce.provider.BouncyCastleProvider()
                val cur = java.security.Security.getProvider("BC")
                if (cur == null || cur.javaClass !== full.javaClass) {
                    java.security.Security.removeProvider("BC")
                    java.security.Security.addProvider(full)
                }
            }
        }
    }
}
