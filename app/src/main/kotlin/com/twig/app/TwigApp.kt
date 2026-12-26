package com.twig.app

import android.app.Application
import android.content.Context
import com.twig.app.ui.index.InstantIndexSearchState
import com.twig.core.FsRegistry
import com.twig.fs.archive.SevenZFileSystem
import com.twig.fs.archive.SingleFileSystem
import com.twig.fs.archive.TarFileSystem
import com.twig.fs.archive.ZipFileSystem
import com.twig.fs.local.LocalFileSystem

/** App entry point: apply the persisted theme as early as possible to avoid startup flash; also register the base sources that don't depend on user configuration. */
class TwigApp : Application() {
    internal val instantIndexSearchState = InstantIndexSearchState()
    internal val editorSearchState = com.twig.app.ui.largeeditor.EditorSearchState()

    override fun onCreate() {
        super.onCreate()
        // The disposable regex process needs no filesystem registry, privileged access or UI state.
        if (com.twig.app.ui.largeeditor.RegexWorkerService.workerProcess()) return
        registerActivityLifecycleCallbacks(ServerCertificateTrust)
        registerActivityLifecycleCallbacks(com.twig.app.ui.OperationFeedback)
        AppTheme.install(this)
        // TODO(1.21): Temporary migration for website shortcuts pinned before the ui package split.
        // Remove this refresh in 1.21.
        com.twig.app.ui.website.WebsiteDialogs.refreshShortcuts(this)
        // Read the decoding priority list once into memory: subtitle / lyrics
        // callers don't carry a Context.
        // Also inject it into the core-fs hook — the media server's lyrics come
        // back from the server as a text string (not an openInput() stream),
        // and that side in fs-network cannot reach this preference itself.
        TextCodec.load(this)
        com.twig.core.TextDecoding.decode = { TextCodec.decode(it).text }
        registerBaseFs(this)
        MediaScan.install(this) // local writes → notify the system media store, so copied photos show up in Gallery
        Privileged.restore(this) // if root/Shizuku was on last time, reconnect it in the background (silently stay off on failure)
        // Terminal sessions outlive their Activity; the session list needs a Context so its foreground
        // service can follow it (see TermManager.attach / TerminalService).
        com.twig.app.ui.terminal.TermManager.attach(this)
    }

    companion object {
        /**
         * Base file systems (local / archives / SAF / apps / external content://
         * sources).
         * ★ Must be registered in Application, not just in MainActivity — the
         * "Open with Twig" entry ([ui.ViewIntentActivity]) and the share-target
         * paths can cold-start the process with no main UI present, and at that
         * point FsRegistry is still empty, so a viewer asking for a FileSystem
         * would throw "file system not registered".
         */
        fun registerBaseFs(ctx: Context) {
            val app = ctx.applicationContext
            LocalFileSystem.symbolicLinkTarget = { path ->
                try { android.system.Os.readlink(path) } catch (_: android.system.ErrnoException) { null }
            }
            LocalFileSystem.unixMetadataReader = UnixFiles::stat
            LocalFileSystem.unixMetadataWriter = UnixFiles::apply
            LocalFileSystem.symbolicLinkWriter = UnixFiles::symlink
            LocalFileSystem.selinuxContextReader = UnixFiles::context
            FsRegistry.register(LocalFileSystem(
                unixModifiedHasMillis = android.os.Build.VERSION.SDK_INT >= 27,
                hasReadWriteAccess = UnixFiles::hasReadWriteAccess,
                openExclusiveOutput = if (android.os.Build.VERSION.SDK_INT >= 26) UnixFiles::openExclusiveOutput else null,
            ))
            FsRegistry.register(ZipFileSystem { TextCodec.preferred })
            FsRegistry.register(SevenZFileSystem())
            FsRegistry.register(TarFileSystem())
            // Single-file compression: one scheme per format, one shared implementation
            FsRegistry.register(SingleFileSystem.gzip())
            FsRegistry.register(SingleFileSystem.xz())
            FsRegistry.register(SingleFileSystem.bzip2())
            // zstd is the one codec :fs-archive cannot decode on its own (JNI, and that
            // module is plain JVM) — hand it the stream wrapper here
            FsRegistry.register(SingleFileSystem.zstd { com.twig.fs.zstd.ZstdInputStream(it) })
            rarFileSystem()?.let { FsRegistry.register(it) } // the libre flavor has no RAR, see RarSupport.kt
            FsRegistry.register(SafFileSystem(app))
            AndroidDataAccess.install(app)
            FsRegistry.register(AppsFileSystem(app))
            FsRegistry.register(TrashFileSystem(app))
            FsRegistry.register(ShareSourceFileSystem(app))
        }
    }
}
