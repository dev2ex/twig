package com.twig.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.twig.app.share.ShareTreeLabels
import com.twig.app.databinding.ActionStripBinding
import com.twig.app.databinding.ActivityMainBinding
import com.twig.app.databinding.DialogFtpBinding
import com.twig.app.databinding.DialogSmbBinding
import com.twig.app.databinding.DialogWebdavBinding
import com.twig.app.ui.compare.CompareActivity
import com.twig.app.ui.pane.FileClipboard
import com.twig.app.ui.index.IndexScanService
import com.twig.app.ui.index.showIndexScanProgress
import com.twig.app.share.WebShare
import com.twig.app.ui.OpenType
import com.twig.app.ui.pane.PaneFragment
import com.twig.app.ui.pane.PaneViewModel
import com.twig.app.ui.DestinationState
import com.twig.app.ui.share.ShareDialogs
import com.twig.app.ui.terminal.TerminalActivity
import com.twig.app.ui.sizeIconsLikeRows
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isWritableDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * X-plore-style dual pane:
 * - Portrait: single pane full-screen, action strip on the "opposite" side (left pane → right column,
 *   right pane → left column), swipe horizontally to switch panes;
 * - Landscape: two panes side-by-side, action strip in the middle, touch determines the active pane.
 */
class MainActivity : TwigActivity(), PaneFragment.Host {
    override val insetMode = InsetMode.FULLSCREEN_TOGGLE

    private lateinit var b: ActivityMainBinding
    private val toolbarSource by lazy {
        StripItems.all.associate { it.id to b.browser.stripMid.root.findViewById<View>(it.viewId) }
    }
    private val toolbarButtons = mutableMapOf<String, AppCompatImageButton>()
    private var activeIndex = 0
    private var ignoringSourceTouch = false
    private lateinit var fullscreenLayout: com.twig.app.ui.StatusBarFullscreen
    /** Snapshot of layout-affecting preferences; when changed in onResume (after settings edit), recreate. */
    private var uiSig = ""

    companion object {
        /** Width (dp) of one action-strip column; matches the include's default width in activity_main.xml */
        private const val STRIP_COL_DP = 52

        /** Disabled-state alpha: visible but clearly grey, so users don't think the button has disappeared. */
        private const val DISABLED_ALPHA = 0.35f

        private const val EXTRA_REVEAL_SCHEME = "reveal_scheme"
        private const val EXTRA_REVEAL_PATH = "reveal_path"
        private const val EXTRA_REVEAL_FILE = "reveal_file"

        private const val EXTRA_MOUNT = "typed_mount"
        private data class MountRequest(val file: XFile, val openAs: OpenType?, val parent: XFile?)
        private var mountRequest: Pair<String, MountRequest>? = null

        /** A null [openAs] opens a recognized archive using its file name. The relay's read grant stays with its task. */
        internal fun mountIntent(ctx: Context, file: XFile, openAs: OpenType? = null, parent: XFile? = null): Intent {
            val token = java.util.UUID.randomUUID().toString()
            mountRequest = token to MountRequest(file, openAs, parent)
            return Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_MOUNT, token)
                .apply {
                    if (file.scheme == ShareSourceFileSystem.SCHEME && file.path.startsWith("content://")) {
                        data = Uri.parse(file.path)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
        }

        private const val EXTRA_LOCATE_SCHEME = "locate_scheme"
        private const val EXTRA_LOCATE_PATH = "locate_path"
        private const val EXTRA_LOCATE_LABEL = "locate_label"
        private const val EXTRA_SHOW_TRANSFER = "show_transfer"
        private const val EXTRA_SHOW_SHARE = "show_share"
        private const val ACTION_INSTANT_SEARCH = "com.twig.app.INSTANT_SEARCH"
        private const val ACTION_SHOW_INDEX_SCAN = "com.twig.app.SHOW_INDEX_SCAN"

        /** Interval (ms) for polling removable volumes while in the foreground (see [pollVolumes]). */
        private const val VOLUME_POLL_MS = 3000L

        /**
         * Jump to the file manager and locate a directory in the tree (used by the music
         * player page / listing page's "go to containing directory").
         * When [file] is given (a full path on the same scheme as [path]), scroll to that
         * row after expanding so "go to containing directory" lands you directly on the file
         * rather than stopping at the directory.
         */
        /**
         * Show a terminal session's directory **without navigating the pane**: it is pinned on top
         * of the tree like an externally opened archive and taken down again when the user goes
         * back, which also returns them to the terminal they came from.
         *
         * That, rather than [revealIntent], is how the terminal jumps: a session can sit anywhere on
         * a server, including outside the subdirectory the connection mounts, where there is no row
         * in the tree to reveal — and a temporary node leaves the pane exactly as the user left it.
         */
        fun locateIntent(ctx: Context, scheme: String, path: String, label: String): Intent =
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_LOCATE_SCHEME, scheme)
                putExtra(EXTRA_LOCATE_PATH, path)
                putExtra(EXTRA_LOCATE_LABEL, label)
            }

