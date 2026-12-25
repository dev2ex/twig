package com.twig.app.ui.largeeditor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import com.twig.core.edit.RegexRunner
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Owned by one batch operation. Bind on main; synchronous match IPC runs only on session IO. */
internal class RegexProcess(private val context: Context, private val active: AtomicBoolean) : RegexRunner, Closeable {
    companion object { private val worker = Mutex() }
    private var ownsWorker = false
    private val handler = Handler(Looper.getMainLooper())
    private var connection: ServiceConnection? = null
    private var binder: IBinder? = null
    @Volatile private var pid = -1
    @Volatile private var closed = false
    private val directory = File(context.cacheDir, "large-editor").apply { mkdirs() }
    private val input = File.createTempFile("regex-input-", ".tmp", directory)
    private val output = File.createTempFile("regex-output-", ".tmp", directory)
    suspend fun connect(waitForWorker: Boolean = false) {
        // Highlighting and counting share one killable service. Wait without blocking the UI.
        if (waitForWorker) worker.lock(this)
        else check(worker.tryLock(this)) { "Another editor is using the regex worker" }
        if (closed || !active.get()) {
            worker.unlock(this)
            throw kotlinx.coroutines.CancellationException("Regex request cancelled")
        }
        ownsWorker = true
        bindWorker()
    }

    private suspend fun bindWorker() = suspendCancellableCoroutine<Unit> { continuation ->
        val timeout = Runnable {
            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Regex worker did not start"))
            close()
        }
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (!continuation.isActive || closed) return
                try {
                    val data = Parcel.obtain(); val reply = Parcel.obtain()
                    try {
                        check(service.transact(RegexWorkerService.PID, data, reply, 0))
                        pid = reply.readInt()
                        check(pid > 0 && pid != Process.myPid()) { "Regex requires a separate worker process" }
                    } finally { data.recycle(); reply.recycle() }
                    binder = service; handler.removeCallbacks(timeout); continuation.resume(Unit)
                } catch (e: Exception) {
                    handler.removeCallbacks(timeout); continuation.resumeWithException(e); close()
                }
            }
            override fun onServiceDisconnected(name: ComponentName) { binder = null; pid = -1 }
            override fun onNullBinding(name: ComponentName) {
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Regex worker unavailable"))
                close()
            }
        }
        connection = conn
        continuation.invokeOnCancellation { handler.post { handler.removeCallbacks(timeout); close() } }
        if (!context.bindService(Intent(context, RegexWorkerService::class.java), conn, Context.BIND_AUTO_CREATE)) {
            connection = null; continuation.resumeWithException(IllegalStateException("Cannot start regex worker"))
        } else handler.postDelayed(timeout, 5000)
    }
    fun cancel() { active.set(false); terminate() }
    private fun terminate() {
        val worker = pid
        if (worker > 0 && worker != Process.myPid()) Process.killProcess(worker)
        pid = -1
    }
    override fun matches(text: String, pattern: String, replacement: String, emit: (Int, Int, String) -> Unit) {
        check(active.get() && !closed) { "Replacement cancelled" }
        batch(listOf(text), pattern, replacement) { _, start, end, value -> emit(start, end, value) }
    }
    override fun batch(lines: List<String>, pattern: String, replacement: String, emit: (Int, Int, Int, String) -> Unit) {
        execute(lines, pattern, replacement, -1, false, emit)
    }
    override fun first(lines: List<String>, pattern: String, replacement: String, from: Int, skipEmpty: Boolean,
        emit: (Int, Int, Int, String) -> Unit) {
        execute(lines, pattern, replacement, from, skipEmpty, emit)
    }
    private fun execute(lines: List<String>, pattern: String, replacement: String, from: Int, skipEmpty: Boolean,
        emit: (Int, Int, Int, String) -> Unit) {
        check(active.get() && !closed) { "Replacement cancelled" }
        DataOutputStream(input.outputStream().buffered()).use { out ->
            out.writeInt(lines.size)
            for (line in lines) {
                val bytes = line.toByteArray(Charsets.UTF_8)
                out.writeInt(bytes.size); out.write(bytes)
            }
        }
        val service = binder ?: error("Regex worker disconnected")
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        val timedOut = AtomicBoolean(false)
        val timeout = Runnable { timedOut.set(true); terminate() }
        handler.postDelayed(timeout, 2000)
        try {
            data.writeString(input.path); data.writeString(output.path)
            data.writeString(pattern); data.writeString(replacement)
            data.writeInt(from); data.writeInt(if (skipEmpty) 1 else 0)
            check(service.transact(RegexWorkerService.MATCH, data, reply, 0))
            check(!timedOut.get()) { "Regex timed out" }
            reply.readString()?.let { error(it) }
        } catch (e: android.os.RemoteException) {
            error(if (timedOut.get()) "Regex timed out" else if (!active.get()) "Replacement cancelled" else "Regex worker stopped")
        } finally { handler.removeCallbacks(timeout); data.recycle(); reply.recycle() }
        DataInputStream(output.inputStream().buffered()).use { stream ->
            var records = 0
            while (true) {
                check(active.get()) { "Replacement cancelled" }
                val line = stream.readInt()
                if (line == -1) { check(stream.read() == -1); break }
                val start = stream.readInt()
                val end = stream.readInt(); val n = stream.readInt()
                require(++records <= RegexWorkerService.MAX_MATCHES && n in 0..JavaLimits.MAX_UTF8_REPLACEMENT)
                val bytes = ByteArray(n); stream.readFully(bytes)
                emit(line, start, end, bytes.toString(Charsets.UTF_8))
            }
        }
    }
    override fun close() {
        if (closed) return
        closed = true; terminate()
        connection?.let { runCatching { context.unbindService(it) } }; connection = null
        input.delete(); output.delete()
        if (ownsWorker) { ownsWorker = false; worker.unlock(this) }
    }
    private object JavaLimits { const val MAX_UTF8_REPLACEMENT = 4 * 1024 * 1024 }
}
