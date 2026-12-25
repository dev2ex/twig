package com.twig.app.ui.largeeditor

import android.app.Application
import android.content.ComponentName
import android.os.*
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import java.io.File
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24, 34])
class RegexProcessTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val workerPid = 98765
    @Before fun setup() { ShadowProcess.clearKilledProcesses() }
    private fun worker(block: (Parcel, Parcel) -> Unit) {
        val service = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == RegexWorkerService.PID) reply!!.writeInt(workerPid)
                else block(data, reply!!)
                return true
            }
        }
        shadowOf(app).setBindServiceCallsOnServiceConnectedDirectly(true)
        shadowOf(app).setComponentNameAndServiceForBindService(ComponentName(app, RegexWorkerService::class.java), service)
    }
    @Test fun `count waits for highlighting to release the regex worker`() = runBlocking {
        worker { _, _ -> fail() }
        RegexProcess(app, AtomicBoolean(true)).use { highlight ->
            highlight.connect()
            RegexProcess(app, AtomicBoolean(true)).use { count ->
                val job = launch { count.connect(waitForWorker = true) }
                yield()
                assertTrue(job.isActive)
                highlight.close()
                job.join()
                assertFalse(job.isCancelled)
            }
        }
    }
    @Test fun `bounded IPC forwards matches and only kills the worker on close`() {
        worker { data, reply ->
            val input = File(data.readString()!!); val output = File(data.readString()!!)
            RegexWorkerService.evaluate(input, output, data.readString()!!, data.readString()!!, data.readInt(), data.readInt() != 0)
            reply.writeString(null)
        }
        val process = RegexProcess(app, AtomicBoolean(true))
        try {
            runBlocking { process.connect() }
            val hits = ArrayList<Pair<Int, Int>>()
            process.first(listOf("foo foo foo", "foo"), "foo", "", 3, false) { line, start, _, _ ->
                hits.add(line to start)
            }
            assertEquals(listOf(0 to 4), hits)
            val values = ArrayList<String>()
            process.batch(listOf("a=12", "b=3"), "([ab])=(\\d+)", "${'$'}2${'$'}1") { line, a, b, value -> values.add("$line:$a:$b:$value") }
            assertEquals(listOf("0:0:4:12a", "1:0:3:3b"), values)
        } finally { process.close() }
        assertTrue(ShadowProcess.wasKilled(workerPid))
        assertFalse(ShadowProcess.wasKilled(Process.myPid()))
    }
    @Test fun `deadline kills blocked worker and reports timeout without changing cancellation state`() {
        blocked(false)
    }
    @Test fun `cancel kills blocked worker and releases the next operation`() {
        blocked(true)
    }
    private fun blocked(cancel: Boolean) {
        val entered = CountDownLatch(1)
        worker { _, _ ->
            entered.countDown()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!ShadowProcess.wasKilled(workerPid) && System.nanoTime() < until) Thread.sleep(2)
            throw DeadObjectException()
        }
        val active = AtomicBoolean(true)
        val process = RegexProcess(app, active)
        try {
            runBlocking { process.connect() }
            val result = CompletableFuture.supplyAsync {
                try { process.matches("a", "a", "b") { _, _, _ -> }; null }
                catch (e: Exception) { e }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            if (cancel) process.cancel() else shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2100))
            assertTrue(ShadowProcess.wasKilled(workerPid))
            assertFalse(ShadowProcess.wasKilled(Process.myPid()))
            assertEquals(if (cancel) "Replacement cancelled" else "Regex timed out", result.get(3, TimeUnit.SECONDS)?.message)
            assertEquals(!cancel, active.get())
        } finally { process.close() }
        // A failed job must release the single-worker lease.
        val next = RegexProcess(app, AtomicBoolean(true))
        try { runBlocking { next.connect() } } finally { next.close() }
    }
    @Test fun `second editor cannot take over an active regex process`() {
        worker { _, _ -> }
        val first = RegexProcess(app, AtomicBoolean(true)); val second = RegexProcess(app, AtomicBoolean(true))
        try {
            runBlocking { first.connect() }
            assertThrows(IllegalStateException::class.java) { runBlocking { second.connect() } }
            second.close()
            assertFalse(ShadowProcess.wasKilled(workerPid))
        } finally { first.close(); second.close() }
    }
}
