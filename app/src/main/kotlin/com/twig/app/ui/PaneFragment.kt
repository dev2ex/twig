package com.twig.app.ui

import android.content.ComponentName
import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.widget.doAfterTextChanged
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.OrientationHelper
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.ShareSourceFileSystem
import com.twig.app.sqlite.SqliteSession
import com.twig.app.AppsFileSystem
import com.twig.app.AndroidDataAccess
import com.twig.app.CompareStore
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.HistoryEntry
import com.twig.app.PlaybackMark
import com.twig.app.PrivShell
import com.twig.app.Privileged
import com.twig.app.MainActivity
import com.twig.app.OpenFiles
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.SavedConnection
import com.twig.app.Format
import com.twig.app.favoriteDisplayName
import com.twig.app.isMovableSource
import com.twig.app.favoriteFullPath
import com.twig.app.databinding.DialogConflictBinding
import com.twig.app.databinding.DialogCopyProgressBinding
import com.twig.app.databinding.FragmentPaneBinding
import com.twig.core.CopyEngine
import com.twig.fs.archive.ArchiveWriter
import com.twig.core.FsException
import com.twig.core.FsRegistry
import com.twig.core.SourceLayout
import com.twig.core.XFile
import com.twig.core.isMutable
import com.twig.core.isWritableDir
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date
import java.util.TimeZone

/**
 * A single pane: path bar + the whole tree. The action buttons live in MainActivity's side action
 * column and are invoked through the public action* methods.
 * Horizontal quick swipe → notifies the host to switch panes (portrait); touch → notifies the host
 * that this pane is the active one (landscape).
 */
class PaneFragment : Fragment() {

    private var treeIndentation: TreeIndentation? = null

    interface Host {
        fun siblingOf(self: PaneFragment): PaneFragment?
        fun onAddServer(type: String)
        fun onEditServer(conn: com.twig.app.SavedConnection)
        fun onPaneTouched(self: PaneFragment)
        fun onPaneSwipe(velocityX: Float)
        fun refreshTrees()
        val sharesTrashResumeRefresh: Boolean get() = false
        fun isPaneActive(self: PaneFragment): Boolean
        /** Main-screen copies can choose directly in the other resident pane. */
        fun chooseDestination(source: PaneFragment): Boolean = false
        fun isChoosingDestination(): Boolean = false
        /** Make a pane the currently-shown one (e.g. the treemap's "Show on the other side" then focus the target pane). */
        fun focusPane(pane: PaneFragment)
        /** This pane's current directory (= the clipboard bar's paste target) changed; let the host refresh that line on the bar.
         *  Only MainActivity has this bar; hosts with embedded panes like the share-target page don't need to react. */
        fun onClipTargetChanged() {}

        /** This pane's checked items (or the treemap's tile selection) changed.
         *
         *  ★ The host has to recompute its **write actions** on this: they follow what the
         *  selection points at, and a check / uncheck does not touch the tree state, so no
         *  `render` follows it. Without this callback the strip keeps the state of the last
         *  navigation (symptom: Move / Rename / Delete stay greyed out on a perfectly writable
         *  source until you switch panes once, which recomputes them as a side effect).
         */
        fun onSelectionChanged() {}

        /** File-picker mode: if the host takes the click (returns true), don't proceed to open / viewer. */
        fun onPickFile(file: XFile): Boolean = false

        /** External multi-file pickers select rows immediately, including the first selection. */
        val selectFilesByRow: Boolean get() = false

        /** Launcher configuration can observe navigation and consume leaf clicks. */
        fun onPickNode(node: PaneViewModel.Node): Boolean = false
        val shortcutResult: ((ShortcutInfoCompat) -> Unit)? get() = null

        /** Notify the host when a transfer finishes (the share-target page should close itself after copying); the main UI ignores this. */
        fun onTransferFinished(session: Transfers.Session) {}

        /** Open the SAF folder-grant picker (jumps straight there if [initial] is non-null); only the main UI accepts this. */
        fun openSafPicker(initial: android.net.Uri?) {}
        fun onSafGrantsChanged() { refreshTrees() }
    }


    private var _b: FragmentPaneBinding? = null
    private val b get() = _b!!

    val viewModel: PaneViewModel by viewModels()
    internal val destinationState: DestinationState by viewModels()
    private lateinit var adapter: FileAdapter
    private var pendingDestinationSelection: List<XFile> = emptyList()

