package com.twig.app.ui.largeeditor

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.twig.core.edit.JavaRegexRunner
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** A separate app process makes native Android regex backtracking genuinely cancellable. */
class RegexWorkerService : Service() {
    companion object {
        const val PID = IBinder.FIRST_CALL_TRANSACTION
        const val MATCH = PID + 1
        const val MAX_OUTPUT = 32L * 1024 * 1024
        const val MAX_MATCHES = 263000
        fun workerProcess(): Boolean = try {
            File("/proc/self/cmdline").readText().trimEnd('\u0000').endsWith(":large_regex")
        } catch (_: Exception) { false }

        /** File protocol keeps both Binder transactions and heap use bounded, even for many matches. */
        internal fun evaluate(input: File, output: File, pattern: String, replacement: String,
            from: Int = -1, skipEmpty: Boolean = false) {
            // Matcher.group(String) was added in API 26. Escaped dollars remain ordinary literals.
            if (android.os.Build.VERSION.SDK_INT < 26) {
                var index = 0
                while (index < replacement.length) {
                    val c = replacement[index++]
                    if (c == '\\' && index < replacement.length) index++
                    else require(c != '$' || index >= replacement.length || replacement[index] != '{') {
                        "Named replacements require Android 8 or newer; use numbered references such as ${'$'}1"
                    }
                }
            }
            require(input.length() <= com.twig.core.edit.BatchReplace.MAX_REGEX_RANGE_BYTES * 3L + 4096)
            var count = 0
            var size = 0L
            DataInputStream(input.inputStream().buffered()).use { source ->
                val lines = source.readInt()
                require(lines in 1..512)
                DataOutputStream(output.outputStream().buffered()).use { out ->
                    for (line in 0 until lines) {
                        val n = source.readInt()
                        require(n in 0..com.twig.core.edit.BatchReplace.MAX_REGEX_RANGE_BYTES * 3)
                        val text = ByteArray(n).also { source.readFully(it) }.toString(Charsets.UTF_8)
                        val writeHit = { start: Int, end: Int, value: String ->
                            val bytes = value.toByteArray(Charsets.UTF_8)
                            size += 16L + bytes.size
                            require(++count <= MAX_MATCHES && size <= MAX_OUTPUT) { "Regex output exceeds the per-range limit" }
                            out.writeInt(line); out.writeInt(start); out.writeInt(end); out.writeInt(bytes.size); out.write(bytes)
                        }
                        if (from < 0) JavaRegexRunner.matches(text, pattern, replacement, writeHit)
                        else {
                            JavaRegexRunner.first(listOf(text), pattern, replacement, if (line == 0) from else 0,
                                line == 0 && skipEmpty) { _, start, end, value -> writeHit(start, end, value) }
                            if (count > 0) break
                        }
                    }
                    if (from < 0) check(source.read() == -1)
                    out.writeInt(-1)
                }
            }
        }
    }
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == PID) { reply!!.writeInt(Process.myPid()); return true }
            if (code != MATCH) return super.onTransact(code, data, reply, flags)
            val input = File(data.readString()!!).canonicalFile
            val output = File(data.readString()!!).canonicalFile
            val pattern = data.readString()!!
            val replacement = data.readString()!!
            try {
                val dir = File(cacheDir, "large-editor").canonicalFile
                require(input.parentFile == dir && output.parentFile == dir)
                evaluate(input, output, pattern, replacement, data.readInt(), data.readInt() != 0)
                reply!!.writeString(null)
            } catch (e: Exception) { reply!!.writeString(e.message ?: e.javaClass.simpleName) }
            catch (_: StackOverflowError) { reply!!.writeString("Regex exceeded the worker stack limit") }
            return true
        }
    }
    override fun onBind(intent: Intent): IBinder = binder
}