        fun revealIntent(ctx: Context, scheme: String, path: String, file: String? = null): Intent =
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_REVEAL_SCHEME, scheme)
                putExtra(EXTRA_REVEAL_PATH, path)
                file?.let { putExtra(EXTRA_REVEAL_FILE, it) }
            }

        /**
         * Tap the transfer progress notification: return to the file manager and re-attach
         * the progress dialog (see [ui.TransferService]). NEW_TASK is needed because a
         * notification launch has no task stack.
         */
        fun transferIntent(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_SHOW_TRANSFER, true)
            }

        internal fun instantSearchIntent(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java)
                .setAction(ACTION_INSTANT_SEARCH)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        internal fun indexScanIntent(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java).setAction(ACTION_SHOW_INDEX_SCAN).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }

        /** Tap the "Sharing" notification: return to the file manager and pop up the share status dialog (address / stop). */
        fun shareIntent(ctx: Context): Intent =
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_SHOW_SHARE, true)
            }
    }

    // Pending target directory: when the intent carries scheme+path, record it first, then expand once the pane is ready (may have to wait for permission / async init)
    private var pendingReveal: XFile? = null
    /** File inside the pending target to scroll to (optional, see [revealIntent]). */
    private var pendingRevealFile: XFile? = null
    private var pendingMount: MountRequest? = null
    private var pendingLocate: XFile? = null
    private var pendingLocateLabel: String? = null
    /** Returning from a notification tap: re-attach the transfer progress dialog once the pane is ready (see [transferIntent]). */
    private var pendingShowTransfer = false
    private var pendingPaneInit = false
    private var instantSearchDialog: androidx.appcompat.app.AppCompatDialog? = null

    private val legacyPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) initPanesIfNeeded() else showPermissionRationale()
        }

    private val manageAllFilesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (hasStoragePermission()) initPanesIfNeeded() else showPermissionRationale()
        }

    /** SFTP private-key picker: after SAF selection, copy the file into the app's private dir (so cross-app permissions don't expire) and fill the path back into the dialog. */
    private var keyPathTarget: android.widget.EditText? = null
    private val keyPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val target = keyPathTarget ?: return@registerForActivityResult
            val uri = r.data?.data ?: return@registerForActivityResult
            runCatching {
                val name = contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && i >= 0) c.getString(i) else null
                } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "key"
                val dir = java.io.File(filesDir, "keys").apply { mkdirs() }
                val out = java.io.File(dir, name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
                contentResolver.openInputStream(uri)!!.use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                out.path
            }.fold(
                onSuccess = { p ->
                    target.setText(p)
                    Toast.makeText(this, getString(R.string.sftp_key_copied, p), Toast.LENGTH_SHORT).show()
                },
                onFailure = {
                    Toast.makeText(this, getString(R.string.sftp_key_failed, it.message ?: ""), Toast.LENGTH_LONG).show()
                },
            )
        }

    private var safFromVolume = false
    private val safPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val fromVolume = safFromVolume
            safFromVolume = false
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                val persisted = runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
                    .recoverCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                if (persisted.isFailure) {
                    Toast.makeText(this, getString(R.string.saf_failed, persisted.exceptionOrNull()?.message ?: ""), Toast.LENGTH_LONG).show()
                    return@registerForActivityResult
                }
                SafFileSystem.restoreRoot(this, uri)
                AndroidDataAccess.instance?.refresh()
                onSafGrantsChanged()
                val docs = WebShare.session?.documents
                if (docs != null && ShareTreeLabels.owns(this, uri)) lifecycleScope.launch {
                    if (withContext(Dispatchers.IO) { ShareTreeLabels.remember(applicationContext, docs, uri) }) {
                        refreshTrees()
                    }
                }
                if (!fromVolume) activePane()?.viewModel?.expandGroup("saf")
            }
        }

    private val inlineSortTouch = com.twig.app.ui.InlineSortTouch()

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            val bounds = android.graphics.Rect()
            val source = destinationSource()?.view
            ignoringSourceTouch = if (source?.getGlobalVisibleRect(bounds) == true) {
                // Global view bounds use root coordinates; raw touch coordinates include
                // the window's screen offset in split-screen and freeform windows.
                val rootLocation = IntArray(2)
                source.rootView.getLocationOnScreen(rootLocation)
                bounds.offset(rootLocation[0], rootLocation[1])
                bounds.contains(event.rawX.toInt(), event.rawY.toInt())
            } else false
        }
        if (ignoringSourceTouch) return true
        return inlineSortTouch.dispatch(this, event) { super.dispatchTouchEvent(event) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("safFromVolume", safFromVolume)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState == null) AppTheme.shuffleOnLaunch(this)
        super.onCreate(savedInstanceState)
        setTaskTitle(getString(R.string.app_name))
        registerBackHandler { handleBack() }
        safFromVolume = savedInstanceState?.getBoolean("safFromVolume") ?: false
        if (Prefs.rememberLocation(this)) activeIndex = Prefs.activePane(this)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        fullscreenLayout = com.twig.app.ui.StatusBarFullscreen(this, b.root)
        com.twig.app.ui.NavBarTint.surface(this) // tint the nav bar to the pane's background, no longer a black strip at the bottom
        b.toolbar.setNavigationIcon(R.drawable.ic_up)
        b.toolbar.setNavigationContentDescription(R.string.strip_up)
        b.toolbar.setNavigationOnClickListener { activePane()?.actionUp() }
        com.twig.app.ui.ToolbarLongPress.bind(
            b.toolbar,
            navigation = { activePane()?.actionScrollToTop() },
            title = { com.twig.app.ui.AboutDialog.show(this) },
        )
        TwigApp.registerBaseFs(this) // Base sources (local / archive / SAF / apps / content://)
        volumeRevision = StorageVolumes.revision
        grantRevision = AndroidDataAccess.instance?.revision

        uiSig = Prefs.uiSignature(this)
        wireStrip(b.browser.stripLeft)
        wireStrip(b.browser.stripMid)
        wireStrip(b.browser.stripRight)
        syncShareIcon()
        installClipboardBar()
        b.btnCopyDestinationCancel.setOnClickListener { finishDestination(cancelled = true) }
        b.btnCopyDestinationConfirm.setOnClickListener { finishDestination(cancelled = false) }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WebShare.running.collect { syncShareIcon() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                IndexScanService.completions.collect {
                    if (!com.twig.app.secure.Secrets.locked(this@MainActivity)) {
                        paneAt(0)?.viewModel?.reloadIndexBrowser()
                        paneAt(1)?.viewModel?.reloadIndexBrowser()
                    }
                }
            }
        }
        applyLayoutMode()
        applyFullscreen()

        // Desktop long-press menu: re-publish every time we enter the main UI, so language changes follow too (see Shortcuts)
        com.twig.app.ui.Shortcuts.publish(this)

        readRevealExtras(intent)
        readMountExtras(intent)
        readLocateExtras(intent)
        readTransferExtra(intent)
        readShareExtra(intent)
        // ★ Unlocking must happen before the panes initialise: as soon as the panes exist, they
        // reconnect to the server last expanded (via "remember last location") — if still
        // locked, the "password" read back then is still ciphertext, and the resulting
        // FileSystem instance keeps carrying it (see that note in Connections.ensure).
        com.twig.app.ui.SecurityUi.gate(this) {
            ensurePermissionThenInit()
            showPendingIndexScan()
        }
    }


    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            Prefs.paletteChoice(this) == AppTheme.Palette.RANDOM) {
            val previous = Prefs.palette(this)
            Prefs.shufflePalette()
            if (Prefs.palette(this) != previous) AppTheme.changePalette(this)
        }
        readRevealExtras(intent)
        readMountExtras(intent)
        readLocateExtras(intent)
        readTransferExtra(intent)
        readShareExtra(intent)
        applyPendingReveal()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (pendingPaneInit && !com.twig.app.secure.Secrets.locked(this)) initPanesIfNeeded()
        showPendingIndexScan()
        showPendingInstantSearch()
    }

    private fun showPendingInstantSearch() {
        if (intent?.action != ACTION_INSTANT_SEARCH || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            com.twig.app.secure.Secrets.locked(this)
        ) return
        val pane = activePane()?.takeIf { it.isReady() } ?: return
        intent.action = null
        openInstantSearch(pane)
    }

    private fun openInstantSearch(pane: PaneFragment) {
        if (instantSearchDialog?.isShowing == true) return
        instantSearchDialog = com.twig.app.ui.index.showInstantIndexSearch(this, pane) { dismissed ->
            if (instantSearchDialog === dismissed) instantSearchDialog = null
        }
    }

    private fun showPendingIndexScan() {
        if (intent?.action != ACTION_SHOW_INDEX_SCAN || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
            com.twig.app.secure.Secrets.locked(this)
        ) return
        intent.action = null
        showIndexScanProgress(this, this)
    }

    private fun readRevealExtras(intent: Intent?) {
        val scheme = intent?.getStringExtra(EXTRA_REVEAL_SCHEME) ?: return
        val path = intent.getStringExtra(EXTRA_REVEAL_PATH) ?: return
        pendingReveal = XFile(scheme, path, isDir = true)
        pendingRevealFile = intent.getStringExtra(EXTRA_REVEAL_FILE)
            ?.let { XFile(scheme, it, isDir = false) }
    }

    private fun readLocateExtras(intent: Intent?) {
        val scheme = intent?.getStringExtra(EXTRA_LOCATE_SCHEME) ?: return
        val path = intent.getStringExtra(EXTRA_LOCATE_PATH) ?: return
        pendingLocate = XFile(scheme, path, isDir = true)
        pendingLocateLabel = intent.getStringExtra(EXTRA_LOCATE_LABEL)
        // A relaunch after a configuration change must not mount it a second time.
        intent.removeExtra(EXTRA_LOCATE_SCHEME)
    }

    private fun readTransferExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SHOW_TRANSFER, false) == true) pendingShowTransfer = true
    }

    /**
     * Returning from the "Sharing" notification: directly pop the status dialog. Unlike
     * the transfer progress dialog, this doesn't wait for pane readiness — the share
     * dialog depends on no pane state; the post() is just to avoid show()ing a window
     * inside onCreate.
     */
    private fun readShareExtra(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SHOW_SHARE, false) != true) return
        intent.removeExtra(EXTRA_SHOW_SHARE) // don't let the post-config-change recreate pop it again
        window.decorView.post { if (!isFinishing && !isDestroyed) ShareDialogs.show(this) }
    }

    private fun readMountExtras(intent: Intent?) {
        // MainActivity is exported. The token only resolves to a file supplied by a Twig relay.
        val request = mountRequest ?: return
        if (request.first != intent?.getStringExtra(EXTRA_MOUNT)) return
        mountRequest = null
        pendingMount = request.second
    }

    private fun applyPendingReveal() {
        if (activePane() == null) return // pane not ready yet (permission / init not done); try again after initPanesIfNeeded
        if (pendingShowTransfer) {
            pendingShowTransfer = false
            activePane()?.showTransferBox()
        }
        pendingMount?.let { (file, openAs, parent) ->
            pendingMount = null
            activePane()?.mountFile(file, openAs, parent)
        }
        pendingLocate?.let {
            pendingLocate = null
            activePane()?.mountLocated(it, pendingLocateLabel)
            pendingLocateLabel = null
        }
        val target = pendingReveal ?: return
        val focus = pendingRevealFile
        pendingReveal = null
        pendingRevealFile = null
        activePane()?.reveal(target, focus)
    }

    private fun handleBack() {
        if (destinationSource() != null) { finishDestination(cancelled = true); return }
        if (activePane()?.handleBack() == true) return // inside a takeover view: go up a level / exit the takeover view
        if (activePane()?.viewModel?.unmountPinnedEntry() == true) return
        // Came here from a terminal session's "Locate current directory": take the temporary node
        // down, put the pane back the way it was, and return to the session — which is still
        // running in its own task, so this brings that task forward rather than starting anything.
        if (activePane()?.unmountLocated() == true) {
            startActivity(
                Intent(this, com.twig.app.ui.terminal.TerminalActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        when (Prefs.backAction(this)) {
            Prefs.BackAction.EXIT -> {
                confirmExit(alwaysConfirm = true)
                return
            }
            Prefs.BackAction.UP, Prefs.BackAction.UP_EXIT -> {
                val pane = activePane()
                if (pane?.viewModel?.state?.value?.currentKey != null) {
                    pane.actionUp()
                    return
                }
                if (Prefs.backAction(this) == Prefs.BackAction.UP_EXIT) {
                    confirmExit(alwaysConfirm = true)
                    return
                }
            }
            Prefs.BackAction.CLOSE -> Unit
        }
        onBackPressedDispatcher.onBackPressed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::fullscreenLayout.isInitialized) applyFullscreen() // the system may restore the status bar after switching; re-apply
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(this, volumeReceiver, volumeFilter(), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, transferReceiver,
            android.content.IntentFilter(com.twig.app.ui.Transfers.ACTION_FINISHED), ContextCompat.RECEIVER_NOT_EXPORTED)
        // After locking and switching back (or locking elsewhere) must re-enter — onCreate only handles cold start
        if (com.twig.app.secure.Secrets.locked(this)) {
            com.twig.app.ui.SecurityUi.gate(this) {
                if (pendingPaneInit) initPanesIfNeeded()
                showPendingIndexScan()
                showPendingInstantSearch()
            }
            return
        }
        // Returning from settings: if layout-affecting prefs changed (row height / thumbnails etc.), recreate
        if (uiSig.isNotEmpty() && uiSig != Prefs.uiSignature(this)) {
            uiSig = Prefs.uiSignature(this)
            recreate()
            return
        }
        // A transfer finished while the UI wasn't around: come back and catch up (clear selection / refresh both sides).
        // Don't consume if the pane isn't ready — taken too early nothing will handle it, defer to next onResume
        consumeFinishedTransfer()
        val hideTitleBar = isLandscape() || Prefs.hideTitleBarPortrait(this)
        for (s in listOf(b.browser.stripMid, b.browser.stripLeft, b.browser.stripRight)) applyStripState(s, hideTitleBar)
        applyToolbarItems()
        // SD cards / USB drives are usually inserted/removed while the app isn't in the foreground; rescan on return — only refresh the tree if something changed
        rescanVolumes(checkGrants = true)
        pollVolumes()
    }

    override fun onPause() {
        b.browser.root.finishTransition()
        super.onPause()
        runCatching { unregisterReceiver(volumeReceiver) }
        runCatching { unregisterReceiver(transferReceiver) }
    }

    private fun consumeFinishedTransfer() {
        com.twig.app.ui.share.ShareTransfers.attach(this)
        activePane()?.takeIf { it.isReady() }?.let { pane ->
            com.twig.app.ui.Transfers.consumeFinished()?.let { pane.finishTransfer(it) }
        }
    }

    private val transferReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = consumeFinishedTransfer()
    }

    private var volumeScan: Job? = null
    private var pendingGrantCheck: Boolean? = null
    private var volumeRevision = 0L
    private var grantRevision: Long? = null

    /** Coalesce requests that arrive during a scan, keeping any pending resume grant check. */
    private fun rescanVolumes(checkGrants: Boolean = false) {
        pendingGrantCheck = checkGrants || pendingGrantCheck == true
        if (volumeScan?.isActive == true) return
        volumeScan = lifecycleScope.launch {
            val app = applicationContext
            while (true) {
                val check = pendingGrantCheck ?: break
                pendingGrantCheck = null
                val previousVolumes = volumeRevision
                val volumes = withContext(Dispatchers.IO) {
                    StorageVolumes.refresh(app)
                    val volumes = StorageVolumes.revision
                    if (check || volumes != previousVolumes) AndroidDataAccess.instance?.refresh()
                    volumes
                }
                // This refresh also rebuilds both trees after updating their storage metadata.
                val volumesChanged = volumes != volumeRevision
                if (volumesChanged || AndroidDataAccess.instance?.revision != grantRevision) {
                    volumeRevision = volumes
                    onSafGrantsChanged()
                }
                if (check || volumesChanged) refreshTrashAfterVolumeScan()
            }
        }
    }

    /** Plug/unplug while in foreground: refresh the volume row on both trees when something changed.
     *  ★ Registration goes at the very top of onResume: several paths below early-return (locked / recreate on layout change) but still walk into onPause, so a missed registration would unregister a never-registered receiver there. */
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { rescanVolumes() }
    }

    /**
     * When in the foreground, poll removable volumes every few seconds so a freshly
     * plugged-in USB drive / SD card shows up without the user leaving and returning.
     *
     * ★ **Polling is the only reliable option**: in testing (Sony Android 16 with a USB
     * drive), the system mounted the volume as "invisible to the app", neither firing
     * ACTION_MEDIA_MOUNTED nor calling `StorageManager.StorageVolumeCallback` — both
     * event paths were tried, none fired once, while `getStorageVolumes()` does return
     * that volume. So those two channels stay to cover ordinary SD cards; the actual
     * fallback for "plug-in shows up immediately" is here.
     * Poll requests stop outside RESUMED. An in-flight scan can finish and publish
     * its result so the next resume cannot miss a change already recorded in the cache.
     */
    private var volumePoll: Job? = null

    private fun pollVolumes() {
        if (volumePoll != null) return
        volumePoll = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(VOLUME_POLL_MS)
                    rescanVolumes()
                }
            }
        }
    }

    /** ★ `addDataScheme("file")` cannot be omitted — these broadcasts all carry file:// data; without it, none of them arrive. */
    private fun volumeFilter() = IntentFilter().apply {
        addAction(Intent.ACTION_MEDIA_MOUNTED)
        addAction(Intent.ACTION_MEDIA_UNMOUNTED)
        addAction(Intent.ACTION_MEDIA_EJECT)
        addAction(Intent.ACTION_MEDIA_REMOVED)
        addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
        addDataScheme("file")
    }

    private fun applyFullscreen() {
        fullscreenLayout.apply(Prefs.fullscreen(this))
    }

    // ---- Side action row ----

    private fun wireStrip(s: ActionStripBinding) {
        s.sizeIconsLikeRows(this)
        s.asExit.setOnClickListener { confirmExit() }
        s.asExit.setOnLongClickListener { com.twig.app.ui.AppExit.quit(this); true }
        s.asInfo.setOnClickListener { activePane()?.actionInfo() }
        s.asInfo.setOnLongClickListener { activePane()?.actionInfo(secondTab = true); true }
        s.asUp.setOnClickListener { activePane()?.actionUp() }
        s.asUp.setOnLongClickListener { activePane()?.actionScrollToTop(); true }
        s.asSort.setOnLongClickListener { showSortDialog(selectedDirectory = true); true }
        s.asRefresh.setOnLongClickListener { activePane()?.actionRefreshThumbnails(); true }
        s.asNewFolder.setOnLongClickListener { activePane()?.actionNewTextFile(); true }
        s.asNewText.setOnLongClickListener { activePane()?.actionNewFolder(); true }
        s.asPattern.setOnLongClickListener { activePane()?.actionPatternSelection(invert = true); true }
        s.asCopy.setOnLongClickListener { activePane()?.actionCopy(move = false, immediate = true); true }
        s.asDuplicate.setOnLongClickListener { activePane()?.actionDuplicate(immediate = true); true }
        s.asMove.setOnLongClickListener { activePane()?.actionCopy(move = true, immediate = true); true }
        s.asCompress.setOnLongClickListener { activePane()?.actionCompress(immediate = true); true }
        s.asRename.setOnLongClickListener { activePane()?.actionNumberedRename(); true }
        s.asDelete.setOnLongClickListener { activePane()?.actionDelete(skipTrashConfirmation = true); true }
        s.asCompare.setOnLongClickListener { startCompare(reversed = true); true }
        s.asMap.setOnLongClickListener {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
                .recoverCatching { startActivity(Intent(android.provider.Settings.ACTION_MEMORY_CARD_SETTINGS)) }
                .onFailure { Toast.makeText(this, R.string.err_failed, Toast.LENGTH_SHORT).show() }
            true
        }
        s.asSearch.setOnLongClickListener {
            activePane()?.let(::openInstantSearch)
            true
        }
        s.asHistory.setOnLongClickListener { activePane()?.actionHistory(continueWatching = true); true }
        s.asShare.setOnLongClickListener {
            ShareDialogs.toggleBackground(this, activePane()?.viewModel?.currentDir); true
        }
        s.asTerm.setOnLongClickListener { activePane()?.actionTerminal(); true }
        s.asMusic.setOnLongClickListener { openMusicPlaying(); true }
        s.asMenu.setOnLongClickListener { confirmExit(); true }
        s.asSort.setOnClickListener { showSortDialog() }
        s.asHidden.setOnClickListener {
            Prefs.setShowHidden(this, !Prefs.showHidden(this))
            uiSig = Prefs.uiSignature(this)
            for (index in 0..1) paneAt(index)?.viewModel?.refreshHiddenFiles()
            syncHiddenIcon()
        }
        s.asRefresh.setOnClickListener { activePane()?.actionRefresh() }
        s.asNewFolder.setOnClickListener { activePane()?.actionNewFolder() }
        s.asNewText.setOnClickListener { activePane()?.actionNewTextFile() }
        s.asPattern.setOnClickListener { activePane()?.actionPatternSelection() }
        s.asCopy.setOnClickListener { activePane()?.actionCopy(move = false) }
        s.asDuplicate.setOnClickListener { activePane()?.actionDuplicate() }
        s.asShareFiles.setOnClickListener { activePane()?.actionShareFiles() }
        s.asMove.setOnClickListener { activePane()?.actionCopy(move = true) }
        s.asCompress.setOnClickListener { activePane()?.actionCompress() }
        s.asRename.setOnClickListener { activePane()?.actionRename() }
        s.asDelete.setOnClickListener { activePane()?.actionDelete() }
        s.asCompare.setOnClickListener { startCompare() }
        s.asMap.setOnClickListener { activePane()?.actionTreemap() }
        s.asSearch.setOnClickListener {
            activePane()?.takeIf { it.isReady() }?.let { pane ->
                pane.actionSearch { openInstantSearch(pane) }
            }
        }
        s.asHistory.setOnClickListener { activePane()?.actionHistory() }
        // Shared scope defaults to the green-highlighted directory ([PaneViewModel.currentDir]),
        // the dialog no longer offers a separate directory picker — the entry point is
        // next to the file tree, and the location was already chosen before the dialog opened
        s.asShare.setOnClickListener {
            ShareDialogs.show(this, activePane()?.viewModel?.currentDir)
        }

        s.asTerm.setOnClickListener { TerminalActivity.resume(this) }
        s.asMusic.setOnClickListener {
            startActivity(Intent(this, com.twig.app.ui.player.MusicPlayerActivity::class.java))
        }
        s.asSwap.setOnClickListener { setActiveIndex(1 - activeIndex, animateSwitch = true) }
        s.asSwap.setOnLongClickListener { showCurrentDirInOtherPane(); true }
        s.asMenu.setOnClickListener { showStripOverflow(it) }
    }

    private fun showCurrentDirInOtherPane() {
        if (isChoosingDestination()) return
        val dir = activePane()?.viewModel?.currentDir
        if (dir == null) {
            Toast.makeText(this, R.string.msg_pick_dir_first, Toast.LENGTH_SHORT).show()
            return
        }
        val targetIndex = 1 - activeIndex
        val target = paneAt(targetIndex) ?: return
        target.mountPinnedDirectory(dir, Format.pathLabel(dir))
        setActiveIndex(targetIndex, animateSwitch = true)
    }

    /** Main menu anchored to the current Menu button. */
    private fun showStripOverflow(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.inflate(R.menu.main)
        syncMenuChecks(popup.menu)
        popup.menu.findItem(R.id.action_lock)?.isVisible = com.twig.app.secure.Secrets.hasMasterPassword(this)
        popup.setOnMenuItemClickListener { onMainMenuItemSelected(it) }
        popup.show()
    }

    private fun syncHiddenIcon() {
        val icon = if (Prefs.showHidden(this)) R.drawable.ic_visible else R.drawable.ic_hidden
        for (strip in listOf(b.browser.stripMid, b.browser.stripLeft, b.browser.stripRight)) {
            strip.asHiddenIcon.setImageResource(icon)
        }
        toolbarButtons["hidden"]?.setImageResource(icon)
    }

    private fun syncShareIcon() {
        val res = if (WebShare.isRunning) R.drawable.ic_share_wifi_on else R.drawable.ic_share_wifi
        for (s in listOf(b.browser.stripMid, b.browser.stripLeft, b.browser.stripRight)) s.asShareIcon.setImageResource(res)
        toolbarButtons["share"]?.setImageResource(res)
    }

    private fun applyStripState(s: ActionStripBinding, hideTitleBar: Boolean) {
        val available = if (hideTitleBar) StripItems.ids else StripItems.ids - Prefs.toolbarItems(this)
        s.asGrid.applyItems(available)
        val direction = if (activeIndex == 0) 1f else -1f
        s.asCopyIcon.scaleX = direction
        s.asMoveIcon.scaleX = direction
        s.asCompareIcon.scaleX = direction
        s.asSwapIcon.setImageResource(swapIcon())
    }

    private fun swapIcon() = if (activeIndex == 0) R.drawable.ic_pane_to_right else R.drawable.ic_pane_to_left

    private fun applyToolbarItems() {
        val pinned = Prefs.toolbarItems(this)
        val items = Prefs.stripItemOrder(this).filter { it.id in pinned && Prefs.stripItemVisible(this, it.id) }
        if (toolbarButtons.keys.toList() != items.map { it.id }) {
            toolbarButtons.clear()
            b.toolbarActions.removeAllViews()
            val width = (48 * resources.displayMetrics.density).toInt()
            for (item in items) {
                val action = toolbarSource.getValue(item.id)
                val button = AppCompatImageButton(b.toolbar.context, null, androidx.appcompat.R.attr.actionButtonStyle).apply {
                    tag = item.id
                    contentDescription = getString(item.label)
                    setColorFilter(ContextCompat.getColor(this@MainActivity, R.color.white))
                    setImageResource(item.icon)
                    setOnClickListener { anchor ->
                        if (item.canHide) action.callOnClick() else showStripOverflow(anchor)
                    }
                    setOnLongClickListener { action.performLongClick() }
                }
                toolbarButtons[item.id] = button
                b.toolbarActions.addView(button, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        val direction = if (activeIndex == 0) 1f else -1f
        for (id in listOf("copy", "move", "compare")) toolbarButtons[id]?.scaleX = direction
        toolbarButtons["swap"]?.setImageResource(swapIcon())
        syncHiddenIcon()
        syncShareIcon()
        syncToolbarEnabled()
    }

    private fun syncToolbarEnabled() {
        for ((id, button) in toolbarButtons) setStripEnabled(button, toolbarSource.getValue(id).isEnabled)
    }

    // ---- Clipboard bar (spans the whole window, doesn't belong to either pane) ----

    /**
     * Content and "Move" check come from the global [FileClipboard]; **the paste target is
     * the active pane's current directory** — the bar spans the area beneath both panes,
     * so switching the pane switches the target, no need for one bar per side.
     */
    private fun installClipboardBar() {
        b.cbClipMove.setOnCheckedChangeListener { _, checked -> FileClipboard.setMove(checked) }
        b.btnPaste.setOnClickListener { activePane()?.pasteFromClipboard() }
        b.btnClipClear.setOnClickListener { FileClipboard.clear() }
        b.tvClip.setOnClickListener { showClipContents() }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                FileClipboard.state.collect { renderClipBar(it) }
            }
        }
    }

    private fun renderClipBar(s: FileClipboard.State = FileClipboard.state.value) {
        val hasChecks = (0..1).any { index ->
            paneAt(index)?.takeIf { it.isAdded }?.viewModel?.selection?.keys?.isNotEmpty() == true
        }
        val visible = s.items.isNotEmpty() && destinationSource() == null && !hasChecks
        b.clipBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        b.tvClip.text =
            if (s.items.size == 1) getString(R.string.clip_bar_one, s.items[0].name)
            else getString(R.string.clip_bar_n, s.items.size)
        // Paste no longer has a confirmation dialog, this line is the only landing-point hint; when it can't land, write the reason here and grey out the button
        val target = activePane()?.clipTarget()
        val block = FileClipboard.pasteBlockReason(target)
        b.tvClipDest.text = when {
            block != null -> getString(block)
            target == null -> getString(R.string.clip_dest_none)
            else -> getString(R.string.clip_dest, activePane()?.clipTargetLabel().orEmpty())
        }
        val canPaste = target?.isWritableDir() == true && block == null
        b.btnPaste.isEnabled = canPaste
        b.btnPaste.alpha = if (canPaste) 1f else 0.4f
        // Don't write back when the value is the same; avoids bouncing with setOnCheckedChangeListener
        if (b.cbClipMove.isChecked != s.move) b.cbClipMove.isChecked = s.move
        // Sources that can't be moved (the document tree root grant, "Apps" entries) don't get a "Move" toggle; FileClipboard.put already judged this, here it's just shown on the bar
        val movable = FileClipboard.movable(s.items)
        b.cbClipMove.isEnabled = movable
        b.cbClipMove.alpha = if (movable) 1f else DISABLED_ALPHA
    }

    /** Tap the content summary on the bar: list every entry to confirm exactly what was put in. */
    private fun showClipContents() {
        val items = FileClipboard.items
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.clip_title)
            .setItems(items.map { it.toUri() }.toTypedArray(), null)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    private fun destinationSource(): PaneFragment? = (0..1).mapNotNull(::paneAt)
        .firstOrNull { it.isAdded && it.destinationState.choosingDestination }

    override fun chooseDestination(source: PaneFragment): Boolean {
        val state = source.destinationState
        val target = siblingOf(source) ?: return false
        if (state.draft == null) return false
        target.prepareDestinationSelection()
        val confirmation = source.childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) as? androidx.fragment.app.DialogFragment
        state.returnToConfirmation = confirmation != null
        state.choosingDestination = true
        if (state.checkedSources.isEmpty()) state.checkedSources = source.checkedFiles()
        confirmation?.dismiss()
        setActiveIndex(1 - source.paneIndex, animateSwitch = true)
        renderDestination()
        renderClipBar()
        syncStripEnabled()
        return true
    }

    private fun renderDestination(): XFile? {
        val source = destinationSource()
        b.copyDestinationBar.visibility = if (source == null) View.GONE else View.VISIBLE
        for ((index, container) in listOf(b.browser.paneA, b.browser.paneB).withIndex()) {
            val blocked = source?.paneIndex == index || !Prefs.dualPane(this) && index != activeIndex
            container.descendantFocusability = if (blocked) android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                else android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS
            if (blocked) container.clearFocus()
            container.importantForAccessibility = if (blocked) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
        val draft = source?.destinationState?.draft ?: return null
        val target = siblingOf(source)?.operationDirectory()
        val reason = if (target == null) R.string.msg_dest_not_writable else draft.blockReason(target)
        b.tvCopyDestinationLabel.setText(when {
            draft.extraction != null -> R.string.extract_to
            draft.compression != null -> R.string.compress_save_to
            else -> R.string.copy_to
        })
        b.tvCopyDestinationLabel.visibility = if (target != null && reason == null) View.VISIBLE else View.GONE
        b.tvCopyDestination.text = when {
            target == null -> getString(R.string.picker_hint_dir, getString(R.string.copy_use_destination))
            reason != null -> getString(reason)
            else -> source.displayPath(target)
        }
        b.btnCopyDestinationConfirm.isEnabled = target != null && reason == null
        b.btnCopyDestinationConfirm.alpha = if (b.btnCopyDestinationConfirm.isEnabled) 1f else 0.4f
        return target?.takeIf { reason == null }
    }

    private fun finishDestination(cancelled: Boolean) {
        val source = destinationSource() ?: return
        val state = source.destinationState
        val draft = state.draft ?: return
        if (!cancelled) {
            draft.destination = renderDestination() ?: return
            draft.usePickedDestination()
        }
        val confirm = !cancelled || state.returnToConfirmation
        state.choosingDestination = false
        siblingOf(source)?.finishDestinationSelection()
        state.returnToConfirmation = false
        if (!confirm) state.clear()
        setActiveIndex(source.paneIndex, animateSwitch = true)
        renderDestination()
        renderClipBar()
        syncStripEnabled()
        if (confirm) source.showDestinationConfirmation()
    }

    override fun onPickFile(file: XFile): Boolean = destinationSource() != null

    override fun isChoosingDestination(): Boolean = destinationSource() != null

    override fun onPickNode(node: PaneViewModel.Node): Boolean = destinationSource() != null &&
        (node is PaneViewModel.WebsiteNode || node is PaneViewModel.CompareNode)

    // ---- Layout mode ----

    private fun isLandscape() =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun applyLayoutMode(animateSwitch: Boolean = false) {
        val land = isLandscape()
        val dual = Prefs.dualPane(this)
        destinationSource()?.let { activeIndex = 1 - it.paneIndex }
        b.browser.paneA.visibility = View.VISIBLE
        b.browser.paneB.visibility = View.VISIBLE
        b.browser.stripMid.root.visibility = if (dual) View.VISIBLE else View.GONE
        b.browser.stripLeft.root.visibility = View.GONE
        b.browser.stripRight.root.visibility = if (!dual) View.VISIBLE else View.GONE
        val hideTitleBar = land || Prefs.hideTitleBarPortrait(this)
        b.toolbar.visibility = if (hideTitleBar) View.GONE else View.VISIBLE
        com.twig.app.ui.ToolbarPlacement.apply(this, b.toolbar, Prefs.toolbarAtBottom(this))
        // Landscape's height can't fit a full single column, so the strip becomes two columns (width doubles)
        for (s in listOf(b.browser.stripMid, b.browser.stripLeft, b.browser.stripRight)) {
            applyStripColumns(s, land)
            applyStripState(s, hideTitleBar)
        }
        applyToolbarItems()
        b.browser.root.showPane(activeIndex, animateSwitch && !dual)
        b.browser.root.requestLayout()
        paneAt(0)?.setActive(activeIndex == 0)
        paneAt(1)?.setActive(activeIndex == 1)
        renderDestination()
        renderClipBar() // active pane changed, the paste target follows
    }

    /** Strip column count: 1 column in portrait (height is enough), 2 in landscape; column width is fixed at [STRIP_COL_DP], total width scales with column count. */
    private fun applyStripColumns(s: ActionStripBinding, land: Boolean) {
        val on = Prefs.rowDivider(this) // shares the switch with list row dividers
        s.asGrid.dividers = on
        val cols = if (land) 2 else 1
        s.asGrid.setColumns(cols)
        val w = (STRIP_COL_DP * cols * resources.displayMetrics.density).toInt()
        val lp = s.root.layoutParams
        if (lp.width != w) {
            lp.width = w
            s.root.layoutParams = lp
        }
    }

    private fun setActiveIndex(i: Int, animateSwitch: Boolean = false) {
        if (destinationSource()?.paneIndex == i) return
        if (activeIndex != i) {
            activeIndex = i
            Prefs.setActivePane(this, i)
            applyLayoutMode(animateSwitch)
            paneAt(i)?.viewModel?.refreshOnActivation()
            if (Prefs.dualPane(this)) paneAt(1 - i)?.viewModel?.refreshOnActivation()
            // The two panes can land on sources with different capabilities (one local, one a media server); switching active pane means recomputing the action strip — ★ must happen **after** activeIndex updates, otherwise we still read the previous pane
            syncStripEnabled()
        }
    }

    private fun checkedComparePair(): List<XFile>? {
        val checked = (0..1).flatMap { paneAt(it)?.checkedFiles().orEmpty() }
            .distinctBy { PaneViewModel.fileKey(it) }
        return checked.takeIf { it.size == 2 && it.all { file -> !file.isDir && file.isReadable } }
    }

    private fun startCompare(reversed: Boolean = false) {
        if (activePane()?.hasSqliteVirtualSelection() == true) return
        checkedComparePair()?.let { pair ->
            val (left, right) = if (reversed) pair.asReversed() else pair
            val title = if (left.name == right.name) left.name else "${left.name} ↔ ${right.name}"
            startActivity(CompareActivity.filePairIntent(this, left, right, title))
            return
        }
        val l = paneAt(0)?.operationDirectory()
        val r = paneAt(1)?.operationDirectory()
        if (l == null || r == null) {
            android.widget.Toast.makeText(this, R.string.compare_need_two, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        paneAt(0)?.viewModel?.noteChangedIn(l)
        paneAt(1)?.viewModel?.noteChangedIn(r)
        CompareActivity.start(this, if (reversed) r else l, if (reversed) l else r)
    }

    /** Back-triggered exits always ask; explicit exit shortcuts ask only when tasks are running. */
    private fun confirmExit(alwaysConfirm: Boolean = false) {
        val running = com.twig.app.ui.AppExit.running(this)
        if (running.isEmpty() && !alwaysConfirm) {
            com.twig.app.ui.AppExit.quit(this)
            return
        }
        val canLock = running.isNotEmpty() && com.twig.app.secure.Secrets.hasMasterPassword(this)
        val msg = buildString {
            append(getString(R.string.exit_note))
            running.forEach { append("\n  • ").append(it) }
            if (canLock) append("\n\n").append(getString(R.string.exit_lock_hint))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.exit_title)
            .setMessage(msg.takeIf { running.isNotEmpty() })
            .setPositiveButton(R.string.exit_confirm) { _, _ -> com.twig.app.ui.AppExit.quit(this) }
            .apply {
                // "Lock instead" is the "don't interrupt anything" path; it's only available when
// a master password has been set.
                if (canLock) {
                    setNeutralButton(R.string.exit_lock_instead) { _, _ ->
                        com.twig.app.ui.AppExit.lock(this@MainActivity)
                    }
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun paneAt(i: Int): PaneFragment? =
        supportFragmentManager.findFragmentByTag("pane$i") as? PaneFragment

    private fun activePane(): PaneFragment? = paneAt(activeIndex)

    private fun initPanesIfNeeded() {
        if (isFinishing || isDestroyed) return
        val fragments = supportFragmentManager
        // Authentication or a permission result can arrive after the Activity saves fragment state.
        if (fragments.isStateSaved) {
            pendingPaneInit = true
            return
        }
        pendingPaneInit = false
        if (fragments.findFragmentByTag("pane0") == null) {
            fragments.beginTransaction()
                .replace(R.id.pane_a, PaneFragment.newInstance(0), "pane0")
                .replace(R.id.pane_b, PaneFragment.newInstance(1), "pane1")
                .commit()
        }
        applyLayoutMode()
        // Wait for the fragment transaction to land and the panes to be ready.
        if (intent?.action == ACTION_INSTANT_SEARCH) b.root.post { showPendingInstantSearch() }
        if (pendingReveal != null || pendingMount != null || pendingLocate != null) {
            b.root.post { applyPendingReveal() }
        }
    }

    // ---- Host ----

    override fun siblingOf(self: PaneFragment): PaneFragment? = paneAt(1 - self.paneIndex)

    override val sharesTrashResumeRefresh: Boolean get() = true

    private fun refreshTrashAfterVolumeScan() {
        val left = paneAt(0)?.viewModel
        val right = paneAt(1)?.viewModel
        if (left != null) left.refreshTrashOnResume(right) else right?.refreshTrashOnResume()
    }

    override fun focusPane(pane: PaneFragment) = setActiveIndex(pane.paneIndex)

    override fun isPaneActive(self: PaneFragment): Boolean = self.paneIndex == activeIndex

    override fun onPaneTouched(self: PaneFragment) {
        if (Prefs.dualPane(this)) setActiveIndex(self.paneIndex)
    }

    override fun onPaneSwipe(velocityX: Float) {
        // Swipe left (negative velocity) → show right pane; swipe right → left pane
        if (!Prefs.dualPane(this)) setActiveIndex(if (velocityX < 0) 1 else 0, animateSwitch = true)
    }

    override fun onClipTargetChanged() {
        renderDestination()
        if (b.clipBar.visibility == View.VISIBLE) renderClipBar()
        syncStripEnabled()
    }

    /**
     * ★ A check / uncheck changes what Move / Rename / Delete act on without touching the tree,
     * so no `render` follows it — the strip has to be recomputed here. Missing this left the
     * buttons greyed out on writable sources until the next pane switch recomputed them by accident
     * (only [setActiveIndex] and [onClipTargetChanged] used to call [syncStripEnabled]).
     */
    override fun onSelectionChanged() {
        renderClipBar()
        syncStripEnabled()
    }

    /** Refresh all strip instances when either pane, the selection or map mode changes. */
    private fun syncStripEnabled() {
        // The first pane can render before the other pane's adapter is initialized.
        val pane = activePane()?.takeIf { it.isReady() }
        val actions = pane?.stripActions() ?: PaneFragment.StripActions()
        val choosing = destinationSource() != null
        val compare = pane?.hasSqliteVirtualSelection() != true &&
            (pane?.operationDirectory()?.isDir == true || checkedComparePair() != null)
        for (s in listOf(b.browser.stripMid, b.browser.stripLeft, b.browser.stripRight)) {
            setStripEnabled(s.asNewFolder, actions.create)
            setStripEnabled(s.asNewText, actions.create)
            setStripEnabled(s.asPattern, actions.pattern && !choosing)
            setStripEnabled(s.asCopy, actions.copy && !choosing)
            setStripEnabled(s.asCompress, actions.copy && !choosing)
            setStripEnabled(s.asShareFiles, actions.share && !choosing)
            setStripEnabled(s.asDuplicate, actions.rename && !choosing)
            setStripEnabled(s.asMove, actions.move && !choosing)
            setStripEnabled(s.asRename, actions.rename && !choosing)
            setStripEnabled(s.asDelete, actions.delete && !choosing)
            setStripEnabled(s.asCompare, compare && !choosing)
            setStripEnabled(s.asMap, actions.treemap && !choosing)
            setStripEnabled(s.asInfo, actions.info)
        }
        syncToolbarEnabled()
    }

    /**
     * ★ Setting `alpha` alone is not enough — looks grey, but a tap still fires the action.
     * `isEnabled = false` makes `View.onTouchEvent` not dispatch clicks at all, and that
     * works on `LinearLayout` too; both are required.
     * Child views (icon / text) don't need to be touched, `alpha` is applied to the whole container.
     */
    private fun setStripEnabled(v: View, enabled: Boolean) {
        v.isEnabled = enabled
        v.alpha = if (enabled) 1f else DISABLED_ALPHA
    }

    override fun onSafGrantsChanged() {
        grantRevision = AndroidDataAccess.instance?.revision
        paneAt(0)?.viewModel?.refreshDocumentAccess()
        paneAt(1)?.viewModel?.refreshDocumentAccess()
    }

    override fun refreshTrees() {
        paneAt(0)?.viewModel?.refreshTree()
        paneAt(1)?.viewModel?.refreshTree()
    }

    override fun onAddServer(type: String) = when (type) {
        "nfs" -> NfsSupport.showEditor(this, null) { saveServer(null, it, "nfs") }
        "smb" -> showSmbDialog()
        "ftp" -> showFtpDialog()
        "sftp" -> showSftpDialog()
        "webdav" -> showWebdavDialog()
        "cloud" -> showCloudProviders()
        "s3" -> showS3Dialog()
        "jellyfin", "emby" -> showMediaDialog(type)
        // Scanned Twig shares are stored as WebDAV connections, so the entry lives in the WebDAV group
        "scan_twig" -> ShareDialogs.scanAndAdd(this) {
            refreshTrees()
            activePane()?.viewModel?.expandGroup("dav")
        }
        "saf" -> openSafPicker(null)
        else -> Unit
    }

    /** When [initial] is non-null, the system picker opens straight at that location (used by the removable volume's "Authorise this volume with SAF" entry). */
    override fun openSafPicker(initial: Uri?) {
        safFromVolume = initial != null
        runCatching { safPickerLauncher.launch(initial) }
            .onFailure {
                safFromVolume = false
                Toast.makeText(this, getString(R.string.saf_failed, it.message ?: ""), Toast.LENGTH_LONG).show()
            }
    }

    override fun onEditServer(conn: SavedConnection) = when (conn.type) {
        "nfs" -> NfsSupport.showEditor(this, conn) { saveServer(conn, it, "nfs") }
        "smb" -> showSmbDialog(conn)
        "ftp" -> showFtpDialog(conn)
        "sftp" -> showSftpDialog(conn)
        "webdav" -> showWebdavDialog(conn)
        "cloud" -> if (conn.isDavCloud) showWebdavDialog(conn, cloud = true)
            else if (conn.domain == "mediafire") showMediaFireDialog(conn)
            else if (conn.domain == "mega") showMegaDialog(conn) else showCloudDialog(conn)
        "s3" -> showS3Dialog(conn)
        "jellyfin", "emby" -> showMediaDialog(conn.type, conn)
        else -> Unit
    }

    // ---- Add / edit server (only save the config; connect on node expand) ----

    /**
     * Save (on edit, drop any cached connection for the old entry).
     *
     * Editing goes through [ConnectionStore.replace] rather than remove + save so the
     * server **keeps its position in the sidebar**: an edit may change the label (host,
     * port, root directory are all part of it), and re-adding at the end would move a row
     * the user only meant to rename.
     */
    private fun saveServer(edit: SavedConnection?, conn: SavedConnection, group: String) {
        if (edit != null) {
            paneAt(0)?.viewModel?.forgetServer(edit.label())
            paneAt(1)?.viewModel?.forgetServer(edit.label())
            ConnectionStore.replace(this, edit, conn)
        } else {
            ConnectionStore.save(this, conn)
        }
        refreshTrees()
        activePane()?.viewModel?.expandGroup(group)
    }

    private fun showSmbDialog(edit: SavedConnection? = null) {
        val d = DialogSmbBinding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etHost.setText(it.host); d.etShare.setText(it.share)
            d.etUser.setText(it.user); d.etPass.setText(it.password); d.etDomain.setText(it.domain)
            d.smb1.isChecked = it.smb1
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (edit == null) getString(R.string.action_connect_smb) else getString(R.string.server_edit))
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val host = d.etHost.text.toString().trim()
                // Optional, and it doubles as the start path: empty mounts the whole
                // server (the root lists every share), "Public/Photos" roots the
                // connection at that directory. See SmbFileSystem.
                val share = d.etShare.text.toString().trim().trim('/')
                saveServer(
                    edit,
                    SavedConnection(
                        "smb", host, share = share,
                        user = d.etUser.text.toString().trim(),
                        password = d.etPass.text.toString(),
                        domain = d.etDomain.text.toString().trim(),
                        name = d.etName.text.toString().trim(),
                        smb1 = d.smb1.isChecked,
                    ),
                    "lan",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etHost) {
            d.etHost.text.isNotBlank()
        }
    }

    private fun showFtpDialog(edit: SavedConnection? = null) {
        val d = DialogFtpBinding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etHost.setText(it.host); d.etPort.setText(it.port.toString())
            d.etPath.setText(it.share)
            d.etUser.setText(it.user); d.etPass.setText(it.password)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (edit == null) getString(R.string.action_connect_ftp) else getString(R.string.server_edit))
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val host = d.etHost.text.toString().trim()
                saveServer(
                    edit,
                    SavedConnection(
                        "ftp", host,
                        port = d.etPort.text.toString().toIntOrNull() ?: 21,
                        share = d.etPath.text.toString().trim().trim('/'),
                        user = d.etUser.text.toString().trim().ifEmpty { "anonymous" },
                        password = d.etPass.text.toString(),
                        name = d.etName.text.toString().trim(),
                    ),
                    "ftp",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etHost) {
            d.etHost.text.isNotBlank()
        }
    }

    private fun showSftpDialog(edit: SavedConnection? = null) {
        val d = com.twig.app.databinding.DialogSftpBinding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etHost.setText(it.host); d.etPort.setText(it.port.toString())
            d.etPath.setText(it.share)
            d.etUser.setText(it.user); d.etPass.setText(it.password); d.etKey.setText(it.keyPath)
        }
        d.btnPickKey.setOnClickListener {
            keyPathTarget = d.etKey
            runCatching {
                keyPickerLauncher.launch(
                    com.twig.app.ui.share.PickerActivity.intent(this, getString(R.string.sftp_pick_key)),
                )
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (edit == null) getString(R.string.action_connect_sftp) else getString(R.string.server_edit))
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val host = d.etHost.text.toString().trim()
                val user = d.etUser.text.toString().trim()
                saveServer(
                    edit,
                    SavedConnection(
                        "sftp", host,
                        port = d.etPort.text.toString().toIntOrNull() ?: 22,
                        share = d.etPath.text.toString().trim().trim('/'),
                        user = user,
                        password = d.etPass.text.toString(),
                        name = d.etName.text.toString().trim(),
                        keyPath = d.etKey.text.toString().trim(),
                        // Keep the remembered host key: changing a display name should not also wipe trust.
                        // To reset, use "Forget host key" in the server's long-press menu.
                        hostKey = edit?.hostKey.orEmpty(),
                    ),
                    "sftp",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etHost, d.etUser) {
            d.etHost.text.isNotBlank() && d.etUser.text.isNotBlank()
        }
    }

    private fun showWebdavDialog(edit: SavedConnection? = null, cloud: Boolean = false) {
        val d = DialogWebdavBinding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etUrl.setText(it.host)
            d.etUser.setText(it.user); d.etPass.setText(it.password)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (cloud) R.string.nextcloud_owncloud else if (edit == null) R.string.action_connect_webdav else R.string.server_edit)
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val url = d.etUrl.text.toString().trim()
                saveServer(
                    edit,
                    SavedConnection(
                        if (!cloud) "webdav" else "cloud",
                        if (!cloud) url else requireNotNull(DavCloud.serverRoot(url)),
                        domain = if (cloud) edit?.domain ?: DavCloud.DOMAIN else "",
                        user = d.etUser.text.toString().trim(),
                        password = d.etPass.text.toString(),
                        name = d.etName.text.toString().trim(),
                    ),
                    if (!cloud) "dav" else "cloud",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etUrl, d.etUser, d.etPass) {
            val url = d.etUrl.text.toString().trim()
            if (!cloud) url.toHttpUrlOrNull() != null
            else DavCloud.serverRoot(url) != null && DavCloud.validUser(d.etUser.text.toString().trim()) &&
                d.etPass.text.isNotEmpty()
        }
    }

    private fun showCloudProviders() {
        val rows = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val picker = AlertDialog.Builder(this).setTitle(R.string.cloud_provider)
            .setView(android.widget.ScrollView(this).apply { addView(rows) })
            .setNegativeButton(R.string.dialog_cancel, null).create()
        fun provider(title: Int, icon: Int, open: () -> Unit) {
            rows.addView(layoutInflater.inflate(R.layout.item_menu_action, rows, false).apply {
                findViewById<android.widget.ImageView>(R.id.icon).setImageResource(icon)
                findViewById<android.widget.TextView>(R.id.label).setText(title)
                setOnClickListener {
                    picker.dismiss()
                    open()
                }
            })
        }
        provider(R.string.google_drive, R.drawable.ic_google_drive) { showCloudDialog(null) }
        provider(R.string.onedrive, R.drawable.ic_onedrive) { showCloudDialog(null, oneDrive = true) }
        provider(R.string.dropbox, R.drawable.ic_dropbox) { showCloudDialog(null, dropbox = true) }
        provider(R.string.mediafire, R.drawable.ic_mediafire) { showMediaFireDialog(null) }
        provider(R.string.mega, R.drawable.ic_mega) { showMegaDialog(null) }
        provider(R.string.nextcloud_owncloud, R.drawable.ic_nextcloud) { showWebdavDialog(cloud = true) }
        picker.show()
    }

    private fun showMediaFireDialog(edit: SavedConnection?) {
        val web = android.webkit.WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : android.webkit.WebViewClient() {
                override fun shouldOverrideUrlLoading(view: android.webkit.WebView, request: android.webkit.WebResourceRequest): Boolean {
                    val url = request.url
                    return url.scheme != "https" || (url.host != "mediafire.com" && url.host?.endsWith(".mediafire.com") != true)
                }
            }
        }
        // A signed-in page can report zero content height during its initial redirect.
        val metrics = resources.displayMetrics
        val height = minOf(metrics.heightPixels * 0.55f, 480 * metrics.density).toInt()
        val content = android.widget.FrameLayout(this).apply {
            addView(web, LinearLayout.LayoutParams.MATCH_PARENT, height)
        }
        val title = com.twig.app.ui.ClosableDialogTitle(this, R.string.mediafire).apply {
            hideAction()
            minimumHeight = (56 * metrics.density).toInt()
            setPaddingRelative(paddingStart, 0, paddingStart, 0)
        }
        val dialog = AlertDialog.Builder(this).setCustomTitle(title).setView(content)
            .setPositiveButton(R.string.conn_connect, null)
            .setNegativeButton(R.string.dialog_cancel, null).create()
        var login: kotlinx.coroutines.Job? = null
        dialog.setOnDismissListener {
            login?.cancel()
            web.stopLoading()
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
        }
        dialog.show()
        dialog.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        web.loadUrl("https://www.mediafire.com/login/")
        connect.setOnClickListener {
            val cookies = android.webkit.CookieManager.getInstance().getCookie(
                "https://www.mediafire.com/application/get_session_token.php").orEmpty()
            val agent = web.settings.userAgentString
            connect.isEnabled = false
            login = lifecycleScope.launch {
                try {
                    val account = withContext(Dispatchers.IO) {
                        val token = com.twig.fs.cloud.drive.MediaFire.webSession(cookies, agent)
                        val drive = com.twig.fs.cloud.drive.MediaFire("mediafire", token, cacheDir)
                        val email = drive.accountEmail()
                        drive.list(drive.root())
                        SavedConnection("cloud", email, domain = "mediafire", name = edit?.name.orEmpty(),
                            accountName = drive.accountName, token = token)
                    }
                    if (dialog.isShowing) {
                        saveServer(edit, account, "cloud")
                        dialog.dismiss()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    connect.isEnabled = true
                    if (dialog.isShowing) AlertDialog.Builder(this@MainActivity).setTitle(R.string.mediafire)
                        .setMessage(e.message).setPositiveButton(android.R.string.ok, null).show()
                }
            }
        }
    }

    private fun showMegaDialog(edit: SavedConnection?) {
        val d = com.twig.app.databinding.DialogDriveBinding.inflate(layoutInflater)
        d.etName.setText(edit?.name)
        if (!edit?.accountName.isNullOrBlank()) d.etName.hint = edit.accountName
        d.etClientId.hint = getString(R.string.common_username)
        d.etClientId.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        d.etClientId.setText(edit?.host)
        d.etClientSecret.hint = getString(R.string.common_password)
        val code = android.widget.EditText(this).apply {
            setHint(R.string.mega_code)
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        (d.etClientSecret.parent as android.widget.LinearLayout).addView(code)
        val dialog = AlertDialog.Builder(this).setTitle(R.string.mega).setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.conn_connect, null).show()
        val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        connect.setOnClickListener {
            val email = d.etClientId.text.toString().trim().lowercase()
            val password = d.etClientSecret.text.toString()
            val otp = code.text.toString()
            val name = d.etName.text.toString().trim()
            val reuse = edit?.takeIf { email == it.host && password.isEmpty() }
            if (reuse != null && (name.isNotEmpty() || reuse.accountName.isNotBlank())) {
                dialog.dismiss()
                saveServer(edit, reuse.copy(name = name), "cloud")
                return@setOnClickListener
            }
            if (email.isBlank() || (reuse == null && password.isEmpty())) return@setOnClickListener
            connect.isEnabled = false
            code.text.clear()
            lifecycleScope.launch {
                try {
                    val account = withContext(Dispatchers.IO) {
                        if (reuse != null) {
                            reuse.copy(name = name, accountName = com.twig.fs.cloud.drive.megaAccountName(reuse.apiKey))
                        } else {
                            val (session, username) = com.twig.fs.cloud.drive.megaLogin(email, password, otp)
                            SavedConnection(type = "cloud", domain = "mega", host = email,
                                name = name, apiKey = session, accountName = username)
                        }
                    }
                    if (dialog.isShowing) {
                        dialog.dismiss()
                        saveServer(edit, account, "cloud")
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    connect.isEnabled = true
                    if (dialog.isShowing) {
                        if (e.message in listOf("MEGA -26", "MEGA -27")) {
                            code.error = getString(R.string.mega_code).substringBefore('(').substringBefore('（')
                            code.requestFocus()
                        } else d.etClientSecret.error = e.message
                    }
                }
            }
        }
    }

    private val oneDriveClientId = "5af61c75-5e83-4d0f-a929-c903a54c0cb5"
    private val dropboxAppKey = "fqoj0zaspjpynqk"

    private fun showCloudDialog(edit: SavedConnection?, dropbox: Boolean = edit?.domain == "dropbox", oneDrive: Boolean = edit?.domain == "onedrive") {
        val d = com.twig.app.databinding.DialogDriveBinding.inflate(layoutInflater)
        val defaultId = when {
            oneDrive -> oneDriveClientId
            dropbox -> dropboxAppKey
            else -> ""
        }
        if (defaultId.isNotEmpty()) {
            d.etClientSecret.visibility = android.view.View.GONE
            d.etClientId.hint = getString(if (oneDrive) R.string.onedrive_client_id else R.string.dropbox_key)
            d.etClientId.setHorizontallyScrolling(false)
            d.etClientId.maxLines = 2
        }
        edit?.let {
            if (it.accountName.isNotBlank()) d.etName.hint = it.accountName
            d.etName.setText(it.name)
            if (it.apiKey.isNotBlank()) d.reauthorize.visibility = android.view.View.VISIBLE
            if (it.user != defaultId) d.etClientId.setText(it.user)
            d.etClientSecret.setText(it.password)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (oneDrive) R.string.onedrive else if (dropbox) R.string.dropbox else R.string.google_drive)
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.conn_connect) { _, _ ->
                val name = d.etName.text.toString().trim()
                val id = d.etClientId.text.toString().trim().ifEmpty { defaultId }
                val secret = d.etClientSecret.text.toString().trim()
                if (!d.reauthorize.isChecked && edit != null && edit.user == id &&
                    edit.password == secret && edit.apiKey.isNotBlank()) {
                    saveServer(edit, edit.copy(name = name), "cloud")
                } else {
                    connectDrive(edit, id, secret, name, dropbox, oneDrive)
                }
            }.show()
        dialog.enableServerSaveWhen(d.etClientId, d.etClientSecret) {
            defaultId.isNotEmpty() || (d.etClientId.text.isNotBlank() && d.etClientSecret.text.isNotBlank())
        }
    }

    private fun connectDrive(edit: SavedConnection?, id: String, secret: String, name: String, dropbox: Boolean, oneDrive: Boolean) {
        val previous = if (dropbox || oneDrive) pendingLoopbackLogin else null
        previous?.cancel()
        val login = lifecycleScope.launch {
            if (previous != null) withContext(kotlinx.coroutines.NonCancellable) { previous.join() }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            try {
                val account = authorizeDrive(this@MainActivity, id, secret, name, dropbox, oneDrive)
                saveServer(edit, account, "cloud")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isFinishing && !isDestroyed) {
                    AlertDialog.Builder(this@MainActivity).setTitle(if (oneDrive) R.string.onedrive else if (dropbox) R.string.dropbox else R.string.google_drive)
                        .setMessage(e.message).setPositiveButton(android.R.string.ok, null).show()
                }
            }
        }
        if (dropbox || oneDrive) pendingLoopbackLogin = login.takeIf { it.isActive }
    }

    private fun showS3Dialog(edit: SavedConnection? = null) {
        val d = com.twig.app.databinding.DialogS3Binding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etEndpoint.setText(it.host)
            d.etKey.setText(it.user); d.etSecret.setText(it.password)
            d.etBucket.setText(it.share); d.etRegion.setText(it.region)
            d.cbPathStyle.isChecked = it.pathStyle
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (edit == null) getString(R.string.action_connect_s3) else getString(R.string.server_edit))
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val endpoint = d.etEndpoint.text.toString().trim()
                saveServer(
                    edit,
                    SavedConnection(
                        "s3", endpoint,
                        share = d.etBucket.text.toString().trim(),
                        user = d.etKey.text.toString().trim(),
                        password = d.etSecret.text.toString().trim(),
                        name = d.etName.text.toString().trim(),
                        region = d.etRegion.text.toString().trim().ifEmpty { "us-east-1" },
                        pathStyle = d.cbPathStyle.isChecked,
                    ),
                    "s3",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etEndpoint, d.etKey, d.etSecret) {
            d.etEndpoint.text.toString().trim().toHttpUrlOrNull() != null &&
                d.etKey.text.isNotBlank() && d.etSecret.text.isNotBlank()
        }
    }

    /**
     * Jellyfin / Emby add / edit dialog. The two server endpoints share the same source and
     * identical fields, so they reuse one dialog; [type] only decides the title and the
     * persisted type.
     *
     * On edit we **don't prefill token / userId, nor clear them** — they're credentials
     * obtained from login, not fields the user filled in. If the address or user changed,
     * we invalidate them below (a new identity makes the old token meaningless).
     */
    private fun showMediaDialog(type: String, edit: SavedConnection? = null) {
        val d = com.twig.app.databinding.DialogJellyfinBinding.inflate(layoutInflater)
        edit?.let {
            d.etName.setText(it.name); d.etUrl.setText(it.host)
            d.etUser.setText(it.user); d.etPass.setText(it.password)
            d.etApiKey.setText(it.apiKey)
        }
        val title =
            if (type == "emby") R.string.action_connect_emby else R.string.action_connect_jellyfin
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (edit == null) getString(title) else getString(R.string.server_edit))
            .setView(d.root)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val url = d.etUrl.text.toString().trim().trimEnd('/')
                val user = d.etUser.text.toString().trim()
                val apiKey = d.etApiKey.text.toString().trim()
                // Address or user changed = new identity; invalidate token/userId together, otherwise
                // we'd list the new user's "Continue watching" using the old user's token
                val same = edit != null && edit.host == url && edit.user == user
                saveServer(
                    edit,
                    SavedConnection(
                        type, url,
                        user = user,
                        password = d.etPass.text.toString(),
                        name = d.etName.text.toString().trim(),
                        apiKey = apiKey,
                        token = if (same) edit.token else "",
                        userId = if (same) edit.userId else "",
                    ),
                    "media",
                )
            }
            .show()
        dialog.enableServerSaveWhen(d.etUrl, d.etUser, d.etApiKey) {
            d.etUrl.text.toString().trim().toHttpUrlOrNull() != null &&
                (d.etUser.text.isNotBlank() || d.etApiKey.text.isNotBlank())
        }
    }

    // ---- Menu ----

    /** Checked states of the toggle items in R.menu.main. */
    private fun syncMenuChecks(menu: Menu) {
        menu.findItem(R.id.action_settings)?.title = "${getString(R.string.action_settings)}  ⚙︎"
        menu.findItem(R.id.action_remember_location)?.isChecked = Prefs.rememberLocation(this)
        menu.findItem(R.id.action_fullscreen)?.isChecked = Prefs.fullscreen(this)
        menu.findItem(R.id.action_thumbs)?.isChecked = Prefs.thumbs(this)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun onMainMenuItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_view_mode -> {
            showViewModeDialog(); true
        }
        R.id.action_strip_items -> {
            com.twig.app.ui.StripItemsDialog.show(this) {
                applyLayoutMode()
                syncStripEnabled()
            }
            true
        }
        R.id.action_entry_menu_items -> {
            com.twig.app.ui.EntryMenuItemsDialog.show(this)
            true
        }
        R.id.action_root_items -> {
            showRootItemsDialog(); true
        }
        R.id.action_thumbs -> {
            Prefs.setThumbs(this, !item.isChecked)
            uiSig = Prefs.uiSignature(this)
            recreate()
            true
        }
        R.id.action_settings -> {
            startActivity(Intent(this, com.twig.app.ui.SettingsActivity::class.java)); true
        }
        R.id.action_lock -> {
            com.twig.app.ui.AppExit.lock(this); true
        }
        R.id.action_exit -> {
            confirmExit(); true
        }
        R.id.action_remember_location -> {
            val on = !item.isChecked
            item.isChecked = on
            Prefs.setRememberLocation(this, on)
            true
        }
        R.id.action_fullscreen -> {
            val on = !item.isChecked
            item.isChecked = on
            Prefs.setFullscreen(this, on)
            applyFullscreen()
            true
        }
        R.id.action_theme -> {
            showThemeDialog(); true
        }
        else -> false
    }

    private fun showRootItemsDialog() {
        com.twig.app.ui.RootItemsDialog.show(this) {
            for (pane in 0..1) paneAt(pane)?.viewModel?.refreshRootItems()
        }
    }

    private fun showSortDialog(selectedDirectory: Boolean = false) {
        com.twig.app.ui.SortDialog.show(this, activePane()?.viewModel?.currentDir, selectedDirectory,
            parentOf = { activePane()?.viewModel?.directoryViewParent(it) }) {
            paneAt(0)?.refreshSortAndView()
            paneAt(1)?.refreshSortAndView()
            uiSig = Prefs.uiSignature(this)
        }
    }

    private fun openMusicPlaying() {
        startActivity(Intent(this, com.twig.app.ui.player.MusicPlayerActivity::class.java).putExtra(com.twig.app.ui.player.MusicPlayerActivity.EXTRA_AUTO_PLAY, true))
    }

    private fun showViewModeDialog() {
        com.twig.app.ui.SortDialog.showView(this, activePane()?.viewModel?.currentDir,
            parentOf = { activePane()?.viewModel?.directoryViewParent(it) }) {
            paneAt(0)?.refreshSortAndView()
            paneAt(1)?.refreshSortAndView()
            uiSig = Prefs.uiSignature(this)
        }
    }

    private fun showThemeDialog() {
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES,
            AppTheme.MODE_OLED,
            AppTheme.MODE_SYSTEM_OLED,
        )
        val labels = arrayOf(
            getString(R.string.theme_system),
            getString(R.string.theme_light),
            getString(R.string.theme_dark),
            getString(R.string.theme_oled),
            getString(R.string.theme_system_oled),
        )
        val current = modes.indexOf(Prefs.themeMode(this)).coerceAtLeast(0)
        val swatches = LinearLayout(this).apply {
            gravity = Gravity.CENTER
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.action_theme)
            .setSingleChoiceItems(labels, current) { dlg, which ->
                Prefs.setThemeMode(this, modes[which])
                dlg.dismiss()
            }
            .setView(android.widget.HorizontalScrollView(this).apply {
                isFillViewport = true
                addView(swatches)
            })
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        val size = (48 * resources.displayMetrics.density).toInt()
        val selected = Prefs.paletteChoice(this)
        for (palette in AppTheme.Palette.entries) {
            // Start from the base theme so Green never inherits the current overlay.
            val preview = resources.newTheme().apply {
                applyStyle(R.style.Theme_Twig, true)
                if (palette.overlay != 0) applyStyle(palette.overlay, true)
            }
            val color = resources.getColor(R.color.primary, preview)
            val button = AppCompatImageButton(this, null, 0).apply {
                contentDescription = getString(palette.label)
                isFocusable = true
                foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x33000000), null, null,
                )
                isSelected = palette == selected
                background = InsetDrawable(GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (palette == AppTheme.Palette.RANDOM) {
                        colors = intArrayOf(0xFFCB5050.toInt(), 0xFF9752BD.toInt(), 0xFF3478C5.toInt(), 0xFF24865B.toInt(), 0xFFE69A24.toInt())
                        orientation = GradientDrawable.Orientation.TL_BR
                    } else setColor(color)
                }, size / 6)
                val random = palette == AppTheme.Palette.RANDOM
                if (random) androidx.appcompat.widget.TooltipCompat.setTooltipText(this, contentDescription)
                if (isSelected || random) {
                    val inset = size / 4
                    setPadding(inset, inset, inset, inset)
                    setImageResource(if (isSelected) R.drawable.ic_sel_check else R.drawable.ic_palette_random)
                    setColorFilter(if (!random && Color.luminance(color) > 0.18f) Color.BLACK else Color.WHITE)
                }
                setOnClickListener {
                    dialog.dismiss()
                    Prefs.setPalette(this@MainActivity, palette)
                }
            }
            swatches.addView(button, size, size)
        }
        dialog.show()
    }

    // ---- Permission ----

    private fun hasStoragePermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun ensurePermissionThenInit() {
        if (hasStoragePermission()) {
            initPanesIfNeeded()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AlertDialog.Builder(this)
                .setTitle(R.string.perm_needed_title)
                .setMessage(R.string.perm_needed_msg)
                .setPositiveButton(R.string.perm_go_settings) { _, _ -> requestManageAllFiles() }
                .setNegativeButton(R.string.dialog_cancel, null)
                .show()
        } else {
            legacyPermLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
            )
        }
    }

    private fun requestManageAllFiles() {
        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { manageAllFilesLauncher.launch(intent) }
            .onFailure {
                manageAllFilesLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
    }

    private fun showPermissionRationale() {
        AlertDialog.Builder(this)
            .setTitle(R.string.perm_needed_title)
            .setMessage(R.string.perm_needed_msg)
            .setPositiveButton(R.string.perm_go_settings) { _, _ -> ensurePermissionThenInit() }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }
}