    private var pendingDataPath: String? = null
    private val dataPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val requested = pendingDataPath?.let { XFile("file", it, true) }
        pendingDataPath = null
        val data = result.data
        val uri = data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null || requested == null) return@registerForActivityResult
        val access = AndroidDataAccess.instance ?: return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (!access.accepts(uri, requested) || flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) {
            toast(getString(R.string.android_data_wrong_folder)); return@registerForActivityResult
        }
        val persisted = runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, flags)
            access.refresh()
        }
        if (persisted.isFailure) {
            toast(getString(R.string.saf_failed, persisted.exceptionOrNull()?.message ?: ""))
            return@registerForActivityResult
        }
        val path = access.grantedPath(uri) ?: return@registerForActivityResult
        lifecycleScope.launch {
            val folder = withContext(Dispatchers.IO) { runCatching { FsRegistry.of("file").stat(path) }.getOrNull() }
            if (folder == null) toast(getString(R.string.android_data_wrong_folder))
            else {
                pendingScrollToCurrent = true
                viewModel.revealGrantedDataFolder(folder)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingDataPath = savedInstanceState?.getString("android_data_request")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("android_data_request", pendingDataPath)
    }

    private fun askDataAccess(file: XFile) {
        if (!AndroidDataAccess.isRoot(file)) {
            launchDataPicker(file)
            return
        }
        AlertDialog.Builder(requireContext())
            .setCustomTitle(layoutInflater.inflate(R.layout.dialog_android_data_title, null))
            .setItems(arrayOf(getString(R.string.android_data_whole),
                getString(R.string.android_data_app))) { _, which ->
                if (which == 0) launchDataPicker(file) else showAppDataFolders(file)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showAppDataFolders(root: XFile) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                AndroidDataAccess.instance?.appFolderCandidates(root).orEmpty()
            }
            if (folders.isEmpty()) {
                toast(getString(R.string.android_data_detect_empty))
                return@launch
            }
            AppDataFolderDialog.show(ctx, viewLifecycleOwner.lifecycleScope, folders, ::launchDataPicker)
        }
    }

    private fun launchDataPicker(file: XFile) {
        pendingDataPath = file.path
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, AndroidDataAccess.initialUri(file))
        }
        runCatching { dataPicker.launch(intent) }.onFailure {
            pendingDataPath = null
            toast(getString(R.string.saf_failed, it.message ?: ""))
        }
    }

    private var pendingScrollToCurrent = false // Scroll once to the current directory after restoring the previous position.
    private var pendingSelectionInfoScroll = false

    // inotify watches on already-expanded local directories (real-time sync when external apps add/remove files).
    private val observers = HashMap<String, android.os.FileObserver>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var refreshQueued = false

    /** Pane index: 0=left, 1=right. */
    val paneIndex: Int get() = arguments?.getInt(ARG_INDEX, 0) ?: 0

    private val host get() = activity as? Host

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?,
    ): View {
        _b = FragmentPaneBinding.inflate(inflater, container, false)
        updatePathBarLayout(b.pathBar, viewModel.selection.keys.isNotEmpty())
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        viewModel.paneIndex = paneIndex
        pendingDestinationSelection = destinationState.checkedSources
        com.twig.app.WebsiteStore.preferences(requireContext()).registerOnSharedPreferenceChangeListener(websiteListener)
        // A row tap and an icon tap differ in one thing only: the icon opens a branch
        // that survives the accordion ("keep this branch"), the row stays a plain
        // toggle. Everything else is shared.
        fun handleClick(node: PaneViewModel.Node, keepOpen: Boolean) {
            viewModel.pathBarExpanded = false
            renderPathSegments()
            if (host?.onPickNode(node) == true) return
            when (node) {
                is PaneViewModel.FileNode ->
                    if (node.expandable) {
                        openExpandableRow(node, keepOpen)
                    } else if (node.file.scheme != "trash" || node.file.isReadable) {
                        if (node.indexBrowse) openIndexedFile(node)
                        else open(node.file, node)
                    }
                is PaneViewModel.WebsiteNode -> startActivity(WebsiteActivity.intent(requireContext(), node.site.id))
                is PaneViewModel.ActionNode ->
                    if (node.id == "add_website") WebsiteDialogs.edit(requireContext())
                    else if (node.id.startsWith(AndroidDataAccess.ACTION_PREFIX))
                        askDataAccess(XFile("file", node.id.removePrefix(AndroidDataAccess.ACTION_PREFIX), true))
                    else if (node.id.startsWith("add_")) host?.onAddServer(node.id.removePrefix("add_"))
                is PaneViewModel.ResticNode -> when {
                    node.connecting -> Unit // Unlocking in progress — don't show the password dialog again / don't stack another unlock.
                    node.unlocked -> viewModel.toggleRestic(node)
                    else -> unlockRestic(node)
                }
                is PaneViewModel.FavoriteNode -> onFavoriteClick(node)
                is PaneViewModel.CompareNode ->
                    CompareActivity.startSaved(requireContext(), node.session.id)
                else -> viewModel.toggle(node)
            }
        }
        adapter = FileAdapter(
            density = Prefs.density(requireContext()),
            textSize = Prefs.textSize(requireContext()),
            thumbs = Prefs.thumbs(requireContext()),
            gridMode = Prefs.thumbsGrid(requireContext()),
            gridNames = Prefs.thumbsGridNames(requireContext()),
            selectFilesByRow = host?.selectFilesByRow == true,
            selection = viewModel.selection,
            onClick = { node -> handleClick(node, keepOpen = false) },
            onLongClick = { node ->
                if (host?.isChoosingDestination() == true) Unit
                else if (host?.shortcutResult != null) host?.onPickNode(node)
                else onLongClick(node)
            },
            onIconClick = { node -> handleClick(node, keepOpen = true) },
            onSelectionChanged = {
                updateSelectionCount()
                host?.onSelectionChanged()
            },
            onInfoTab = { node, idx -> viewModel.selectInfoTab(node, idx) },
            onInfoHash = { node -> viewModel.computeHash(node) },
            onEditUnixField = { node, field, current ->
                UnixPropertyEditor.show(requireContext(), viewLifecycleOwner, field, current) { value ->
                    viewModel.saveUnixField(node.file, field, value)
                }
            },
            propertiesScope = viewLifecycleOwner.lifecycleScope,
            onDefaultApp = { node -> showDefaultApps(node) },
            onInfo = { node -> viewModel.toggleInfo(node) },
            onInfoLongClick = { node -> if (node.indexBrowse) viewModel.toggleInfo(node) else viewModel.showInfo(node.file, 1) },
            onSqliteCommand = { node, command -> viewModel.sqliteCommand(node, command) },
            onSqliteFocus = { node ->
                host?.onPaneTouched(this)
                if (viewModel.state.value.currentKey != node.key) viewModel.highlightNode(node)
            },
            onSqlitePage = { node, offset -> viewModel.sqlitePage(node, offset) },
            onSqliteFilter = { node, column -> showSqliteFilter(node, column) },
            onSqliteSort = { node, column -> viewModel.sqliteSort(node, column) },
            onSqliteCell = { node, row, column -> showSqliteCell(node, row, column) },
        )
        // One GridLayoutManager handles both: ordinary rows take a full row, thumbnail grid cells take 1 column;
        // the column count follows the pane's own width (dual-pane / portrait-vs-landscape widths differ) and is
        // decided inside the layout pass -- see AutoFitGrid for why that timing matters.
        val glm = AutoFitGrid(requireContext(), cellDp = Prefs.gridCellDp(requireContext())) { px, rowsOnScreen ->
            if (::adapter.isInitialized) {
                adapter.cellPx = px
                // Cells bound later in this pass read the new edge directly; ones already on screen were bound
                // with the old one, and notifying the adapter from inside a layout pass throws.
                if (rowsOnScreen) _b?.list?.post { if (_b != null) adapter.notifyDataSetChanged() }
            }
        }
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (adapter.isCellAt(position)) 1 else glm.spanCount
        }
        Prefs.defaultAppPreferences(requireContext()).registerOnSharedPreferenceChangeListener(defaultAppListener)
        b.list.layoutManager = glm
        b.list.adapter = adapter
        treeIndentation = TreeIndentation(b.list, adapter) { Prefs.autoTreeIndent(requireContext()) }
        val itemDrag = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false
            override fun getMovementFlags(rv: RecyclerView, holder: RecyclerView.ViewHolder): Int {
                val node = adapter.currentList.getOrNull(holder.bindingAdapterPosition)
                return if (node?.reordering == true)
                    makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) else 0
            }
            override fun canDropOver(rv: RecyclerView, current: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean =
                adapter.currentList.getOrNull(target.bindingAdapterPosition)?.reordering == true
            override fun onMove(rv: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = adapter.currentList.getOrNull(source.bindingAdapterPosition) ?: return false
                val to = adapter.currentList.getOrNull(target.bindingAdapterPosition) ?: return false
                return viewModel.moveSortedItem(from.key, to.key,
                    adapter.currentList.filter { it.reordering }.map { it.key })
            }
            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(rv: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(rv, holder)
                viewModel.saveItemOrder()
                host?.refreshTrees()
            }
        })
        itemDrag.attachToRecyclerView(b.list)
        adapter.onItemDrag = { itemDrag.startDrag(it) }
        b.list.itemAnimator = null // The tree changes instantly on tap; item animations would make the highlight frame drift through the transition.
        if (Prefs.rowDivider(requireContext())) b.list.addItemDecoration(RowDivider(requireContext()))
        b.list.addItemDecoration(CurrentDirFrame(requireContext()))

        installGestures()
        // Match the list checkbox's 36dp width minus its 8dp padding on each side.
        b.tvSelectionCount.compoundDrawablesRelative[2]?.let { check ->
            val size = (20 * resources.displayMetrics.density).toInt()
            check.setBounds(0, 0, size, size)
            b.tvSelectionCount.setCompoundDrawablesRelative(null, null, check, null)
        }
        b.tvSelectionCount.setOnClickListener { if (!mapMode) showCheckedItems() }
        b.tvPath.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && !mapMode) renderAddressBar(viewModel.state.value)
        }
        b.pathBar.setOnClickListener {
            host?.onPaneTouched(this)
            if (!mapMode) {
                viewModel.pathBarExpanded = !viewModel.pathBarExpanded
                renderPathSegments()
            }
        }
        b.ivPathIcon.setOnClickListener { b.pathBar.performClick() }
        b.ivPathIcon.setOnLongClickListener { editCurrentPath() }
        b.pathBar.setOnLongClickListener { editCurrentPath() }
        var pathDoubleTap = false
        val pathGestures = GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                pathDoubleTap = editCurrentPath()
                return pathDoubleTap
            }
        }).apply { setIsLongpressEnabled(false) }
        val pathTouch = View.OnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                pathDoubleTap = false
                host?.onPaneTouched(this)
            }
            pathGestures.onTouchEvent(event)
            // Consume the second tap so editing does not also navigate or toggle the bar.
            pathDoubleTap
        }
        b.pathBar.setOnTouchListener(pathTouch)
        b.ivPathIcon.setOnTouchListener(pathTouch)
        pathSegmentTouch = pathTouch
        // Keep the map in place while the scanning path wraps across different numbers of lines.
        b.mapScanPath.apply {
            val font = paint.fontMetricsInt
            layoutParams.height = lineHeight * (maxLines - 1) + font.bottom - font.top + paddingTop + paddingBottom
        }
        // The map's swipes / touches share the same interaction as the tree list: horizontal swipe switches panes, touch reports the active pane.
        b.map.onTouchDown = { host?.onPaneTouched(this) }
        b.map.onSwipe = { dx -> host?.onPaneSwipe(dx) }
        b.map.onZoomChanged = { zoomed ->
            b.mapResetZoom.visibility = if (zoomed) View.VISIBLE else View.GONE
        }
        b.mapResetZoom.setOnClickListener {
            host?.onPaneTouched(this)
            b.map.resetZoom()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }

        setActive(host?.isPaneActive(this) ?: (paneIndex == 0))
        val lockScheme = arguments?.getString(ARG_LOCK_SCHEME)
        if (lockScheme != null) {
            // Lock to a single source (picker mode): don't restore position — that would expand a different root.
            if (viewModel.state.value.rows.isEmpty()) {
                viewModel.lockLabel = arguments?.getString(ARG_LOCK_LABEL)
                viewModel.lockRoot = XFile(lockScheme, "/", isDir = true)
                viewModel.refreshTree()
                val start = arguments?.getString(ARG_LOCK_PATH)
                if (!start.isNullOrEmpty() && start != "/") {
                    pendingScrollToCurrent = true
                    viewModel.revealPath(XFile(lockScheme, start, isDir = true))
                } else {
                    viewModel.state.value.rows.firstOrNull { it is PaneViewModel.FileNode }
                        ?.let { viewModel.toggle(it) }
                }
            }
        } else if (viewModel.state.value.rows.isNotEmpty()) {
            // recreate triggered by a settings change: the VM survives; just re-sort by the new settings (e.g. media-first).
            viewModel.resortAll()
        } else if (Prefs.rememberLocation(requireContext())) {
            val cur = Prefs.locationCurrent(requireContext(), paneIndex)
            pendingScrollToCurrent = cur != null // Scroll to the previous directory once restoration finishes.
            viewModel.bootstrap(Prefs.locationExpanded(requireContext(), paneIndex), cur)
        } else {
            viewModel.bootstrap()
        }
    }

    /**
     * Touch reports the active pane; horizontal drag switches panes — judged by the net horizontal
     * displacement; recognized swipes cancel the row's click and consume the rest of the gesture.
     * Vertical scrolling and property-card gestures keep their usual handling.
     */
    private fun installGestures() {
        b.list.addOnItemTouchListener(PaneSwipeListener(
            threshold = 48 * resources.displayMetrics.density,
            onDown = {
                host?.onPaneTouched(this@PaneFragment)
                // User input takes priority over restoring the old scroll position.
                pendingScrollToCurrent = false
            },
            onSwipe = { dx -> if (!viewModel.sortingItems) host?.onPaneSwipe(dx) },
        ))
    }

    fun refreshSortAndView() {
        if (::adapter.isInitialized) {
            val grid = Prefs.thumbsGrid(requireContext())
            val changed = adapter.gridMode != grid
            adapter.gridMode = grid
            viewModel.refreshSortAndView()
            if (changed) adapter.notifyDataSetChanged()
        }
    }

    override fun onStop() {
        if (::adapter.isInitialized) adapter.setDirectoryCountsActive(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Apply tree viewer targets after foreground refresh starts. Index reauthorization
        // temporarily removes directory rows, so the old list cannot consume the target.
        val returningTreeImage = awaitingImageResult && awaitingTreeImages != null
        if (!returningTreeImage) takeImageViewerResult()
        refreshSortAndView()
        if (::adapter.isInitialized) {
            updateSelectionCount()
            adapter.setDirectoryCountsActive(
                Prefs.dualPane(requireContext()) ||
                    (host?.isPaneActive(this) ?: (paneIndex == 0)))
            adapter.refreshPlaybackProgress(requireContext())
        }
        // Re-read the current directory on every backend. The expanded local directories are
        // only re-read when the app was away long enough for something to have changed (or
        // when a watcher event was missed) — re-reading the whole tree on every return from
        // a file cost a stat per file and made the file list feel slow to come back to.
        val away = if (backgroundedAt == 0L) 0L else SystemClock.elapsedRealtime() - backgroundedAt
        val reReadExpanded = missedLocalEvents || away > RESUME_REREAD_AFTER_MS
        viewModel.refreshOnResume(reReadExpanded, checkTrashRoot = host?.sharesTrashResumeRefresh != true)
        missedLocalEvents = false
        if (returningTreeImage) takeImageViewerResult()
        if (mapMode && mapLibrary == null && mapIndexPolicy != com.twig.app.index.ScanExclusionSettings.usageUseIndex(requireContext())) {
            (mapStack.lastOrNull()?.file ?: mapTarget)?.let { enterTreemap(it) }
        }
        syncObservers(viewModel.state.value.rows)
    }

    private fun updatePathBarLayout(bar: View, hasSelection: Boolean) {
        val ctx = bar.context
        val showOnlyWithSelection = Prefs.hidePathBarSinglePane(ctx) && !Prefs.dualPane(ctx)
        val parent = bar.parent as ViewGroup
        val index = if (showOnlyWithSelection || Prefs.pathBarAtBottom(ctx)) parent.childCount - 1 else 0
        if (parent.indexOfChild(bar) != index) {
            parent.removeView(bar)
            parent.addView(bar, index)
        }
        bar.visibility = if (showOnlyWithSelection && !hasSelection) View.GONE else View.VISIBLE
    }

    /**
     * The active pane's path bar is highlighted, inactive ones dim. In dark theme just lowering alpha blends into the
     * pane background, so the two states swap background color instead ([R.color.path_bar_active] / [R.color.path_bar]).
     */
    fun setActive(active: Boolean) {
        val v = _b?.pathBar ?: return
        if (::adapter.isInitialized) adapter.setDirectoryCountsActive(
            active || Prefs.dualPane(requireContext()))
        v.alpha = if (active) 1f else 0.5f
        v.setBackgroundColor(androidx.core.content.ContextCompat.getColor(requireContext(), if (active) R.color.path_bar_active else R.color.path_bar))
    }

    private fun addSelectionReview(actions: ArrayList<MenuAct>) {
        if (mapMode) return
        val count = checkedFiles().size
        if (count > 0) actions.item(getString(R.string.title_selected_count, count), R.drawable.ic_sel_check) { showCheckedItems() }
    }

    private fun showCheckedItems() {
        val files = checkedFiles()
        if (files.isEmpty()) return
        val keep = BooleanArray(files.size) { true }
        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.title_selected_count, files.size))
            .setMultiChoiceItems(files.map(::displayPath).toTypedArray(), keep) { _, index, checked -> keep[index] = checked }
            .setNeutralButton(R.string.selection_clear_all) { _, _ -> adapter.clearSelection() }
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ -> adapter.setSelection(files.filterIndexed { index, _ -> keep[index] }) }
            .show()
    }

    private fun updateSelectionCount() {
        val bb = _b ?: return
        val count = if (mapMode) mapSelected.size else adapter.selectedItems().size
        bb.tvSelectionCount.text = if (count > 0) count.toString() else ""
        bb.tvSelectionCount.contentDescription = if (count > 0) getString(R.string.title_selected_count, count) else null
        bb.tvSelectionCount.visibility = if (count > 0) View.VISIBLE else View.GONE
        updatePathBarLayout(bb.pathBar, count > 0)
    }

    private var pendingSqliteQueryScroll: String? = null

    private fun captureScrollAnchor(next: List<PaneViewModel.Node>): PaneScrollAnchor? {
        val list = _b?.list ?: return null
        if (list.visibility != View.VISIBLE || pendingScrollToCurrent ||
            pendingSelectionInfoScroll || pendingSqliteQueryScroll != null
        ) return null
        val layout = list.layoutManager as? LinearLayoutManager ?: return null
        val orientation = OrientationHelper.createVerticalHelper(layout)
        val previous = adapter.currentList
        val visible = buildList {
            for (i in 0 until layout.childCount) {
                val child = layout.getChildAt(i) ?: continue
                val position = list.getChildAdapterPosition(child)
                if (position !in previous.indices) continue
                val top = orientation.getDecoratedStart(child)
                if (top < orientation.endAfterPadding &&
                    orientation.getDecoratedEnd(child) > orientation.startAfterPadding
                ) add(PaneScrollAnchor(position, top - orientation.startAfterPadding))
            }
        }.sortedBy { it.position }
        return PaneScrollAnchor.afterUpdate(previous, next, visible)
    }

    private fun render(s: PaneViewModel.State) {
        updateSelectionCount()
        if (!mapMode) renderAddressBar(s)
        adapter.currentKey = s.currentKey
        var anchor: PaneScrollAnchor? = null
        adapter.submitList(s.rows, beforeCommit = { anchor = captureScrollAnchor(s.rows) }) {
            val bb = _b ?: return@submitList
            anchor?.let {
                (bb.list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(it.position, it.offset)
            }
            if (pendingDestinationSelection.isNotEmpty()) {
                adapter.setSelection(pendingDestinationSelection)
                pendingDestinationSelection = emptyList()
            }
            bb.list.invalidate() // The highlight frame redraws as currentKey changes.
            pendingSqliteQueryScroll?.let { owner ->
                val index = s.rows.indexOfFirst { it is SqliteQueryNode && it.owner == owner }
                if (index >= 0) {
                    (bb.list.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(index, bb.list.height / 4)
                    pendingSqliteQueryScroll = null
                } else if (s.rows.none { it.key == owner } ||
                    s.rows.any { it is PaneViewModel.ActionNode && it.id == "sqlite_error:$owner" }) {
                    pendingSqliteQueryScroll = null
                }
            }
            if (pendingSelectionInfoScroll) {
                val index = s.rows.indexOfFirst { it is PaneViewModel.InfoNode && it.selection }
                if (index >= 0) (bb.list.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(index, bb.list.height / 4)
                pendingSelectionInfoScroll = false
            }
            if (pendingScrollToCurrent) {
                // Restoration expands directories asynchronously, so the row count keeps shifting: re-anchor to the target row on every
                // version until restoring drops — only anchoring once stops at the half-built version's position.
                // The file row requested by "jump to containing directory" wins; if that's not (yet) there, fall back to the current directory.
                val search = s.rows.indexOfFirst { it.key == s.currentKey && it is PaneViewModel.SearchNode }
                val searchEnd = if (search >= 0) (search + 1 until s.rows.size)
                    .firstOrNull { s.rows[it].depth <= s.rows[search].depth } ?: s.rows.size else 0
                val idx = listOfNotNull(s.scrollKey, s.currentKey)
                    .firstNotNullOfOrNull { k ->
                        if (k == s.scrollKey && k != s.currentKey && search >= 0) (search + 1 until searchEnd).firstOrNull { s.rows[it].key == k }
                        else s.rows.indexOfFirst { it.key == k }.takeIf { it >= 0 }
                    } ?: -1
                if (idx >= 0) {
                    (bb.list.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(idx, bb.list.height / 4)
                }
                if (!s.restoring) pendingScrollToCurrent = false
            }
        }
        b.tvEmpty.visibility = if (s.rows.isEmpty()) View.VISIBLE else View.GONE
        host?.onClipTargetChanged() // Paste target = currentDir, refresh that line on the bar to follow.
        s.error?.let {
            viewModel.dismissError()
            toast(it)
        }
        s.openAsFallback?.let { (file, mime) ->
            viewModel.dismissOpenAsFallback()
            openExternal(file, mime)
        }
        s.passwordFor?.let { askArchivePassword(it) }
        s.dataAccessFor?.let { file ->
            viewModel.dismissDataAccessRequest()
            askDataAccess(file)
        }
        s.confirmMaterialize?.let { askMaterializeConfirm(it) }
        syncObservers(s.rows)
    }

    /** Keep the inotify watch set in sync with "expanded local directories". */
    private fun syncObservers(rows: List<PaneViewModel.Node>) {
        if (!isResumed) return
        val wanted = rows.filterIsInstance<PaneViewModel.FileNode>()
            .filter { !it.indexBrowse && it.expanded && it.file.isDir && it.file.scheme == "file" }
            .map { it.file.path }.toSet()
        observers.keys.toList().forEach { p ->
            if (p !in wanted) observers.remove(p)?.stopWatching()
        }
        val mask = android.os.FileObserver.ATTRIB or android.os.FileObserver.CREATE or android.os.FileObserver.DELETE or
            android.os.FileObserver.MOVED_FROM or android.os.FileObserver.MOVED_TO or
            android.os.FileObserver.CLOSE_WRITE
        for (p in wanted) {
            if (p in observers) continue
            @Suppress("DEPRECATION")
            val o = object : android.os.FileObserver(p, mask) {
                override fun onEvent(event: Int, path: String?) = scheduleLocalRefresh()
            }
            runCatching { o.startWatching(); observers[p] = o }
        }
    }

    /** Events fire on the observer thread; debounce 400ms before going back to the main thread to refresh local dirs. */
    private fun scheduleLocalRefresh() {
        if (refreshQueued) return
        refreshQueued = true
        mainHandler.postDelayed({
            refreshQueued = false
            if (_b == null) return@postDelayed
            if (!isResumed) {
                // The app is in the background: the event cannot be served now, so remember it
                // and re-read the local directories on the next resume instead of losing it.
                missedLocalEvents = true
                return@postDelayed
            }
            val transfer = Transfers.active
            if (transfer?.deletesLocalEntries == true) {
                // Each affected pane must catch up, including deletions started by another UI.
                scheduleLocalRefresh()
                return@postDelayed
            }
            val copy = transfer?.work as? Transfers.Work.Copy
            // finishTransfer refreshes both panes, including on cancellation or failure.
            // Avoid repeatedly enumerating a growing local destination during the copy.
            if (copy?.dest?.scheme != "file") viewModel.refreshLocal()
        }, 400)
    }

    /** A watcher event arrived while the app was not resumed; the resume re-reads those directories. */
    private var missedLocalEvents = false

    /** When the pane was paused; 0 while it was never paused. */
    private var backgroundedAt = 0L

    private fun stopObservers() {
        observers.values.forEach { runCatching { it.stopWatching() } }
        observers.clear()
    }

    private fun renderAddressBar(state: PaneViewModel.State) {
        val sqlite = viewModel.sqlitePathTarget(state)
        val file = sqlite?.file ?: state.currentDir
        setPathText(file)
        b.ivPathIcon.setImageResource(
            if (sqlite != null) R.drawable.ic_sqlite_database else file?.let(::pathIcon) ?: R.drawable.ic_folder,
        )
    }

    /** Match history and directory settings, retaining this pane's server lookup. */
    private fun pathLabel(f: XFile): String =
        if (f.scheme == ShareSourceFileSystem.SCHEME) f.name
        else Format.pathLabel(f, viewModel.connOf(f.scheme) ?: Connections.ofScheme(f.scheme))

    private fun setPathText(file: XFile?) {
        val full = file?.let(::pathLabel).orEmpty()
        val location = file?.let { com.twig.app.resticLocation(it) }
        b.tvPath.contentDescription = full
        b.tvPath.text = location?.fitted(
            b.tvPath.paint,
            (b.tvPath.width - b.tvPath.compoundPaddingLeft - b.tvPath.compoundPaddingRight).toFloat(),
        ) ?: full
        renderPathSegments()
    }

    private var pathSegmentTouch: View.OnTouchListener? = null
    private var renderedPath: Pair<List<PaneViewModel.PathSegment>, String?>? = null

    private fun renderPathSegments() {
        val expanded = viewModel.pathBarExpanded && !mapMode
        b.tvPath.visibility = if (expanded) View.GONE else View.VISIBLE
        b.pathScroll.visibility = if (expanded) View.VISIBLE else View.GONE
        val state = viewModel.state.value
        val sqlite = viewModel.sqlitePathTarget(state)
        val segments = viewModel.pathSegments(sqlite)
        val signature = segments to (sqlite?.key ?: state.currentKey)
        if (!expanded || signature == renderedPath) return
        renderedPath = signature
        b.pathSegments.removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        var selectedView: View? = null
        segments.forEach { segment ->
            val selected = segment.key == signature.second
            val button = TextView(requireContext()).apply {
                text = segment.label
                textSize = 12f
                setTextColor(b.tvPath.currentTextColor)
                setSingleLine()
                gravity = android.view.Gravity.CENTER
                setPadding(dp(6), 0, dp(6), 0)
                includeFontPadding = false
                isSelected = selected
                isFocusable = true
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (selected) 0x33FFFFFF else android.graphics.Color.TRANSPARENT)
                }
                contentDescription = pathLabel(segment.file)
                setOnClickListener {
                    host?.onPaneTouched(this@PaneFragment)
                    pendingScrollToCurrent = true
                    viewModel.selectPathSegment(segment.key)
                }
                setOnLongClickListener { editCurrentPath() }
                setOnTouchListener(pathSegmentTouch)
            }
            b.pathSegments.addView(button, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT,
            ))
            if (selected) selectedView = button
        }
        selectedView?.let { selected ->
            b.pathScroll.post {
                if (_b != null && selected.parent === b.pathSegments) {
                    selected.requestRectangleOnScreen(android.graphics.Rect(0, 0, selected.width, selected.height), true)
                }
            }
        }
    }

    /** For the host (share-target page) to display a path in the same format. */
    fun displayPath(f: XFile): String = pathLabel(f)

    /** Path-bar source-type icon (same set as Recent / copy / compress target rows; see [FileIcons.sourceIconRes]). */
    private fun pathIcon(f: XFile): Int = FileIcons.sourceIconRes(f.scheme)

    // ---- Open file ----

    private var defaultAppPickerJob: kotlinx.coroutines.Job? = null

    private fun showDefaultApps(node: PaneViewModel.InfoNode) {
        val context = requireContext()
        defaultAppPickerJob?.cancel()
        defaultAppPickerJob = viewLifecycleOwner.lifecycleScope.launch {
            DefaultApps.show(context, node.file, DefaultApps.displayedBuiltIn(node))
        }
    }

    private fun open(
        file: XFile,
        treeNode: PaneViewModel.FileNode? = null,
        revealImageOnReturn: Boolean = true,
        fromIndex: Boolean = false,
    ) {
        if (host?.onPickFile(file) == true) return // Picker mode: tap selects, doesn't open.
        if (file.scheme.startsWith("git")) return openGitEntry(file)
        viewModel.noteChangedIn(XFile(file.scheme, file.parentPath, isDir = true))
        if (DefaultApps.launchSaved(requireContext(), file)) return
        // No extension: nothing below can match by name, so read the head first (see FileSniff).
        if (com.twig.app.FileSniff.applies(file) && file.scheme != AppsFileSystem.SCHEME &&
            com.twig.app.Prefs.sniffTypes(requireContext())
        ) return openSniffed(file, treeNode, revealImageOnReturn, fromIndex)
        // Installed app rows launch the app or show its system details.
        if (file.scheme == AppsFileSystem.SCHEME) {
            launchApp(file, fallbackToInfo = true)
            return
        }
        when (OpenDispatch.builtIn(file)) {
            OpenDispatch.BuiltIn.PDF -> PdfViewerActivity.start(requireContext(), file)
            OpenDispatch.BuiltIn.TEXT -> TextViewerActivity.start(requireContext(), file)
            OpenDispatch.BuiltIn.IMAGE -> {
                val origin = treeNode?.let(viewModel::imageOrigin)
                val (images, index) = origin?.let { it.images to it.startIndex } ?: viewModel.imageSiblings(file)
                openImages(images, index, origin, revealImageOnReturn)
            }
            // xapk/apks/apkm: base + splits in one zip, which the system installer cannot
            // take. Streamed into a PackageInstaller session instead, see ApkBundleInstall.
            OpenDispatch.BuiltIn.BUNDLE -> ApkBundleInstall.start(requireContext(), file)
            OpenDispatch.BuiltIn.AUDIO -> openAudio(file)
            OpenDispatch.BuiltIn.PLAYLIST -> openM3u(file, fromIndex)
            OpenDispatch.BuiltIn.VIDEO -> MediaPlayerActivity.start(requireContext(), file)
            // No built-in viewer: pop the system resolver directly (with "Just once / Always"); if nothing can open it, fall back to the Open as menu.
            else -> if (!OpenFiles.openWith(requireContext(), file)) showOpenAsMenu(file, revealImageOnReturn = revealImageOnReturn)
        }
    }

    /**
     * Extensionless file: sniff its head (one small read, off the main thread) and open it with
     * the built-in viewer for what it turned out to be; anything unrecognised takes the same
     * route as an unknown extension. Images and audio open on their own when the sibling
     * lists, which are built by extension, do not contain the file.
     */
    private fun openSniffed(
        file: XFile,
        treeNode: PaneViewModel.FileNode?,
        revealImageOnReturn: Boolean,
        fromIndex: Boolean,
    ) {
        val ctx = requireContext()
        val wasKnown = com.twig.app.FileSniff.cached(file) != null
        viewLifecycleOwner.lifecycleScope.launch {
            suspend fun sniff() = withContext(Dispatchers.IO) { com.twig.app.FileSniff.sniff(file) }
            val ext = if (fromIndex && !wasKnown) withFileOpeningFeedback(ctx, file) { sniff() } else sniff()
            if (fromIndex && com.twig.app.secure.Secrets.locked(ctx)) return@launch
            // Tapped before its bind-time sniff finished (or the row was never re-bound since):
            // now that the type is known, redraw it so the icon says what the file is.
            if (!wasKnown && ext != null && ::adapter.isInitialized) {
                val i = adapter.currentList.indexOfFirst {
                    it is PaneViewModel.FileNode && it.file.scheme == file.scheme && it.file.path == file.path
                }
                if (i >= 0) adapter.notifyItemChanged(i)
            }
            val typed = ext?.let { com.twig.app.FileSniff.typedTwin(file, it) }
            when (typed?.let(OpenDispatch::builtIn)) {
                OpenDispatch.BuiltIn.PDF -> PdfViewerActivity.start(ctx, file)
                OpenDispatch.BuiltIn.TEXT -> TextViewerActivity.start(ctx, file)
                OpenDispatch.BuiltIn.IMAGE -> {
                    openImages(listOf(file), 0, treeNode?.let(viewModel::imageOrigin), revealImageOnReturn)
                }
                OpenDispatch.BuiltIn.AUDIO -> openAudio(file)
                OpenDispatch.BuiltIn.VIDEO -> MediaPlayerActivity.start(ctx, file, asVideo = true)
                else -> if (!OpenFiles.openWith(ctx, file)) showOpenAsMenu(file, revealImageOnReturn = revealImageOnReturn)
            }
        }
    }

    /**
     * Open audio: same-directory audio files join "Now playing" (ordered by pane), start from the tapped track, launch the background service + main UI.
     * Mounted archives/restic use a temporary queue; unsupported sources use MediaPlayerActivity.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openAudio(file: XFile) {
        val self = viewModel.trackFrom(file)
        if (self == null) { MediaPlayerActivity.start(requireContext(), file); return }
        val (siblings, _) = viewModel.audioSiblings(file)
        val tracks = siblings.mapNotNull { viewModel.trackFrom(it) }
        val startIndex = tracks.indexOfFirst { it.id == self.id }.coerceAtLeast(0)
        val dirName = viewModel.parentLabel(file)
        val ctx = requireContext()
        val now = com.twig.app.PlaylistStore.setNow(ctx, dirName, tracks.ifEmpty { listOf(self) })
        MusicEngine.play(ctx, now, startIndex, autoPlay = true)
        startActivity(android.content.Intent(ctx, MusicPlayerActivity::class.java))
    }

    /**
     * Open m3u/m3u8 playlist: parse in the background (relative paths resolve against the m3u's directory and same source),
     * load its tracks into "Now playing" and play from the start. Mounted archive/restic entries make the queue temporary. Unsupported entries are skipped.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun openM3u(file: XFile, fromIndex: Boolean) {
        val ctx = requireContext()
        val name = file.name.substringBeforeLast('.').ifEmpty { file.name }
        viewLifecycleOwner.lifecycleScope.launch {
            suspend fun loadTracks() = loadOpenTarget { com.twig.app.M3uPlaylist.tracks(ctx, file) }
            val result = if (fromIndex) withFileOpeningFeedback(ctx, file) { loadTracks() } else loadTracks()
            if (fromIndex && com.twig.app.secure.Secrets.locked(ctx)) return@launch
            val tracks = result.getOrDefault(emptyList())
            if (tracks.isEmpty()) { toast(getString(R.string.music_no_playable)); return@launch }
            val now = com.twig.app.PlaylistStore.setNow(ctx, name, tracks)
            MusicEngine.play(ctx, now, 0, autoPlay = true)
            startActivity(android.content.Intent(ctx, MusicPlayerActivity::class.java))
        }
    }

    /** git virtual entries: files inside a change/commit → two-column diff; everything else (commit info, etc.) → text viewer. */
    private fun openGitEntry(file: XFile) {
        val p = file.path
        val diffable = !p.endsWith("/") && !p.endsWith("#info") &&
            (
                (p.startsWith("/changes/") && p.removePrefix("/changes/").contains('/')) ||
                    (p.startsWith("/history/") && p.removePrefix("/history/").contains('/'))
                )
        if (diffable) {
            DiffActivity.start(requireContext(), file.scheme, p, file.name)
        } else {
            TextViewerActivity.start(requireContext(), file)
        }
    }

    private fun showOpenAsMenu(
        file: XFile,
        sourceNode: PaneViewModel.FileNode? = null,
        revealImageOnReturn: Boolean = true,
    ) {
        val context = requireContext()
        val node = sourceNode ?: viewModel.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .firstOrNull { it.file.scheme == file.scheme && it.file.path == file.path }
        val actions = ArrayList<MenuAct>()
        for (type in OpenType.entries) {
            actions.item(getString(type.label), type.icon) {
                type.open(context, file,
                    image = {
                        awaitingImageResult = true
                        this.revealImageOnReturn = revealImageOnReturn
                        ImageViewerActivity.start(context, listOf(file), 0, selection = adapter.selectedItems(), asImage = true)
                    },
                    tree = {
                        when {
                            it == OpenType.SQLITE && file.scheme != "trash" -> {
                                if (node == null) mountFile(file, it, parent = null)
                                else viewModel.openAsSqlite(node)
                            }
                            it == OpenType.ARCHIVE && node != null && file.scheme != "trash" ->
                                viewModel.openAsArchive(node)
                            it == OpenType.ARCHIVE -> openExternal(file, OpenFiles.archiveMime(file.extension))
                            else -> openExternal(file, SqliteSession.MIME_TYPE)
                        }
                    },
                    external = { openExternal(file, it) },
                )
            }
        }
        showActionMenu(context, getString(R.string.open_as), actions)
    }

    private fun openExternal(file: XFile, mime: String? = null) {
        if (!OpenFiles.openWith(requireContext(), file, forceChooser = true, mime = mime)) {
            toast(getString(R.string.open_no_app))
        }
    }

    /**
     * System share: prepare nonlocal sources with progress, then grant the receiving app access.
     * This is a different thing from the per-directory "WiFi sharing" item
     * (which is for letting other devices connect to this one).
     */
    private fun shareFile(file: XFile) {
        shareFiles(listOf(file))
    }

    private fun shareFiles(files: List<XFile>) {
        val r = runCatching { OpenFiles.share(requireContext(), files) }
        if (r.isFailure) toast(getString(R.string.open_no_app))
    }

    // ---- Actions (called by MainActivity's side action column) ----

    fun actionShareFiles() {
        val files = selectionOrCurrent(readOnly = true)
        if (canShareFiles(files)) shareFiles(files)
    }

    private fun canShareFiles(files: List<XFile>): Boolean =
        files.isNotEmpty() && files.all { !it.isDir && it.isReadable }

    fun actionUp() {
        if (mapMode) { handleBack(); return }
        if (viewModel.sqlitePathTarget() != null) pendingScrollToCurrent = true
        viewModel.up()
    }

    /** Long-press Up reveals an off-screen frame top; otherwise collapse the tree. */
    fun actionScrollToTop() {
        if (mapMode) return
        val key = viewModel.state.value.currentKey
        val index = adapter.currentList.indexOfFirst { it.key == key }
        val row = index.takeIf { it >= 0 }?.let { b.list.findViewHolderForAdapterPosition(it)?.itemView }
        val topVisible = row != null && row.top >= b.list.paddingTop &&
            row.top < b.list.height - b.list.paddingBottom
        if (index >= 0 && !topVisible) {
            scrollRowToTop(index)
        } else {
            b.list.stopScroll()
            pendingScrollToCurrent = false
            pendingSelectionInfoScroll = false
            viewModel.collapseAll()
        }
    }

    private fun scrollRowToTop(index: Int) {
        val layout = b.list.layoutManager as? LinearLayoutManager ?: return
        b.list.stopScroll()
        layout.startSmoothScroll(object : LinearSmoothScroller(requireContext()) {
            override fun getVerticalSnapPreference() = SNAP_TO_START
        }.apply { targetPosition = index })
    }

    fun actionRefreshThumbnails() {
        val targets = selectionOrCurrent(readOnly = true)
        if (targets.isEmpty()) return toast(getString(R.string.msg_no_selection))
        if (targets.all { it.isReadable } && targets.any { it.isDir || Thumbs.canThumb(it) })
            refreshThumb(targets)
    }

    /**
     * The refresh button is also the pane's reset: it re-reads the listings and drops the
     * file selection — the tree checks, the treemap tiles and the properties card that
     * described them — so a refresh always leaves a clean state.
     */
    fun actionRefresh() {
        viewModel.currentDir?.let(viewModel::noteChangedIn)
        if (::adapter.isInitialized) adapter.clearSelection()
        clearMapSelection()
        viewModel.clearSelectionInfo()
        viewModel.refresh()
    }

    /**
     * Expand in the tree and scroll to [target] (triggered by the other pane's "Show on the other side").
     * If [focus] is non-null, scroll to this file's row inside the directory ("Jump to containing directory").
     */
    fun reveal(target: XFile, focus: XFile? = null) {
        if (mapMode) exitTreemap()
        pendingScrollToCurrent = true
        if (focus != null && viewModel.revealViewedFile(focus)) return
        viewModel.revealPath(target, focus)
    }

    private fun openExpandableRow(node: PaneViewModel.FileNode, keepOpen: Boolean = false, reveal: Boolean = false) {
        if (!keepOpen && DefaultApps.launchSaved(requireContext(), node.file)) return
        if (reveal) {
            if (mapMode) exitTreemap()
            pendingScrollToCurrent = true
        }
        if (keepOpen) viewModel.toggleKeepingOpen(node) else viewModel.toggle(node)
    }

    private var indexedOpenJob: kotlinx.coroutines.Job? = null

    private fun openIndexedFile(node: PaneViewModel.FileNode) {
        val file = node.file
        val context = requireContext()
        if (indexedOpenJob?.isActive == true || com.twig.app.secure.Secrets.locked(context)) return
        if (tryOpenIndexedVideo(file, node.indexLibrary)) return
        indexedOpenJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = withFileOpeningFeedback(context, file) {
                loadOpenTarget {
                    resolveIndexedTarget(context, file, node.indexLibrary?.id) {
                        viewModel.schemeForConn(it, recheck = true)
                    }
                }
            }
            if (com.twig.app.secure.Secrets.locked(context)) return@launch
            result.onSuccess { openInstantIndexFile(it, node.copy(file = it)) }
                .onFailure { toast(it.message ?: getString(R.string.err_read_failed, file.path)) }
        }
    }

    internal fun tryOpenIndexedVideo(file: XFile, source: com.twig.app.index.FileIndexSource?): Boolean {
        val activity = activity as? MainActivity ?: return false
        if (OpenDispatch.builtIn(file) != OpenDispatch.BuiltIn.VIDEO ||
            com.twig.app.secure.Secrets.locked(activity) || activity.onPickFile(file) ||
            DefaultApps.configured(activity, file) != null ||
            liveIndexResultRow(file)?.expandable == true ||
            viewModel.isSqlite(file) || viewModel.expandableArchive(file)
        ) return false
        MediaPlayerActivity.startIndexed(activity, file, source)
        return true
    }

    private fun liveIndexResultRow(file: XFile): PaneViewModel.FileNode? =
        viewModel.state.value.rows.asSequence().filterIsInstance<PaneViewModel.FileNode>()
            .firstOrNull {
                !it.indexBrowse && it.file.scheme == file.scheme && it.file.path == file.path &&
                    it.file.isDir == file.isDir
            }
    internal fun openInstantIndexFile(file: XFile, indexNode: PaneViewModel.FileNode? = null) {
        val row = liveIndexResultRow(file)
        if (row?.expandable == true) {
            if (!file.isDir || !row.expanded) openExpandableRow(row.copy(file = file), reveal = true)
            else reveal(file)
            return
        }
        if (file.isDir) {
            mountPinnedDirectory(file, null)
            return
        }
        val sqlite = row == null && viewModel.isSqlite(file)
        if (sqlite || row == null && viewModel.expandableArchive(file)) {
            if (DefaultApps.launchSaved(requireContext(), file)) return
            if (sqlite) {
                mountFile(file, OpenType.SQLITE, XFile(file.scheme, file.parentPath, isDir = true))
            } else {
                if (mapMode) exitTreemap()
                pendingScrollToCurrent = true
                viewModel.mountPinnedArchive(file)
            }
        } else {
            open(file, indexNode ?: row, revealImageOnReturn = indexNode != null, fromIndex = true)
        }
    }

    /** Mount an externally opened file at the top of the tree and scroll to it. */
    internal fun mountFile(file: XFile, openAs: OpenType?, parent: XFile?) {
        if (mapMode) exitTreemap()
        pendingScrollToCurrent = true
        if (openAs == null) viewModel.mountExternal(file)
        else viewModel.mountTypedFile(file, openAs, parent)
    }

    /** A terminal session's directory, pinned on top until the user goes back (see [PaneViewModel.mountLocated]). */
    fun mountLocated(dir: XFile, label: String?) {
        if (mapMode) exitTreemap()
        pendingScrollToCurrent = true
        viewModel.mountLocated(dir, label)
    }

    /** Show a directory from the other pane as an independent top-level tree entry. */
    fun mountPinnedDirectory(dir: XFile, label: String?, focus: XFile? = null) {
        if (mapMode) exitTreemap()
        pendingScrollToCurrent = true
        viewModel.mountPinnedDirectory(dir, label, focus)
    }

    /** Undo [mountLocated]; false when no such mount is up. */
    fun unmountLocated(): Boolean = viewModel.unmountLocated()

    /** Open on recent locations, with unfinished videos available in a separate tab. */
    fun actionHistory(continueWatching: Boolean = false) {
        HistoryDialog.show(requireContext(), ::jumpToHistory, ::openRecentVideo, continueWatching)
    }

    private fun openRecentVideo(mark: PlaybackMark, fromStart: Boolean = false) {
        MediaPlayerActivity.startRecent(requireContext(), mark, fromStart)
    }

    internal fun jumpToHistory(e: HistoryEntry) {
        if (mapMode) exitTreemap()
        if (e.kind == "restic" && viewModel.resticHistoryNeedsPassword(e)) {
            promptResticPassword(e.repoPath) { password, result ->
                pendingScrollToCurrent = true
                if (!viewModel.revealHistory(e, password) { ok, err ->
                    if (!ok) pendingScrollToCurrent = false
                    result(ok, err)
                }) {
                    pendingScrollToCurrent = false
                    result(false, getString(R.string.history_conn_missing))
                }
            }
            return
        }
        pendingScrollToCurrent = true
        if (!viewModel.revealHistory(e) { ok, err ->
            if (!ok) {
                pendingScrollToCurrent = false
                toast(err?.takeIf { it.isNotBlank() } ?: getString(R.string.err_operation_failed))
            }
        }) {
            pendingScrollToCurrent = false
            toast(getString(R.string.history_conn_missing))
        }
    }

    // ---- Space-usage treemap (replaces the tree view in place) ----

    private var mapLibrary: com.twig.app.index.FileIndexSource? = null
    private var mapMode = false
    private var mapIndexPolicy = true
    private var mapJob: kotlinx.coroutines.Job? = null
    private var mapScanner: TreemapScanner? = null
    private var mapIndexed: UsageNavigation? = null
    private var mapLoadJob: kotlinx.coroutines.Job? = null
    private var mapTarget: XFile? = null
    private val mapStack = ArrayList<TreemapEntry>()
    /** Multi-selection inside the treemap (toggled via the menu's "Select"); side-bar copy/move/delete/rename prefer it. */
    private val mapSelected = LinkedHashSet<TreemapEntry>()

    /** Action bar "Treemap" toggle: for the green-highlighted directory / archive (current directory when nothing is highlighted). */
    fun actionTreemap() {
        if (mapMode) { exitTreemap(); return }
        val t = viewModel.currentSelection() ?: operationDirectory()
        if (t == null || (!t.isDir && !com.twig.fs.archive.Archives.isArchive(t))) {
            toast(getString(R.string.msg_pick_dir_first)); return
        }
        val indexed = viewModel.state.value.rows.filterIsInstance<PaneViewModel.FileNode>()
            .firstOrNull { it.key==viewModel.state.value.currentKey && it.indexBrowse }
        if (indexed != null) { enterTreemap(indexed.file, library = indexed.indexLibrary); return }
        if (t.isDir) viewModel.noteChangedIn(t) else noteSourceDirs(listOf(t))
        enterTreemap(t)
    }

    private fun enterTreemap(target: XFile, forceLive: Boolean = false, library: com.twig.app.index.FileIndexSource? = null) {
        mapLibrary = library
        mapIndexPolicy = com.twig.app.index.ScanExclusionSettings.usageUseIndex(requireContext())
        stopMapWork()
        mapStack.clear()
        clearMapSelection()
        mapTarget = target
        mapMode = true
        updateSelectionCount()
        b.list.visibility = View.GONE
        b.tvEmpty.visibility = View.GONE
        host?.onClipTargetChanged()
        b.mapPanel.visibility = View.VISIBLE
        b.map.visibility = View.VISIBLE
        showMapLoading(target)
        b.map.clear()
        b.map.onTapTile = { e ->
            if (e.isDir) {
                navigateMap(e)
            } else if (e.aggregated == 0) {
                if (mapLibrary != null) withLiveSources(listOf(e.file)) { open(e.file) } else open(e.file)
            } else showUsageGroup(e)
        }
        b.map.onLongTile = { e -> if (e.aggregated == 0) treemapMenu(e) else showUsageGroup(e) }
        mapJob = viewLifecycleOwner.lifecycleScope.launch {
            val scanner = TreemapScanner(requireContext().cacheDir)
            mapScanner = scanner
            val ticker = launch { trackMapScan(scanner) }
            var prepared: UsageResult? = null
            var delivered = false
            try {
                val context = coroutineContext
                val app = requireContext().applicationContext
                withContext(Dispatchers.IO) {
                    prepared = readUsage(app, target, scanner, forceLive, library=library) {
                        context.ensureActive()
                        if (scanner.stop) throw java.util.concurrent.CancellationException()
                    }
                }
                ticker.cancel()
                if (_b == null || !mapMode) return@launch
                val result = prepared!!
                mapIndexed = if (result.library != null || result.indexed != null || result.layered) UsageNavigation(app, forceLive, result) else null
                delivered = true
                val root = result.root
                if (!root.incomplete) viewModel.retainUsage(result.analysis, root)
                mapStack.clear()
                mapStack.add(root)
                renderMap()
            } catch (e: java.util.concurrent.CancellationException) { throw e
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                if (_b != null && mapMode && scanner === mapScanner) showMapReadError()
            } finally {
                ticker.cancel()
                if (!delivered) com.twig.app.index.FileIndexes.closeLater(prepared?.indexed)
            }
        }
    }

    private fun showMapLoading(file: XFile) {
        setPathText(file)
        b.ivPathIcon.setImageResource(pathIcon(file))
        b.mapScanPath.visibility = View.GONE
        b.mapStatus.setText(R.string.info_loading)
        b.mapStatus.visibility = View.VISIBLE
    }

    private suspend fun trackMapScan(scanner: TreemapScanner) {
        while (true) {
            scanner.currentDirectory?.let { path ->
                b.mapStatus.text = getString(R.string.treemap_scanning, scanner.scanned, Format.size(scanner.bytes))
                b.mapStatus.visibility = View.VISIBLE
                if (b.mapScanPath.text != path) b.mapScanPath.text = path
                b.mapScanPath.visibility = View.VISIBLE
            }
            kotlinx.coroutines.delay(200)
        }
    }

    private fun showMapReadError() {
        b.map.clear()
        b.mapScanPath.visibility = View.GONE
        b.mapStatus.setText(R.string.index_read_failed)
        b.mapStatus.visibility = View.VISIBLE
    }

    private fun navigateMap(entry: TreemapEntry) {
        mapLoadJob?.cancel()
        val snapshot = mapIndexed
        if (snapshot == null) {
            if (!entry.children.isNullOrEmpty()) { mapStack.add(entry); renderMap() }
            return
        }
        showMapLoading(entry.file)
        mapLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            val scanner = TreemapScanner(requireContext().cacheDir)
            val ticker = launch { trackMapScan(scanner) }
            var prepared: UsageResult? = null
            var delivered = false
            try {
                val context = coroutineContext
                withContext(Dispatchers.IO) { prepared = snapshot.prepare(entry, scanner) { context.ensureActive() } }
                if (snapshot !== mapIndexed || !mapMode) return@launch
                snapshot.show(entry, prepared!!)
                delivered = true
                val root = mapStack.firstOrNull() ?: entry
                if (!root.incomplete && !entry.incomplete) viewModel.retainUsage(snapshot.analysis, root, entry)
                mapStack.add(entry)
                renderMap()
            } catch (e: java.util.concurrent.CancellationException) { throw e
            } catch (_: Exception) {
                coroutineContext.ensureActive()
                if (_b != null && mapMode && snapshot === mapIndexed) {
                    showMapReadError()
                    mapStack.clear(); clearMapSelection()
                    com.twig.app.index.FileIndexes.closeLater(mapIndexed); mapIndexed = null
                }
            } finally {
                ticker.cancel()
                if (!delivered) com.twig.app.index.FileIndexes.closeLater(prepared?.indexed)
            }
        }
    }

    private fun showUsageGroup(entry: TreemapEntry) {
        val parent = entry.parent?.file ?: mapTarget ?: return
        AlertDialog.Builder(requireContext()).setTitle(entry.name)
            .setItems(arrayOf(getString(R.string.treemap_reveal))) { _, _ -> revealInSibling(parent) }
            .setNegativeButton(R.string.dialog_cancel, null).show()
    }

    private fun stopMapWork() {
        mapScanner?.stop = true
        mapScanner = null
        mapJob?.cancel(); mapJob = null
        mapLoadJob?.cancel(); mapLoadJob = null
        com.twig.app.index.FileIndexes.closeLater(mapIndexed)
        mapIndexed = null
    }

    private fun renderMap() {
        val cur = mapStack.lastOrNull() ?: return
        b.mapScanPath.visibility = View.GONE
        b.map.show(cur)
        val index = cur.index
        val indexLabel = index?.label(requireContext(), compact = true, showTime = mapStack.size == 1).orEmpty()
        b.mapStatus.text = when {
            cur.incomplete && (index == null || index.candidate.scanState == com.twig.app.index.IndexScanState.COMPLETE) ->
                getString(R.string.index_partial)
            !cur.incomplete && cur.children.isNullOrEmpty() -> getString(R.string.treemap_empty)
            else -> ""
        }
        b.mapStatus.visibility = if (b.mapStatus.text.isEmpty()) View.GONE else View.VISIBLE
        val items = cur.children.orEmpty().sumOf { if (it.size > 0) it.aggregated.coerceAtLeast(1) else 0 }
        val summary = buildString {
            append(getString(
                R.string.treemap_path_summary,
                pathLabel(cur.file), Format.size(cur.size), items,
            ))
            if (indexLabel.isNotEmpty()) append(" · ").append(indexLabel)
        }
        b.tvPath.text = summary
        b.tvPath.contentDescription = summary
    }

    private fun exitTreemap() {
        mapMode = false
        stopMapWork()
        mapTarget = null
        mapStack.clear()
        clearMapSelection()
        val bb = _b ?: return
        bb.map.clear()
        bb.map.visibility = View.GONE
        bb.mapPanel.visibility = View.GONE
        bb.mapStatus.visibility = View.GONE
        bb.mapScanPath.visibility = View.GONE
        bb.list.visibility = View.VISIBLE
        host?.onClipTargetChanged()
        render(viewModel.state.value) // Restore path bar / empty state.
    }

    internal fun isItemDragHandleAt(screenX: Float, screenY: Float): Boolean {
        val list = _b?.list ?: return false
        val bounds = android.graphics.Rect()
        for (index in 0 until list.childCount) {
            val child = list.getChildAt(index)
            val position = list.getChildViewHolder(child).bindingAdapterPosition
            val node = adapter.currentList.getOrNull(position) ?: continue
            if (!node.reordering) continue
            val handle = child.findViewById<View>(R.id.indicator) ?: continue
            if (handle.getGlobalVisibleRect(bounds) && bounds.contains(screenX.toInt(), screenY.toInt())) return true
        }
        return false
    }

    internal fun finishInlineSorting() {
        if (!viewModel.sortingItems) return
        viewModel.finishItemSorting()
        host?.refreshTrees()
    }

    internal fun prepareDestinationSelection() {
        if (mapMode) exitTreemap()
        if (viewModel.sortingItems) finishInlineSorting()
    }

    /** Back first finishes inline reordering; in the treemap it goes up or returns to the tree. */
    fun handleBack(): Boolean {
        if (viewModel.sortingItems) {
            finishInlineSorting()
            return true
        }
        if (!mapMode) return false
        if (mapStack.size > 1) {
            val parent = mapStack[mapStack.size - 2]
            mapStack.removeAt(mapStack.size - 1)
            mapStack.removeAt(mapStack.size - 1)
            navigateMap(parent)
        } else {
            exitTreemap()
        }
        return true
    }

    private fun toggleMapSelection(e: TreemapEntry) {
        if (!mapSelected.remove(e)) mapSelected.add(e)
        b.map.selectedKeys = mapSelected.mapTo(HashSet()) { TreemapView.keyOf(it) }
        updateSelectionCount()
        // Tile selection is the same input as the tree's checks (see selectionOrCurrent), so the host's write actions follow it too.
        host?.onSelectionChanged()
    }

    private fun clearMapSelection() {
        if (mapSelected.isEmpty()) return
        mapSelected.clear()
        _b?.map?.selectedKeys = emptySet()
        updateSelectionCount()
        host?.onSelectionChanged()
    }

    /** Tile menu = Select + tree's directory/file long-press menu (shared) + Delete. */
    private fun treemapMenu(e: TreemapEntry) {
        mapLibrary?.let { library ->
            indexNodeMenu(PaneViewModel.FileNode(e.file,0,e.isDir,false,indexBrowse=true,indexLibrary=library,
                sourceConnection=com.twig.app.ConnectionStore.all(requireContext()).firstOrNull { Connections.schemeOf(it)==e.file.scheme }))
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { sizeScanActionFile(e.file) }
            if (_b == null || !mapMode) return@launch
            e.file = file
            showTreemapMenu(e)
        }
    }

    private fun showTreemapMenu(e: TreemapEntry) {
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.action_select), R.drawable.ic_sel_check) { toggleMapSelection(e) }
        actions += commonFileActions(e.file, includeDelete = false)
        // The tile menu's own Delete (with the size confirmation dialog) also has to check whether the source is mutable — the common
        // delete in commonFileActions has already checked it; this one is a separate path, missing the check leaves a delete entry on read-only sources.
        if (e.file.isMutable()) {
            actions.item(getString(R.string.action_delete), R.drawable.ic_delete, DANGER) { confirmDeleteEntry(e) }
        }
        showActionMenu(requireContext(), e.name, actions) {
            noteSourceDirs(listOf(e.file))
        }
    }

    private fun confirmDeleteEntry(e: TreemapEntry) {
        DeleteUi.confirm(requireContext(), viewLifecycleOwner, listOf(e.file), onDeleted = ::removeDeletedSearchResults) { success ->
            if (success) {
                e.parent?.children?.remove(e)
                var p = e.parent
                while (p != null) { p.size -= e.size; p = p.parent }
                while (mapStack.size > 1 && mapStack.last() === e) mapStack.removeAt(mapStack.size - 1)
                if (mapMode && mapStack.isNotEmpty()) renderMap()
            }
            viewModel.refresh()
        }
    }

    fun actionPatternSelection(invert: Boolean = false) {
        if (!isReady() || mapMode || host?.isChoosingDestination() == true) return
        val dir = operationDirectory() ?: return
        val folder = viewModel.openDirectoryRow(adapter.currentList) ?: return
        val ctx = requireContext()
        if (invert) {
            val types = Prefs.patternSelectionTypes(ctx)
            adapter.changeChildSelection(folder, dir.scheme, { types.includes(it.isDir) }) { !it }
            return
        }
        PatternSelectionDialog.show(ctx) { action, pattern, types ->
            if (!isReady() || mapMode || host?.isChoosingDestination() == true) return@show
            val current = operationDirectory() ?: return@show
            if (current.scheme != dir.scheme || current.path != dir.path) return@show
            val target = viewModel.openDirectoryRow(adapter.currentList)?.takeIf { it.key == folder.key }
                ?: return@show
            Prefs.setPatternSelectionTypes(ctx, types)
            val matchesName = pattern?.let(::searchMatcher)
            if (pattern != null) Prefs.rememberSelectionPattern(ctx, pattern)
            val count = adapter.changeChildSelection(target, dir.scheme, {
                types.includes(it.isDir) && (matchesName?.invoke(it.name) ?: true)
            }, action::checked)
            if (count == 0) {
                toast(getString(R.string.pattern_no_matches))
            }
        }
    }

    // ---- File search (recursive glob, results attached as a virtual directory on the tree) ----

    /** Last-entered glob; pre-filled in the dialog so consecutive searches don't re-type. */
    private var lastSearchPattern = ""

    /** Search the selected index, database/table, or directory when available. */
    fun actionSearch(onUnavailable: () -> Unit = { toast(getString(R.string.msg_pick_dir_first)) }) {
        viewModel.indexSearchTarget()?.let { target ->
            promptIndexSearch(target as? PaneViewModel.FileNode)
            return
        }
        viewModel.sqliteSearchTarget()?.let { database ->
            val query = viewModel.state.value.rows.filterIsInstance<SqliteSearchNode>()
                .firstOrNull { it.owner == database.key }?.query ?: lastSqliteQuery
            val selected = viewModel.state.value.let { state -> state.rows.firstOrNull { it.key == state.currentKey } }
            val table = when (selected) {
                is SqliteNode -> selected.state.table.name.takeIf { selected.state.execution == null }
                is SqliteSearchNode -> selected.table
                else -> null
            }
            promptSqliteSearch(database, query, table)
            return
        }
        val t = viewModel.currentSelection() ?: operationDirectory()
        if (t == null || !t.isDir) {
            onUnavailable()
            return
        }
        viewModel.noteChangedIn(t)
        promptSearch(t)
    }

    /** Dialog inputs the glob (e.g. `*.jpg`; without wildcards it degrades to a substring search); on confirm, recursive search starts at [dir]. */
    private fun promptSearch(
        dir: XFile,
        initialPattern: String = lastSearchPattern,
        initialFilter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        initialSizeInput: Pair<String, String>? = null,
    ) = showSearchDialog(R.string.action_search, dir, initialPattern, initialFilter, initialSizeInput) { pattern, filter, sizeInput, live ->
        viewModel.startSearch(dir, pattern, forceLive = live, filter = filter, sizeInput = sizeInput)
    }

    private fun showSearchDialog(
        title: Int,
        dir: XFile?,
        initialPattern: String,
        initialFilter: com.twig.app.index.IndexFilter,
        initialSizeInput: Pair<String, String>?,
        onSearch: (String, com.twig.app.index.IndexFilter, Pair<String, String>, Boolean) -> Unit,
    ) {
        val ctx = requireContext()
        fun dp(value: Int) = (value * ctx.resources.displayMetrics.density + .5f).toInt()
        val input = EditText(ctx).apply {
            hint = getString(R.string.search_hint)
            setText(initialPattern)
            setSelection(text.length)
        }
        val dateFormat = searchDateFormat(requireContext())
        val dateParser = (dateFormat.clone() as java.text.DateFormat).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val zone = ZoneId.systemDefault()
        fun formatDay(day: LocalDate): String =
            dateParser.format(Date(day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()))
        val dateHint = formatDay(LocalDate.of(LocalDate.now(zone).year, 6, 24))
        fun bound(example: String, value: String?) = EditText(ctx).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = example
            setText(value)
        }
        val minSize = bound("0", initialSizeInput?.first ?: initialFilter.minBytes?.toString())
        val maxSize = bound("10m", initialSizeInput?.second ?: initialFilter.maxBytes?.toString())
        val from = bound(dateHint, initialFilter.minMtimeMs?.let { dateFormat.format(Date(it)) })
        val to = bound(dateHint, initialFilter.maxMtimeMs?.let { dateFormat.format(Date(it)) })
        var picker: DatePickerDialog? = null
        fun dateField(field: EditText) = LinearLayout(ctx).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            field.textSize = 14f
            addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ImageButton(ctx, null, android.R.attr.borderlessButtonStyle).apply {
                setImageResource(R.drawable.ic_calendar)
                setColorFilter(field.currentTextColor)
                contentDescription = getString(R.string.sort_date)
                scaleType = ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    val current = runCatching { parseSearchDate(field.text.toString(), dateParser) }.getOrNull()
                    val day = current ?: LocalDate.now(zone)
                    picker = DatePickerDialog(ctx, { _, year, month, dayOfMonth ->
                        field.setText(formatDay(LocalDate.of(year, month + 1, dayOfMonth)))
                        field.error = null
                    }, day.year, day.monthValue - 1, day.dayOfMonth).also { it.show() }
                }
            }, LinearLayout.LayoutParams(dp(40), dp(48)))
        }

        fun LinearLayout.addRange(label: String, lower: View, upper: View) {
            addView(TextView(ctx).apply {
                text = label
                textSize = 12f
                setPaddingRelative(dp(4), dp(10), dp(4), 0)
            })
            addView(LinearLayout(ctx).apply {
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(lower, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(ctx).apply {
                    setText(R.string.index_range_to)
                    setPaddingRelative(dp(4), 0, dp(4), 0)
                })
                addView(upper, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            })
        }
        val source = android.widget.CheckBox(ctx).apply {
            setText(R.string.index_use)
            isChecked = true
            visibility = View.GONE
        }
        val fields = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPaddingRelative(dp(20), dp(4), dp(20), dp(8))
            addView(input)
            addRange(getString(R.string.common_size) + " (B/K/M/G)", minSize, maxSize)
            addRange(getString(R.string.info_modified), dateField(from), dateField(to))
            addView(source)
        }
        fun <T> readBound(field: EditText, parse: (String) -> T): T {
            try {
                return parse(field.text.toString())
            } catch (e: IllegalArgumentException) {
                field.error = getString(R.string.index_filter_invalid)
                field.requestFocus()
                throw e
            }
        }
        fun start(live: Boolean): Boolean {
            val filter = try {
                val min = readBound(minSize, ::parseSearchSize)
                val max = readBound(maxSize, ::parseSearchSize)
                val start = readBound(from) { parseSearchDate(it, dateParser) }
                val end = readBound(to) { parseSearchDate(it, dateParser) }
                searchFilters(min, max, start, end, zone)
            } catch (_: IllegalArgumentException) {
                if (listOf(minSize, maxSize, from, to).none { it.error != null }) {
                    toast(getString(R.string.index_filter_invalid))
                }
                return false
            }
            val pattern = input.text.toString().trim()
            if (pattern.isNotEmpty()) {
                lastSearchPattern = pattern
                val sizeInput = minSize.text.toString().trim() to maxSize.text.toString().trim()
                onSearch(pattern, filter, sizeInput, live)
                return true
            }
            input.error = getString(R.string.search_hint)
            return false
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(android.widget.ScrollView(ctx).apply { addView(fields) })
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (start(source.visibility != View.VISIBLE || !source.isChecked)) dialog.dismiss() }
        val load = dir?.let { liveDir ->
            viewLifecycleOwner.lifecycleScope.launch {
                val coverage = withContext(Dispatchers.IO) {
                    try { com.twig.app.index.FileIndexes.runtime(ctx).openRead(liveDir)?.use { it.selection } }
                    catch (e: java.util.concurrent.CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
                if (dialog.isShowing && coverage != null) {
                    coverage.candidate.coveredMs?.let { source.append(" · ${Format.dateTime(it, ctx)}") }
                    source.visibility = View.VISIBLE
                }
            }
        }
        dialog.setOnDismissListener {
            picker?.dismiss()
            load?.cancel()
        }
    }

    private fun promptSqliteSql(node: PaneViewModel.FileNode, initial: String? = null, table: String? = null) {
        val history = com.twig.app.sqlite.SqliteQueryHistory(requireContext())
        val input = EditText(requireContext()).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = android.graphics.Typeface.MONOSPACE
            minLines = 1
            maxLines = 12
            textSize = 13f
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            setText(initial ?: table?.let { "SELECT * FROM ${com.twig.app.sqlite.SqliteSession.quote(it)} LIMIT 100" }
                ?: history.recent(node.file).firstOrNull().orEmpty())
        }
        val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.sqlite_sql_query).setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.history_title, null)
            .setPositiveButton(R.string.sqlite_sql_run, null).create()
        val stopHighlight = SqliteHighlight.edit(input, viewLifecycleOwner.lifecycleScope)
        dialog.setOnDismissListener { stopHighlight() }
        dialog.showNameInput(input)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val sql = input.text.toString().trim()
            val statement = try {
                com.twig.app.sqlite.SqliteSql.statement(requireContext(), sql, allowWrites = true)
            } catch (e: IllegalArgumentException) {
                input.error = e.message
                return@setOnClickListener
            }
            if (statement.writes) {
                if (!com.twig.app.sqlite.SqliteSession.supportsSqlWrites(node.file)) {
                    input.error = getString(R.string.sqlite_sql_write_local)
                    return@setOnClickListener
                }
                AlertDialog.Builder(requireContext())
                    .setMessage(getString(R.string.sqlite_sql_write_confirm, node.file.name))
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.sqlite_sql_run) { _, _ ->
                        val execute = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                        val historyButton = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                        input.error = null
                        input.isEnabled = false
                        execute.setText(R.string.viewer_saving)
                        listOf(execute, cancel, historyButton).forEach { it.isEnabled = false }
                        dialog.setCancelable(false)
                        history.remember(node.file, sql)
                        viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                val affected = viewModel.executeSqliteWrite(node, statement.sql)
                                if (input.isAttachedToWindow && isAdded) {
                                    dialog.dismiss()
                                    toast(getString(R.string.sqlite_sql_changes, affected))
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (input.isAttachedToWindow && isAdded) {
                                    input.error = getString(R.string.viewer_save_failed, e.message.orEmpty())
                                }
                            } finally {
                                input.isEnabled = true
                                execute.setText(R.string.sqlite_sql_run)
                                listOf(execute, cancel, historyButton).forEach { it.isEnabled = true }
                                dialog.setCancelable(true)
                            }
                        }
                    }
                    .show()
            } else {
                history.remember(node.file, sql)
                pendingSqliteQueryScroll = node.key
                viewModel.startSqliteSql(node, sql)
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val recent = history.recent(node.file)
            if (recent.isEmpty()) toast(getString(R.string.history_empty))
            else AlertDialog.Builder(requireContext()).setTitle(R.string.sqlite_sql_query)
                .setItems(recent.map { SqliteHighlight.text(requireContext(), it) }.toTypedArray()) { _, index -> input.setText(recent[index]); input.setSelection(input.length()) }
                .setNeutralButton(R.string.history_clear) { _, _ -> history.clear(node.file) }
                .setNegativeButton(R.string.dialog_cancel, null).show()
        }
    }

    private fun sqliteQueryMenu(node: SqliteQueryNode) {
        val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().firstOrNull { it.key == node.owner } ?: return
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.sqlite_sql_edit), R.drawable.ic_edit) { promptSqliteSql(source, node.sql) }
        actions.item(getString(R.string.sqlite_sql_rerun), R.drawable.ic_refresh) { viewModel.startSqliteSql(source, node.sql) }
        node.state?.let { state ->
            actions.item(getString(R.string.sqlite_export_csv), R.drawable.ic_save) {
                exportSqliteCsv(SqliteDataNode(node.owner, node.depth + 1, state))
            }
        }
        actions.item(getString(if (node.running) R.string.dialog_cancel else R.string.dialog_close), R.drawable.ic_close) {
            viewModel.closeSqliteQuery(node)
        }
        showActionMenu(requireContext(), getString(R.string.sqlite_sql_result), actions)
    }

    private var lastSqliteQuery = ""

    private fun promptSqliteSearch(node: PaneViewModel.FileNode, initial: String = lastSqliteQuery, table: String? = null) {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.sqlite_search_hint)
            setText(initial)
            setSelection(text.length)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(listOfNotNull(getString(R.string.action_search), table).joinToString(" · "))
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) {
                    lastSqliteQuery = query
                    viewModel.startSqliteSearch(node, query, table)
                }
            }.show()
    }

    private fun sqliteSearchMenu(node: SqliteSearchNode) {
        val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().firstOrNull { it.key == node.owner } ?: return
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSqliteSearch(source, node.query, node.table) }
        if (node.table != null) {
            val table = adapter.currentList.filterIsInstance<SqliteTableNode>()
                .firstOrNull { it.owner == node.owner && it.state.table.name == node.table }
            if (table != null) actions.item(getString(R.string.sqlite_export_csv), R.drawable.ic_save) {
                val state = adapter.currentList.filterIsInstance<SqliteDataNode>()
                    .firstOrNull { it.owner == node.owner && it.state.query == node.query && it.state.table.name == node.table }?.state
                    ?: table.state.copy(query = node.query, sort = null)
                exportSqliteCsv(table.copy(state = state))
            }
        }
        actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) { viewModel.startSqliteSearch(source, node.query, node.table) }
        actions.item(getString(R.string.dialog_close), R.drawable.ic_close) { viewModel.closeSqliteSearch(node) }
        showActionMenu(requireContext(), getString(R.string.search_result_title, node.matches), actions)
    }

    private fun editCurrentPath(): Boolean {
        viewModel.state.value.currentDir?.let { com.twig.app.resticLocation(it) }?.let {
            host?.onPaneTouched(this)
            showResticLocation(it)
            return true
        }
        val target = viewModel.pathEditTarget() ?: return false
        host?.onPaneTouched(this)
        promptGoto(target.key, target.root, target.path)
        return true
    }

    /**
     * "Go to path": type a path under this root and jump straight there — every level
     * on the way is expanded, a trailing file scrolls the list to its row. Accepts a
     * pasted absolute path too (see [PaneViewModel.revealUnder]).
     *
     * [root] is null only for a server that has not been connected yet — the jump
     * connects it on the way.
     */
    private fun promptGoto(rootKey: String, root: XFile?, initialPath: String = "") {
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.goto_hint)
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(initialPath)
            setSelection(text.length)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_goto_path)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val path = input.text.toString().trim()
                if (path.isEmpty()) return@setPositiveButton
                if (mapMode) exitTreemap()
                pendingScrollToCurrent = true
                viewModel.revealUnder(rootKey, root, path)
            }
            .create()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
    }

    /** Search virtual directory's long-press menu: show on other side (the directory being searched) + Properties (stats; only shows on tap, no longer pops on long-press). */
    private fun searchNodeMenu(node: PaneViewModel.SearchNode) {
        if(node.root.scheme=="index") {
            val actions=ArrayList<MenuAct>()
            actions.item(getString(R.string.action_search),R.drawable.ic_search) {
                promptIndexSearch(viewModel.indexSearchNode(node.root), node.pattern, node.filter, node.sizeInput)
            }
            actions.item(getString(R.string.file_info),R.drawable.ic_info) { showSearchStats(node) }
            showActionMenu(requireContext(),getString(R.string.search_result_title, node.matchedFiles + node.matchedDirs),actions)
            return
        }
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.treemap_reveal), R.drawable.ic_pane_to_right) {
            revealInSibling(node.root)
        }
        actions.item(getString(R.string.file_info), R.drawable.ic_info) { showSearchStats(node) }
        actions.item(getString(R.string.action_search), R.drawable.ic_search) {
            promptSearch(node.root, node.pattern, node.filter, node.sizeInput)
        }
        showActionMenu(
            requireContext(),
            getString(R.string.search_result_title, node.matchedFiles + node.matchedDirs),
            actions,
        )
    }

    /** Stats dialog: matching files / directories are counted separately; an extra note is appended while the scan is still running. */
    private fun showSearchStats(node: PaneViewModel.SearchNode) {
        val msg = getString(
            R.string.search_stats, pathLabel(node.root), node.pattern, node.matchedFiles, node.matchedDirs,
        ) + (if (node.scanning) getString(R.string.search_scanning_suffix) else "") +
            node.index?.let { index ->
                val status = index.label(requireContext(), showTime = false)
                "\n${index.candidate.rootPath}" + (if (status.isEmpty()) "" else "\n$status")
            }.orEmpty() +
            (if (node.truncated) "\n" + getString(R.string.index_truncated) else "") +
            (if (node.failed) "\n" + getString(R.string.index_search_failed) else "") +
            node.filter.label(requireContext(), node.sizeInput).let { if (it.isEmpty()) "" else "\n$it" }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.file_info)
            .setMessage(msg)
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    fun actionNewTextFile() {
        val dir = operationDirectory() ?: return toast(getString(R.string.msg_pick_dir_first))
        if (canCreateHere()) performNewTextFile(dir)
    }

    fun actionTerminal() {
        val dir = operationDirectory() ?: return toast(getString(R.string.msg_pick_dir_first))
        when {
            dir.scheme == "file" -> TerminalActivity.startLocal(requireContext(), dir.path)
            FsRegistry.of(dir) is com.twig.fs.network.SftpFileSystem ->
                TerminalActivity.start(requireContext(), dir.scheme, dir.name, Connections.shellPath(dir.scheme, dir.path))
            else -> toast(getString(R.string.terminal_locate_failed))
        }
    }

    fun actionNewFolder() {
        val dir = operationDirectory() ?: return toast(getString(R.string.msg_pick_dir_first))
        if (canCreateHere()) performNewFolder(dir)
    }

    /** Create a folder directly inside [dir], independent of currentDir — used by the directory long-press menu; works even if the directory hasn't been expanded or selected. */
    private fun performNewFolder(dir: XFile) {
        if (!dir.isWritableDir()) return
        val input = EditText(requireContext()).apply { hint = getString(R.string.common_name) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_new_folder)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                runIo({ FsRegistry.of(dir).mkdir(dir, name) }) {
                    viewModel.invalidate(dir); viewModel.refresh()
                }
            }
            .create().showNameInput(input)
    }

    /**
     * Create an empty text file inside [dir], then jump straight into editing — creating an empty file is itself useless,
     * what the user wants is to start writing immediately. The default name's extension is not auto-completed: .md/.sh/.json are all common,
     * and pre-selecting just the stem part lets the user replace it directly.
     */
    private fun performNewTextFile(dir: XFile) {
        if (!dir.isWritableDir()) return
        val preset = getString(R.string.new_text_default)
        val input = EditText(requireContext()).apply {
            hint = getString(R.string.common_name)
            setText(preset)
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_new_text)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                var created: XFile? = null
                runIo({
                    val fs = FsRegistry.of(dir)
                    // For most implementations createFile is just path concatenation, but SAF really does create a document,
                    // so call it once and use the resulting target all the way down.
                    val target = fs.createFile(dir, name)
                    if (fs.exists(target)) throw FsException(getString(R.string.new_text_exists, name))
                    fs.openOutput(target).use { } // Create 0-byte file.
                    created = target
                }) {
                    viewModel.invalidate(dir); viewModel.refresh()
                    created?.let { TextViewerActivity.start(requireContext(), it, edit = true) }
                }
            }
            .create().showNameInput(input, selectStem = true)
    }

    /** Currently-checked files (for picker hosts to grab multi-selection results); empty when nothing is checked. */
    fun checkedFiles(): List<XFile> = if (::adapter.isInitialized) adapter.selectedItems() else emptyList()

    /**
     * Whether this side's view has been built yet.
     *
     * ★ The host ([MainActivity]) will come asking this side for state when the *other* pane refreshes
     * (`render → onClipTargetChanged → syncStripEnabled`), and the two panes' `onViewCreated` runs **one at a time** —
     * when the first one built emits its first frame, the other's [adapter] hasn't been assigned yet. The
     * old setup didn't hit this because the panes were committed in `Activity.onCreate`, so by the time there was
     * state to render both sides were ready; the master-password unlock dialog pushes initialization past RESUMED,
     * and that's when this race surfaces (symptom: crash the moment you finish typing the master password, `lateinit property adapter`).
     */
    fun isReady(): Boolean = view != null && ::adapter.isInitialized

    /** Checked items (in treemap mode, prefer the selected tiles on the map); when nothing is checked, fall back to the green-highlighted current node. */
    private fun sourceParentLookup(): (XFile) -> XFile? {
        val parents = viewModel.sourceParents()
        return { parents[it.toUri()] ?: SourceLayout.lexicalParent(it) }
    }

    private fun normalizedSources(files: List<XFile>): List<XFile> =
        if (files.size < 2 || files.none { it.isDir }) files.distinctBy { it.toUri() }
        else SourceLayout.normalize(files, sourceParentLookup())

    private fun spansSourceDirectories(files: List<XFile>, parentOf: (XFile) -> XFile?): Boolean {
        val first = files.firstOrNull() ?: return false
        val firstDirectory = (parentOf(first) ?: first).toUri()
        return files.drop(1).any { (parentOf(it) ?: it).toUri() != firstDirectory }
    }

    private fun sourcePaths(files: List<XFile>, parentOf: (XFile) -> XFile?): Map<String, String>? = runCatching {
        SourceLayout.paths(files, parentOf) { root ->
            viewModel.connOf(root.scheme)?.displayLabel()
                ?: if (root.scheme == "file") getString(R.string.group_internal_storage) else root.name.takeIf { it != "/" } ?: root.scheme
        }
    }.getOrNull()

    private fun selectionOrCurrent(readOnly: Boolean = false): List<XFile> {
        if (hasSqliteVirtualSelection()) return emptyList()
        // Reading may include a favorite or storage root; mutation keeps the VM's root protections.
        val current = if (readOnly) {
            viewModel.currentReadSelection() ?: viewModel.currentDir?.let {
                // A filesystem root is readable, but '/' is not a valid destination entry name.
                if (it.name == "/") it.copy(displayName = "root") else it
            }
        } else {
            viewModel.currentSelection()
        }
        return normalizedSources(when {
            mapMode && mapSelected.isNotEmpty() -> mapSelected.map { it.file }
            // The pane owns checks even while its adapter is being recreated.
            !::adapter.isInitialized -> viewModel.selection.files.values.toList().ifEmpty { listOfNotNull(current) }
            else -> adapter.selectedItems().ifEmpty { listOfNotNull(current) }
        })
    }

    fun actionInfo(secondTab: Boolean = false) {
        if (mapMode && mapLibrary != null) {
            val file = mapSelected.singleOrNull()?.file ?: mapStack.lastOrNull()?.file ?: mapTarget ?: return
            showIndexInfo(PaneViewModel.FileNode(file, 0, file.isDir, false,
                indexBrowse=true, indexLibrary=mapLibrary, indexRecords=file.path == "/"))
            return
        }
        val indexed = viewModel.state.value.rows.firstOrNull { it.key == viewModel.state.value.currentKey }
        if (indexed is PaneViewModel.FileNode && indexed.indexBrowse) {
            viewModel.toggleIndexInfo(indexed)
            return
        }
        viewModel.indexSearchTarget()?.let { scope ->
            viewModel.toggleIndexInfo(scope as? PaneViewModel.FileNode)
            return
        }
        val targets = selectionOrCurrent(readOnly = true)
        if (targets.isEmpty()) return toast(getString(R.string.msg_no_selection))
        if (targets.size > 1) {
            val infoAnchor = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().firstOrNull { adapter.isSelected(it) }
            pendingSelectionInfoScroll = true
            viewModel.toggleSelectionInfo(targets, infoAnchor?.key)
        } else {
            if (secondTab) viewModel.showInfo(targets.single(), 1) else viewModel.toggleInfo(targets.single())
        }
    }

    data class StripActions(
        val create: Boolean = false,
        val copy: Boolean = false,
        val share: Boolean = false,
        val move: Boolean = false,
        val rename: Boolean = false,
        val delete: Boolean = false,
        val treemap: Boolean = false,
        val pattern: Boolean = false,
        val info: Boolean = false,
    )

    /** Check source availability; transfer destinations are validated when clicked. */
    fun stripActions(): StripActions {
        if (hasSqliteVirtualSelection()) return StripActions()
        val sources = selectionOrCurrent()
        val modify = sources.isNotEmpty() && sources.all { it.isMutable() }
        val readSources = selectionOrCurrent(readOnly = true)
        val transfer = readSources.isNotEmpty()
        val target = viewModel.currentSelection() ?: operationDirectory()
        return StripActions(
            create = canCreateHere(),
            copy = transfer,
            share = canShareFiles(readSources),
            move = sources.isNotEmpty() && sources.all { it.isMovableSource() },
            rename = modify,
            delete = modify,
            treemap = mapMode || target?.let { it.isDir || com.twig.fs.archive.Archives.isArchive(it) } == true,
            pattern = !mapMode && viewModel.openDirectoryRow() != null,
            info = if (mapMode) mapLibrary != null else transfer || viewModel.indexSearchTarget() != null,
        )
    }

    internal fun hasSqliteVirtualSelection(): Boolean = !mapMode && viewModel.hasSqliteVirtualSelection()

    internal fun operationDirectory(): XFile? =
        viewModel.currentDir.takeUnless { hasSqliteVirtualSelection() }

    fun canCreateHere(): Boolean = !viewModel.isIndexBrowsing() && operationDirectory()?.isWritableDir() == true

    fun actionDuplicate(immediate: Boolean = false) {
        val files = selectionOrCurrent().distinctBy { it.scheme to it.path }
        if (files.isEmpty()) return toast(getString(R.string.msg_no_selection))
        if (!files.all { it.isMutable() }) return
        val parents = files.associateWith(viewModel::renameParent)
        noteSourceDirs(files)
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val pairs = DuplicateEntries.parents(context, files, parents)
                    pairs to if (immediate) null else DuplicateEntries.names(pairs)
                }
            }.onSuccess { (pairs, names) ->
                if (names == null) startDuplicate(pairs)
                else DuplicateConfirmDialog.show(context, viewLifecycleOwner, pairs, names) { chosen ->
                    startDuplicate(pairs, chosen)
                }
            }.onFailure { toast(it.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.err_failed)) }
        }
    }

    private fun startDuplicate(pairs: List<Pair<XFile, XFile>>, names: Map<String, String>? = null) {
        launchSession(Transfers.Session(
            Transfers.Work.Sync(pairs, move = false, duplicate = true).apply { targetNames = names },
            R.string.progress_copy, getString(R.string.strip_duplicate), R.drawable.ic_duplicate, null,
        ))
    }

    fun actionNumberedRename() {
        val files = selectionOrCurrent().distinctBy { it.scheme to it.path }
        if (files.isEmpty()) return toast(getString(R.string.msg_no_selection))
        if (!files.all { it.isMutable() }) return
        val parents = files.associateWith(viewModel::renameParent)
        noteSourceDirs(files)
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            var changed = false
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val pairs = DuplicateEntries.parents(context, files, parents)
                    val names = DuplicateEntries.names(pairs)
                    BatchRenameDialog.execute(context, files, files.map { names.getValue(it.toUri()) }, parents) {
                        changed = true
                    }
                }
            }
            if (changed) {
                adapter.clearSelection(); clearMapSelection(); viewModel.refresh(); host?.refreshTrees()
            }
            result.onFailure { toast(it.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.err_failed)) }
        }
    }

    fun actionRename() {
        val sel = selectionOrCurrent()
        if (sel.isEmpty()) {
            toast(getString(R.string.msg_no_selection)); return
        }
        if (!sel.all { it.isMutable() }) return
        noteSourceDirs(sel)
        if (sel.size == 1) performRename(sel.first()) else performBatchRename(sel)
    }

    private fun performBatchRename(targets: List<XFile>) {
        BatchRenameDialog.show(requireContext(), this, targets.distinctBy { it.scheme to it.path }, viewModel::renameParent) {
            adapter.clearSelection(); clearMapSelection(); viewModel.refresh()
        }
    }

    private fun performRename(target: XFile) {
        if (target.scheme == AppsFileSystem.SCHEME) {
            toast(getString(R.string.apps_read_only)); return
        }
        val input = EditText(requireContext()).apply { setText(target.name) }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.action_rename)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty() || name == target.name) return@setPositiveButton
                runIo({ FsRegistry.of(target).rename(target, name) }) {
                    adapter.clearSelection(); clearMapSelection(); viewModel.refresh()
                }
            }
            .create().showNameInput(input, selectStem = !target.isDir)
    }

    fun actionDelete(skipTrashConfirmation: Boolean = false) {
        val sel = selectionOrCurrent()
        if (sel.isEmpty()) {
            toast(getString(R.string.msg_no_selection)); return
        }
        noteSourceDirs(sel)
        performDelete(sel, skipTrashConfirmation)
    }

    /**
     * Delete. For app entries, "delete" means **uninstall** and is delegated to the system uninstall UI (which has its own confirmation, so we don't layer ours on top); for a mixed selection across sources, apps go to uninstall and the rest are deleted as usual.
     */
    private fun performDelete(sel: List<XFile>, skipTrashConfirmation: Boolean = false) {
        val apps = sel.filter { it.scheme == AppsFileSystem.SCHEME }
        if (apps.isNotEmpty()) uninstallApps(apps)
        val rest = sel.filterNot { it.scheme == AppsFileSystem.SCHEME }
        if (rest.isEmpty()) return
        DeleteUi.confirm(
            requireContext(), viewLifecycleOwner, rest,
            skipTrashConfirmation = skipTrashConfirmation && apps.isEmpty(),
            onDeleted = ::removeDeletedSearchResults,
        ) {
            adapter.clearSelection(); clearMapSelection(); viewModel.refresh()
        }
    }

    // ---- App management (scheme=apps) ----

    /** Pending uninstall package-name queue: the system uninstall UI only accepts one at a time, batches must line up (see [uninstallNext]). */
    private val uninstallQueue = ArrayDeque<String>()

    /** Returned from uninstall (whether completed or user-cancelled): if the queue still has items, start the next one; only when it's empty do we refresh the tree. */
    private val uninstallLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
            if (!uninstallNext()) {
                adapter.clearSelection(); clearMapSelection(); viewModel.refresh()
            }
        }

    private fun appsFs(): AppsFileSystem? =
        runCatching { FsRegistry.of(AppsFileSystem.SCHEME) }.getOrNull() as? AppsFileSystem

    /**
     * Launch the system uninstall UI (one per app; the system itself shows the confirmation). System apps can't be uninstalled — we only
     * expose the uninstall entry in the "Installed" category, and this catch-all here is a safety net so paths like the treemap / multi-select don't sneak one through.
     *
     * Multi-select **must queue**: launching several uninstall intents in a row, the system only displays the last one and silently drops the earlier ones.
     * After queueing, [uninstallNext] launches them one at a time — only the previous one returning triggers the next.
     */
    private fun uninstallApps(files: List<XFile>) {
        val fs = appsFs() ?: return
        val busy = uninstallQueue.isNotEmpty()
        var skippedSystem = false
        for (f in files) {
            if (isSystemApp(f)) { skippedSystem = true; continue }
            fs.packageOf(f)?.let { uninstallQueue.addLast(it) }
        }
        if (skippedSystem) toast(getString(R.string.apps_uninstall_system))
        if (!busy) uninstallNext()
    }

    /**
     * Launch the system uninstall UI for the head of the queue; returns false when the queue is empty (caller finishes up by refreshing the tree).
     * ★ This intent requires the manifest to declare `REQUEST_DELETE_PACKAGES` (Android 8+); otherwise the system uninstall UI just calls finish,
     * which looks like "tap does nothing".
     */
    private fun uninstallNext(): Boolean {
        while (true) {
            val pkg = uninstallQueue.firstOrNull() ?: return false
            val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, android.net.Uri.parse("package:$pkg"))
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            val ok = runCatching { uninstallLauncher.launch(intent) }
                .onFailure { toast(it.message ?: "") }
                .isSuccess
            // If launching fails (device has no uninstall UI, etc.) just skip it and continue — don't deadlock the whole queue.
            uninstallQueue.removeFirst()
            if (ok) return true
        }
    }

    /** The system Settings "App info" page (permissions / storage / disable; system apps' "Uninstall updates" lives there too). */
    private fun openAppInfo(file: XFile) {
        val pkg = appsFs()?.packageOf(file) ?: return
        val intent = Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            android.net.Uri.parse("package:$pkg"),
        )
        runCatching { startActivity(intent) }.onFailure { toast(it.message ?: "") }
    }

    /** [fallbackToInfo]: when there's no launch entry, open the app info page instead (a tap walks this path; the menu item only hints at it). */
    private fun launchApp(file: XFile, fallbackToInfo: Boolean = false) {
        val pkg = appsFs()?.packageOf(file) ?: return
        val intent = requireContext().packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            if (fallbackToInfo) openAppInfo(file) else toast(getString(R.string.apps_launch_failed))
            return
        }
        runCatching { startActivity(intent) }.onFailure { toast(it.message ?: "") }
    }

    /** Whether the app entry is in the "System" category (path shape: apps:/system/<package>). */
    private fun isSystemApp(file: XFile): Boolean =
        file.scheme == AppsFileSystem.SCHEME && file.path.startsWith("/system/")

    // ---- Clipboard (cross-pane stash + paste) ----
    // The bar itself is in MainActivity (spanning the whole window); here we only provide the "target directory" and the actual move.

    /** Replace-mode put into the clipboard (no append); the bar refreshes itself via [FileClipboard]'s flow. */
    private fun addToClipboard(files: List<XFile>) {
        if (files.isEmpty()) return
        FileClipboard.put(files)
        adapter.clearSelection()
        toast(getString(R.string.msg_clip_added, files.size))
    }

    /**
     * This pane's paste target = the green-highlighted current directory. In treemap mode the green frame is invisible,
     * so return null and let the bar prompt to pick a directory — otherwise we'd paste to somewhere the user can't see right now.
     */
    fun clipTarget(): XFile? = if (mapMode) null else operationDirectory()

    /** Paste-target display text (the line on the bar); null when there is no target. */
    fun clipTargetLabel(): String? = clipTarget()?.let { pathLabel(it) }

    /**
     * Paste into this pane's current directory: **no confirmation dialog** — go straight to the move. The target and copy/move mode are both written on the clipboard bar
     * and visible before pressing paste, so confirming again would be pure overhead. The progress dialog and same-name-conflict handling are unchanged.
     */
    fun pasteFromClipboard() {
        val items = FileClipboard.items
        if (items.isEmpty()) return
        val dest = clipTarget()
        if (dest == null) {
            toast(getString(R.string.msg_pick_dir_first)); return
        }
        if (!dest.isWritableDir()) {
            toast(getString(R.string.msg_dest_not_writable)); return
        }
        // The bar's button is already greyed out for this reason; this is the safety net: if the green frame just moved and the bar hasn't redrawn yet, the tap shouldn't take effect either.
        FileClipboard.pasteBlockReason(dest)?.let { toast(getString(it)); return }
        // "move" was already determined when the clipboard was filled (see FileClipboard.put), so just reuse it.
        startTransfer(items, dest, FileClipboard.move, plan0 = null, fromClipboard = true)
    }

    private fun withLiveSources(files: List<XFile>, action: () -> Unit) {
        val registered = FsRegistry.all().mapTo(HashSet()) { it.scheme }
        val connections = com.twig.app.ConnectionStore.all(requireContext()).filter { connection ->
            Connections.schemeOf(connection) !in registered && files.any { it.scheme==Connections.schemeOf(connection) }
        }
        if (connections.isEmpty()) { action(); return }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val app=requireContext().applicationContext
                withContext(Dispatchers.IO) { connections.forEach { Connections.ensure(app,it) } }
                action()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                toast(e.message.orEmpty())
            }
        }
    }

    /** Copy/move checked items (or the current node), choosing a target first when the other pane has no writable directory. */
    fun actionCopy(move: Boolean, immediate: Boolean = false) {
        val sel = selectionOrCurrent(readOnly = !move)
        if (sel.isEmpty()) {
            toast(getString(R.string.msg_no_selection)); return
        }
        noteSourceDirs(sel)
        val allowMove = move || selectionOrCurrent().toHashSet().containsAll(sel)
        withLiveSources(sel) { performCopy(sel, move, allowMove = allowMove, immediate = immediate) }
    }

    private fun performCopy(selected: List<XFile>, move: Boolean, allowMove: Boolean = true, immediate: Boolean = false) {
        val sel = normalizedSources(selected)
        // Move = copy + delete source. Apps can't be deleted (uninstall is a different thing), and the document tree root
        // can't be deleted (it's a grant, see [isMovableSource]); the action bar's "Move" and batch-after-check bypass the menu,
        // so we catch the failure here rather than failing after the copy completes.
        val movable = allowMove && sel.all { it.isMovableSource() }
        if (move && !movable) {
            toast(
                getString(
                    if (sel.any { it.scheme == AppsFileSystem.SCHEME }) R.string.apps_read_only
                    else R.string.saf_root_no_move,
                ),
            )
            return
        }
        val sibling = host?.siblingOf(this)
        val dest = sibling?.operationDirectory()
        if (immediate && dest?.isWritableDir() == true && FileClipboard.pasteBlockReason(dest, sel) == null) {
            startTransfer(sel, dest, move, null)
            return
        }

        // Keep the source snapshot while the destination picker is open.
        if (childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) != null) return
        val state = destinationState
        val parentOf = sourceParentLookup()
        val spansDirectories = spansSourceDirectories(sel, parentOf)
        state.prepare(DestinationState.Draft(sel.toList(), dest, move, movable,
            relativePaths = if (spansDirectories) sourcePaths(sel, parentOf) else emptyMap(),
            canKeepStructure = spansDirectories))
        if (dest?.isWritableDir() == true) showDestinationConfirmation() else chooseDestination()
    }

    private val destinationPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val state = destinationState
        val draft = state.draft ?: return@registerForActivityResult
        val data = result.data
        val scheme = data?.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME)
        val path = data?.getStringExtra(PickerActivity.EXTRA_PICKED_PATH)
        val picked = result.resultCode == Activity.RESULT_OK && scheme != null && path != null
        if (picked) {
            draft.destination = XFile(scheme!!, path!!, true,
                displayName = data.getStringExtra(PickerActivity.EXTRA_PICKED_NAME))
            draft.usePickedDestination()
        }
        val confirm = picked || state.returnToConfirmation
        state.returnToConfirmation = false
        if (confirm) showDestinationConfirmation() else state.clear()
    }

    internal fun chooseDestination() {
        if (host?.chooseDestination(this) == true) return
        val confirmation = childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) as? androidx.fragment.app.DialogFragment
        destinationState.returnToConfirmation = confirmation != null
        confirmation?.dismiss()
        val title = when {
            destinationState.draft?.extraction != null -> R.string.extract_to
            destinationState.draft?.compression != null -> R.string.compress_save_to
            else -> R.string.copy_to
        }
        destinationPicker.launch(PickerActivity.dirIntent(requireContext(), getString(title)))
    }

    internal fun showDestinationConfirmation() {
        val draft = destinationState.draft ?: return
        val dialog = if (draft.compression == null) CopyConfirmDialog() else CompressConfirmDialog()
        dialog.show(childFragmentManager, DestinationState.CONFIRMATION_TAG)
    }

    /** Hand the move to the background session, and attach the progress dialog (see [Transfers]). */
    internal fun startTransfer(
        sel: List<XFile>,
        dest: XFile,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        fromClipboard: Boolean = false,
        targetPaths: Map<String, String> = emptyMap(),
        extraction: Boolean = false,
        destinationFolder: String? = null,
        streamingTar: XFile? = null,
        preservePermissions: Boolean = false,
    ) {
        launchSession(
            Transfers.Session(
                Transfers.Work.Copy(sel, dest, move, fromClipboard, targetPaths, destinationFolder, streamingTar, preservePermissions),
                if (extraction) R.string.progress_extract else if (move) R.string.progress_move else R.string.progress_copy,
                pathLabel(dest) + destinationFolder?.let { "/$it" }.orEmpty(), pathIcon(dest), plan0,
            ),
        )
    }

    /** Start the session + pop the progress dialog; if a transfer is already running, don't steal the session (it's a singleton, see [Transfers.start]). */
    private fun launchSession(session: Transfers.Session) {
        val started = runCatching { Transfers.start(requireContext().applicationContext, session) }
            .getOrElse { toast(it.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.err_failed)); return }
        if (!started) { toast(getString(R.string.transfer_busy)); return }
        // The session owns its source list now; dismiss the clipboard bar immediately.
        if ((session.work as? Transfers.Work.Copy)?.fromClipboard == true) FileClipboard.clear()
        showTransferBox()
    }

    /**
     * Attach the progress dialog to the running session (starting a new task, or returning from the notification).
     * If the session is gone / the dialog is already up, do nothing.
     */
    fun showTransferBox() {
        // `active` is cleared by the transfer thread (right at completion); copy it locally before checking, don't crash on `!!`.
        val session = Transfers.active ?: return
        if (session.isShare) { ShareTransfers.attach(requireContext(), reveal = true); return }
        if (_b == null || Transfers.ui != null) return
        progressBox = TransferBox(
            requireContext(), layoutInflater, session,
            alive = { _b != null },
            onBackground = {
                requestNotifPermission()
                toast(getString(R.string.transfer_background_hint))
            },
            onDetach = { progressBox = null },
            onFinished = { finishTransfer(it) },
        )
    }

    private var progressBox: TransferBox? = null

    /**
     * Transfer finished: clear selection, refresh both panes, surface the result. The session can finish while the UI is away;
     * [MainActivity] calls back into here after returning to the foreground to cover that case (so it can't live only in the progress dialog).
     */
    fun finishTransfer(s: Transfers.Session) {
        adapter.clearSelection()
        clearMapSelection()
        removeDeletedSearchResults(s.deletedFiles)
        viewModel.refresh()
        host?.siblingOf(this)?.viewModel?.refresh()
        if (s.finished == null) return
        host?.onTransferFinished(s)
        showTransferRetry(requireContext(), s, onStarted = { showTransferBox() })
    }

    private fun removeDeletedSearchResults(files: List<XFile>) {
        if (files.isEmpty()) return
        viewModel.removeDeletedSearchResults(files)
        host?.siblingOf(this)?.viewModel?.removeDeletedSearchResults(files)
    }

    /** Android 13+ requires runtime permission for notifications; only ask the moment we go to background — before that the notification is just a side effect. */
    private fun requestNotifPermission() {
        val act = activity ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            act.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                act.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
    }

    // ---- Compress (pack into the other pane's current directory) ----

    /** Action bar "Compress": pack the checked items (or the green-highlighted current node when nothing is checked) into the other pane's current directory. */
    fun actionCompress(immediate: Boolean = false) {
        val sel = selectionOrCurrent(readOnly = true)
        if (sel.isEmpty()) {
            toast(getString(R.string.msg_no_selection)); return
        }
        noteSourceDirs(sel)
        val allowMove = selectionOrCurrent().toHashSet().containsAll(sel)
        withLiveSources(sel) { performCompress(sel, allowMove = allowMove, immediate = immediate) }
    }

    /** Compression shares destination selection with copy/move, retaining its own form fields. */
    private fun performCompress(selected: List<XFile>, allowMove: Boolean = true, immediate: Boolean = false) =
        prepareCompression(selected, allowMove, immediate)

    private fun performCompressFromMenu(selected: List<XFile>, anchor: XFile) =
        prepareCompression(selected, allowMove = true, immediate = false, nameFrom = anchor)

    private fun prepareCompression(selected: List<XFile>, allowMove: Boolean, immediate: Boolean, nameFrom: XFile? = null) {
        val sel = normalizedSources(selected)
        if (childFragmentManager.findFragmentByTag(DestinationState.CONFIRMATION_TAG) != null) return
        val dest = host?.siblingOf(this)?.operationDirectory()
        val format = Prefs.compressFormat(requireContext())
        val level = Prefs.compressLevel(requireContext())
        val parentOf = sourceParentLookup()
        val paths = sourcePaths(sel, parentOf)
        // Only a shared top-level directory can become the archive's enclosing name.
        // Independent roots keep their distinguishing prefixes inside the archive.
        val structureRoot = paths?.values?.firstOrNull()?.substringBefore('/')?.takeIf { root ->
            sel.all { file ->
                val path = paths[file.toUri()]
                path?.startsWith("$root/") == true || (file.isDir && path == root)
            }
        }
        val name = "${nameFrom?.let(::archiveStem) ?: structureRoot ?: defaultArchiveName(sel)}.${format.extensionFor(level)}"
        val parents = sel.map { file ->
            viewModel.renameParent(file) ?: file.takeIf { it.path.startsWith("/") && it.path != "/" }
                ?.let { XFile(it.scheme, it.parentPath, isDir = true) }
        }
        val sourceDirectory = parents.firstOrNull()?.takeIf { first ->
            first.isWritableDir() && parents.all { it?.scheme == first.scheme && it.path == first.path }
        }
        val draft = DestinationState.Draft(sel.toList(), dest, move = false,
            movable = allowMove && sel.all { it.isMovableSource() },
            compression = DestinationState.Compression(name, format, level = level, sourceDirectory = sourceDirectory,
                structureRoot = structureRoot),
            relativePaths = paths, canKeepStructure = spansSourceDirectories(sel, parentOf))
        draft.compression?.saveToSource = dest?.let { draft.blockReason(it) == null } != true &&
            sourceDirectory?.let { draft.blockReason(it) == null } == true
        if (immediate && dest != null && draft.blockReason(dest) == null) {
            startCompress(sel, dest, name, format, false, null, "", level)
            return
        }
        destinationState.prepare(draft)
        showDestinationConfirmation()
    }

    private fun archiveStem(file: XFile): String =
        if (file.isDir) file.name else file.name.substringBeforeLast('.', file.name).ifEmpty { file.name }

    /** Single item → that item's name (file strips extension); multiple items → containing directory name. */
    private fun defaultArchiveName(sel: List<XFile>): String {
        if (sel.size == 1) {
            return archiveStem(sel[0])
        }
        val parent = sel[0].parentPath.trimEnd('/').substringAfterLast('/')
        return parent.ifEmpty { viewModel.currentDir?.name?.trimEnd('/') ?: "" }.ifEmpty { "archive" }
    }

    /** If the destination name already exists, ask about overwriting first, then go to [runCompress]. */
    internal fun startCompress(
        sel: List<XFile>,
        dest: XFile,
        name: String,
        format: ArchiveWriter.Format,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        password: String,
        level: ArchiveWriter.Level = ArchiveWriter.Level.STANDARD,
        hideNames: Boolean = true,
        targetPaths: Map<String, String> = emptyMap(),
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            val destFs = FsRegistry.of(dest)
            val target = runCatching { withContext(Dispatchers.IO) { destFs.createFile(dest, name) } }
                .getOrElse { toast(it.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.err_failed)); return@launch }
            val exists = withContext(Dispatchers.IO) {
                runCatching { destFs.exists(target) }.getOrDefault(false)
            }
            if (_b == null) return@launch
            if (exists) {
                AlertDialog.Builder(requireContext())
                    .setMessage(getString(R.string.compress_overwrite, name))
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setPositiveButton(R.string.dialog_ok) { _, _ ->
                        runCompress(sel, dest, target, format, move, plan0, password, level, hideNames, targetPaths)
                    }
                    .show()
            } else {
                runCompress(sel, dest, target, format, move, plan0, password, level, hideNames, targetPaths)
            }
        }
    }

    /** Packing also goes through the background session (copy / compress share one progress dialog and one foreground service). */
    private fun runCompress(
        sel: List<XFile>,
        dest: XFile,
        target: XFile,
        format: ArchiveWriter.Format,
        move: Boolean,
        plan0: CopyEngine.Plan?,
        password: String,
        level: ArchiveWriter.Level,
        hideNames: Boolean,
        targetPaths: Map<String, String>,
    ) {
        launchSession(
            Transfers.Session(
                Transfers.Work.Compress(sel, dest, target, format, move, password.ifEmpty { null }, level, hideNames, targetPaths),
                R.string.progress_compress,
                pathLabel(target), pathIcon(target), plan0,
            ),
        )
    }

    /**
     * Password dialog for encrypted archives. Triggered by [PaneViewModel.State.passwordFor] when expanding an encrypted archive,
     * interaction mirrors the restic unlock (optional save). Wrong password just prompts again in place — no need to re-open the archive.
     *
     * Only one dialog for the same archive: state is a StateFlow, every render during the dialog's lifetime sees the same passwordFor again.
     */
    private var pwDialogFor: String? = null

    private fun askArchivePassword(archive: XFile, afterUnlock: (() -> Unit)? = null) {
        val key = "${archive.scheme}:${archive.path}"
        if (pwDialogFor == key) return
        val ctx = context ?: return
        pwDialogFor = key
        EncryptedFilePasswordDialog.show(
            ctx, archive.name,
            onDismiss = { pwDialogFor = null },
        ) { text, save ->
            viewModel.unlockArchive(archive, text, save, expand = afterUnlock == null) { ok ->
                if (_b == null) return@unlockArchive
                if (ok) { afterUnlock?.invoke(); return@unlockArchive }
                toast(getString(R.string.archive_wrong_pw))
                askArchivePassword(archive, afterUnlock)
            }
        }
    }

    /** Extract archive contents with the same destination draft and picker as copying. */
    private fun performExtract(archive: XFile, original: XFile = archive, materializeConfirmed: Boolean = false) {
        if (destinationState.draft != null) return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val streaming = com.twig.fs.archive.StreamingTar.supports(archive)
                if (!streaming && !materializeConfirmed && viewModel.extractionNeedsMaterialization(archive)) {
                    val message = if (archive.size > 0)
                        getString(R.string.archive_confirm_materialize, archive.name, Format.size(archive.size))
                    else getString(R.string.archive_confirm_materialize_unknown, archive.name)
                    AlertDialog.Builder(requireContext()).setMessage(message)
                        .setNegativeButton(R.string.dialog_cancel, null)
                        .setPositiveButton(R.string.dialog_ok) { _, _ -> performExtract(archive, original, true) }
                        .show()
                    return@launch
                }
                val probe = if (streaming) {
                    val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                    val loading = AlertDialog.Builder(requireContext())
                        .setTitle(R.string.extract_to)
                        .setMessage(R.string.info_loading)
                        .setNegativeButton(R.string.dialog_cancel) { _, _ -> job?.cancel() }
                        .setOnCancelListener { job?.cancel() }
                        .show()
                    try {
                        withContext(Dispatchers.IO) {
                            com.twig.fs.archive.StreamingTar.probe(archive) { job?.isActive == false }
                        }
                    } finally { loading.dismiss() }
                } else null
                val sources = if (streaming) listOf(archive) else viewModel.extractionSources(archive)
                // tar.gz and its shorthand forms extract the tar's contents in one action.
                if (!streaming && FsRegistry.of(com.twig.fs.archive.Archives.schemeFor(archive)!!) is com.twig.fs.archive.SingleFileSystem &&
                    sources.size == 1 && sources.single().extension == "tar") {
                    performExtract(sources.single(), original)
                    return@launch
                }
                val dest = host?.siblingOf(this@PaneFragment)?.operationDirectory()
                val sourceDirectory = (viewModel.renameParent(original) ?: withContext(Dispatchers.IO) {
                    FsRegistry.of(original).parentOf(original)
                })?.takeIf { it.isWritableDir() }
                if (destinationState.draft != null) return@launch
                noteSourceDirs(listOf(original))
                val draft = DestinationState.Draft(sources, dest, move = false, movable = false,
                    relativePaths = emptyMap(), extraction = DestinationState.Extraction(original, sourceDirectory,
                        folderName = DestinationState.Extraction.folderName(original, probe?.roots?.size ?: sources.size),
                        streamingTar = archive.takeIf { streaming }, streamingProbe = probe))
                draft.extraction?.saveToSource = dest?.let { draft.blockReason(it) == null } != true &&
                    sourceDirectory?.let { draft.blockReason(it) == null } == true
                destinationState.prepare(draft)
                showDestinationConfirmation()
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: com.twig.fs.archive.ArchivePasswordException) {
                askArchivePassword(archive) { performExtract(archive, original, materializeConfirmed) }
            } catch (t: Exception) {
                toast(t.message ?: getString(R.string.err_failed))
            }
        }
    }

    /**
     * "This needs downloading, continue?" dialog. Triggered by [PaneViewModel.State.confirmMaterialize]
     * when a tap would materialize a large (or unknown-size) nested archive to local
     * cache before it can be browsed (see [PaneViewModel.materializeConfirmNeeded]).
     */
    private var materializeDialogFor: String? = null

    private fun askMaterializeConfirm(file: XFile) {
        val key = "${file.scheme}:${file.path}"
        if (materializeDialogFor == key) return
        val ctx = context ?: return
        materializeDialogFor = key
        val rowKey = viewModel.state.value.currentKey ?: PaneViewModel.fileKey(file)
        val msg = if (viewModel.isSqlite(file, rowKey)) {
            getString(R.string.sqlite_snapshot_confirm, file.name)
        } else if (file.size > 0) {
            getString(R.string.archive_confirm_materialize, file.name, Format.size(file.size))
        } else {
            getString(R.string.archive_confirm_materialize_unknown, file.name)
        }
        AlertDialog.Builder(ctx)
            .setMessage(msg)
            .setNegativeButton(R.string.dialog_cancel) { _, _ -> viewModel.answerMaterializeConfirm(file, false) }
            .setPositiveButton(R.string.dialog_ok) { _, _ -> viewModel.answerMaterializeConfirm(file, true) }
            .setOnCancelListener { viewModel.answerMaterializeConfirm(file, false) }
            .setOnDismissListener { materializeDialogFor = null }
            .show()
    }

    /** Unlock a restic repository: if there's a saved password, use it directly; otherwise show a password dialog (with optional save). */
    private fun unlockRestic(node: PaneViewModel.ResticNode) {
        val ctx = requireContext()
        val saved = Prefs.resticPassword(ctx, node.repoDir.path)
        if (saved != null) {
            doUnlock(node, saved, save = false)
            return
        }
        val pw = EditText(ctx).apply {
            hint = getString(R.string.restic_password)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val save = android.widget.CheckBox(ctx).apply {
            text = getString(R.string.restic_save_pw)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(pw)
            addView(save)
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.restic_repo)
            .setView(box)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val text = pw.text.toString()
                if (text.isNotEmpty()) doUnlock(node, text, save.isChecked)
            }
            .show()
    }

    private fun doUnlock(node: PaneViewModel.ResticNode, password: String, save: Boolean) {
        toast(getString(R.string.restic_unlocking))
        viewModel.unlockRestic(node.repoDir, password) { ok, err ->
            if (ok) {
                if (save) Prefs.setResticPassword(requireContext(), node.repoDir.path, password)
            } else {
                toast(getString(R.string.restic_wrong_pw, err ?: ""))
            }
        }
    }

    // ---- Long-press context menu ----

    private var sqliteFilterJob: kotlinx.coroutines.Job? = null

    private fun showSqliteFilter(node: SqliteDataNode, column: Int) {
        val spec = node.state.table.visibleColumns.getOrNull(column) ?: return
        if (spec.type.contains("BLOB", ignoreCase = true)) return
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.sqlite_filter_values), R.drawable.ic_filter) { showSqliteFilterValues(node, column) }
        actions.item(getString(R.string.sqlite_filter_keyword), R.drawable.ic_search) { promptSqliteFilter(node, column, keyword = true) }
        actions.item(getString(R.string.sqlite_filter_custom), R.drawable.ic_edit) { promptSqliteFilter(node, column, keyword = false) }
        if (node.state.filters.any { it.column == spec.name }) {
            actions.item(getString(R.string.sqlite_filter_clear), R.drawable.ic_close) { viewModel.sqliteFilter(node, column, emptyList()) }
        }
        showActionMenu(requireContext(), getString(R.string.sqlite_filter_title, spec.name), actions)
    }

    private fun promptSqliteFilter(node: SqliteDataNode, column: Int, keyword: Boolean) {
        val spec = node.state.table.visibleColumns.getOrNull(column) ?: return
        val current = node.state.filters.firstOrNull { it.column == spec.name }?.condition
        val input = EditText(requireContext()).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            hint = if (keyword) getString(R.string.sqlite_filter_keyword) else ">= 18 / LIKE '%abc%' / IS NULL"
            setText(if (keyword) current?.keyword.orEmpty() else current?.expression.orEmpty())
            setSelection(text.length)
        }
        val content = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(TextView(context).apply { setText(if (keyword) R.string.sqlite_filter_keyword_hint else R.string.sqlite_filter_custom_hint) })
            addView(input)
        }
        val builder = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.sqlite_filter_title, spec.name))
            .setView(content)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok, null)
        if (!keyword) builder.setNeutralButton(R.string.sqlite_filter_operator, null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString()
                val condition = if (raw.isBlank()) null else if (keyword)
                    com.twig.app.sqlite.SqliteCondition.keyword(raw) else com.twig.app.sqlite.SqliteCondition.parse(raw)
                if (raw.isNotBlank() && condition == null) {
                    input.error = getString(R.string.sqlite_filter_invalid)
                } else {
                    viewModel.sqliteFilter(node, column, emptyList(), condition)
                    dialog.dismiss()
                }
            }
            if (!keyword) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val operators = com.twig.app.sqlite.SqliteOperator.entries
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.sqlite_filter_operator)
                    .setItems(operators.map { it.sql }.toTypedArray()) { _, index ->
                        val operator = operators[index]
                        val parsed = com.twig.app.sqlite.SqliteCondition.parse(input.text.toString())
                        val operand = parsed?.expression?.removePrefix(parsed.operator.sql)?.trim().orEmpty()
                        input.setText(operator.sql + if (operator.unary) "" else " $operand")
                        input.setSelection(input.text.length)
                        input.error = null
                    }.show()
            }
        }
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
    }

    private fun showSqliteFilterValues(node: SqliteDataNode, column: Int) {
        val spec = node.state.table.visibleColumns.getOrNull(column) ?: return
        if (spec.type.contains("BLOB", ignoreCase = true)) return
        sqliteFilterJob?.cancel()
        val loading = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.sqlite_filter_title, spec.name))
            .setMessage(R.string.sqlite_loading)
            .setNegativeButton(R.string.dialog_cancel, null).create()
        loading.setOnDismissListener { sqliteFilterJob?.cancel() }
        loading.show()
        sqliteFilterJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val options = viewModel.sqliteFilterOptions(node, column) ?: return@launch
                val selected = node.state.filters.firstOrNull { it.column == spec.name }?.values.orEmpty()
                // Retain selected values that have fallen out of the top ten after another filter changed.
                val values = (options.map { it.value } + selected).distinct()
                val labels = values.map { value ->
                    val text = when {
                        value.kind == 'n' -> "NULL"
                        value.kind == 't' && value.text.isEmpty() -> getString(R.string.sqlite_filter_empty_text)
                        else -> value.text.replace('\n', ' ').replace('\r', ' ').take(160) +
                            if (value.text.length > 160) "…" else ""
                    }
                    text + (options.firstOrNull { it.value == value }?.let { " · ${it.count}" } ?: "") +
                        if (value.truncated) " " + getString(R.string.sqlite_filter_oversized) else ""
                }
                val list = android.widget.ListView(requireContext()).apply {
                    choiceMode = android.widget.ListView.CHOICE_MODE_MULTIPLE
                    adapter = object : ArrayAdapter<String>(context,
                        android.R.layout.simple_list_item_multiple_choice, labels) {
                        override fun areAllItemsEnabled() = values.none { it.truncated }
                        override fun isEnabled(position: Int) = !values[position].truncated
                    }
                    values.forEachIndexed { index, value -> setItemChecked(index, value in selected) }
                }
                val builder = AlertDialog.Builder(requireContext())
                    .setTitle(getString(R.string.sqlite_filter_title, spec.name))
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setNeutralButton(R.string.sqlite_filter_clear) { _, _ -> viewModel.sqliteFilter(node, column, emptyList()) }
                    .setPositiveButton(R.string.dialog_ok) { _, _ ->
                        viewModel.sqliteFilter(node, column, values.filterIndexed { index, _ -> list.isItemChecked(index) })
                    }
                if (values.isEmpty()) builder.setMessage(R.string.sqlite_no_rows) else builder.setView(list)
                loading.setOnDismissListener(null)
                loading.dismiss()
                builder.show()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { toast(e.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.sqlite_read_failed)) }
            finally { loading.setOnDismissListener(null); loading.dismiss() }
        }
    }

    private var sqliteCellJob: kotlinx.coroutines.Job? = null
    private var sqliteRowDrawer: SqliteRowDrawer? = null
    private var sqliteBlobSelection: ((XFile) -> Unit)? = null
    private val sqliteBlobPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val selected = sqliteBlobSelection
        sqliteBlobSelection = null
        if (result.resultCode != Activity.RESULT_OK || selected == null) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val scheme = data.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME) ?: return@registerForActivityResult
        val path = data.getStringExtra(PickerActivity.EXTRA_PICKED_PATH) ?: return@registerForActivityResult
        selected(XFile(scheme, path, false, displayName = data.getStringExtra(PickerActivity.EXTRA_PICKED_NAME)))
    }

    private val saveAsDialog = SaveAsDialog(this)

    private fun exportSqliteCsv(node: SqliteNode) {
        val columns = node.state.table.visibleColumns.map { it.name }
        val selected = BooleanArray(columns.size) { true }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.sqlite_export_columns)
            .setMultiChoiceItems(columns.toTypedArray(), selected) { alert, _, _ ->
                (alert as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = selected.any { it }
            }
            .setNeutralButton(R.string.action_select_all, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.sqlite_export_csv) { _, _ ->
                val names = columns.filterIndexed { index, _ -> selected[index] }.toSet()
                val writer = viewModel.sqliteCsvWriter(node, names) ?: return@setPositiveButton
                val name = if (node.state.execution == null) node.state.table.name else getString(R.string.sqlite_sql_result)
                saveAsDialog.offerStream(name.take(100) + ".csv", write = writer) {
                    viewModel.refreshOnResume()
                    host?.siblingOf(this@PaneFragment)?.viewModel?.refreshOnResume()
                }
            }.create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = selected.any { it }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val checked = !selected.all { it }
            selected.indices.forEach { index ->
                selected[index] = checked
                dialog.listView.setItemChecked(index, checked)
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = checked
        }
    }

    private fun showSqliteCell(node: SqliteDataNode, row: Int, column: Int) {
        sqliteCellJob?.cancel()
        sqliteCellJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val draft = try {
                    viewModel.sqliteRowEditor(node, row)
                } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                    null
                }
                if (draft != null) {
                    openSqliteRowDrawer(node, column, draft)
                    return@launch
                }
                openSqliteCellDetails(node, row, column)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { toast(e.message?.takeIf { it.isNotBlank() } ?: getString(R.string.sqlite_read_failed)) }
        }
    }

    private fun showNewSqliteRow(node: SqliteNode, column: Int = 0) {
        sqliteCellJob?.cancel()
        sqliteCellJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val draft = viewModel.sqliteNewRowEditor(node) ?: return@launch
                openSqliteRowDrawer(node, column, draft)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { toast(e.message?.takeIf { it.isNotBlank() } ?: getString(R.string.sqlite_read_failed)) }
        }
    }

    private fun openSqliteRowDrawer(node: SqliteNode, column: Int, draft: SqliteRowDraft) {
        sqliteRowDrawer?.dismiss()
        sqliteRowDrawer = SqliteRowDrawer(requireActivity(), viewLifecycleOwner, viewLifecycleOwner.lifecycleScope,
            node.state.table, column, draft,
            pickFile = { selected ->
                sqliteBlobSelection = selected
                try {
                    sqliteBlobPicker.launch(PickerActivity.pathIntentAny(
                        requireContext(), getString(R.string.sqlite_blob_select_file)))
                } catch (e: Exception) {
                    sqliteBlobSelection = null
                    throw e
                }
            },
            openBlob = { title, bytes ->
                showSqliteBlob(title, bytes.size.toLong()) { offset, count ->
                    val start = offset.toInt()
                    bytes.copyOfRange(start, start + count)
                }
            })
    }

    private suspend fun openSqliteCellDetails(node: SqliteDataNode, row: Int, column: Int) {
        val value = viewModel.sqliteCell(node, row, column) ?: return
        val title = node.state.table.visibleColumns[column].name
        if (value.kind == 'b') {
            val reader = viewModel.sqliteBlobReader(node, row, column, value.length) ?: return
            showSqliteBlob(title, value.length, reader)
        } else SqliteCellDialog.show(requireContext(), title, value)
    }

    private fun showSqliteBlob(title: String, size: Long, reader: suspend (Long, Int) -> ByteArray) {
        SqliteBlobDialog.show(requireContext(), title, size, viewLifecycleOwner.lifecycleScope,
            onSave = {
                saveAsDialog.offer(title.take(60) + ".bin", size, reader) {
                    viewModel.refreshOnResume()
                    host?.siblingOf(this@PaneFragment)?.viewModel?.refreshOnResume()
                }
            }, read = reader)
    }

    private fun onLongClick(node: PaneViewModel.Node) {
        when (node) {
            is SqliteQueryNode -> sqliteQueryMenu(node)
            is SqliteSearchNode -> sqliteSearchMenu(node)
            is SqliteTableNode -> {
                val actions = ArrayList<MenuAct>()
                if (viewModel.canInsertSqliteRow(node)) {
                    actions.item(getString(R.string.sqlite_add_row), R.drawable.ic_add) { showNewSqliteRow(node) }
                }
                actions.item(getString(R.string.sqlite_sql_query), R.drawable.ic_terminal) {
                    val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>()
                        .firstOrNull { it.key == node.owner } ?: return@item
                    promptSqliteSql(source, table = node.state.table.name)
                }
                actions.item(getString(R.string.sqlite_export_csv), R.drawable.ic_save) { exportSqliteCsv(node) }
                actions.item(getString(R.string.action_search), R.drawable.ic_search) {
                    val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>()
                        .firstOrNull { it.key == node.owner } ?: return@item
                    promptSqliteSearch(source, node.state.query ?: lastSqliteQuery, node.state.table.name)
                }
                actions.item(getString(R.string.file_info), R.drawable.ic_info) {
                    viewModel.sqliteCommand(node, SqliteCommand.PROPERTIES)
                }
                actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) {
                    viewModel.sqliteCommand(node, SqliteCommand.REFRESH)
                }
                showActionMenu(requireContext(), node.state.table.name, actions)
            }
            is PaneViewModel.FileNode -> if(node.indexBrowse) indexNodeMenu(node) else longClickFile(node)
            is PaneViewModel.ServerNode -> serverMenu(node)
            is PaneViewModel.FavoriteNode -> favoriteMenu(node)
            is PaneViewModel.GroupNode -> groupMenu(node)
            is PaneViewModel.WebsiteNode -> WebsiteDialogs.menu(requireContext(), node.site)
            is PaneViewModel.CompareNode -> compareFavMenu(node)
            is PaneViewModel.SearchNode -> searchNodeMenu(node)
            else -> Unit
        }
    }

    private fun indexNodeMenu(node: PaneViewModel.FileNode?) {
        val actions=ArrayList<MenuAct>()
        actions.item(getString(R.string.file_info), R.drawable.ic_info) {
            if (mapMode) showIndexInfo(node) else viewModel.toggleIndexInfo(node)
        }
        if(node==null || node.file.isDir) {
            actions.item(getString(if(node==null) R.string.index_search_all else R.string.action_search),R.drawable.ic_search) { promptIndexSearch(node) }
            if (node != null && !node.indexRecords) {
                actions.item(getString(R.string.index_delete), R.drawable.ic_delete, DANGER) { confirmDeleteIndex(node) }
            }
        }
        if(node!=null) {
            fun resolved(action: (XFile) -> Unit) {
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val root=withContext(Dispatchers.IO) { viewModel.resolveIndexRoot(node) }
                        action(root)
                    } catch(e: Exception) { if(e is kotlinx.coroutines.CancellationException) throw e; toast(e.message.orEmpty()) }
                }
            }
            if(node.file.isDir) {
                actions.item(getString(R.string.strip_map),R.drawable.ic_treemap) { enterTreemap(node.file, library = node.indexLibrary) }
                actions.item(getString(R.string.index_regenerate), R.drawable.ic_refresh) {
                    resolved { showGenerateIndex(requireActivity(), viewLifecycleOwner, it) }
                }
                actions.item(getString(R.string.slideshow),R.drawable.ic_play) { resolved { startSlideshow(it, node) } }
            }
            actions.item(getString(R.string.strip_copy),R.drawable.ic_copy) { resolved { performCopy(listOf(it),move=false) } }
            actions.item(getString(R.string.strip_compress),R.drawable.ic_compress) { resolved { performCompressFromMenu(listOf(it),it) } }
            actions.item(getString(R.string.index_go_to_directory),R.drawable.ic_pane_to_right) {
                resolved { file ->
                    val sibling=host?.siblingOf(this) ?: return@resolved
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val dir = withContext(Dispatchers.IO) {
                                val fs = FsRegistry.of(file)
                                val path = if (file.isDir) file.path else file.parentPath
                                fs.stat(path) ?: XFile(file.scheme,path,true,canWrite=false)
                            }
                            sibling.mountPinnedDirectory(dir, null, file.takeUnless { it.isDir })
                            host?.focusPane(sibling)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            toast(e.message.orEmpty())
                        }
                    }
                }
            }
        }
        showActionMenu(requireContext(),node?.label ?: node?.file?.name ?: getString(R.string.index_title),actions)
    }

    private fun confirmDeleteIndex(node: PaneViewModel.FileNode) {
        var exclude = false
        val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.index_delete)
        if (com.twig.app.index.ScanExclusionSettings.canExcludeFromParent(node.file)) {
            dialog.setMultiChoiceItems(arrayOf(getString(R.string.index_delete_exclude)), booleanArrayOf(false)) { _, _, checked ->
                exclude = checked
            }
        }
        dialog.setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                viewModel.deleteIndex(node, exclude) { host?.siblingOf(this)?.viewModel?.reloadIndexBrowser() }
            }
            .show()
    }

    /** Map properties use the same stored Basic section as tree cards. */
    private fun showIndexInfo(node: PaneViewModel.FileNode?) {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val details = withContext(Dispatchers.IO) { viewModel.indexInfo(node) }
                if (_b == null) return@launch
                val content = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
                val tabs = LinearLayout(requireContext())
                val text = TextView(requireContext()).apply {
                    val density = resources.displayMetrics.density
                    setPadding((24*density).toInt(), (16*density).toInt(), (24*density).toInt(), (16*density).toInt())
                    setTextIsSelectable(true)
                    text = details.sections.single().rows.joinToString("\n\n") { (label, value) -> "$label: $value" }
                }
                content.addView(tabs)
                content.addView(android.widget.ScrollView(requireContext()).apply { addView(text) })
                val dialog = AlertDialog.Builder(requireContext()).setTitle(R.string.file_info).setView(content).create()
                InfoCardTabs.bind(tabs, listOf(getString(R.string.info_section_basic)), 0, 13f,
                    onTab = {}, onClose = { dialog.dismiss() })
                dialog.show()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                toast(getString(R.string.index_read_failed))
            }
        }
    }

    private fun promptIndexSearch(
        node: PaneViewModel.FileNode?,
        initialPattern: String = lastSearchPattern,
        initialFilter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        initialSizeInput: Pair<String, String>? = null,
    ) {
        val title = if (node == null) R.string.index_search_all else R.string.action_search
        showSearchDialog(title, null, initialPattern, initialFilter, initialSizeInput) { pattern, filter, sizeInput, _ ->
            viewModel.startIndexSearch(node, pattern, filter, sizeInput)
        }
    }

    private fun groupMenu(node: PaneViewModel.GroupNode) {
        if (node.id == "index") {
            indexNodeMenu(null)
            return
        }
        val actions = ArrayList<MenuAct>()
        if (node.id == "websites") {
            actions.item(getString(R.string.website_open_url), R.drawable.ic_website) {
                val context = requireContext()
                WebsiteDialogs.openAddress(context) { address ->
                    context.startActivity(WebsiteActivity.browserIntent(context, address))
                }
            }
            actions.item(getString(R.string.search_engine), R.drawable.ic_search) {
                WebSearch.configure(requireContext())
            }
            actions.item(getString(R.string.website_defaults), R.drawable.ic_edit) {
                WebsiteDialogs.defaults(requireContext())
            }
        }
        if (node.sortable) {
            actions.item(getString(R.string.action_sort), R.drawable.ic_sort) {
                viewModel.startItemSorting(node.id)
                host?.refreshTrees()
            }
        }
        if (actions.isNotEmpty()) showActionMenu(requireContext(), node.label, actions)
    }

    /** Record each operated-on item's actual parent, even after another tree row became current. */
    private fun noteSourceDirs(files: List<XFile>) {
        files.distinctBy { it.scheme to it.parentPath }.forEach { file ->
            viewModel.noteChangedIn(XFile(file.scheme, file.parentPath, isDir = true))
        }
    }

    /** Trash is shared by both trees, including a sibling whose root is collapsed or hidden. */
    private fun refreshTrashPanes() {
        viewModel.refreshTrash()
        host?.siblingOf(this)?.viewModel?.refreshTrash()
    }

    private fun longClickFile(node: PaneViewModel.FileNode) {
        if (node.file.scheme == "trash") {
            val selected = adapter.selectedItems()
            if (adapter.isSelected(node) && selected.size > 1) { showBatchMenu(selected, node.file); return }
            TrashDialogs(requireContext(), viewLifecycleOwner) { refreshTrashPanes() }.show(node.file, trashFileActions(node))
            return
        }
        if (node.file.isDir && node.file.scheme.startsWith("git")) {
            val actions = ArrayList<MenuAct>()
            actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) { viewModel.refreshNode(node) }
            actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSearch(node.file) }
            showActionMenu(requireContext(), node.file.name, actions)
            return
        }
        if (node.label != null) { rootNodeMenu(node); return } // Top-level storage nodes take the "non-mutable directory" path.
        if (SafFileSystem.isTreeRoot(node.file)) { safRootMenu(node); return }
        // Long-press hit one of the already-checked multi-selection items (and not just itself) → batch-specific menu;
        // otherwise (not checked, or only it is selected) treat as a normal single-file menu.
        val selItems = adapter.selectedItems()
        if (adapter.isSelected(node) && selItems.size > 1) {
            showBatchMenu(selItems, node.file)
            return
        }
        // Tree-node-only items + the generic items shared with the treemap.
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.action_select), R.drawable.ic_sel_check) { adapter.toggleSelection(node) }
        actions.item(getString(R.string.file_info), R.drawable.ic_info) { viewModel.toggleInfo(node) }
        if (node.expandable) {
            actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) { viewModel.refreshNode(node) }
        }
        if (viewModel.isSqlite(node.file, node.key)) {
            actions.item(getString(R.string.sqlite_sql_query), R.drawable.ic_terminal) { promptSqliteSql(node) }
            actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSqliteSearch(node) }
        }
        if (OpenFiles.isInstallable(node.file)) {
            actions.item(getString(R.string.open_as_archive), R.drawable.ic_file_archive) {
                viewModel.openAsArchive(node)
            }
        }
        if (node.file.isDir) {
            // Operate directly on this directory, independent of currentDir — works even if not yet expanded / not yet selected (so we can create / run treemap analysis here).
            // ★ Both "New" entries have to check writability: on read-only sources (media server / restic / archive / git view …) we currently
            // still expose the entry and a tap only errors out. Previously only "New text file" had the check.
            if (node.file.isWritableDir()) {
                actions.item(getString(R.string.action_new_folder), R.drawable.ic_new_folder) {
                    performNewFolder(node.file)
                }
                actions.item(getString(R.string.action_new_text), R.drawable.ic_file_doc) {
                    performNewTextFile(node.file)
                }
            }
            actions.item(getString(R.string.strip_map), R.drawable.ic_treemap) { enterTreemap(node.file) }
            actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSearch(node.file) }
        }
        actions += commonFileActions(node.file, sourceNode = node)
        showActionMenu(requireContext(), node.file.name, actions) {
            noteSourceDirs(listOf(node.file))
        }
    }

    /** Deleted entries remain read-only; inspection and export use their virtual source. */
    private fun trashFileActions(node: PaneViewModel.FileNode): List<MenuAct> {
        val file = node.file
        val actions = ArrayList<MenuAct>()
        if (file.path == "/") {
            if (adapter.hasChildren(node)) {
                actions.item(getString(R.string.action_select_all), R.drawable.ic_sel_check) { adapter.toggleChildrenSelection(node) }
            }
            actions.item(getString(R.string.action_refresh_thumb), R.drawable.ic_file_image) { refreshThumb(listOf(file)) }
            return actions
        }
        actions.item(getString(R.string.file_info), R.drawable.ic_info) { viewModel.toggleInfo(node) }
        actions.item(getString(R.string.action_select), R.drawable.ic_sel_check) { adapter.toggleSelection(node) }
        if (!file.isReadable) return actions // A deleted symlink can be inspected/restored, never followed.
        if (file.isDir || Thumbs.canThumb(file)) {
            actions.item(getString(R.string.action_refresh_thumb), R.drawable.ic_file_image) {
                refreshThumb(listOf(file))
            }
        }
        if (file.isDir) {
            actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) { viewModel.refreshNode(node) }
            actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSearch(file) }
            actions.item(getString(R.string.strip_map), R.drawable.ic_treemap) { enterTreemap(file) }
        } else {
            actions.item(getString(R.string.open_with_external), R.drawable.ic_open_with) { openExternal(file) }
            actions.item(getString(R.string.open_as), R.drawable.ic_tune) { showOpenAsMenu(file) }
            actions.item(getString(R.string.action_share), R.drawable.ic_share) { shareFile(file) }
        }
        actions.item(getString(R.string.action_clip_add), R.drawable.ic_clipboard) { addToClipboard(listOf(file)) }
        actions.item(getString(R.string.strip_copy), R.drawable.ic_copy) { performCopy(listOf(file), move = false) }
        actions.item(getString(R.string.strip_compress), R.drawable.ic_compress) { performCompressFromMenu(listOf(file), file) }
        return actions
    }

    /**
     * Multi-selection (> 1 checked) menu, including aggregate properties and system sharing for files.
     * Single-file operations such as Open with / Favorite are hidden.
     * The title uses the check count instead of a file name.
     */
    private fun showBatchMenu(selected: List<XFile>, anchor: XFile) {
        val targets = normalizedSources(selected)
        val actions = ArrayList<MenuAct>()
        addSelectionReview(actions)
        if (targets.all { it.scheme == "trash" && it.path != "/" }) {
            actions.item(getString(R.string.trash_restore), R.drawable.ic_up) {
                TrashDialogs(requireContext(), viewLifecycleOwner) { adapter.clearSelection(); refreshTrashPanes() }
                    .restoreSelected(targets)
            }
            actions.item(getString(R.string.trash_delete_permanently), R.drawable.ic_delete, DANGER) {
                TrashDialogs(requireContext(), viewLifecycleOwner) { adapter.clearSelection(); refreshTrashPanes() }
                    .purgeSelected(targets)
            }
        }
        actions.item(getString(R.string.file_info), R.drawable.ic_info) {
            val infoAnchor = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>().firstOrNull { adapter.isSelected(it) }
            pendingSelectionInfoScroll = true
            viewModel.toggleSelectionInfo(targets, infoAnchor?.key)
        }
        if (canShareFiles(targets)) {
            actions.item(getString(R.string.action_share), R.drawable.ic_share) { shareFiles(targets) }
        }
        if (targets.all { it.isReadable } && targets.any { it.isDir || Thumbs.canThumb(it) }) {
            actions.item(getString(R.string.action_refresh_thumb), R.drawable.ic_file_image) {
                refreshThumb(targets)
            }
        }
        if (targets.all { it.isReadable }) actions.item(getString(R.string.action_clip_add), R.drawable.ic_clipboard) { addToClipboard(targets) }
        // Same as commonFileActions: copy / compress are pure read-source and always allowed; move / delete require *every* source to be mutable.
        val mutable = targets.all { it.isMutable() }
        if (targets.all { it.isReadable }) actions.item(getString(R.string.strip_copy), R.drawable.ic_copy) { performCopy(targets, move = false) }
        if (targets.all { it.isMovableSource() }) {
            actions.item(getString(R.string.strip_move), R.drawable.ic_move) { performCopy(targets, move = true) }
        }
        if (targets.all { it.isReadable }) actions.item(getString(R.string.strip_compress), R.drawable.ic_compress) { performCompressFromMenu(targets, anchor) }
        if (mutable) {
            actions.item(getString(R.string.batch_rename), R.drawable.ic_rename) { performBatchRename(targets) }
            actions.item(getString(R.string.action_delete), R.drawable.ic_delete, DANGER) { performDelete(targets) }
        }
        showActionMenu(requireContext(), getString(R.string.title_selected_count, targets.size), actions) {
            noteSourceDirs(targets)
        }
    }

    /**
     * Menu items shared between the tree and the treemap: directory (show on other side / slideshow / Git / terminal / desktop shortcut),
     * file (open), favorite + the action bar's copy/move/rename (+ delete; the treemap tile menu already has its own dedicated delete,
     * so [includeDelete] turns off the generic one here to avoid duplication). Always operates on a single [file] — batch operations
     * go through [showBatchMenu], this is not reused.
     * [includeEdit] turns off the whole copy/move/rename/delete group ([includeCopy] can bring just "copy" back,
     * used by the document tree root), [includeFavorite] turns off "add to favorite" — the favorite row's own menu uses
     * this ([favoriteMenu]: rename/delete target the real directory the favorite points to, which is semantically too easy
     * to confuse with "unfavorite"; and it already is a favorite anyway). [includeShell] turns off the terminal/command shortcut
     * entries for SFTP directories — those entries are given by the server row itself and land in $HOME rather than the root path, see [serverMenu].
     */
    private fun commonFileActions(
        file: XFile,
        includeDelete: Boolean = true,
        includeEdit: Boolean = true,
        includeFavorite: Boolean = true,
        includeShell: Boolean = true,
        includeCopy: Boolean = includeEdit,
        sourceNode: PaneViewModel.FileNode? = null,
    ): ArrayList<MenuAct> {
        val actions = ArrayList<MenuAct>()
        addSelectionReview(actions)
        if (file.isDir) {
            if (com.twig.app.index.FileIndexes.supports(file)) {
                actions.item(getString(R.string.index_generate), R.drawable.ic_refresh) { showGenerateIndex(requireActivity(), viewLifecycleOwner, file) }
                viewModel.portableIndexFile(file)?.let { index ->
                    val label = if (index.lastModified > 0) getString(R.string.index_import_dated, Format.time(index.lastModified, requireContext()))
                        else getString(R.string.index_import)
                    actions.item(label, R.drawable.ic_refresh) { showImportIndex(requireContext(), viewLifecycleOwner, file, index) }
                }
            }
            if (file.scheme == "file" || viewModel.isConnScheme(file.scheme)) {
                actions.item(getString(R.string.treemap_reveal), R.drawable.ic_pane_to_right) {
                    revealInSibling(file)
                }
            }
            actions.item(getString(R.string.slideshow), R.drawable.ic_play) { startSlideshow(file) }
            if (file.scheme == "file" && com.twig.git.GitRepo.isRepo(java.io.File(file.path))) {
                actions.item("Git", R.drawable.ic_git) { GitActivity.start(requireContext(), file.path) }
            }
            // Local directory: open a local shell at this working directory (system-provided mksh + toybox).
            if (includeShell && file.scheme == "file") {
                actions.item(getString(R.string.terminal_here), R.drawable.ic_terminal) {
                    TerminalActivity.startLocal(requireContext(), file.path)
                }
                // When privileged access is on, **add a separate entry** instead of changing the existing one's behavior — silently
                // swapping a plain shell for root lets the user think they're trying commands under the app's uid, when a single
                // `rm` would be wiping the whole disk. The identity is in the menu text, so the user knows where they're going before tapping.
                privTerminalLabel()?.let { (label, mode) ->
                    actions.item(label, R.drawable.ic_terminal) {
                        TerminalActivity.startLocal(requireContext(), file.path, mode)
                    }
                }
            }
            // SFTP directory: open a terminal with this working directory.
            if (includeShell &&
                runCatching { FsRegistry.of(file) }.getOrNull() is com.twig.fs.network.SftpFileSystem
            ) {
                // The shell needs the server's own path, which differs from the one on
                // screen when the connection is rooted at a sub-directory (Connections.shellPath).
                val shellDir = Connections.shellPath(file.scheme, file.path)
                actions.item(getString(R.string.terminal_here), R.drawable.ic_terminal) {
                    TerminalActivity.start(requireContext(), file.scheme, file.name, shellDir)
                }
                viewModel.connOf(file.scheme)?.let { conn ->
                    actions.item(getString(R.string.cmd_shortcut), R.drawable.ic_play) {
                        showCommandDialog(conn, file.scheme, shellDir, getString(R.string.cmd_title_dir, file.name))
                    }
                }
            }
            actions.item(getString(R.string.action_pin_shortcut), R.drawable.ic_shortcut) { pinFileShortcut(file) }
            // WiFi sharing this directory: scope is passed straight through, no need to pick it in the main menu.
            actions.item(getString(R.string.share_dir_menu), R.drawable.ic_share_wifi) {
                (activity as? androidx.appcompat.app.AppCompatActivity)
                    ?.let { ShareDialogs.show(it, file) }
            }
        } else if (file.scheme == AppsFileSystem.SCHEME) {
            // App entries have package-specific actions. The tree menu supplies archive browsing.
            actions.item(getString(R.string.apps_launch), R.drawable.ic_play) { launchApp(file) }
            actions.item(getString(R.string.apps_app_info), R.drawable.ic_info) { openAppInfo(file) }
            actions.item(getString(R.string.action_share), R.drawable.ic_share) { shareFile(file) }
            if (!isSystemApp(file)) {
                actions.item(getString(R.string.apps_uninstall), R.drawable.ic_delete, DANGER) {
                    uninstallApps(listOf(file))
                }
            }
        } else {
            actions.item(getString(R.string.open_with_external), R.drawable.ic_open_with) { openExternal(file) }
            actions.item(getString(R.string.open_as), R.drawable.ic_tune) { showOpenAsMenu(file, sourceNode) }
            actions.item(getString(R.string.action_pin_shortcut), R.drawable.ic_shortcut) { pinFileOpenShortcut(file) }
            actions.item(getString(R.string.action_share), R.drawable.ic_share) { shareFile(file) }
        }
        if (includeFavorite) {
            viewModel.favoriteFrom(file)?.let { fav ->
                actions.item(getString(R.string.action_add_favorite), R.drawable.ic_star) {
                    viewModel.addFavorite(fav); toast(getString(R.string.msg_added_favorite))
                }
            }
        }
        if (file.isDir || Thumbs.canThumb(file)) {
            actions.item(getString(R.string.action_refresh_thumb), R.drawable.ic_file_image) {
                refreshThumb(listOf(file))
            }
        }
        // Just stash, don't touch the source — the favorite row set (includeEdit=false) is included too, so a favorite directory can be pasted elsewhere too.
        actions.item(getString(R.string.action_clip_add), R.drawable.ic_clipboard) { addToClipboard(listOf(file)) }
        // ★ Copy / pack are **pure read-source** and always allowed; move (the "delete source" step) / rename / delete require the source
        // to be mutable — media servers, restic, 7z/RAR, git view, "Apps" all have writable() == false. (App entries'
        // "delete" semantics is uninstall, already covered by the "Uninstall" entry above.)
        // Move has another rule: the document tree root can't be deleted (see [isMovableSource]), but copy is still allowed.
        if (includeCopy) {
            actions.item(getString(R.string.strip_copy), R.drawable.ic_copy) {
                performCopy(listOf(file), move = false)
            }
            val archiveScheme = com.twig.fs.archive.Archives.schemeFor(file)
            if (file.isReadable && archiveScheme != null &&
                runCatching { FsRegistry.of(archiveScheme) is com.twig.fs.archive.ArchiveFileSystem }.getOrDefault(false)) {
                actions.item(getString(R.string.extract_to), R.drawable.ic_file_archive) { performExtract(file) }
            }
        }
        if (includeEdit) {
            val mutable = file.isMutable()
            if (file.isMovableSource()) {
                actions.item(getString(R.string.strip_move), R.drawable.ic_move) {
                    performCopy(listOf(file), move = true)
                }
            }
            actions.item(getString(R.string.strip_compress), R.drawable.ic_compress) {
                performCompressFromMenu(listOf(file), file)
            }
            if (mutable) {
                actions.item(getString(R.string.strip_rename), R.drawable.ic_rename) { performRename(file) }
                if (includeDelete) {
                    actions.item(getString(R.string.action_delete), R.drawable.ic_delete, DANGER) {
                        performDelete(listOf(file))
                    }
                }
            }
        }
        return actions
    }

    /** Force-regenerate thumbnails (batchable): clear each item's in-memory / disk cache and failure marker (directories also recurse into all sub-items),
     * then rebind the whole screen so the list fetches fresh images. Directory traversal can hit network I/O,
     * so it runs asynchronously and refreshes the list once everything completes.
     *
     * ★ **The selected directories themselves need clearing too**: media-server shows/seasons/albums/photo-albums/collections/libraries are all
     * directories, and their covers hang on the directory row. First clear them synchronously (purely local cache removal, no network),
     * then refresh the list immediately so that row's cover swaps right away — otherwise the big library recursion takes dozens of seconds and
     * it looks like "tapping did nothing" in the meantime. */
    private fun refreshThumb(targets: List<XFile>) {
        val ctx = requireContext()
        val dirs = targets.filter { it.isDir }
        targets.forEach { Thumbs.invalidate(ctx, it) }
        if (::adapter.isInitialized) adapter.notifyDataSetChanged()
        if (dirs.isEmpty()) return
        toast(getString(R.string.msg_thumbs_refreshing))
        var remaining = dirs.size
        dirs.forEach { dir ->
            Thumbs.invalidateDir(ctx, dir) {
                if (--remaining == 0 && isAdded && ::adapter.isInitialized) adapter.notifyDataSetChanged()
            }
        }
    }

    private fun deliverShortcut(shortcut: ShortcutInfoCompat) {
        val result = host?.shortcutResult
        if (result != null) result(shortcut)
        else ShortcutManagerCompat.requestPinShortcut(requireContext(), shortcut, null)
    }

    /** Configure a launcher action using the same builders and dialogs as the tree menu. */
    fun createNodeShortcut(node: PaneViewModel.Node, command: Boolean) {
        val file = when (node) {
            is PaneViewModel.FileNode -> node.file
            is PaneViewModel.ServerNode -> viewModel.serverTarget(node)
            is PaneViewModel.FavoriteNode -> viewModel.favoriteTarget(node)
            else -> null
        }
        if (command) {
            if (file?.scheme == "file" && file.isDir) {
                showCommandDialog(null, "file", file.path, getString(R.string.terminal_local), com.twig.app.RemoteCmd.TARGET_LOCAL)
                return
            }
            val conn = when (node) {
                is PaneViewModel.ServerNode -> node.conn
                else -> file?.let { viewModel.connOf(it.scheme) }
            } ?: return
            if (conn.type != "sftp") return
            val dir = file?.takeIf { it.isDir }?.let { Connections.shellPath(it.scheme, it.path) }.orEmpty()
            showCommandDialog(conn, file?.scheme, dir, getString(R.string.cmd_title_server, conn.shortLabel()))
        } else if (node is PaneViewModel.WebsiteNode) {
            deliverShortcut(WebsiteDialogs.shortcut(requireContext(), node.site))
        } else if (file != null) {
            if (file.isDir) pinFileShortcut(file) else pinFileOpenShortcut(file)
        }
    }

    /** Standalone home-screen shortcut: directory → expand to itself (and its contents); file → expand parent and scroll to that file's row. */
    private fun pinFileShortcut(file: XFile) {
        val ctx = requireContext()
        if (host?.shortcutResult == null && !ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            toast(getString(R.string.pin_shortcut_unsupported)); return
        }
        val revealPath = if (file.isDir) file.path else file.parentPath
        val focus = if (file.isDir) null else file.path
        val intent = MainActivity.revealIntent(ctx, file.scheme, revealPath, focus)
            .setAction(Intent.ACTION_VIEW)
        // id is computed from the file itself: two files under the same directory now land on their own rows; sharing the parent id would overwrite each other.
        val id = "shortcut_" + (file.scheme + ":" + file.path).hashCode()
        val iconRes = if (file.isDir) R.drawable.ic_folder else FileIcons.baseIconRes(file)
        val shortcut = ShortcutInfoCompat.Builder(ctx, id)
            .setShortLabel(file.name.ifEmpty { revealPath })
            .setIcon(ShortcutIcons.of(ctx, iconRes))
            .setIntent(intent)
            .build()
        deliverShortcut(shortcut)
    }

    /**
     * Desktop shortcut for a single file: unlike [pinFileShortcut] (which just reveals a
     * directory in the tree), tapping this one opens the file directly — so first ask how:
     * the default app, a file type, or a specific app chosen
     * at creation time ([pickAppForShortcut]).
     */
    private fun pinFileOpenShortcut(file: XFile) {
        val ctx = requireContext()
        if (host?.shortcutResult == null && !ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
            toast(getString(R.string.pin_shortcut_unsupported)); return
        }
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.info_default_app), R.drawable.ic_shortcut) {
            pinFileShortcutWithMode(file, OpenShortcutActivity.MODE_AUTO)
        }
        for (type in OpenType.entries.filterNot { it == OpenType.ANY }) {
            actions.item(getString(type.label), type.icon) { pinFileShortcutWithMode(file, type.id) }
        }
        actions.item(getString(R.string.shortcut_open_other_app), R.drawable.ic_open_with) {
            pickAppForShortcut(file)
        }
        showActionMenu(ctx, getString(R.string.shortcut_open_mode_title), actions)
    }

    private fun pickAppForShortcut(file: XFile) {
        val context = requireContext()
        defaultAppPickerJob?.cancel()
        defaultAppPickerJob = viewLifecycleOwner.lifecycleScope.launch {
            DefaultApps.pickExternal(context, file) { target ->
                pinFileShortcutWithMode(file, OpenShortcutActivity.MODE_EXTERNAL, target.component, target.wildcard)
            }
        }
    }

    /** Icon: the row's thumbnail if thumbnails are on and one is already cached (no fresh
     * generation triggered — see [Thumbs.cached]), otherwise the same type icon the row itself
     * falls back to. */
    private fun pinFileShortcutWithMode(
        file: XFile,
        mode: String,
        component: ComponentName? = null,
        wildcard: Boolean = false,
    ) {
        val ctx = requireContext()
        val id = "shortcut_" + (file.scheme + ":" + file.path).hashCode()
        val thumb = if (Prefs.thumbs(ctx) && (Thumbs.canThumb(file) || Thumbs.isHtml(file))) Thumbs.cached(file) else null
        val icon = if (thumb != null) ShortcutIcons.of(ctx, thumb) else ShortcutIcons.of(ctx, FileIcons.baseIconRes(file))
        val parent = if (mode == OpenType.SQLITE.id && file.scheme == SafFileSystem.SCHEME) {
            viewModel.renameParent(file)
        } else null
        val shortcut = ShortcutInfoCompat.Builder(ctx, id)
            .setShortLabel(file.name.ifEmpty { file.path })
            .setIcon(icon)
            .setIntent(OpenShortcutActivity.intent(ctx, file, mode, component, parent, wildcard))
            .build()
        deliverShortcut(shortcut)
    }

    /** Show on other side: expand level by level in the sibling pane to locate and focus this directory. */
    private fun revealInSibling(dir: XFile) {
        val sib = host?.siblingOf(this) ?: return
        sib.reveal(dir)
        host?.focusPane(sib)
    }

    /** Slideshow: the viewer itself recursively scans this directory (including subdirectories) for images and plays as it scans — see
     * [ImageViewerActivity.startSlideshow]; we don't pre-collect the whole tree here, to avoid stalling on large directories / deep network paths before the first image shows. */
    private fun startSlideshow(dir: XFile, indexNode: PaneViewModel.FileNode? = null) {
        awaitingTreeImages = indexNode?.let { PaneViewModel.TreeImages(emptyList(), 0, it.key, emptyMap()) }
        awaitingIndexedMapImage = mapMode && mapLibrary != null
        awaitingImageResult = true
        ImageViewerActivity.startSlideshow(requireContext(), dir)
    }

    /** This pane just launched an image viewer; pick up its result on return (both panes hit onResume, don't steal the other pane's). */
    private fun openImages(
        images: List<XFile>,
        index: Int,
        origin: PaneViewModel.TreeImages?,
        revealImageOnReturn: Boolean,
    ) {
        awaitingTreeImages = origin.takeIf { revealImageOnReturn }
        awaitingIndexedMapImage = mapMode && mapLibrary != null
        awaitingImageResult = true
        this.revealImageOnReturn = revealImageOnReturn
        ImageViewerActivity.start(requireContext(), images, index, selection = adapter.selectedItems())
    }

    private var revealImageOnReturn = true
    private var awaitingImageResult = false
    private var awaitingTreeImages: PaneViewModel.TreeImages? = null
    private var awaitingIndexedMapImage = false

    /**
     * Apply the viewer's updated pane checks, including an empty selection after the last image is unchecked.
     * A null selection means checks were disabled (e.g. slideshow); deletions still request a refresh.
     */
    private fun takeImageViewerResult() {
        if (!awaitingImageResult || !::adapter.isInitialized) return
        awaitingImageResult = false
        val origin = awaitingTreeImages.also { awaitingTreeImages = null }
        val indexedMap = awaitingIndexedMapImage.also { awaitingIndexedMapImage = false }
        val revealImage = revealImageOnReturn.also { revealImageOnReturn = true }
        val r = ImageViewerActivity.takeResult() ?: return
        if (indexedMap) {
            if (r.changed) viewModel.reloadIndexBrowser()
            return
        }
        if (origin != null) {
            r.selection?.let { adapter.setSelection(it) }
            pendingScrollToCurrent = true
            if (!viewModel.revealTreeImage(r.currentImage, origin)) pendingScrollToCurrent = false
            if (r.changed) {
                if (origin.indexed) viewModel.reloadIndexBrowser() else viewModel.refresh()
            }
            return
        }
        r.selection?.let { adapter.setSelection(it) }
        if (r.changed) viewModel.refresh()
        if (!revealImage) return
        r.currentImage?.let { file ->
            if (mapMode) exitTreemap()
            pendingScrollToCurrent = true
            if (!viewModel.revealViewedFile(file)) pendingScrollToCurrent = false
        }
    }

    /**
     * Shared menu body for "directory rows that shouldn't be renamed/deleted" (favorites / server roots / top-level storage nodes / document tree roots):
     * select all children / properties / refresh / new / treemap / search + [commonFileActions] (minus copy/move/rename/delete —
     * acting on the real directory the favorite points to, the server root, or the storage root is either semantically confusing or pointless).
     * [includeCopy] brings "copy" back alone: copy is **read-source**, copying an entire document tree is a real need,
     * but move/rename/delete act on the real directory the grant points to (see [safRootMenu]).
     * "Select" doesn't pick this row itself (it isn't a copy/delete target); instead it's a two-state toggle: select-all / deselect-all direct children,
     * same as the search-result row.
     */
    private fun dirRowActions(
        node: PaneViewModel.Node,
        target: XFile,
        refresh: () -> Unit,
        includeFavorite: Boolean = true,
        includeShell: Boolean = true,
        includeCopy: Boolean = false,
    ): ArrayList<MenuAct> {
        val actions = ArrayList<MenuAct>()
        if (adapter.hasChildren(node)) {
            actions.item(getString(R.string.action_select_all), R.drawable.ic_sel_check) {
                adapter.toggleChildrenSelection(node)
            }
        }
        actions.item(getString(R.string.file_info), R.drawable.ic_info) { viewModel.toggleInfo(target) }
        actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh, run = refresh)
        if (target.isWritableDir()) {
            actions.item(getString(R.string.action_new_folder), R.drawable.ic_new_folder) {
                performNewFolder(target)
            }
            actions.item(getString(R.string.action_new_text), R.drawable.ic_file_doc) { performNewTextFile(target) }
        }
        actions.item(getString(R.string.strip_map), R.drawable.ic_treemap) { enterTreemap(target) }
        actions.item(getString(R.string.action_search), R.drawable.ic_search) { promptSearch(target) }
        if (supportsGoto(target, viewModel.connOf(target.scheme))) {
            actions.item(getString(R.string.action_goto_path), R.drawable.ic_goto) {
                promptGoto(node.key, target)
            }
        }
        actions += commonFileActions(
            target,
            includeEdit = false,
            includeFavorite = includeFavorite,
            includeShell = includeShell,
            includeCopy = includeCopy,
        )
        return actions
    }

    /**
     * Long-press menu for top-level storage nodes (internal storage / root / Apps / locked root): uses the [dirRowActions] set.
     * Previously this just `return`-ed with zero entries — but properties/search/treemap/new apply just as well to storage roots.
     */
    private fun rootNodeMenu(node: PaneViewModel.FileNode) {
        val actions = dirRowActions(node, node.file, refresh = { viewModel.refreshNode(node) })
        // Removable volume: some ROMs don't let ordinary APIs read USB drives (MANAGE_EXTERNAL_STORAGE doesn't help either),
        // then SAF is the only path — the system picker jumps straight to this card / this USB drive.
        com.twig.app.StorageVolumes.of(node.file.path)?.initialUri?.let { uri ->
            actions.item(getString(R.string.volume_grant_saf), R.drawable.ic_folder) {
                host?.openSafPicker(uri)
            }
        }
        showActionMenu(requireContext(), node.label ?: node.file.name, actions)
    }

    /**
     * Long-press menu for the document-tree (SAF) root row = [dirRowActions] + "Remove document tree".
     *
     * This row looks like a directory but is actually **a grant**: rename/delete/move act on the real directory the grant points to,
     * while what the user wants when long-pressing it is "remove this tree from the sidebar" — these two collide, and the consequence is the directory getting deleted.
     * So it goes through the "non-mutable directory" path, with **copy** brought back alone (pure read-source; copying an entire tree is a real use case).
     *
     * There's also no per-grant revocation entry in system settings — without this entry the only way out is clearing the app's data.
     */
    private fun safRootMenu(node: PaneViewModel.FileNode) {
        val actions = dirRowActions(
            node, node.file,
            refresh = { viewModel.refreshNode(node) },
            includeCopy = true,
        )
        actions.item(getString(R.string.action_remove_saf), R.drawable.ic_close, DANGER) {
            confirmRemoveSaf(node.file)
        }
        showActionMenu(requireContext(), node.file.name, actions)
    }

    private fun confirmRemoveSaf(file: XFile) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.confirm_remove_saf, file.name))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                if (!SafFileSystem.release(requireContext(), file)) {
                    toast(getString(R.string.saf_remove_failed)); return@setPositiveButton
                }
                viewModel.forgetSaf(file)
                host?.onSafGrantsChanged() // Refresh cached local routes and both panes as well as the SAF roots.
            }
            .show()
    }

    /**
     * Long-press menu for the favorite row = [dirRowActions] + "Remove favorite", minus "Add to favorite" (it already is one).
     * Directory-related items only make sense once we have the real directory; if the favorite hasn't been expanded yet (not connected / not unlocked), only "Remove favorite" remains.
     */
    private fun favoriteMenu(node: PaneViewModel.FavoriteNode) {
        val actions = ArrayList<MenuAct>()
        val target = viewModel.favoriteTarget(node)
        if (target != null) {
            actions += dirRowActions(
                node, target,
                refresh = { viewModel.refreshFavorite(node) },
                includeFavorite = false,
            )
        }
        if (node.fav.kind == "restic") {
            actions.item(getString(R.string.restic_location_details), R.drawable.ic_info) {
                showResticLocation(com.twig.app.resticLocation(node.fav, node.conn))
            }
        }
        val label = favoriteDisplayName(node.fav, node.conn)
        actions.item(getString(R.string.action_rename), R.drawable.ic_rename) {
            promptRenameFavorite(node.fav, label)
        }
        actions.item(getString(R.string.action_remove_favorite), R.drawable.ic_star, DANGER) {
            confirmRemoveFavorite(node.fav, label)
        }
        showActionMenu(requireContext(), if (node.fav.kind == "restic") label else target?.name?.ifEmpty { null } ?: label, actions)
    }

    private fun showResticLocation(location: com.twig.app.ResticLocation) {
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.restic_location_details)
            .setMessage(location.details(requireContext()))
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun confirmRemoveFavorite(fav: com.twig.app.Favorite, label: String) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.confirm_remove_favorite, label))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ -> viewModel.removeFavorite(fav) }
            .show()
    }

    /** Rename dialog: favorite / saved compare share the same interaction, writing to their respective Stores. */
    private fun promptRenameLabel(title: Int, current: String, onRenamed: (String) -> Unit) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(current)
            setSingleLine()
            setSelection(text.length)
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) onRenamed(name)
            }
            .create().showNameInput(input)
    }

    private fun promptRenameFavorite(fav: com.twig.app.Favorite, current: String) {
        promptRenameLabel(R.string.action_rename, current) { viewModel.renameFavorite(fav, it) }
    }

    /**
     * Long-press menu for a saved compare row: unlike favorites it can't be "expanded to see content" (it's two locations, not
     * a single browsable directory), so it gets "Show both paths" instead — rename / delete share the favorite row's interaction.
     */
    private fun compareFavMenu(node: PaneViewModel.CompareNode) {
        val s = node.session
        val actions = ArrayList<MenuAct>()
        actions.item(getString(R.string.action_show_compare_paths), R.drawable.ic_compare) { showComparePaths(s) }
        // Sync doesn't need to enter the compare page first: the direction is fixed in the menu, the background scans and goes straight to the confirmation dialog
        // (see [syncFromSaved]). If the incremental switch is toggled in the dialog it's saved back to **this** favorite, not the global default.
        for (to in 0..1) {
            val toName = getString(if (to == 0) R.string.compare_side_left else R.string.compare_side_right)
            actions.item(getString(R.string.compare_sync_to, toName), R.drawable.ic_sync, DANGER) {
                syncFromSaved(
                    requireContext(), viewLifecycleOwner.lifecycleScope, s, to,
                    onOptions = { o -> CompareStore.updateOptions(requireContext(), s, o) },
                    // Progress dialog pops up as usual, same set as paste/compress; the user can switch to background by tapping "Hide" themselves.
                    onStarted = { showTransferBox() },
                )
            }
        }
        actions.item(getString(R.string.action_rename), R.drawable.ic_rename) {
            promptRenameLabel(R.string.action_rename, s.label) { name -> viewModel.renameCompare(s, name) }
        }
        actions.item(getString(R.string.compare_remove), R.drawable.ic_delete, DANGER) {
            confirmRemoveCompare(s)
        }
        showActionMenu(requireContext(), s.label, actions)
    }

    private fun showComparePaths(s: com.twig.app.CompareSession) {
        val conns = ConnectionStore.all(requireContext()).associateBy { it.label() }
        // Same as the line under the favorite row: use favoriteFullPath, so the SAF side doesn't spread out an entire document URI.
        val left = favoriteFullPath(s.left, conns[s.left.connLabel])
        val right = favoriteFullPath(s.right, conns[s.right.connLabel])
        AlertDialog.Builder(requireContext())
            .setTitle(s.label)
            .setMessage(getString(R.string.compare_paths_msg, left, right))
            .setPositiveButton(R.string.dialog_ok, null)
            .show()
    }

    private fun confirmRemoveCompare(s: com.twig.app.CompareSession) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.compare_remove_confirm, s.label))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ -> viewModel.removeCompare(s) }
            .show()
    }

    /** Favorite tap: local / network → expand directly; restic uses the saved password — only when there's no saved password does it prompt; failure shows the actual error. */
    private fun onFavoriteClick(node: PaneViewModel.FavoriteNode) {
        val saved = if (node.fav.kind == "restic") {
            Prefs.resticPassword(requireContext(), node.fav.repoPath)
        } else null
        viewModel.toggleFavorite(node, saved) { ok, err ->
            if (!ok) {
                // Restic without a saved password → prompt; otherwise (network / saved password) just show the actual error.
                if (node.fav.kind == "restic" && saved == null) {
                    promptFavoriteRestic(node)
                } else {
                    toast(err ?: getString(R.string.err_operation_failed))
                }
            }
        }
    }

    private fun promptFavoriteRestic(node: PaneViewModel.FavoriteNode) {
        promptResticPassword(node.fav.repoPath) { password, result ->
            viewModel.toggleFavorite(node, password, result)
        }
    }

    private fun promptResticPassword(
        repoPath: String,
        unlock: (String, (Boolean, String?) -> Unit) -> Unit,
    ) {
        val ctx = requireContext()
        val pw = EditText(ctx).apply {
            hint = getString(R.string.restic_password)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val save = android.widget.CheckBox(ctx).apply { text = getString(R.string.restic_save_pw) }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0); addView(pw); addView(save)
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.restic_repo)
            .setView(box)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val text = pw.text.toString()
                if (text.isEmpty()) return@setPositiveButton
                unlock(text) { ok, err ->
                    if (ok) {
                        if (save.isChecked) Prefs.setResticPassword(ctx, repoPath, text)
                    } else {
                        toast(getString(R.string.restic_wrong_pw, err ?: ""))
                    }
                }
            }
            .show()
    }

    /**
     * Server long-press menu = the directory set when connected ([dirRowActions], aimed at the server root)
     * + the server's own Edit / Remove (SFTP additionally gets an SSH terminal and command shortcut).
     * The directory group only exists once the server has been connected at least once (so we have its root); otherwise it's just the original entries.
     * [dirRowActions]' terminal/command entries are turned off: the ones here land in the post-login default directory (home),
     * which is more useful than opening at root "/", and offering both would just duplicate.
     */
    private fun serverMenu(node: PaneViewModel.ServerNode) {
        val conn = node.conn
        val actions = ArrayList<MenuAct>()
        val target = viewModel.serverTarget(node)
        if (target != null) {
            actions += dirRowActions(
                node, target,
                refresh = { viewModel.refreshServer(node) },
                includeShell = false,
            )
        } else if (!conn.isMediaServer()) {
            if (conn.type in com.twig.app.index.FileIndexes.hierarchicalTypes) actions.item(getString(R.string.index_generate), R.drawable.ic_refresh) {
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val root = withContext(Dispatchers.IO) { FsRegistry.of(Connections.ensure(requireContext().applicationContext, conn)).root() }
                        showGenerateIndex(requireActivity(), viewLifecycleOwner, root)
                    } catch (e: java.util.concurrent.CancellationException) { throw e }
                    catch (_: Exception) { toast(getString(R.string.index_read_failed)) }
                }
            }
            // Never connected in this session, so there is no root XFile yet — but the
            // jump still holds: revealUnder connects the server on its way down.
            actions.item(getString(R.string.action_goto_path), R.drawable.ic_goto) {
                promptGoto(node.key, null)
            }
        }
        actions.item(getString(R.string.server_edit), R.drawable.ic_edit) { host?.onEditServer(conn) }
        actions.item(getString(R.string.server_remove), R.drawable.ic_delete, DANGER) { confirmDeleteServer(conn) }
        if (conn.type == "sftp") {
            if (conn.hostKey.isNotEmpty()) {
                actions.item(getString(R.string.server_forget_hostkey), R.drawable.ic_close, DANGER) {
                    confirmForgetHostKey(conn)
                }
            }
            actions.item(getString(R.string.terminal_menu), R.drawable.ic_terminal) { openTerminal(conn, dir = null) }
            actions.item(getString(R.string.cmd_shortcut), R.drawable.ic_play) {
                showCommandDialog(conn, null, "", getString(R.string.cmd_title_server, conn.shortLabel()))
            }
        }
        showActionMenu(requireContext(), conn.displayLabel(), actions)
    }

    // ---- Remote command / command shortcut ----

    /** "Choose script…" backfill target input field (valid for the lifetime of the dialog, same approach as picking a private key). */
    private var scriptTarget: android.widget.EditText? = null
    private var scriptLocal = false

    private val scriptPicker =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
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
    private fun showCommandDialog(
        conn: SavedConnection?,
        scheme: String?,
        workdir: String,
        title: String,
        target: String = com.twig.app.RemoteCmd.TARGET_SSH,
    ) {
        val ctx = requireContext()
        val dp = resources.displayMetrics.density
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

        val etLabel = field(getString(R.string.cmd_label), conn?.shortLabel() ?: title)
        val etCommand = field(getString(R.string.cmd_command), "", maxLines = 4)
        val etWorkdir = field(getString(R.string.cmd_workdir), workdir)
        // Login shell only makes sense for silent execution: the terminal is already an interactive login shell.
        val cbLogin = android.widget.CheckBox(ctx).apply {
            text = getString(R.string.cmd_login_shell)
            textSize = 14f
            visibility = View.GONE
        }
        val cbTerminal = android.widget.CheckBox(ctx).apply {
            text = getString(R.string.cmd_in_terminal)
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
                com.twig.app.RemoteCmd.TARGET_ROOT -> getString(R.string.priv_mode_root)
                com.twig.app.RemoteCmd.TARGET_SHIZUKU_ROOT -> getString(R.string.priv_state_shizuku_root)
                else -> getString(R.string.priv_mode_shizuku)
            }
            text = getString(R.string.cmd_use_privileged, identity)
            textSize = 14f
            isChecked = false
            visibility = if (conn == null && privilegedTarget != null) View.VISIBLE else View.GONE
        }
        val btnScript = android.widget.Button(ctx).apply {
            text = getString(R.string.cmd_pick_script)
            isAllCaps = false
            setOnClickListener {
                scriptTarget = etCommand
                scriptLocal = scheme == "file"
                if (scheme != null) {
                    launchScriptPicker(scheme, etWorkdir.text.toString(), conn?.shortLabel() ?: title)
                } else if (conn != null) {
                    // Haven't connected to this server yet: connect first, get the scheme, then open the picker.
                    toast(getString(R.string.ftp_connecting))
                    viewLifecycleOwner.lifecycleScope.launch {
                        val s = withContext(Dispatchers.IO) { viewModel.connSchemeBlocking(conn) }
                        if (s == null) toast(getString(R.string.terminal_failed))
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
            .setPositiveButton(if (host?.shortcutResult != null) R.string.picker_confirm else R.string.cmd_create, null)
        if (host?.shortcutResult == null && conn != null) {
            builder.setNeutralButton(R.string.cmd_run_now) { _, _ -> runCommandNow(conn, scheme, collect()) }
        }
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val cmd = collect()
            if (host?.shortcutResult != null) deliverShortcut(com.twig.app.RemoteCmd.shortcut(ctx, cmd))
            else if (!com.twig.app.RemoteCmd.pin(ctx, cmd)) toast(getString(R.string.cmd_pin_unsupported))
            dialog.dismiss()
        }
    }

    private fun launchScriptPicker(scheme: String, startPath: String, label: String?) {
        scriptPicker.launch(
            PickerActivity.pathIntent(
                requireContext(),
                getString(R.string.cmd_pick_script),
                scheme,
                startPath,
                label,
            ),
        )
    }

    /** Run once immediately (no shortcut): terminal mode needs the scheme, silent mode goes to the foreground service. */
    private fun runCommandNow(conn: SavedConnection, scheme: String?, cmd: com.twig.app.RemoteCmd) {
        val ctx = requireContext()
        if (!cmd.inTerminal) {
            CmdService.start(ctx, cmd)
            toast(getString(R.string.cmd_started, cmd.label))
            return
        }
        if (scheme != null) {
            TerminalActivity.start(ctx, scheme, conn.shortLabel(), cmd.workdir.ifEmpty { null }, cmd.command)
            return
        }
        toast(getString(R.string.ftp_connecting))
        viewLifecycleOwner.lifecycleScope.launch {
            val s = withContext(Dispatchers.IO) { viewModel.connSchemeBlocking(conn) }
            if (s == null) toast(getString(R.string.terminal_failed))
            else TerminalActivity.start(ctx, s, conn.shortLabel(), cmd.workdir.ifEmpty { null }, cmd.command)
        }
    }

    /** Open an SSH terminal (connect first if needed, on the IO thread). */
    private fun openTerminal(conn: SavedConnection, dir: String?) {
        toast(getString(R.string.ftp_connecting))
        viewLifecycleOwner.lifecycleScope.launch {
            val scheme = withContext(Dispatchers.IO) { viewModel.connSchemeBlocking(conn) }
            if (scheme == null) {
                toast(getString(R.string.terminal_failed))
            } else {
                TerminalActivity.start(requireContext(), scheme, conn.displayLabel(), dir)
            }
        }
    }

    /**
     * Which privileged terminal can currently be opened → (menu text, mode); null if none can.
     *
     * The criterion is **privileged access has connected** ([Privileged.active]), not "is there su on the device" —
     * showing this entry when it isn't connected just leads to a tap that errors out, better to not show it. The extra
     * [PrivShell.available] layer is because "file access can elevate" doesn't equal "a terminal can launch":
     * the Shizuku route also needs to fetch the rish dex from its APK.
     */
    private fun privTerminalLabel(): Pair<String, Int>? {
        val mode = Privileged.active
        if (mode == Privileged.OFF) return null
        if (!PrivShell.available(requireContext(), mode)) return null
        val label = when (mode) {
            Privileged.ROOT -> getString(R.string.terminal_here_root)
            else -> getString(R.string.terminal_here_shizuku)
        }
        return label to mode
    }

    /**
     * Forget the remembered host key (TOFU reset). After a server reinstall / hardware swap the fingerprint changes and
     * the connection gets refused, prompting to come here; after clearing, a new one is recorded on the next connect.
     * Also forgetServer: the SftpFileSystem in the registry is still holding the old knownHostKey, and unless it's unregistered,
     * the next expand will reuse it and still fail to connect.
     */
    private fun confirmForgetHostKey(conn: SavedConnection) {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.server_forget_hostkey)
            .setMessage(getString(R.string.server_forget_hostkey_msg, conn.hostKey))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                ConnectionStore.save(requireContext(), conn.copy(hostKey = ""))
                viewModel.forgetServer(conn.label())
                host?.siblingOf(this)?.viewModel?.forgetServer(conn.label())
                host?.refreshTrees()
                toast(getString(R.string.server_forget_hostkey_done))
            }
            .show()
    }

    private fun confirmDeleteServer(conn: SavedConnection) {
        AlertDialog.Builder(requireContext())
            .setMessage(getString(R.string.confirm_delete_server, conn.displayLabel()))
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                ConnectionStore.remove(requireContext(), conn)
                host?.refreshTrees()
            }
            .show()
    }

    // ---- Utilities ----

    private fun runIo(block: () -> Unit, onOk: () -> Unit) {
        viewLifecycleOwner.lifecycleScope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { block() } }
            r.fold(onSuccess = { onOk() }, onFailure = {
                toast(it.message?.takeIf { message -> message.isNotBlank() } ?: getString(R.string.err_failed))
            })
        }
    }

    internal fun toast(msg: String) =
        Toast.makeText(requireContext(), msg.ifBlank { getString(R.string.err_failed) }, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        backgroundedAt = SystemClock.elapsedRealtime()
        // ★ The file watchers stay registered while the app is in the background: they cost
        // an inotify watch each and report what changed, so the resume knows whether the
        // expanded local directories have to be re-read at all. Stopping them here would
        // lose every change made while another app was in front.
        if (Prefs.rememberLocation(requireContext())) {
            Prefs.saveLocation(
                requireContext(), paneIndex,
                viewModel.expandedDescriptors(), viewModel.currentDescriptor(),
            )
        }
    }

    private val websiteListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        viewModel.refreshTree()
    }

    private val defaultAppListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key?.startsWith(Prefs.DEFAULT_APP_PREFIX) == true) {
            _b?.list?.post {
                if (_b != null) {
                    adapter.refreshDefaultAppIcons(key)
                    adapter.refreshDefaultAppProperties(key)
                }
            }
        }
    }

    override fun onDestroyView() {
        stopMapWork()
        mapMode = false
        mapTarget = null
        mapStack.clear()
        mapSelected.clear()
        sqliteBlobSelection = null
        sqliteRowDrawer?.dismiss()
        sqliteRowDrawer = null
        renderedPath = null
        pathSegmentTouch = null
        saveAsDialog.destroy()
        treeIndentation?.dispose()
        treeIndentation = null
        com.twig.app.WebsiteStore.preferences(requireContext()).unregisterOnSharedPreferenceChangeListener(websiteListener)
        Prefs.defaultAppPreferences(requireContext()).unregisterOnSharedPreferenceChangeListener(defaultAppListener)
        super.onDestroyView()
        progressBox?.detach() // The transfer itself isn't affected — just no one's watching anymore (the notification is still there).
        stopObservers()
        mainHandler.removeCallbacksAndMessages(null)
        _b = null
    }

    companion object {
        private const val ARG_INDEX = "index"
        private const val ARG_LOCK_SCHEME = "lock_scheme"
        private const val ARG_LOCK_PATH = "lock_path"
        private const val ARG_LOCK_LABEL = "lock_label"

        /**
         * How long the app may stay in the background before the resume re-reads the expanded
         * local directories even without a watcher event. Opening a file and coming straight
         * back is the common case and must stay cheap; a longer absence may have seen
         * changes the watchers could not report.
         */
        private const val RESUME_REREAD_AFTER_MS = 5000L

        fun newInstance(index: Int) = PaneFragment().apply {
            arguments = Bundle().apply { putInt(ARG_INDEX, index) }
        }

        /**
         * Locked to a single source (for picker use): the tree has only [scheme] as its root,
         * and opens already expanded to [startPath].
         */
        fun locked(scheme: String, startPath: String, label: String?, index: Int = 0) = PaneFragment().apply {
            arguments = Bundle().apply {
                putInt(ARG_INDEX, index)
                putString(ARG_LOCK_SCHEME, scheme)
                putString(ARG_LOCK_PATH, startPath)
                putString(ARG_LOCK_LABEL, label)
            }
        }
    }
}
