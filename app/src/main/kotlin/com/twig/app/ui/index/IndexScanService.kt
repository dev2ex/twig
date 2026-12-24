package com.twig.app.ui.index

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.twig.app.MainActivity
import com.twig.app.R
import com.twig.app.index.IndexStorageLimitException
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.twig.app.ui.OperationFeedback
import com.twig.app.ui.ScanLimits
import com.twig.app.ui.TransferService
import com.twig.app.ui.pane.DirStat

/** Owns the explicit generation job independently of the progress dialog. */
class IndexScanService : Service() {
    internal data class Outcome(val message: String, val cancelled: Boolean = false, val failed: Boolean = false)

    internal data class Progress(
        val directory: String,
        val stats: DirStat = DirStat(),
        val waiting: Boolean = false,
        val outcome: Outcome? = null,
    )

    // Session state is main-thread confined, except for the latest path written by traversal.
    internal class Session(val id: Int, val root: XFile) {
        val progress = MutableStateFlow(Progress(root.path))
        @Volatile var directory = root.path
        var dialogAttached = false
        var cancelled = false
            private set
        var job: Job? = null

        fun cancel() {
            cancelled = true
            job?.cancel()
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private lateinit var notifications: NotificationManager
    private var running: Session? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notifications.createNotificationChannel(
                NotificationChannel(TransferService.CHANNEL, getString(R.string.transfer_channel),
                    NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Release the foreground slot even if backend I/O is still unwinding.
        running?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = active
        if (session == null) {
            stopSelf(startId)
        } else if (intent?.action == ACTION_CANCEL) {
            if (session.id == intent.getIntExtra(EXTRA_SESSION, 0)) session.cancel()
        } else if (running == null) {
            running = session
            startForeground(NOTIFICATION_ID, notification(session, session.progress.value))
            session.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                var outcome = Outcome(getString(R.string.dialog_cancel), cancelled = true)
                try {
                    if (!session.cancelled) {
                        outcome = scan(session)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    outcome = failure(e)
                } finally {
                    finish(session, outcome)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun failure(error: Exception): Outcome {
        android.util.Log.w("twig-index", "Index generation failed", error)
        val reason = when (error) {
            is IndexStorageLimitException -> getString(R.string.index_import_limit)
            is SecurityException -> getString(R.string.index_read_failed)
            else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: getString(R.string.err_failed)
        }
        return Outcome(reason, failed = true)
    }

    private suspend fun scan(session: Session): Outcome = coroutineScope {
        val published = AtomicBoolean()
        val writeFailure = AtomicReference<Exception>()
        val initial = session.progress.value
        val updates = launch {
            var lastNotification = initial
            var ticks = 0
            while (isActive) {
                delay(UI_REFRESH_MS)
                val current = session.progress.value
                val directory = session.directory
                if (current.directory != directory) {
                    session.progress.value = current.copy(directory = directory)
                }
                if (++ticks == 5) {
                    ticks = 0
                    val snapshot = session.progress.value
                    if (snapshot != lastNotification) {
                        runCatching { notifications.notify(NOTIFICATION_ID, notification(session, snapshot)) }
                        lastNotification = snapshot
                    }
                }
            }
        }
        try {
            generationStats(applicationContext, session.root, onPublished = { published.set(true) },
                onWaiting = { session.progress.value = session.progress.value.copy(waiting = true) },
                onDirectory = { session.directory = it },
                onFailure = { writeFailure.compareAndSet(null, it) },
            ).collect { stats ->
                session.progress.value = Progress(session.directory, stats)
            }
        } finally {
            updates.cancel()
        }
        val stats = session.progress.value.stats
        val error = writeFailure.get()
        when {
            error != null -> failure(error)
            stats.failed -> Outcome(getString(R.string.index_read_failed), failed = true)
            stats.scanEntryLimitReached ->
                Outcome(getString(R.string.index_scan_entry_limit, ScanLimits.MAX_ENTRIES), failed = true)
            published.get() -> Outcome(getString(R.string.index_generated))
            else -> Outcome(getString(R.string.index_update_incomplete), failed = true)
        }
    }

    private fun finish(session: Session, outcome: Outcome) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        running = null
        active = null
        session.job = null
        session.progress.value = session.progress.value.copy(outcome = outcome)
        completed.tryEmit(Unit)
        OperationFeedback.finished(
            this, getString(R.string.index_generate), outcome.message,
            cancelled = outcome.cancelled, failed = outcome.failed,
            openIntent = MainActivity.indexScanIntent(this),
            showToast = !session.dialogAttached && !outcome.cancelled,
        )
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(session: Session, progress: Progress): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, TransferService.CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val open = PendingIntent.getActivity(
            this, 0, MainActivity.indexScanIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this, session.id, Intent(this, IndexScanService::class.java).setAction(ACTION_CANCEL)
                .putExtra(EXTRA_SESSION, session.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val counts = if (progress.waiting) getString(R.string.index_updating) else progress.stats.generationCounts(this)
        return builder.setContentTitle(getString(R.string.index_generate))
            .setContentText(progress.directory)
            .setStyle(Notification.BigTextStyle().bigText(progress.directory + "\n" + counts))
            .setSmallIcon(R.drawable.ic_refresh)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_close), getString(R.string.dialog_cancel), cancel,
            ).build())
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 4303
        private const val UI_REFRESH_MS = 200L
        private const val ACTION_CANCEL = "com.twig.app.INDEX_SCAN_CANCEL"
        private const val EXTRA_SESSION = "index_scan_session"
        private var nextId = 0
        internal var active: Session? = null
            private set

        private val completed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        internal val completions = completed.asSharedFlow()

        internal fun start(ctx: Context, root: XFile) {
            if (active != null) return
            val session = Session(++nextId, root)
            active = session
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, IndexScanService::class.java))
            } catch (e: Exception) {
                active = null
                throw e
            }
        }
    }
}
