package com.twig.app.ui.pane

import android.content.ComponentName
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.activity.result.contract.ActivityResultContracts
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
import com.twig.app.AndroidDataAccess
import com.twig.app.Connections
import com.twig.app.HistoryEntry
import com.twig.app.PlaybackMark
import com.twig.app.MainActivity
import com.twig.app.OpenFiles
import com.twig.app.EntryMenuItem
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.app.SafFileSystem
import com.twig.app.SavedConnection
import com.twig.app.Format
import com.twig.app.isMovableSource
import com.twig.app.databinding.FragmentPaneBinding
import com.twig.core.CopyEngine
import com.twig.fs.archive.ArchiveWriter
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.isMutable
import com.twig.core.isWritableDir
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import com.twig.app.ui.AppDataFolderDialog
import com.twig.app.ui.AutoFitGrid
import com.twig.app.ui.DefaultApps
import com.twig.app.ui.DestinationState
import com.twig.app.ui.FileIcons
import com.twig.app.ui.MenuAct
import com.twig.app.ui.OpenDispatch
import com.twig.app.ui.OpenShortcutActivity
import com.twig.app.ui.OpenType
import com.twig.app.ui.PatternSelectionDialog
import com.twig.app.ui.Session
import com.twig.app.ui.ShortcutIcons
import com.twig.app.ui.Thumbs
import com.twig.app.ui.Transfers
import com.twig.app.ui.UnixPropertyEditor
import com.twig.app.ui.WebSearch
import com.twig.app.ui.compare.CompareActivity
import com.twig.app.ui.player.MediaPlayerActivity
import com.twig.app.ui.pane.SqliteCommand
import com.twig.app.ui.pane.SqliteNode
import com.twig.app.ui.pane.SqliteQueryNode
import com.twig.app.ui.pane.SqliteSearchNode
import com.twig.app.ui.pane.SqliteTableNode
import com.twig.app.ui.terminal.TerminalActivity
import com.twig.app.ui.website.WebsiteActivity
import com.twig.app.ui.website.WebsiteDialogs
import com.twig.app.ui.entryMenuActions
import com.twig.app.ui.item
import com.twig.app.ui.index.label
import com.twig.app.ui.index.loadOpenTarget
import com.twig.app.ui.index.resolveIndexedTarget
import com.twig.app.ui.showActionMenu
import com.twig.app.ui.index.showIndexInfo
import com.twig.app.ui.index.showIndexMenu
import com.twig.app.ui.index.withFileOpeningFeedback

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

    internal val host get() = activity as? Host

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
                        else opener.open(node.file, node)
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
            onRemoveExif = { file ->
                val owner = viewModel
                val rows = adapter
                com.twig.app.ui.JpegExif.confirmRemoval(requireActivity(), java.io.File(file.path)) {
                    rows.keepExifPreview(file)
                    owner.exifRemoved(file)
                }
            },
            onDefaultApp = { node -> showDefaultApps(node) },
            onInfo = { node -> viewModel.toggleInfo(node) },
            onInfoLongClick = { node -> if (node.indexBrowse) viewModel.toggleInfo(node) else viewModel.showInfo(node.file, 1) },
            onSqliteCommand = { node, command -> viewModel.sqliteCommand(node, command) },
            onSqliteFocus = { node ->
                host?.onPaneTouched(this)
                if (viewModel.state.value.currentKey != node.key) viewModel.highlightNode(node)
            },
            onSqlitePage = { node, offset -> viewModel.sqlitePage(node, offset) },
            onSqliteFilter = { node, column -> sqlite.showSqliteFilter(node, column) },
            onSqliteSort = { node, column -> viewModel.sqliteSort(node, column) },
            onSqliteCell = { node, row, column -> sqlite.showSqliteCell(node, row, column) },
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
        installFastScroll(glm)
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

    private fun installFastScroll(layout: LinearLayoutManager) {
        val list = b.list
        val bar = b.fastScroll

        var dragFraction = 0f
        var dragRange = 1
        var jumpPending = false

        fun sync(reveal: Boolean = false) {
            val up = list.canScrollVertically(-1)
            val down = list.canScrollVertically(1)
            bar.isEnabled = list.visibility == View.VISIBLE && (up || down)
            if (!bar.isEnabled || bar.dragging) return
            val range = list.computeVerticalScrollRange()
            val extent = list.computeVerticalScrollExtent()
            bar.viewportFraction = if (range > 0) extent.toFloat() / range else 0f
            val scrollable = (range - extent).coerceAtLeast(1)
            val fraction = when {
                !up -> 0f
                !down -> 1f
                // Include partially scrolled rows so the thumb follows pixel movement.
                else -> (list.computeVerticalScrollOffset().toFloat() / scrollable)
                    .coerceIn(0.001f, 0.999f)
            }
            if (reveal && fraction == bar.fraction) bar.poke()
            bar.fraction = fraction
        }

        bar.onGrab = {
            treeIndentation?.setFastScrolling(true)
            list.stopScroll()
            host?.onPaneTouched(this)
            pendingScrollToCurrent = false
            dragFraction = bar.fraction
            dragRange = (list.computeVerticalScrollRange() - list.computeVerticalScrollExtent()).coerceAtLeast(1)
        }
        bar.onDrag = { fraction, ended ->
            if (ended) {
                treeIndentation?.setFastScrolling(false)
                if (bar.isEnabled) list.post { sync() }
            } else if (bar.isEnabled && layout.itemCount > 0) {
                val dy = ((fraction - dragFraction) * dragRange).roundToInt()
                if (fraction > 0f && fraction < 1f && abs(dy) <= list.height && !jumpPending) {
                    // Scroll from the current pixel offset, including within a partly visible row.
                    list.scrollBy(0, dy)
                    dragFraction += dy.toFloat() / dragRange
                } else {
                    val visible = layout.findLastVisibleItemPosition() - layout.findFirstVisibleItemPosition() + 1
                    val lastStart = (layout.itemCount - visible).coerceAtLeast(1)
                    val last = layout.itemCount - 1
                    val position = if (fraction == 1f) last else (fraction * lastStart).roundToInt().coerceAtMost(last)
                    layout.scrollToPositionWithOffset(position, 0)
                    dragFraction = fraction
                    jumpPending = true
                }
            }
        }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                sync(reveal = dy != 0)
            }
        })
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            jumpPending = false
            sync()
        }
        sync()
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
        val returningTreeImage = opener.returningTreeImage
        if (!returningTreeImage) opener.takeImageViewerResult()
        refreshSortAndView()
        if (::adapter.isInitialized) {
            updateSelectionCount()
            adapter.setDirectoryCountsActive(
                Prefs.dualPane(requireContext()) ||
                    (host?.isPaneActive(this) ?: (paneIndex == 0)))
            adapter.refreshPlaybackProgress(requireContext())
        }
        viewModel.refreshOnResume(checkTrashRoot = host?.sharesTrashResumeRefresh != true, refreshAllExpanded = Prefs.dualPane(requireContext()) || (host?.isPaneActive(this) ?: true))
        if (returningTreeImage) opener.takeImageViewerResult()
        treemap.onResume()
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

    internal fun showCheckedItems() {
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
        val count = if (mapMode) treemap.selectionCount else adapter.selectedItems().size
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
            opener.openExternal(file, mime)
        }
        s.passwordFor?.let { archiveActions.askArchivePassword(it) }
        s.dataAccessFor?.let { file ->
            viewModel.dismissDataAccessRequest()
            askDataAccess(file)
        }
        s.confirmMaterialize?.let { archiveActions.askMaterializeConfirm(it) }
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
            if (!isResumed) return@postDelayed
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

    private fun stopObservers() {
        observers.values.forEach { runCatching { it.stopWatching() } }
        observers.clear()
    }

    private fun renderAddressBar(state: PaneViewModel.State) {
        val sqlite = viewModel.sqlitePathTarget(state)
        val file = sqlite?.file ?: state.currentDir
        setPathText(file)
        b.ivPathIcon.setImageResource(
            if (sqlite != null) R.drawable.ic_sqlite_database else file?.let(::pathBarIcon) ?: R.drawable.ic_folder,
        )
    }

    /** Match history and directory settings, retaining this pane's server lookup. */
    internal fun pathLabel(f: XFile): String =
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
    internal fun pathBarIcon(file: XFile): Int = when (val icon = pathIcon(file)) {
        R.drawable.ic_mega -> R.drawable.ic_mega_mono
        else -> icon
    }

    internal fun pathIcon(f: XFile): Int = FileIcons.sourceIconRes(f.scheme)

    // ---- Open file ----

    private var defaultAppPickerJob: kotlinx.coroutines.Job? = null

    private fun showDefaultApps(node: PaneViewModel.InfoNode) {
        val context = requireContext()
        defaultAppPickerJob?.cancel()
        defaultAppPickerJob = viewLifecycleOwner.lifecycleScope.launch {
            DefaultApps.show(context, node.file, DefaultApps.displayedBuiltIn(node))
        }
    }

    internal val opener = PaneFileOpener(this, { if (::adapter.isInitialized) adapter else null }) {
        pendingScrollToCurrent = it
    }

    /**
     * System share: prepare nonlocal sources with progress, then grant the receiving app access.
     * This is a different thing from the per-directory "WiFi sharing" item
     * (which is for letting other devices connect to this one).
     */
    internal fun shareFile(file: XFile) {
        shareFiles(listOf(file))
    }

    internal fun shareFiles(files: List<XFile>) {
        val r = runCatching { OpenFiles.share(requireContext(), files) }
        if (r.isFailure) toast(getString(R.string.open_no_app))
    }

    // ---- Actions (called by MainActivity's side action column) ----

    fun actionShareFiles() {
        val files = selectionOrCurrent(readOnly = true)
        if (canShareFiles(files)) shareFiles(files)
    }

    internal fun canShareFiles(files: List<XFile>): Boolean =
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
        if (mapMode) treemap.exitTreemap()
        pendingScrollToCurrent = true
        if (focus != null && viewModel.revealViewedFile(focus)) return
        viewModel.revealPath(target, focus)
    }

    private fun openExpandableRow(node: PaneViewModel.FileNode, keepOpen: Boolean = false, reveal: Boolean = false) {
        if (!keepOpen && DefaultApps.launchSaved(requireContext(), node.file)) return
        if (reveal) {
            if (mapMode) treemap.exitTreemap()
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
                if (mapMode) treemap.exitTreemap()
                pendingScrollToCurrent = true
                viewModel.mountPinnedArchive(file)
            }
        } else {
            opener.open(file, indexNode ?: row, revealImageOnReturn = indexNode != null, fromIndex = true)
        }
    }

    /** Mount an externally opened file at the top of the tree and scroll to it. */
    internal fun mountFile(file: XFile, openAs: OpenType?, parent: XFile?) {
        if (mapMode) treemap.exitTreemap()
        pendingScrollToCurrent = true
        if (openAs == null) viewModel.mountExternal(file)
        else viewModel.mountTypedFile(file, openAs, parent)
    }

    /** A terminal session's directory, pinned on top until the user goes back (see [PaneViewModel.mountLocated]). */
    fun mountLocated(dir: XFile, label: String?) {
        if (mapMode) treemap.exitTreemap()
        pendingScrollToCurrent = true
        viewModel.mountLocated(dir, label)
    }

    /** Show a directory from the other pane as an independent top-level tree entry. */
    fun mountPinnedDirectory(dir: XFile, label: String?, focus: XFile? = null) {
        if (mapMode) treemap.exitTreemap()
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
        if (mapMode) treemap.exitTreemap()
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

    internal val treemap = PaneTreemap(this, { _b }, ::setPathText, ::updateSelectionCount) {
        render(viewModel.state.value)
    }
    private val mapMode get() = treemap.mapMode
    fun actionTreemap() = treemap.actionTreemap()
    internal fun clearMapSelection() = treemap.clearMapSelection()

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
        if (mapMode) treemap.exitTreemap()
        if (viewModel.sortingItems) finishInlineSorting()
        viewModel.beginDestinationBrowsing()
    }

    internal fun finishDestinationSelection() {
        if (!viewModel.browsingDestination) return
        pendingScrollToCurrent = true
        viewModel.endDestinationBrowsing()
    }

    /** Back first finishes inline reordering; in the treemap it goes up or returns to the tree. */
    fun handleBack(): Boolean {
        if (viewModel.sortingItems) {
            finishInlineSorting()
            return true
        }
        return treemap.handleBack()
    }

    fun actionPatternSelection(invert: Boolean = false) {
        if (!isReady() || mapMode || host?.isChoosingDestination() == true) return
        val dir = operationDirectory() ?: return
        val folder = viewModel.patternSelectionRow(adapter.currentList) ?: return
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
            val target = viewModel.patternSelectionRow(adapter.currentList)?.takeIf { it.key == folder.key }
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
    private val searchDialog = PaneSearchDialog(this)

    /** Search the selected index, database/table, or directory when available. */
    fun actionSearch(onUnavailable: () -> Unit = { toast(getString(R.string.msg_pick_dir_first)) }) {
        viewModel.indexSearchTarget()?.let { target ->
            promptIndexSearch(target as? PaneViewModel.FileNode)
            return
        }
        viewModel.sqliteSearchTarget()?.let { database ->
            val query = viewModel.state.value.rows.filterIsInstance<SqliteSearchNode>()
                .firstOrNull { it.owner == database.key }?.query ?: sqlite.lastSqliteQuery
            val selected = viewModel.state.value.let { state -> state.rows.firstOrNull { it.key == state.currentKey } }
            val table = when (selected) {
                is SqliteNode -> selected.state.table.name.takeIf { selected.state.execution == null }
                is SqliteSearchNode -> selected.table
                else -> null
            }
            sqlite.promptSqliteSearch(database, query, table)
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
    internal fun promptSearch(
        dir: XFile,
        initialPattern: String = searchDialog.lastSearchPattern,
        initialFilter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        initialSizeInput: Pair<String, String>? = null,
    ) = searchDialog.show(R.string.action_search, dir, initialPattern, initialFilter, initialSizeInput) { pattern, filter, sizeInput, live ->
        viewModel.startSearch(dir, pattern, forceLive = live, filter = filter, sizeInput = sizeInput)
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
    internal fun promptGoto(rootKey: String, root: XFile?, initialPath: String = "") {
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
                if (mapMode) treemap.exitTreemap()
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
        if (canCreateHere()) fileActions.performNewTextFile(dir)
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
        if (canCreateHere()) fileActions.performNewFolder(dir)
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

    internal val hasBinding get() = _b != null
    internal fun clearCheckedFiles() = adapter.clearSelection()

    /** Prefer the selected map tiles or rows, then fall back to the current node. */

    internal fun selectionOrCurrent(readOnly: Boolean = false): List<XFile> {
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
        return transfer.normalizedSources(when {
            mapMode && treemap.selectionCount > 0 -> treemap.selectedFiles
            // The pane owns checks even while its adapter is being recreated.
            !::adapter.isInitialized -> viewModel.selection.files.values.toList().ifEmpty { listOfNotNull(current) }
            else -> adapter.selectedItems().ifEmpty { listOfNotNull(current) }
        })
    }

    fun actionInfo(secondTab: Boolean = false) {
        if (mapMode && treemap.mapLibrary != null) {
            val file = treemap.infoTarget ?: return
            showIndexInfo(PaneViewModel.FileNode(file, 0, file.isDir, false,
                indexBrowse=true, indexLibrary=treemap.mapLibrary, indexRecords=file.path == "/"))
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
            pattern = !mapMode && viewModel.patternSelectionRow() != null,
            info = if (mapMode) treemap.mapLibrary != null else transfer || viewModel.indexSearchTarget() != null,
        )
    }

    internal fun hasSqliteVirtualSelection(): Boolean = !mapMode && viewModel.hasSqliteVirtualSelection()

    internal fun operationDirectory(): XFile? =
        viewModel.currentDir.takeUnless { hasSqliteVirtualSelection() }

    fun canCreateHere(): Boolean = !viewModel.isIndexBrowsing() && operationDirectory()?.isWritableDir() == true

    internal val fileActions = PaneFileActions(this)
    fun actionDuplicate(immediate: Boolean = false) = fileActions.actionDuplicate(immediate)
    fun actionNumberedRename() = fileActions.actionNumberedRename()
    fun actionRename() = fileActions.actionRename()
    fun actionDelete(skipTrashConfirmation: Boolean = false) = fileActions.actionDelete(skipTrashConfirmation)

    /**
     * This pane's paste target = the green-highlighted current directory. In treemap mode the green frame is invisible,
     * so return null and let the bar prompt to pick a directory — otherwise we'd paste to somewhere the user can't see right now.
     */
    fun clipTarget(): XFile? = if (mapMode) null else operationDirectory()

    /** Paste-target display text (the line on the bar); null when there is no target. */
    fun clipTargetLabel(): String? = clipTarget()?.let { pathLabel(it) }

    internal val transfer = PaneTransfer(this)
    fun pasteFromClipboard() = transfer.pasteFromClipboard()
    fun actionCopy(move: Boolean, immediate: Boolean = false) = transfer.actionCopy(move, immediate)
    internal fun chooseDestination() = transfer.chooseDestination()
    internal fun showDestinationConfirmation() = transfer.showDestinationConfirmation()
    fun showTransferBox() = transfer.showTransferBox()
    fun finishTransfer(s: Transfers.Session) = transfer.finishTransfer(s)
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
    ) = transfer.startTransfer(
        sel, dest, move, plan0, fromClipboard, targetPaths, extraction, destinationFolder, streamingTar, preservePermissions,
    )

    internal val archiveActions = PaneArchiveActions(this)
    fun actionCompress(immediate: Boolean = false) = archiveActions.actionCompress(immediate)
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
    ) = archiveActions.startCompress(
        sel, dest, name, format, move, plan0, password, level, hideNames, targetPaths,
    )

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
                toast(err ?: getString(R.string.info_failed))
            }
        }
    }

    // ---- Long-press context menu ----

    internal val sqlite = PaneSqliteActions(this, { adapter.currentList }) { pendingSqliteQueryScroll = it }
    internal val fileMenu = PaneFileMenu(this, { adapter }) { pendingSelectionInfoScroll = true }

    private fun onLongClick(node: PaneViewModel.Node) {
        when (node) {
            is SqliteQueryNode -> sqlite.sqliteQueryMenu(node)
            is SqliteSearchNode -> sqlite.sqliteSearchMenu(node)
            is SqliteTableNode -> {
                val actions = ArrayList<MenuAct>()
                if (viewModel.canInsertSqliteRow(node)) {
                    actions.item(getString(R.string.sqlite_add_row), R.drawable.ic_add) { sqlite.showNewSqliteRow(node) }
                }
                actions.item(getString(R.string.sqlite_sql_query), R.drawable.ic_terminal) {
                    val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>()
                        .firstOrNull { it.key == node.owner } ?: return@item
                    sqlite.promptSqliteSql(source, table = node.state.table.name)
                }
                actions.item(getString(R.string.sqlite_export_csv), R.drawable.ic_save) { sqlite.exportSqliteCsv(node) }
                actions.item(getString(R.string.action_search), R.drawable.ic_search) {
                    val source = adapter.currentList.filterIsInstance<PaneViewModel.FileNode>()
                        .firstOrNull { it.key == node.owner } ?: return@item
                    sqlite.promptSqliteSearch(source, node.state.query ?: sqlite.lastSqliteQuery, node.state.table.name)
                }
                actions.item(getString(R.string.file_info), R.drawable.ic_info) {
                    viewModel.sqliteCommand(node, SqliteCommand.PROPERTIES)
                }
                actions.item(getString(R.string.action_refresh), R.drawable.ic_refresh) {
                    viewModel.sqliteCommand(node, SqliteCommand.REFRESH)
                }
                showActionMenu(requireContext(), node.state.table.name, actions)
            }
            is PaneViewModel.FileNode -> if(node.indexBrowse) indexNodeMenu(node) else fileMenu.longClickFile(node)
            is PaneViewModel.ServerNode -> serverMenu(node)
            is PaneViewModel.FavoriteNode -> favoriteMenu(node)
            is PaneViewModel.GroupNode -> groupMenu(node)
            is PaneViewModel.WebsiteNode -> WebsiteDialogs.menu(requireContext(), node.site)
            is PaneViewModel.CompareNode -> compareFavMenu(node)
            is PaneViewModel.SearchNode -> searchNodeMenu(node)
            else -> Unit
        }
    }

    internal fun indexNodeMenu(node: PaneViewModel.FileNode?) {
        showIndexMenu(node, mapMode,
            search = { promptIndexSearch(node) },
            usage = { treemap.enterTreemap(it.file, library = it.indexLibrary) },
            slideshow = opener::startSlideshow,
            copy = { transfer.performCopy(listOf(it), move = false) },
            compress = { archiveActions.performCompressFromMenu(listOf(it), it) },
        )
    }

    private fun promptIndexSearch(
        node: PaneViewModel.FileNode?,
        initialPattern: String = searchDialog.lastSearchPattern,
        initialFilter: com.twig.app.index.IndexFilter = com.twig.app.index.IndexFilter(),
        initialSizeInput: Pair<String, String>? = null,
    ) {
        val title = if (node == null) R.string.index_search_all else R.string.action_search
        searchDialog.show(title, null, initialPattern, initialFilter, initialSizeInput) { pattern, filter, sizeInput, _ ->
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
    internal fun noteSourceDirs(files: List<XFile>) {
        files.distinctBy { it.scheme to it.parentPath }.forEach { file ->
            viewModel.noteChangedIn(XFile(file.scheme, file.parentPath, isDir = true))
        }
    }

    internal fun MutableList<MenuAct>.entryItem(
        item: EntryMenuItem,
        label: String = getString(item.label),
        tint: Int = R.color.menu_icon,
        run: () -> Unit,
    ) {
        add(MenuAct(label, item.icon, tint, entryItem = item, run = run))
    }

    internal fun showEntryMenu(file: XFile, title: String, actions: List<MenuAct>, onSelected: (() -> Unit)? = null) {
        val context = requireContext()
        val visible = entryMenuActions(context, file.isDir, actions)
        if (visible.isEmpty()) {
            toast(getString(R.string.entry_menu_empty))
        } else {
            showActionMenu(context, title, visible, onSelected)
        }
    }

    /** Force-regenerate thumbnails (batchable): clear each item's in-memory / disk cache and failure marker (directories also recurse into all sub-items),
     * then rebind the whole screen so the list fetches fresh images. Directory traversal can hit network I/O,
     * so it runs asynchronously and refreshes the list once everything completes.
     *
     * ★ **The selected directories themselves need clearing too**: media-server shows/seasons/albums/photo-albums/collections/libraries are all
     * directories, and their covers hang on the directory row. First clear them synchronously (purely local cache removal, no network),
     * then refresh the list immediately so that row's cover swaps right away — otherwise the big library recursion takes dozens of seconds and
     * it looks like "tapping did nothing" in the meantime. */
    internal fun refreshThumb(targets: List<XFile>) {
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
                commandDialog.show(null, "file", file.path, getString(R.string.terminal_local), com.twig.app.RemoteCmd.TARGET_LOCAL)
                return
            }
            val conn = when (node) {
                is PaneViewModel.ServerNode -> node.conn
                else -> file?.let { viewModel.connOf(it.scheme) }
            } ?: return
            if (conn.type != "sftp") return
            val dir = file?.takeIf { it.isDir }?.let { Connections.shellPath(it.scheme, it.path) }.orEmpty()
            commandDialog.show(conn, file?.scheme, dir, getString(R.string.cmd_title_server, conn.shortLabel()))
        } else if (node is PaneViewModel.WebsiteNode) {
            deliverShortcut(WebsiteDialogs.shortcut(requireContext(), node.site))
        } else if (file != null) {
            if (file.isDir) pinFileShortcut(file) else pinFileOpenShortcut(file)
        }
    }

    /** Standalone home-screen shortcut: directory → expand to itself (and its contents); file → expand parent and scroll to that file's row. */
    internal fun pinFileShortcut(file: XFile) {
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
    internal fun pinFileOpenShortcut(file: XFile) {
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
    internal fun revealInSibling(dir: XFile) {
        val sib = host?.siblingOf(this) ?: return
        sib.reveal(dir)
        host?.focusPane(sib)
    }

    // ---- Remote command / command shortcut ----

    internal val commandDialog = PaneCommandDialog(this, ::deliverShortcut)

    // ---- Utilities ----

    internal fun toast(msg: String) =
        Toast.makeText(requireContext(), msg.ifBlank { getString(R.string.err_failed) }, Toast.LENGTH_SHORT).show()

    override fun onPause() {
        super.onPause()
        if (!viewModel.browsingDestination && Prefs.rememberLocation(requireContext())) {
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
        treemap.destroyView()
        sqlite.destroyView()
        renderedPath = null
        pathSegmentTouch = null
        treeIndentation?.dispose()
        treeIndentation = null
        com.twig.app.WebsiteStore.preferences(requireContext()).unregisterOnSharedPreferenceChangeListener(websiteListener)
        Prefs.defaultAppPreferences(requireContext()).unregisterOnSharedPreferenceChangeListener(defaultAppListener)
        super.onDestroyView()
        transfer.detach() // The transfer itself isn't affected — just no one's watching anymore (the notification is still there).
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
