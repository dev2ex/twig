package com.twig.app.ui.pane

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.Rect
import android.graphics.Outline
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.LeadingMarginSpan
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.TouchDelegate
import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.AdapterListUpdateCallback
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.AppDetails
import com.twig.app.FileInfo
import com.twig.app.FileSniff
import com.twig.app.GitFileSystem
import com.twig.app.OpenFiles
import com.twig.app.PlaybackStore
import com.twig.app.AppTheme
import com.twig.app.Prefs
import com.twig.app.Format
import com.twig.app.R
import com.twig.app.favoriteDisplayName
import com.twig.app.favoriteFullPath
import com.twig.app.databinding.ItemFileBinding
import com.twig.app.databinding.ItemInfoCardBinding
import com.twig.app.databinding.ItemSqliteDataBinding
import com.twig.app.databinding.ItemThumbCellBinding
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.core.UnixPermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.twig.app.ui.DefaultApps
import com.twig.app.ui.FileIcons
import com.twig.app.ui.InfoCardLayout
import com.twig.app.ui.InfoCardTabs
import com.twig.app.ui.LinkTargets
import com.twig.app.ui.Thumbs
import com.twig.app.ui.UnixPropertyEditor
import com.twig.app.ui.pane.SqliteCommand
import com.twig.app.ui.pane.SqliteDataNode
import com.twig.app.ui.sqlite.SqliteHighlight
import com.twig.app.ui.pane.SqliteInfoNode
import com.twig.app.ui.sqlite.SqliteInfoView
import com.twig.app.ui.pane.SqliteNode
import com.twig.app.ui.pane.SqliteQueryNode
import com.twig.app.ui.pane.SqliteSearchNode
import com.twig.app.ui.pane.SqliteTableNode
import com.twig.app.ui.website.WebsiteIcons
import com.twig.app.ui.index.label

/**
 * The whole tree's adapter (files / directories / storages / groups / servers / action rows),
 * X-plore-style compact rows + right-side grey checkboxes for multi-select. Row height scales
 * with the [density] three-level setting; font size scales with [textSize] (the two are
 * independent). The current directory is highlighted with a border.
 *
 * Grid view ([gridMode], independent of the thumbnails toggle):
 * - 0: tree-style list; 1/2: eligible files render as grid cells (media-only / all files),
 *   directories and expandable items (archives) still take a full row, tree expansion logic
 *   is unchanged. Websites use cells only in all-files mode.
 * - 3: compact tree-style list with icon-sized thumbnails and the selected sort order.
 * Thumbnails (when [thumbs] is on): the tree-row icon is replaced with a larger thumbnail;
 * compact rows keep the regular icon size; grid cells are filled with thumbnails.
 * When off, rows and cells show only the type icon.
 */
class FileAdapter(
    private val density: Int,
    private val onClick: (PaneViewModel.Node) -> Unit,
    private val onLongClick: (PaneViewModel.Node) -> Unit,
    private val onSelectionChanged: () -> Unit,
    private val onInfoTab: (PaneViewModel.InfoNode, Int) -> Unit,
    private val onInfoHash: (PaneViewModel.InfoNode) -> Unit,
    private val thumbs: Boolean = false,
    var gridMode: Int = 0,
    private val gridNames: Boolean = true,
    /** Text size tier (0/1/2), independent of [density]; defaults to follow row height, see `Prefs.textSize`. */
    private val textSize: Int = density,
    private val onInfo: (PaneViewModel.FileNode) -> Unit = {},
    private val onInfoLongClick: (PaneViewModel.FileNode) -> Unit = {},
    private val onRemoveExif: (XFile) -> Unit = {},
    private val onDefaultApp: (PaneViewModel.InfoNode) -> Unit = {},
    private val propertiesScope: CoroutineScope? = null,
    /** External multi-file picking always selects rows, regardless of the normal selection preference. */
    private val selectFilesByRow: Boolean = false,
    private val selection: PaneSelection = PaneSelection(),
    private val onSqliteCommand: (SqliteNode, SqliteCommand) -> Unit = { _, _ -> },
    private val onSqliteFocus: (SqliteDataNode) -> Unit = {},
    private val onSqlitePage: (SqliteDataNode, Int) -> Unit = { _, _ -> },
    private val onSqliteFilter: (SqliteDataNode, Int) -> Unit = { _, _ -> },
    private val onSqliteSort: (SqliteDataNode, Int) -> Unit = { _, _ -> },
    private val onSqliteCell: (SqliteDataNode, Int, Int) -> Unit = { _, _, _ -> },
    /**
     * Tap on the row's type icon. Defaults to [onClick]; the file tree routes it to
     * the "keep this branch" gesture (see `PaneViewModel.toggleKeepingOpen`) — the
     * branch it opens survives the accordion.
     */
    private val onIconClick: ((PaneViewModel.Node) -> Unit)? = null,
    private val onEditUnixField: (PaneViewModel.InfoNode, FileInfo.UnixField, Long) -> Unit = { _, _, _ -> },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    var currentList: List<PaneViewModel.Node> = emptyList()
        private set
    private var listGeneration = 0
    private val listUpdates = AdapterListUpdateCallback(this)

    override fun getItemCount(): Int = currentList.size
    private fun getItem(position: Int) = currentList[position]

    fun submitList(
        rows: List<PaneViewModel.Node>?,
        beforeCommit: (() -> Unit)? = null,
        onCommitted: (() -> Unit)? = null,
    ) {
        val previous = currentList
        val next = rows ?: emptyList()
        val generation = ++listGeneration
        if (previous === next) {
            onCommitted?.invoke()
            return
        }
        fun commit(dispatch: () -> Unit) {
            beforeCommit?.invoke()
            currentList = next
            dispatch()
            reconcileSelection(next)
            onCommitted?.invoke()
        }
        if (previous.isEmpty()) {
            commit { notifyItemRangeInserted(0, next.size) }
        } else if (next.isEmpty()) {
            commit { notifyItemRangeRemoved(0, previous.size) }
        } else {
            listExecutor.execute {
                val ordered = OrderedRowUpdates.calculate(previous, next)
                val diff = if (ordered == null) DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize() = previous.size
                    override fun getNewListSize() = next.size
                    override fun areItemsTheSame(old: Int, new: Int) = previous[old].key == next[new].key
                    override fun areContentsTheSame(old: Int, new: Int) = previous[old] == next[new]
                }) else null
                mainHandler.post {
                    if (generation == listGeneration) commit {
                        if (ordered != null) ordered.dispatchTo(listUpdates)
                        else diff!!.dispatchUpdatesTo(listUpdates)
                    }
                }
            }
        }
    }


    var onItemDrag: ((RecyclerView.ViewHolder) -> Unit)? = null

    private val rowH = intArrayOf(36, 44, 54)[density]
    private val iconDp = rowIconDp(density)
    private val thumbDp = intArrayOf(40, 48, 56)[density]

    private val nameSp = floatArrayOf(12.5f, 14f, 15.5f)[textSize]
    private fun bindMetadataIcon(view: android.widget.TextView, res: Int, tint: Int, atEnd: Boolean = false) {
        val drawable = ContextCompat.getDrawable(view.context, res)!!.mutate()
        drawable.setTint(tint)
        val edge = (view.textSize * 1.2f).toInt().coerceAtLeast(1)
        drawable.setBounds(0, 0, edge, edge)
        if (atEnd) view.setCompoundDrawablesRelative(null, null, drawable, null)
        else view.setCompoundDrawablesRelative(drawable, null, null, null)
        view.compoundDrawablePadding = (view.textSize * 0.25f).toInt()
    }

    private val metaSp = floatArrayOf(10f, 11f, 12f)[textSize]

    /** Image edge length (px) for grid cells, back-filled by PaneFragment based on pane width / column count. */
    var cellPx = 0

    internal var indentOffset = 0f

    /** Change only geometry: selection, thumbnails and count subscriptions keep their bound state. */
    internal fun applyIndentation(holder: RecyclerView.ViewHolder, node: PaneViewModel.Node) {
        val row = holder.itemView
        val dp = row.resources.displayMetrics.density
        if (holder is VH) {
            val content = row.findViewById<View>(R.id.row_content)
            val start = ((2 + (node.depth - indentOffset).coerceAtLeast(0f) * 14) * dp).toInt()
            if (content.paddingStart != start) content.setPaddingRelative(start, 0, 0, 0)
        } else if (holder is InfoVH || holder is SqliteInfoVH) {
            val tabs = row.findViewById<View>(R.id.tab_bar)
            val params = tabs.layoutParams as ViewGroup.MarginLayoutParams
            val start = ((16 + (node.depth - 1 - indentOffset).coerceAtLeast(0f) * 14) * dp).toInt()
            if (params.marginStart != start) {
                params.marginStart = start
                tabs.layoutParams = params
            }
        }
        // Grid cells already fill the available width and have no tree indentation.
    }

    /** One small snapshot per adapter/resume, never JSON parsing or network I/O per row. */
    private var playbackProgress: Map<String, Float>? = null

    private fun playbackSnapshot(ctx: Context): Map<String, Float> =
        if (!thumbs || !Prefs.thumbsPlaybackProgress(ctx) || !Prefs.resumePlayback(ctx)) emptyMap()
        else PlaybackStore.all(ctx).filter { it.posMs > 0 && it.durMs > it.posMs }
            .associate { it.key to (it.posMs.toDouble() / it.durMs).toFloat() }

    private fun videoFile(file: XFile): Boolean = OpenFiles.isVideo(
        FileSniff.cached(file)?.let { FileSniff.typedTwin(file, it) } ?: file,
    )

    private fun playbackFraction(ctx: Context, file: XFile): Float {
        if (!thumbs || !videoFile(file)) return 0f
        val snapshot = playbackProgress ?: playbackSnapshot(ctx).also { playbackProgress = it }
        return snapshot[PlaybackStore.keyOf(file)] ?: 0f
    }

    /** Progress-only payloads preserve loaded images and the thumbnail's measured shape. */
    fun refreshPlaybackProgress(ctx: Context) {
        val previous = playbackProgress.orEmpty()
        val next = playbackSnapshot(ctx)
        playbackProgress = next
        if (previous == next) return
        currentList.forEachIndexed { index, node ->
            val file = (node as? PaneViewModel.FileNode)?.file ?: return@forEachIndexed
            if (videoFile(file)) {
                val key = PlaybackStore.keyOf(file)
                if (previous[key] != next[key]) notifyItemChanged(index, PAYLOAD_PLAYBACK_PROGRESS)
            }
        }
    }

    /** Whether this position renders as a grid cell (spanSize check for GridLayoutManager). */
    fun isCellAt(position: Int): Boolean =
        position in currentList.indices && isCell(currentList[position])

    /** Whether this position is a plain full row (neither grid cell nor info card); used by divider logic. */
    fun isPlainRowAt(position: Int): Boolean =
        position in currentList.indices &&
            currentList[position] !is PaneViewModel.InfoNode &&
            currentList[position] !is SqliteDataNode && currentList[position] !is SqliteInfoNode && !isCell(currentList[position])

    private fun isCell(n: PaneViewModel.Node): Boolean = when (n) {
        is PaneViewModel.WebsiteNode -> gridMode == 2 && !n.reordering
        is PaneViewModel.FileNode -> (if (n.gridMode >= 0) n.gridMode else gridMode).let { mode ->
            mode in 1..2 && n.label == null && !n.file.isDir && !n.expandable &&
                !n.file.scheme.startsWith("git") && (mode == 2 || Thumbs.canThumb(n.file))
        }
        else -> false
    }

    /** Key of the most recently selected node (synced from State by PaneFragment); used to position the highlight frame. */
    var currentKey: String? = null

    // Bulk selections retain a predictable fallback anchor.
    private val selected get() = selection.keys
    private fun selectionKey(node: PaneViewModel.FileNode): String = PaneViewModel.fileKey(node.file)
    private class RangeRow(val key: String, val searchGroupKey: String?) {
        fun matches(node: PaneViewModel.Node): Boolean =
            node is PaneViewModel.FileNode && node.key == key && node.searchGroupKey == searchGroupKey
    }
    private fun rangeRow(node: PaneViewModel.FileNode) = RangeRow(node.key, node.searchGroupKey)

    private var rangeAnchor: RangeRow? = null
    private var rangeSelect = true

    private fun resetRangeAnchor() {
        rangeAnchor = currentList.filterIsInstance<PaneViewModel.FileNode>().lastOrNull { selectionKey(it) in selected }?.let(::rangeRow)
        rangeSelect = true
    }
    fun selectedItems(): List<XFile> {
        if (selected.isEmpty()) return emptyList()
        val visible = currentList.filterIsInstance<PaneViewModel.FileNode>()
            .filter { selectionKey(it) in selected }.map { it.file }.distinctBy { PaneViewModel.fileKey(it) }
        val live = visible.mapTo(HashSet()) { PaneViewModel.fileKey(it) }
        return visible + selection.files.filterKeys { it in selected && it !in live }.values
    }

    fun isSelected(node: PaneViewModel.FileNode): Boolean = selected.contains(selectionKey(node))

    /** Read selection state at click time: selection payloads deliberately keep listeners intact. */
    private fun clickFileRow(node: PaneViewModel.FileNode, ctx: Context) {
        val selectByRow = if (selectFilesByRow) !node.file.isDir
            else selected.isNotEmpty() && Prefs.tapRowToSelect(ctx)
        if (node.label == null && selectByRow) toggleSelection(node)
        else onClick(node)
    }

    fun clearSelection() {
        rangeAnchor = null
        rangeSelect = true
        if (selected.isEmpty()) return
        selected.clear()
        refreshSelection()
        onSelectionChanged()
    }

    /**
     * Three-state cycle for the check button (only for "expanded directories"):
     * ① select the parent directory itself → ② switch to selecting the expanded direct children
     * (excluding the parent) → ③ clear this branch’s selections.
     * Unexpanded directories / files keep the normal toggle behaviour.
     */
    fun cycleSelection(node: PaneViewModel.FileNode) {
        if (!(node.file.isDir && node.expanded)) return toggleSelection(node)
        val kids = directChildren(node)
        if (kids.isEmpty()) return toggleSelection(node)
        val parentSelected = selected.contains(selectionKey(node))
        val kidsAllSelected = kids.all { selected.contains(selectionKey(it)) }
        when {
            parentSelected -> { // ② parent → children
                selected.remove(selectionKey(node))
                kids.forEach { selected.add(selectionKey(it)) }
            }
            kidsAllSelected -> { // ③ children → clear this branch
                kids.forEach { selected.remove(selectionKey(it)) }
            }
            else -> { // ① none → parent directory
                kids.forEach { selected.remove(selectionKey(it)) }
                selected.add(selectionKey(node))
            }
        }
        resetRangeAnchor()
        refreshSelection()
        onSelectionChanged()
    }

    /** Direct children (depth+1) file nodes below this node — not limited to [PaneViewModel.FileNode] itself;
     *  also used to fetch the result list below a search virtual directory ([PaneViewModel.SearchNode] uses the
     *  same key/depth positioning). */
    private fun directChildren(node: PaneViewModel.Node): List<PaneViewModel.FileNode> {
        val list = currentList
        val i = list.indexOfFirst { it === node }.takeIf { it >= 0 } ?: list.indexOfFirst { it.key == node.key }
        if (i < 0) return emptyList()
        val res = ArrayList<PaneViewModel.FileNode>()
        var j = i + 1
        while (j < list.size && list[j].depth > node.depth) {
            val n = list[j]
            if (n.depth == node.depth + 1 && n is PaneViewModel.FileNode) res.add(n)
            j++
        }
        return res
    }

    /** Whether this node has selectable direct children (the "Select all" entry under search results / favorites uses this to decide whether to show). */
    fun hasChildren(node: PaneViewModel.Node): Boolean = directChildren(node).isNotEmpty()

    /** Toggle only this virtual directory’s direct children, preserving checks in other branches. */
    fun toggleChildrenSelection(node: PaneViewModel.Node) {
        val kids = directChildren(node)
        if (kids.isEmpty()) return
        val allSelected = kids.all { selected.contains(selectionKey(it)) }
        if (allSelected) kids.forEach { selected.remove(selectionKey(it)) }
        else kids.forEach { selected.add(selectionKey(it)) }
        resetRangeAnchor()
        refreshSelection()
        onSelectionChanged()
    }

    /** Apply one selection change to matching direct children and publish it in one update. */
    internal fun changeChildSelection(
        folder: PaneViewModel.Node,
        scheme: String,
        matches: (XFile) -> Boolean,
        checked: (Boolean) -> Boolean,
    ): Int {
        val seen = HashSet<String>()
        var changed = false
        for (node in directChildren(folder)) {
            val file = node.file
            if (file.scheme != scheme || node.label != null || !matches(file)) continue
            val key = selectionKey(node)
            if (!seen.add(key)) continue
            val wasChecked = key in selected
            val nowChecked = checked(wasChecked)
            if (nowChecked == wasChecked) continue
            if (nowChecked) selected.add(key) else selected.remove(key)
            changed = true
        }
        if (changed) {
            resetRangeAnchor()
            refreshSelection()
            onSelectionChanged()
        }
        return seen.size
    }

    /** Replace all checks, including entries returned by the image viewer. */
    fun setSelection(files: List<XFile>) {
        selected.clear()
        files.forEach { selected.add(PaneViewModel.fileKey(it)) }
        files.forEach { selection.files[PaneViewModel.fileKey(it)] = it }
        resetRangeAnchor()
        refreshSelection()
        onSelectionChanged()
    }

    /** Toggle one source without changing checks in other directories. */
    fun toggleSelection(node: PaneViewModel.FileNode) {
        val key = selectionKey(node)
        selection.files[key] = node.file
        if (!selected.add(key)) selected.remove(key)
        rangeAnchor = rangeRow(node)
        rangeSelect = isSelected(node)
        refreshSelection()
        onSelectionChanged()
    }

    /** Repeat the last check/uncheck action across displayed siblings or one search group, including both endpoints. */
    fun selectRangeTo(node: PaneViewModel.FileNode): Boolean {
        if (node.label != null || (selectFilesByRow && node.file.isDir)) return false
        val anchorKey = rangeAnchor ?: return false
        val rows = currentList
        val start = rows.indexOfFirst(anchorKey::matches)
        val endpoint = rangeRow(node)
        val end = rows.indexOfFirst(endpoint::matches)
        val anchor = rows.getOrNull(start) as? PaneViewModel.FileNode ?: return false
        val searchGroupKey = node.searchGroupKey
        fun inRangeGroup(row: PaneViewModel.FileNode): Boolean =
            row.depth == node.depth && row.searchGroupKey == searchGroupKey &&
                (searchGroupKey != null || (row.file.scheme == node.file.scheme &&
                    row.file.parentPath == node.file.parentPath))
        if (end < 0 || !inRangeGroup(anchor)) return false
        // Tree identity matters too: a directory can appear under multiple roots or favorites.
        fun treeParent(index: Int): String? = (index - 1 downTo 0)
            .firstOrNull { rows[it].depth < node.depth }?.let { rows[it].key }
        if (searchGroupKey == null && treeParent(start) != treeParent(end)) return false
        for (index in minOf(start, end)..maxOf(start, end)) {
            val sibling = rows[index] as? PaneViewModel.FileNode ?: continue
            if (inRangeGroup(sibling) && sibling.label == null && (!selectFilesByRow || !sibling.file.isDir)) {
                if (rangeSelect) selected.add(selectionKey(sibling)) else selected.remove(selectionKey(sibling))
            }
        }
        // The endpoint becomes the next anchor, including for ranges selected upwards.
        rangeAnchor = rangeRow(node)
        refreshSelection()
        onSelectionChanged()
        return true
    }

    private val appExpanded = HashMap<String, MutableSet<AppDetails.Kind>>()

    /** Folding a branch clears its checks; other visible branches keep their selection. */
    private fun reconcileSelection(currentList: List<PaneViewModel.Node>) {
        appExpanded.keys.retainAll(currentList.filterIsInstance<PaneViewModel.InfoNode>().mapTo(HashSet()) { it.key })
        val files = currentList.filterIsInstance<PaneViewModel.FileNode>()
        val liveKeys = files.mapTo(HashSet()) { selectionKey(it) }
        val changed = selected.retainAll(liveKeys)
        selection.files.keys.retainAll(selected)
        files.forEach {
            if (selectionKey(it) in selected) selection.files[selectionKey(it)] = it.file
        }
        val anchor = rangeAnchor
        if (anchor != null && files.none(anchor::matches)) rangeAnchor = null
        if (changed) onSelectionChanged()
    }

    override fun getItemViewType(position: Int): Int {
        val n = getItem(position)
        return when {
            n is SqliteDataNode -> TYPE_SQLITE_DATA
            n is SqliteInfoNode -> TYPE_SQLITE_INFO
            n is PaneViewModel.InfoNode -> TYPE_INFO
            isCell(n) -> TYPE_CELL
            else -> TYPE_ROW
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_SQLITE_DATA -> SqliteDataVH(ItemSqliteDataBinding.inflate(inflater, parent, false).apply {
                sqliteGrid.layoutParams.height = sqliteViewportHeight(parent, 280)
                sqliteGrid.setBackgroundColor(ContextCompat.getColor(parent.context, R.color.surface))
                sqliteGrid.foreground = ContextCompat.getDrawable(parent.context, R.drawable.sqlite_grid_border)
                // Clip cells independently of the background; only the foreground owns the border.
                sqliteGrid.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height,
                            4 * view.resources.displayMetrics.density)
                    }
                }
                sqliteGrid.clipToOutline = true
            })
            TYPE_SQLITE_INFO -> SqliteInfoVH(SqliteInfoView(parent.context).apply {
                setGridHeight(sqliteViewportHeight(parent, 224))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            TYPE_INFO -> InfoVH(ItemInfoCardBinding.inflate(inflater, parent, false))
            TYPE_CELL -> CellVH(ItemThumbCellBinding.inflate(inflater, parent, false))
            else -> VH(ItemFileBinding.inflate(inflater, parent, false))
        }
    }

    private fun sqliteViewportHeight(parent: ViewGroup, maxDp: Int): Int {
        val dp = parent.resources.displayMetrics.density
        // Leave part of a short landscape pane outside the grid, so the user can leave
        // a million-row table without scrolling its data all the way to an edge.
        return if (parent.height > 0) (parent.height * 0.55f).toInt()
            .coerceIn((72 * dp).toInt(), (maxDp * dp).toInt()) else (maxDp * dp).toInt()
    }

    private inner class SqliteDataVH(private val binding: ItemSqliteDataBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(node: SqliteDataNode) = binding.sqliteGrid.bind(node,
            load = { onSqlitePage(node, it) },
            cell = { row, column -> onSqliteCell(node, row, column) },
            header = { onSqliteSort(node, it) },
            filter = { onSqliteFilter(node, it) },
            focus = { onSqliteFocus(node) },
        )
        fun release() = binding.sqliteGrid.release()
    }
    private inner class SqliteInfoVH(private val card: SqliteInfoView) : RecyclerView.ViewHolder(card) {
        fun bind(node: SqliteInfoNode) = card.bind(node, metaSp + 1f) { onSqliteCommand(node, it) }
    }

    private val attachedCountRows = HashSet<VH>()
    private var directoryCountsActive = true

    fun keepExifPreview(file: XFile) {
        attachedCountRows.forEach { it.keepExifPreview(file) }
    }

    fun setDirectoryCountsActive(active: Boolean) {
        if (directoryCountsActive == active) return
        directoryCountsActive = active
        attachedCountRows.forEach { holder ->
            if (active) holder.refreshDirectoryCounts() else holder.releaseDirectoryCounts()
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is VH) {
            attachedCountRows.add(holder)
            holder.refreshDirectoryCounts()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is VH) {
            attachedCountRows.remove(holder)
            holder.releaseDirectoryCounts()
        }
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is SqliteDataVH) holder.release()
        if (holder is SqliteInfoVH) (holder.itemView as SqliteInfoView).release()
        if (holder is InfoVH) holder.release()
        (holder.itemView as? InfoCardLayout)?.resetPage()
        if (holder is VH) {
            attachedCountRows.remove(holder)
            holder.releaseDirectoryCounts()
        }
        holder.itemView.findViewById<View>(R.id.meta)?.setTag(R.id.size_probe, null)
        holder.itemView.findViewById<android.widget.TextView>(R.id.sub)?.let(LinkTargets::clear)
        holder.itemView.findViewById<android.widget.TextView>(R.id.link_target)?.let(LinkTargets::clear)
        super.onViewRecycled(holder)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is SqliteDataVH -> holder.bind(getItem(position) as SqliteDataNode)
            is SqliteInfoVH -> holder.bind(getItem(position) as SqliteInfoNode)
            is VH -> holder.bind(getItem(position), position)
            is InfoVH -> holder.bind(getItem(position) as PaneViewModel.InfoNode)
            is CellVH -> holder.bind(getItem(position))
        }
        applyIndentation(holder, getItem(position))
    }

    /**
     * Selection-state changes only use partial refresh ([PAYLOAD_SELECTION]), not a full row rebind —
     * rebinding a tree-style thumbnail row first resets the icon frame to square and the image back
     * to the type icon, then on the next frame ([Thumbs.fillAspect]'s post) stretches the height
     * back to the original aspect ratio; to the eye it looks like the entire list flickers with each tick.
     */
    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isNotEmpty() && payloads.all {
                it === PAYLOAD_APP_ICON || it === PAYLOAD_SELECTION || it === PAYLOAD_PLAYBACK_PROGRESS
            }) {
            val node = getItem(position)
            if (payloads.any { it === PAYLOAD_SELECTION }) {
                when (holder) {
                    is VH -> holder.bindSelection(node)
                    is CellVH -> (node as? PaneViewModel.FileNode)?.let { holder.bindSelection(it) }
                }
            }
            if (node is PaneViewModel.FileNode) {
                if (payloads.any { it === PAYLOAD_APP_ICON }) when (holder) {
                    is VH -> holder.bindDefaultAppIcon(node)
                    is CellVH -> holder.bindDefaultAppIcon(node)
                }
                if (payloads.any { it === PAYLOAD_PLAYBACK_PROGRESS }) when (holder) {
                    is VH -> holder.bindPlaybackProgress(node)
                    is CellVH -> holder.bindPlaybackProgress(node)
                }
            }
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    /**
     * For [FileIcons.bind]: once a bind-time sniff has typed [file] (see FileSniff), rebind its
     * row if that type gets a thumbnail — the thumbnail frame is laid out in bind, so setting
     * the icon alone would leave it at icon size.
     */
    private fun onTyped(holder: RecyclerView.ViewHolder, file: XFile): (() -> Unit)? =
        if (!thumbs) null else {
            {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && Thumbs.canThumb(file)) notifyItemChanged(pos)
            }
        }

    private fun refreshSelection() {
        currentList.filterIsInstance<PaneViewModel.FileNode>().forEach {
            if (selectionKey(it) in selected) selection.files[selectionKey(it)] = it.file
        }
        selection.files.keys.retainAll(selected)
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION)
    }

    /** Rebind the icon slot after an opener changes, preserving row geometry and thumbnails. */
    internal fun refreshDefaultAppIcons(key: String) {
        currentList.forEachIndexed { index, node ->
            if (node !is PaneViewModel.FileNode || node.label != null) return@forEachIndexed
            val file = node.file
            if (!file.isDir && DefaultApps.key(file) == key) notifyItemChanged(index, PAYLOAD_APP_ICON)
        }
    }

    internal fun refreshDefaultAppProperties(key: String) {
        currentList.forEachIndexed { index, node ->
            if (node is PaneViewModel.InfoNode && !node.selection && DefaultApps.key(node.file) == key &&
                DefaultApps.supports(node.file)
            ) notifyItemChanged(index)
        }
    }

    /** Checkbox selected-state colours: solid brand colour when selected, grey and translucent when not
     * (the checkbox in cells has a darker background, give alpha separately). */
    private fun tintCheck(v: ImageView, on: Boolean, offAlpha: Float = IDLE_CHECK_ALPHA) {
        v.setColorFilter(
            ContextCompat.getColor(v.context, if (on) R.color.action_text else R.color.text_secondary),
        )
        v.alpha = if (on) 1f else offAlpha
    }

    /** A gesture starting outside the button must not click the row if it ends inside its touch bounds. */
    @android.annotation.SuppressLint("ClickableViewAccessibility") // Cancels a row click; the button owns normal/accessibility clicks.
    private fun guardButtonClicks(row: ViewGroup, vararg buttons: View, receiver: View = row) {
        val bounds = Rect()
        val origin = Rect()
        receiver.setOnTouchListener { view, event ->
            if (event.actionMasked != MotionEvent.ACTION_UP) return@setOnTouchListener false
            origin.set(0, 0, 0, 0)
            if (receiver !== row) row.offsetDescendantRectToMyCoords(receiver, origin)
            val inside = buttons.any { button ->
                if (button.visibility != View.VISIBLE || !button.isClickable) false else {
                    button.getDrawingRect(bounds)
                    row.offsetDescendantRectToMyCoords(button, bounds)
                    bounds.contains((event.x + origin.left).toInt(), (event.y + origin.top).toInt())
                }
            }
            if (inside) {
                val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                try { view.onTouchEvent(cancel) } finally { cancel.recycle() }
                true
            } else false
        }
    }

    private fun rowName(ctx: Context, node: PaneViewModel.FileNode): String =
        node.label ?: if (node.indexBrowse) node.file.name else FileIcons.displayName(ctx, node.file)

    /** Grid cell: square thumbnail + corner grey checkbox, file name is toggleable. Indentation is omitted; the parent is the directory row above. */
    inner class CellVH(private val b: ItemThumbCellBinding) : RecyclerView.ViewHolder(b.root) {
        fun bindDefaultAppIcon(node: PaneViewModel.FileNode) {
            if (!node.indexBrowse) FileIcons.bind(b.thumb, node.file, useSavedDefault = true)
        }
        fun bindPlaybackProgress(node: PaneViewModel.FileNode) {
            b.thumb.playbackFraction = playbackFraction(b.root.context, node.file)
        }
        fun bind(node: PaneViewModel.Node) {
            val ctx = b.root.context
            val dpi = ctx.resources.displayMetrics.density
            val edge = if (cellPx > 0) cellPx else (92 * dpi).toInt()
            b.thumbBox.layoutParams = b.thumbBox.layoutParams.apply { height = edge }
            if (gridNames) {
                b.cellName.visibility = View.VISIBLE
                when (node) {
                    is PaneViewModel.WebsiteNode -> {
                        b.cellName.clearMatches()
                        b.cellName.text = node.site.name
                    }
                    is PaneViewModel.FileNode -> b.cellName.bindName(rowName(ctx, node), node.searchTerms)
                    else -> return
                }
                b.cellName.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp + 0.5f)
            } else {
                b.cellName.visibility = View.GONE
            }
            // Placeholder: ordinary type icon centred with inset; once the thumbnail is filled in, it automatically switches to full-cell centerCrop
            LinkTargets.clear(b.linkTarget)
            b.linkTarget.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            b.thumb.resetThumbnail()
            b.thumb.keptOpen = (node as? PaneViewModel.FileNode)?.keptOpen == true
            b.thumb.symbolicLink = (node as? PaneViewModel.FileNode)?.file?.isSymbolicLink == true
            b.thumb.tag = null
            b.thumb.scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = edge / 5
            b.thumb.setPadding(pad, pad, pad, pad)
            if (node is PaneViewModel.WebsiteNode) {
                b.thumb.setOnClickListener(null)
                b.thumb.isClickable = false
                b.thumb.setOnLongClickListener(null)
                b.thumb.setOnTouchListener(null)
                b.thumb.isLongClickable = false
                WebsiteIcons.bind(b.thumb, node.site)
                b.root.isActivated = false
                b.cellCheck.visibility = View.GONE
                b.infoToggle.visibility = View.GONE
                b.cellCheck.setOnClickListener(null)
                b.cellCheck.setOnLongClickListener(null)
                b.infoToggle.setImageResource(R.drawable.ic_info)
            b.infoToggle.setOnClickListener(null)
                b.infoToggle.setOnLongClickListener(null)
                b.root.setOnTouchListener(null)
                b.root.setOnClickListener { onClick(node) }
                b.root.setOnLongClickListener { onLongClick(node); true }
                return
            }
            node as PaneViewModel.FileNode
            if (node.indexBrowse) {
                FileIcons.bindBase(b.thumb, node.file)
                if (thumbs) Thumbs.bind(b.thumb, node.file, indexed = true)
            } else {
                if (gridNames) LinkTargets.bind(b.linkTarget, node.file)
                FileIcons.bind(b.thumb, node.file, onTyped(this, node.file), useSavedDefault = true)
                if (thumbs) Thumbs.bind(b.thumb, node.file)
            }
            bindPlaybackProgress(node)
            b.cellCheck.visibility = View.VISIBLE
            b.infoToggle.visibility = View.VISIBLE

            bindSelection(node)
            b.cellCheck.setOnClickListener { toggleSelection(node) }
            b.cellCheck.setOnLongClickListener { selectRangeTo(node); true }
            b.infoToggle.visibility = View.VISIBLE
            b.infoToggle.setOnClickListener { onInfo(node) }
            b.infoToggle.setOnLongClickListener { onInfoLongClick(node); true }
            b.thumb.setOnClickListener { onClick(node) }
            b.thumb.setOnLongClickListener { onLongClick(node); true }
            guardButtonClicks(b.root, b.infoToggle, b.cellCheck, b.thumb)
            guardButtonClicks(b.root, b.infoToggle, b.cellCheck, receiver = b.thumb)
            b.root.setOnClickListener { clickFileRow(node, ctx) }
            b.root.setOnLongClickListener { onLongClick(node); true }
        }

        fun bindSelection(node: PaneViewModel.FileNode) {
            val isSel = selected.contains(selectionKey(node))
            b.root.isActivated = isSel
            tintCheck(b.cellCheck, isSel, offAlpha = 0.55f)
        }
    }

    /**
     * Info card: one tab per information section + Hash for readable files, Unix last, ✕ to close.
     * The tab title bar is a thin strip that indents along with the tree, with its left edge aligned to
     * the file row's icon (row-start indent 2+depth*14 + chevron 16 + icon margin 2, minus the card's
     * outer margin 4), so it looks like a node in the tree; the content box does not indent and fills
     * left and right.
     */
    inner class InfoVH(private val b: ItemInfoCardBinding) : RecyclerView.ViewHolder(b.root) {
        private var defaultAppJob: Job? = null
        // The pane stays LTR, so use the localized context for the properties alignment.
        private val rtlLocale =
            b.root.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL

        fun release() {
            defaultAppJob?.cancel()
        }


        init {
            // The copy icon at the end of the name / path rows is a ClickableSpan; rely on it to dispatch clicks
            b.infoBody.movementMethod = LinkMovementMethod.getInstance()
            if (rtlLocale) {
                b.infoBody.textAlignment = View.TEXT_ALIGNMENT_VIEW_END
                b.defaultApp.layoutDirection = View.LAYOUT_DIRECTION_RTL
                b.defaultAppValue.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            }
        }

        fun bind(node: PaneViewModel.InfoNode) {
            val tabs = FileInfo.tabs(b.root.context, node.file, node.details, node.selection)
            val count = tabs.size
            val tab = node.tab.coerceIn(0, (count - 1).coerceAtLeast(0))
            b.root.swipeEnabled = count > 1
            b.root.onSwipe = { step ->
                val target = tab + step
                if (target in 0 until count) onInfoTab(node, target)
            }
            val page = tabs.getOrNull(tab)?.title
            b.root.showPage(node.key, page, tab, b.infoContent) { bindContent(node) }
        }

        private fun bindContent(node: PaneViewModel.InfoNode) {
            release()
            val ctx = b.root.context
            val dpi = ctx.resources.displayMetrics.density
            (b.tabBar.layoutParams as LinearLayout.LayoutParams).marginStart =
                ((16 + (node.depth - 1 - indentOffset).coerceAtLeast(0f) * 14) * dpi).toInt()
            b.infoBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp + 1.5f)
            b.infoBody.visibility = View.VISIBLE
            b.btnHash.visibility = View.GONE
            b.indexStatus.visibility = View.GONE
            b.defaultApp.visibility = View.GONE
            b.removeExif.visibility = View.GONE
            b.appGroups.visibility = View.GONE
            b.appGroups.removeAllViews()
            // Persistent spinner for directory stats or the currently selected section's metadata.
            // It overlays the bottom-right of the content box; when spinning, give the text a bit of right padding so it doesn't cover the value on the last line
            val pages = FileInfo.tabs(ctx, node.file, node.details, node.selection)
            val pageSection = pages.getOrNull(node.tab)?.section
            val spinning = node.scanning || pageSection?.let { node.details?.sections?.getOrNull(it)?.loading } == true
            b.scanSpin.visibility = if (spinning) View.VISIBLE else View.GONE
            b.infoBody.setPaddingRelative(
                b.infoBody.paddingStart, b.infoBody.paddingTop,
                ((if (spinning) 32 else 10) * dpi).toInt(), b.infoBody.paddingBottom,
            )

            val d = node.details
            if (d == null || d.sections.isEmpty()) {
                b.tabBar.visibility = View.GONE
                b.infoBody.text = when {
                    d == null -> ctx.getString(R.string.info_loading)
                    else -> d.error ?: ctx.getString(R.string.info_failed)
                }
                return
            }

            val cur = node.tab.coerceIn(0, pages.size - 1)
            buildTabs(node, pages.map { it.title }, cur)
            val sectionIndex = pages[cur].section

            if (sectionIndex == null) {
                when {
                    node.hashing -> b.infoBody.text = ctx.getString(R.string.info_hash_computing)
                    node.hashRows != null -> b.infoBody.text = renderRows(node.hashRows, hashRows = true)
                    else -> { // not yet computed (network file / not triggered yet): require a manual button tap
                        b.infoBody.visibility = View.GONE
                        b.btnHash.visibility = View.VISIBLE
                        b.btnHash.setOnClickListener { onInfoHash(node) }
                    }
                }
            } else {
                // Directory's recursive stats are appended at the end of the "basic" section, updating in real time as scanning progresses
                val stat = node.dirStat
                if (sectionIndex == 0 && stat != null && (node.file.isDir || node.selection)) {
                    val status = stat.label(ctx)
                    b.indexStatus.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
                    b.indexStatus.text = status
                    b.indexStatus.setOnClickListener(null)
                }
                val rows = if (sectionIndex == 0 && stat != null && !node.selection) {
                    d.sections[0].rows + FileInfo.dirStatRows(ctx, stat)
                } else {
                    d.sections[sectionIndex].rows
                }
                val section = d.sections[sectionIndex]
                b.infoBody.text = when {
                    section.loading -> ctx.getString(R.string.info_loading)
                    rows.isEmpty() && section.appGroups.isEmpty() -> ctx.getString(R.string.info_failed)
                    else -> renderRows(rows, section.unixEdits) { field, value -> onEditUnixField(node, field, value) }
                }
                if (sectionIndex == 0 && !node.selection && DefaultApps.supports(node.file)) {
                    bindDefaultApp(node)
                }
                if (section.canRemoveExif && !node.selection) {
                    if (rows.isEmpty()) b.infoBody.visibility = View.GONE
                    b.removeExif.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp + 1.5f)
                    bindMetadataIcon(b.removeExif, R.drawable.ic_delete,
                        ContextCompat.getColor(b.root.context, R.color.menu_icon_danger), atEnd = true)
                    b.removeExif.visibility = View.VISIBLE
                    b.removeExif.setOnClickListener { onRemoveExif(node.file) }
                }
                if (section.appGroups.isNotEmpty()) renderAppGroups(node, section.appGroups)
            }
        }

        private fun bindDefaultApp(node: PaneViewModel.InfoNode) {
            val ctx = b.root.context
            val kind = DefaultApps.displayedBuiltIn(node)
            val fallbackIcon = ContextCompat.getDrawable(ctx, R.drawable.ic_open_with)
            b.defaultAppChevron.rotation = if (rtlLocale) 180f else 0f
            b.defaultAppLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp + 1.5f)
            b.defaultAppValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp + 1.5f)
            b.defaultAppValue.setText(R.string.info_loading)
            b.defaultAppIcon.setImageDrawable(fallbackIcon)
            b.defaultApp.visibility = View.VISIBLE
            b.defaultApp.setOnClickListener { onDefaultApp(node) }
            fun render(choice: DefaultApps.Choice) {
                b.defaultAppValue.text = choice.label
                b.defaultAppIcon.setImageDrawable(choice.icon ?: fallbackIcon)
            }
            defaultAppJob = propertiesScope?.launch {
                render(withContext(Dispatchers.IO) { DefaultApps.current(ctx, node.file, kind) })
            }
            if (propertiesScope == null) render(DefaultApps.current(ctx, node.file, kind))
        }

        private fun renderAppGroups(node: PaneViewModel.InfoNode, groups: List<AppDetails.Group>) {
            val ctx = b.root.context
            val dpi = ctx.resources.displayMetrics.density
            val expanded = appExpanded.getOrPut(node.key) { HashSet() }
            val actionColor = ContextCompat.getColor(ctx, R.color.primary_text)
            val secondaryColor = ContextCompat.getColor(ctx, R.color.text_secondary)
            val selectable = TypedValue().also {
                ctx.theme.resolveAttribute(androidx.appcompat.R.attr.selectableItemBackground, it, true)
            }.resourceId
            fun textView(text: CharSequence, actionable: Boolean = false) = android.widget.TextView(ctx).apply {
                this.text = text
                if (rtlLocale) textAlignment = View.TEXT_ALIGNMENT_VIEW_END
                setTextSize(TypedValue.COMPLEX_UNIT_PX, b.infoBody.textSize)
                setTextColor(b.infoBody.textColors)
                breakStrategy = b.infoBody.breakStrategy
                hyphenationFrequency = b.infoBody.hyphenationFrequency
                if (actionable) setTextColor(actionColor)
                setPaddingRelative((30 * dpi).toInt(), (3 * dpi).toInt(), (10 * dpi).toInt(), (3 * dpi).toInt())
                if (actionable && selectable != 0) setBackgroundResource(selectable)
            }
            val visibleGroups = groups.filter {
                it.kind == AppDetails.Kind.SIGNATURE || it.entries.isNotEmpty()
            }
            b.appGroups.visibility = if (visibleGroups.isEmpty()) View.GONE else View.VISIBLE
            for (group in visibleGroups) {
                val suffix = if (group.kind == AppDetails.Kind.SIGNATURE)
                    group.entries.map { it.title }.filter { it.isNotBlank() }.distinct().joinToString(", ")
                else group.entries.size.toString()
                val title = ctx.getString(group.kind.title) + if (suffix.isEmpty()) "" else " ($suffix)"
                val header = textView(title, true).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    minimumHeight = (32 * dpi).toInt()
                    setPaddingRelative((10 * dpi).toInt(), (4 * dpi).toInt(), (10 * dpi).toInt(), (4 * dpi).toInt())
                    compoundDrawablePadding = (4 * dpi).toInt()
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                fun update() {
                    val open = group.kind in expanded
                    val arrow = ContextCompat.getDrawable(ctx,
                        if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)!!.mutate()
                    arrow.setBounds(0, 0, (16 * dpi).toInt(), (16 * dpi).toInt())
                    arrow.setTint(actionColor)
                    header.setCompoundDrawablesRelative(arrow, null, null, null)
                    content.visibility = if (open) View.VISIBLE else View.GONE
                    if (!open || content.childCount > 0) return
                    if (group.entries.isEmpty() && group.notice == null)
                        content.addView(textView(ctx.getString(R.string.info_app_none)))
                    group.notice?.let { content.addView(textView(it)) }
                    for (entry in group.entries) {
                        val signature = group.kind == AppDetails.Kind.SIGNATURE
                        val text = SpannableStringBuilder(if (signature) renderRows(entry.rows) else entry.title)
                        if (entry.exported && group.kind != AppDetails.Kind.ACTIVITIES) {
                            val start = text.length
                            text.append(" · ").append(ctx.getString(R.string.info_app_exported))
                            text.setSpan(ForegroundColorSpan(secondaryColor), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        val detailStart = text.length
                        entry.subtitle?.let { text.append("\n").append(it) }
                        if (group.kind == AppDetails.Kind.PROVIDERS && entry.rows.isNotEmpty()) text.append("\n").append(renderRows(entry.rows))
                        if (text.length > detailStart)
                            text.setSpan(ForegroundColorSpan(secondaryColor), detailStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        val row = textView(text, entry.actionable).apply {
                            if (!entry.enabled) setTextColor(secondaryColor)
                        }
                        if (entry.actionable) {
                            row.setOnClickListener {
                                runCatching { AppDetails.open(ctx, entry) }.onFailure {
                                    val message = if (group.kind == AppDetails.Kind.SHORTCUTS)
                                        R.string.info_app_shortcut_failed else R.string.info_activity_failed
                                    Toast.makeText(ctx, ctx.getString(message), Toast.LENGTH_SHORT).show()
                                }
                            }
                            if (entry.action is AppDetails.Action.Activity) row.setOnLongClickListener { anchor ->
                                PopupMenu(ctx, anchor).apply {
                                    menu.add(R.string.action_pin_shortcut).setOnMenuItemClickListener {
                                        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
                                            Toast.makeText(ctx, R.string.pin_shortcut_unsupported, Toast.LENGTH_SHORT).show()
                                        } else {
                                            runCatching {
                                                check(ShortcutManagerCompat.requestPinShortcut(ctx, AppDetails.activityShortcut(ctx, entry), null))
                                            }.onFailure {
                                                Toast.makeText(ctx, R.string.pin_shortcut_failed, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        true
                                    }
                                    show()
                                }
                                true
                            }
                        }
                        content.addView(row, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
                    }
                }
                header.setOnClickListener {
                    if (!expanded.add(group.kind)) expanded.remove(group.kind)
                    update()
                }
                b.appGroups.addView(header, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
                b.appGroups.addView(content)
                update()
            }
        }

        private fun buildTabs(node: PaneViewModel.InfoNode, titles: List<String>, cur: Int) {
            InfoCardTabs.bind(b.tabBar, titles, cur, metaSp + 1f,
                onTab = { onInfoTab(node, it) }, onClose = { onClick(node) })
        }

        /** Field names are gray and values use the normal text color. */
        private fun renderRows(
            rows: List<Pair<String, String>>,
            unixEdits: Map<FileInfo.UnixField, Long> = emptyMap(),
            hashRows: Boolean = false,
            onEdit: (FileInfo.UnixField, Long) -> Unit = { _, _ -> },
        ): CharSequence {
            val ctx = b.root.context
            val label = ContextCompat.getColor(ctx, R.color.text_secondary)
            val linkTarget = ctx.getString(R.string.info_link_target)
            val path = ctx.getString(R.string.info_path)
            val hashError = ctx.getString(R.string.err_hash_failed)
            val fieldsByLabel = unixEdits.keys.associateBy { ctx.getString(it.label) }
            val copyable = setOf(ctx.getString(R.string.common_name), path, linkTarget)
            val sb = SpannableStringBuilder()
            rows.forEachIndexed { i, (k, v) ->
                if (i > 0) sb.append("\n")
                val rowStart = sb.length
                // The replacement span hides the label's strong direction from the bidi algorithm.
                // Anchor the paragraph before the label so an LTR value cannot move the label left.
                if (rtlLocale) sb.append('\u200F')
                val s = sb.length
                // Keep the value attached to its key; long unbroken values must split on this line.
                sb.append(k).append("\u00A0\u00A0")
                sb.setSpan(ForegroundColorSpan(label), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                // CJK permits a break between any two characters; keep the field name atomic too.
                if (k.isNotEmpty()) sb.setSpan(object : android.text.style.ReplacementSpan() {
                    override fun getSize(paint: android.graphics.Paint, text: CharSequence, start: Int, end: Int,
                        fm: android.graphics.Paint.FontMetricsInt?): Int = kotlin.math.ceil(paint.measureText(k)).toInt()
                    override fun draw(canvas: android.graphics.Canvas, text: CharSequence, start: Int, end: Int,
                        x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
                        // ReplacementSpan bypasses ForegroundColorSpan; apply the label color here.
                        val previousColor = paint.color
                        paint.color = label
                        try {
                            canvas.drawText(k, x, y.toFloat(), paint)
                        } finally {
                            paint.color = previousColor
                        }
                    }
                }, s, s + k.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val indent = kotlin.math.ceil(android.text.Layout.getDesiredWidth(sb, s, sb.length, b.infoBody.paint).toDouble()).toInt()
                val isHashValue = hashRows && k != hashError
                val canCopy = (k in copyable || isHashValue) && v.isNotEmpty() &&
                    (k != linkTarget || v != ctx.getString(R.string.info_unavailable))
                val field = fieldsByLabel[k]
                val icon = if (field != null) R.drawable.ic_edit else if (canCopy) R.drawable.ic_copy else null
                val action = if (field != null) { { onEdit(field, unixEdits.getValue(field)) } } else { { copyValue(v) } }
                val description = field?.let { UnixPropertyEditor.title(ctx, it) }
                val leadingIcon = rtlLocale && icon != null
                val hexValue = rtlLocale && (!canCopy || isHashValue) && plainHex.matches(v)
                val fingerprint = rtlLocale && !canCopy && colonSeparatedHex.matches(v)
                val isolate = leadingIcon || hexValue || fingerprint
                if (isolate) sb.append('\u2066')
                if (leadingIcon)
                    appendRowIcon(sb, v, icon, description, leading = true, action)
                // Give long hexadecimal runs wrap points while keeping the label on the first line.
                sb.append(when {
                    fingerprint -> v.replace(":", ":\u200B")
                    hexValue && v.length > 8 -> v.chunked(4).joinToString("\u200B")
                    else -> v
                })
                if (isolate) sb.append('\u2069')
                else if (icon != null) appendRowIcon(sb, v, icon, description, leading = false, action)
                // Explicit value newlines need indentation on their first line too.
                var start = rowStart
                while (start < sb.length) {
                    val newline = sb.indexOf("\n", start)
                    val end = if (newline < 0) sb.length else newline + 1
                    sb.setSpan(LeadingMarginSpan.Standard(if (start == rowStart) 0 else indent, indent),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    start = end
                }
            }
            return sb
        }

        /**
         * RTL rows place the icon before the value in its LTR isolate. LTR rows
         * attach it to the final grapheme so it cannot wrap onto a line by itself.
         */
        private fun appendRowIcon(
            sb: SpannableStringBuilder, value: String, iconRes: Int, description: String?, leading: Boolean,
            action: () -> Unit,
        ) {
            val ctx = b.root.context
            val icon = ContextCompat.getDrawable(ctx, iconRes)?.mutate() ?: return
            val size = (b.infoBody.textSize * 1.15f).toInt()
            icon.setBounds(0, 0, size, size)
            icon.setTint(ContextCompat.getColor(ctx, R.color.primary))
            val click = object : ClickableSpan() {
                override fun onClick(widget: View) = action()
                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = false
                }
            }
            if (leading) {
                val start = sb.length
                sb.append("\uFFFC\u00A0")
                val span = ImageSpan(icon, ImageSpan.ALIGN_BOTTOM)
                if (Build.VERSION.SDK_INT >= 30 && description != null) span.setContentDescription(description)
                sb.setSpan(span, start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(click, start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                return
            }
            val valueEnd = sb.length
            val tailStart = if (value.endsWith("\n")) valueEnd else {
                val boundary = android.icu.text.BreakIterator.getCharacterInstance().apply { setText(value) }
                valueEnd - (value.length - boundary.preceding(value.length))
            }
            val tail = value.takeLast(valueEnd - tailStart)
            sb.append("  \uFFFC")
            // Keep the final grapheme and icon in one replacement span, including during forced word breaks.
            val span = object : ImageSpan(icon, ImageSpan.ALIGN_BOTTOM) {
                private fun textWidth(paint: android.graphics.Paint) = paint.measureText(tail) + paint.measureText("  ")
                override fun getSize(paint: android.graphics.Paint, text: CharSequence, start: Int, end: Int,
                    fm: android.graphics.Paint.FontMetricsInt?): Int =
                    kotlin.math.ceil(textWidth(paint) + super.getSize(paint, text, start, end, fm)).toInt()
                override fun draw(canvas: android.graphics.Canvas, text: CharSequence, start: Int, end: Int,
                    x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
                    canvas.drawText(tail, x, y.toFloat(), paint)
                    super.draw(canvas, text, start, end, x + textWidth(paint), top, y, bottom, paint)
                }
            }
            if (Build.VERSION.SDK_INT >= 30 && description != null) span.setContentDescription("$tail, $description")
            sb.setSpan(span, tailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(click, tailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        private fun copyValue(value: String) {
            val ctx = b.root.context
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("twig", value))
            // From Android 13 onward the system itself shows a copy-confirmation toast; showing one too would be redundant
            if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(ctx, R.string.info_copied, Toast.LENGTH_SHORT).show()
            }
        }
    }

    inner class VH(private val b: ItemFileBinding) : RecyclerView.ViewHolder(b.root) {
        private var gitStatsJob: Job? = null
        private var countNode: PaneViewModel.FileNode? = null
        private var exifPreview: XFile? = null

        fun keepExifPreview(file: XFile) {
            if (countNode?.file == file && b.icon.thumbnailReady) exifPreview = file
        }

        private var countPosition = RecyclerView.NO_POSITION
        private var resticSubtitle: com.twig.app.ResticLocation? = null

        init {
            b.rowContent.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                b.rowContent.touchDelegate = b.check.takeIf { it.visibility == View.VISIBLE }?.let { check ->
                    val bounds = Rect().also(check::getHitRect)
                    val extra = (12 * b.check.resources.displayMetrics.density + 0.5f).toInt()
                    if (b.rowContent.layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                        bounds.left = 0
                        bounds.right += extra
                    } else {
                        bounds.left -= extra
                        bounds.right = b.rowContent.width
                    }
                    TouchDelegate(bounds, check)
                }
            }
            b.meta.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft) fitResticSubtitle()
            }
        }

        private fun fitResticSubtitle() {
            val location = resticSubtitle ?: return
            b.meta.text = location.fitted(b.meta.paint,
                (b.meta.width - b.meta.compoundPaddingLeft - b.meta.compoundPaddingRight).toFloat())
        }

        fun refreshDirectoryCounts() {
            countNode?.let {
                bindDirectoryCounts(it)
                bindGitLineStats(it.file)
            }
        }

        fun bindDefaultAppIcon(node: PaneViewModel.FileNode) {
            if (!node.indexBrowse) FileIcons.bind(b.icon, node.file, useSavedDefault = true)
        }
        fun bindPlaybackProgress(node: PaneViewModel.FileNode) {
            b.icon.playbackFraction = playbackFraction(b.root.context, node.file)
        }

        fun bind(node: PaneViewModel.Node, position: Int = RecyclerView.NO_POSITION) {
            resticSubtitle = null
            b.meta.contentDescription = null
            gitStatsJob?.cancel()
            val previousFile = countNode?.file
            countNode = (node as? PaneViewModel.FileNode)?.takeUnless { it.reordering }
            val file = countNode?.file
            // The card can rebind before the parent listing supplies the new size and mtime.
            // Keep the visible pixels and height across both binds, never across different paths.
            val preview = exifPreview
            val keepPreview = preview != null && file?.scheme == preview.scheme &&
                file.path == preview.path && !file.isDir && thumbs && b.icon.thumbnailReady &&
                Thumbs.canThumb(file)
            if (!keepPreview || file != preview) exifPreview = null
            if (file == null || gitStatsSource(file) == null) {
                b.gitLineStats.visibility = View.GONE
            } else if (file.scheme != previousFile?.scheme || file.path != previousFile.path ||
                b.gitLineStats.visibility == View.GONE) {
                b.gitLineStats.text = "+0 -0"
                b.gitLineStats.visibility = View.INVISIBLE
            }
            b.gitLineStats.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            // MetadataRow may clip the statistics in a narrow pane. Keep their line height reserved.
            b.metaRow.minimumHeight = if (b.gitLineStats.visibility == View.GONE) 0 else b.gitLineStats.lineHeight
            countPosition = position
            val ctx = b.root.context
            val dpi = ctx.resources.displayMetrics.density

            b.root.minimumHeight = (rowH * dpi).toInt()
            if (!keepPreview) size(b.icon, iconDp, dpi)
            b.name.clearMatches()
            b.name.setTextSize(TypedValue.COMPLEX_UNIT_SP, nameSp)
            b.meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            for (count in listOf(b.directoryCount, b.fileCount)) {
                count.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
                // Equal slots fit the icon plus 999+ and stay fixed even when a count is hidden.
                count.layoutParams = count.layoutParams.apply { width = (count.textSize * 4f).toInt() }
            }
            b.fileCount.setPaddingRelative(0, 0, 0, 0)
            b.folderCounts.alpha = IDLE_CHECK_ALPHA
            b.folderCounts.visibility = View.GONE
            b.permissions.visibility = View.GONE
            b.folderCounts.layoutParams = (b.folderCounts.layoutParams as ViewGroup.MarginLayoutParams).apply {
                marginEnd = (8 * dpi).toInt()
            }
            b.permissions.text = ""
            b.permissions.setCompoundDrawablesRelative(null, null, null, null)
            b.permissions.compoundDrawablePadding = 0
            b.permissions.alpha = b.folderCounts.alpha
            b.permissions.setTextColor(b.directoryCount.currentTextColor)
            b.permissions.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            b.folderCounts.contentDescription = null
            if (node !is PaneViewModel.FileNode) releaseDirectoryCounts()
            b.meta.setTag(R.id.size_probe, null)
            b.rowContent.setPaddingRelative(
                ((2 + (node.depth - indentOffset).coerceAtLeast(0f) * 14) * dpi).toInt(), 0, 0, 0,
            )
            b.usageBar.fraction = (node as? PaneViewModel.FileNode)?.usage?.fraction ?: 0f
            // Reset reusable state
            b.check.setOnLongClickListener(null)
            b.check.isLongClickable = false
            if (!keepPreview) b.icon.resetThumbnail()
            b.icon.keptOpen = (node as? PaneViewModel.FileNode)?.keptOpen == true
            b.icon.symbolicLink = (node as? PaneViewModel.FileNode)?.file?.isSymbolicLink == true
            b.icon.tag = null // Cancel any pending thumbnail or website icon.
            b.icon.setOnClickListener(null)
            b.icon.setOnTouchListener(null)
            b.icon.isClickable = false
            b.icon.setOnLongClickListener(null)
            b.icon.isLongClickable = false
            if (!keepPreview) b.icon.scaleType = ImageView.ScaleType.FIT_CENTER
            b.icon.setPadding(0, 0, 0, 0)
            b.icon.clearColorFilter() // some tree icons are tinted temporarily; clear before reuse or it leaks to other rows
            iconVMargin(b.icon, 0)
            b.name.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            b.name.alpha = 1f
            b.appVersion.visibility = View.GONE // only app entries open it (see bindApp)
            LinkTargets.clear(b.sub)
            b.appVersion.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            b.sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, metaSp)
            b.root.isActivated = false
            b.progress.visibility = View.GONE
            // Hiding a live RippleDrawable ends its animation, even when shown again in this bind.
            b.infoToggle.visibility = if (node is PaneViewModel.FileNode) View.VISIBLE else View.INVISIBLE
            b.infoToggle.setOnClickListener(null)
            b.infoToggle.setOnLongClickListener(null)
            b.meta.ellipsize = if (node is PaneViewModel.FileNode) android.text.TextUtils.TruncateAt.START
                else android.text.TextUtils.TruncateAt.END
            b.root.setOnTouchListener(null)
            b.indicator.setOnTouchListener(null)
            b.indicator.setOnClickListener(null)
            b.indicator.isClickable = false
            b.indicator.contentDescription = null
            val sortingItem = node.reordering
            val indicatorPadding = if (sortingItem) (4 * dpi).toInt() else 0
            b.indicator.setPadding(indicatorPadding, indicatorPadding, indicatorPadding, indicatorPadding)
            val indicatorWidth = ((if (sortingItem) 32 else 16) * dpi).toInt()
            val indicatorHeight = if (sortingItem) ViewGroup.LayoutParams.MATCH_PARENT else (16 * dpi).toInt()
            val indicatorLayout = b.indicator.layoutParams
            if (indicatorLayout.width != indicatorWidth || indicatorLayout.height != indicatorHeight) {
                indicatorLayout.width = indicatorWidth
                indicatorLayout.height = indicatorHeight
                b.indicator.layoutParams = indicatorLayout
            }

            when (node) {
                is SqliteQueryNode -> bindSqliteQuery(node)
                is SqliteSearchNode -> bindSqliteSearch(node)
                is SqliteTableNode -> bindSqliteTable(node)
                is SqliteNode -> Unit
                is PaneViewModel.FileNode -> bindFile(node, keepPreview)
                is PaneViewModel.GroupNode -> bindGroup(node)
                is PaneViewModel.ServerNode -> bindServer(node)
                is PaneViewModel.ActionNode -> bindAction(node)
                is PaneViewModel.WebsiteNode -> bindWebsite(node)
                is PaneViewModel.ResticNode -> bindRestic(node)
                is PaneViewModel.FavoriteNode -> bindFavorite(node)
                is PaneViewModel.CompareNode -> bindCompareFavorite(node)
                is PaneViewModel.SearchNode -> bindSearch(node)
                is PaneViewModel.InfoNode -> Unit // routes to InfoVH, never reaches here
            }
            if (node is PaneViewModel.GroupNode && node.id == "cmp" && Prefs.palette(ctx) != AppTheme.Palette.GREEN) {
                b.icon.setColorFilter(ContextCompat.getColor(ctx, R.color.primary))
            }
            if (node is PaneViewModel.FileNode && !sortingItem) {
                guardButtonClicks(b.root, b.infoToggle, b.check, b.icon, b.indicator)
                guardButtonClicks(b.root, b.infoToggle, b.check, receiver = b.icon)
                guardButtonClicks(b.root, b.infoToggle, b.check, receiver = b.indicator)
            } else guardButtonClicks(b.root, b.infoToggle, b.check)
        }

        /**
         * Only refresh selection state, leave icon / text / listeners alone. The row's selected background
         * ([View.isActivated]) is only present on genuinely selectable file rows; for virtual rows like
         * favorites / search the checkbox indicates "all children below are selected", the row itself is
         * not highlighted.
         */
        fun bindSelection(node: PaneViewModel.Node) {
            when (node) {
                is PaneViewModel.FileNode -> {
                    if (node.label != null) return // top-level storage nodes don't take part in multi-select
                    val isSel = selected.contains(selectionKey(node))
                    b.root.isActivated = isSel
                    tintCheck(b.check, isSel)
                }
                is PaneViewModel.FavoriteNode, is PaneViewModel.SearchNode -> {
                    val kids = directChildren(node)
                    tintCheck(b.check, kids.isNotEmpty() && kids.all { selected.contains(selectionKey(it)) })
                }
                else -> Unit // groups / servers / restic / action rows have no checkbox
            }
        }

        private fun bindFavorite(node: PaneViewModel.FavoriteNode) {
            val ctx = b.root.context
            val fav = node.fav
            val localDir = when (fav.kind) {
                "local" -> XFile("file", fav.path, isDir = true)
                "saf" -> XFile(com.twig.app.SafFileSystem.SCHEME, fav.path, isDir = true,
                    displayName = fav.pathName.takeIf { it.isNotEmpty() })
                else -> null
            }
            if (fav.kind == "restic") b.meta.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            b.name.text = favoriteDisplayName(fav, node.conn)
            setMeta(if (node.connecting) ctx.getString(R.string.ftp_connecting) else favoriteFullPath(fav, node.conn))
            if (fav.kind == "restic" && !node.connecting) {
                resticSubtitle = com.twig.app.resticLocation(fav, node.conn)
                b.meta.contentDescription = resticSubtitle!!.compact()
                fitResticSubtitle()
            }
            b.icon.setImageResource(
                when (fav.kind) {
                    "restic" -> R.drawable.ic_restic
                    // The type table lives only in FileIcons (the path bar, recents, and copy-target rows all use this same set)
                    "conn" -> node.conn?.let(FileIcons::connectionIcon)
                        ?: R.drawable.ic_star // connection was deleted, type unknown
                    "local" -> if (fav.path == com.twig.app.PrivateSpace.directory(ctx).path)
                        R.drawable.ic_private_space else R.drawable.ic_folder
                    else -> R.drawable.ic_folder
                },
            )
            localDir?.let { dir ->
                FileIcons.directoryIconRes(dir)?.let { b.icon.setImageResource(it) }
                val appPackage = com.twig.app.AppPackageFolders.packageOf(dir)
                    ?: com.twig.app.SafFileSystem.providerApp(ctx, dir)?.pkg
                if (appPackage != null) FileIcons.bindApp(b.icon, appPackage)
            }
            setIndicator(node.expanded)
            if (node.connecting) { b.progress.visibility = View.VISIBLE; setIndicator(null) }
            // Selection: select / deselect all children below (two states), same as search-result rows (the favorite row itself is not an actionable object);
            // when no children are expanded there's nothing to select, hide this checkbox
            val kids = directChildren(node)
            if (node.connecting || kids.isEmpty()) {
                b.check.visibility = View.GONE
            } else {
                b.check.visibility = View.VISIBLE
                bindSelection(node)
                b.check.setOnClickListener { toggleChildrenSelection(node) }
            }
            bindItemActions(node)
        }

        private fun bindItemActions(node: PaneViewModel.Node) {
            if (node.reordering) {
                b.indicator.visibility = View.VISIBLE
                b.indicator.setImageResource(R.drawable.ic_drag_handle)
                b.indicator.contentDescription = b.root.context.getString(R.string.root_drag_to_reorder)
                b.indicator.setOnTouchListener { _, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) onItemDrag?.invoke(this)
                    false
                }
                b.root.setOnClickListener(null)
                b.root.setOnLongClickListener(null)
            } else {
                b.root.setOnClickListener { onClick(node) }
                b.root.setOnLongClickListener { onLongClick(node); true }
            }
        }

        /** Compare-favorite row: not expandable, click jumps straight to the compare page; no selection state (not an object that can be copied or deleted).
         *  The dedicated icon is reserved for the "compare favorites" root group above ([bindGroup]);
         *  this row reuses [R.drawable.ic_compare], tinted with [R.color.primary] like other tree icons. */
        private fun bindCompareFavorite(node: PaneViewModel.CompareNode) {
            val ctx = b.root.context
            b.name.text = node.session.label
            setMeta(null)
            b.icon.setImageResource(R.drawable.ic_compare)
            b.icon.setColorFilter(ContextCompat.getColor(ctx, R.color.primary))
            setIndicator(null)
            b.check.visibility = View.GONE
            bindItemActions(node)
        }

        private fun bindRestic(node: PaneViewModel.ResticNode) {
            val ctx = b.root.context
            b.name.text = ctx.getString(R.string.restic_repo)
            setMeta(
                when {
                    node.connecting -> ctx.getString(R.string.restic_unlocking)
                    node.unlocked -> null
                    else -> ctx.getString(R.string.restic_locked)
                },
            )
            b.icon.setImageResource(R.drawable.ic_restic)
            setIndicator(if (node.unlocked) node.expanded else null)
            // Unlocking requires scrypt + reading the snapshot list; network repos can take tens of seconds; same as server / favorite rows, the spinner replaces the chevron
            if (node.connecting) { b.progress.visibility = View.VISIBLE; setIndicator(null) }
            b.check.visibility = View.GONE
            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener { false }
        }

        private fun bindSqliteTable(node: SqliteTableNode) {
            val ctx = b.root.context
            val state = node.state
            b.name.text = state.table.name
            setMeta(null)
            b.icon.setImageResource(if (state.table.isView) R.drawable.ic_sqlite_view else R.drawable.ic_sqlite_table)
            setIndicator(state.expanded)
            b.check.visibility = View.GONE
            b.folderCounts.visibility = View.VISIBLE
            b.metaRow.visibility = View.VISIBLE
            b.directoryCount.visibility = View.VISIBLE
            b.fileCount.visibility = View.VISIBLE
            b.directoryCount.text = state.count?.toString() ?: if (state.counting) "…" else "?"
            b.fileCount.text = state.table.visibleColumns.size.toString()
            for (count in listOf(b.directoryCount, b.fileCount)) {
                count.layoutParams = count.layoutParams.apply { width = ViewGroup.LayoutParams.WRAP_CONTENT }
            }
            b.fileCount.setPaddingRelative((8 * ctx.resources.displayMetrics.density).toInt(), 0, 0, 0)
            bindMetadataIcon(b.directoryCount, R.drawable.ic_sqlite_rows, b.meta.currentTextColor)
            bindMetadataIcon(b.fileCount, R.drawable.ic_sqlite_columns, b.meta.currentTextColor)
            b.folderCounts.contentDescription = ctx.getString(R.string.sqlite_grid_description,
                b.directoryCount.text, state.table.visibleColumns.size)
            b.infoToggle.visibility = View.VISIBLE
            b.infoToggle.contentDescription = ctx.getString(R.string.file_info)
            b.infoToggle.setOnClickListener { onSqliteCommand(node, SqliteCommand.PROPERTIES) }
            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener { onLongClick(node); true }
            b.icon.setOnClickListener { onClick(node) }
            b.indicator.setOnClickListener { onClick(node) }
        }

        private fun bindSqliteQuery(node: SqliteQueryNode) {
            val ctx = b.root.context
            if (node.state != null) bindSqliteTable(SqliteTableNode(node.owner, node.depth, node.state))
            b.name.setText(R.string.sqlite_sql_result)
            setMeta(if (node.running) ctx.getString(R.string.sqlite_sql_running, node.elapsedSeconds)
                else node.error ?: SqliteHighlight.text(ctx, node.sql, singleLine = true))
            b.icon.setImageResource(R.drawable.ic_sqlite_table)
            setIndicator(if (node.running) null else node.expanded)
            b.progress.visibility = if (node.running) View.VISIBLE else View.GONE
            b.check.visibility = View.GONE
            b.infoToggle.visibility = View.INVISIBLE
            b.infoToggle.setOnClickListener(null)
            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener { onLongClick(node); true }
            b.icon.setOnClickListener { onClick(node) }
            b.indicator.setOnClickListener { onClick(node) }
        }

        private fun bindSqliteSearch(node: SqliteSearchNode) {
            b.name.text = b.root.context.getString(R.string.search_result_title, node.matches)
            setMeta(listOfNotNull(node.table, node.query).joinToString(" · "))
            b.icon.setImageResource(R.drawable.ic_search)
            setIndicator(if (node.scanning) null else true)
            b.progress.visibility = if (node.scanning) View.VISIBLE else View.GONE
            b.check.visibility = View.GONE
            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener { onLongClick(node); true }
        }

        /**
         * Search-results virtual directory: the name shows the live match count, with a spinner while scanning.
         * Visually identical to a normal directory — the chevron always shows "expanded" (▼, the result rows
         * always render with it, unlike normal directories which have an independent collapse state); but
         * clicking this row is not a normal collapse — it removes both the row and its results from the
         * tree (see [PaneViewModel.toggle]); the collapse / expand semantics are handled by [onClick] on
         * the ViewModel side; here we only render.
         */
        private fun bindSearch(node: PaneViewModel.SearchNode) {
            val ctx = b.root.context
            b.name.text = ctx.getString(R.string.search_result_title, node.matchedFiles + node.matchedDirs)
            setMeta(buildList {
                add(node.pattern)
                node.filter.label(ctx, node.sizeInput).takeIf { it.isNotEmpty() }?.let(::add)
                node.index?.label(ctx, showTime = false)?.takeIf { it.isNotEmpty() }?.let(::add)
                if (node.truncated) add(ctx.getString(R.string.index_truncated))
                if (node.failed) add(ctx.getString(R.string.index_search_failed))
            }.joinToString(" · "))
            b.icon.setImageResource(R.drawable.ic_search)
            setIndicator(true)
            if (node.scanning) b.progress.visibility = View.VISIBLE

            // Selection: select / deselect all results below (not the three-state cycle of normal rows, search results have no "parent directory itself" to pick)
            b.check.visibility = View.VISIBLE
            bindSelection(node)
            b.check.setOnClickListener { toggleChildrenSelection(node) }

            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener { onLongClick(node); true }
        }

        fun releaseDirectoryCounts() {
            gitStatsJob?.cancel()
            DirectoryCounts.release(b.folderCounts)
            DirectoryCounts.release(b.indicator)
        }

        private fun bindDirectoryCounts(node: PaneViewModel.FileNode) {
            val ctx = b.root.context
            val file = node.file
            if(node.indexBrowse) {
                releaseDirectoryCounts()
                node.indexEntry?.totals?.let { totals ->
                    setCounts(DirectoryCounts.Count(
                        totals.directories.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        totals.files.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
                }
                return
            }
            val showCounts = node.depth > 0 && Prefs.folderCountsFor(ctx, file.scheme) && DirectoryCounts.supports(file)
            val localDirectory = file.scheme == "file" && file.isDir
            if (DirectoryCounts.supports(file)) {
                fun applyCount(count: DirectoryCounts.Count) {
                    if (showCounts) setCounts(count)
                    // Keep the row clickable as a destination even when there is nothing to expand.
                    // Synthetic children (search, Git, access hints) must keep their indicator.
                    if (!node.loading && !node.hasVirtualChildren) {
                        setIndicator(if (node.expandable && (count.directories > 0 || count.files > 0))
                            node.expanded else null)
                    }
                }
                (node.directoryCount ?: DirectoryCounts.known(file, Prefs.showHidden(ctx)))?.let(::applyCount)
                if ((showCounts || localDirectory) && !node.loading && directoryCountsActive && this in attachedCountRows) {
                    val owner = if (showCounts) b.folderCounts else b.indicator
                    DirectoryCounts.release(if (showCounts) b.indicator else b.folderCounts)
                    DirectoryCounts.request(owner, file, Prefs.showHidden(ctx), order = {
                        bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }
                            ?: countPosition.takeIf { it != RecyclerView.NO_POSITION } ?: Int.MAX_VALUE
                    }, deliver = ::applyCount)
                } else releaseDirectoryCounts()
            } else releaseDirectoryCounts()
        }

        private fun gitStatsSource(file: XFile): GitFileSystem? {
            if (!file.scheme.startsWith("git")) return null
            val git = runCatching { FsRegistry.of(file) as? GitFileSystem }.getOrNull()
            return git?.takeIf { it.hasLineStats(file.path) }
        }

        private fun bindGitLineStats(file: XFile) {
            if (!directoryCountsActive || this !in attachedCountRows) return
            val git = gitStatsSource(file) ?: return
            gitStatsJob?.cancel()
            gitStatsJob = propertiesScope?.launch {
                val totals = withContext(gitStatsDispatcher) {
                    val context = currentCoroutineContext()
                    runCatching { git.lineStats(file.path, context::ensureActive) }.getOrNull()
                }
                if (totals == null) {
                    b.gitLineStats.visibility = View.INVISIBLE
                    return@launch
                }
                val added = "+${totals.added}"
                val removed = "-${totals.removed}"
                val ctx = b.root.context
                b.gitLineStats.text = SpannableStringBuilder("$added $removed").apply {
                    setSpan(ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.git_lines_added)),
                        0, added.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.git_lines_removed)),
                        added.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                b.gitLineStats.visibility = View.VISIBLE
                b.metaRow.visibility = View.VISIBLE
            }
        }

        private fun bindFile(node: PaneViewModel.FileNode, keepPreview: Boolean) {
            val compact = (if (node.gridMode >= 0) node.gridMode else gridMode) == 3
            val ctx = b.root.context
            val file = node.file
            b.infoToggle.setOnClickListener { onInfo(node) }
            b.infoToggle.setOnLongClickListener { onInfoLongClick(node); true }

            b.infoToggle.visibility = View.VISIBLE
            b.name.bindName(rowName(ctx, node), node.searchTerms)
            if (file.scheme == com.twig.app.AppsFileSystem.SCHEME) bindApp(file)
            if (file.isSymbolicLink && !node.indexBrowse) LinkTargets.bind(b.sub, file)
            file.unixMode?.takeIf { node.depth > 0 && Prefs.unixPermissions(ctx) }?.let { mode ->
                val octal = Prefs.unixPermissionsOctal(ctx)
                b.permissions.text = if (octal) UnixPermissions.octal(mode) else UnixPermissions.symbolic(mode)
                if (octal) bindMetadataIcon(b.permissions, R.drawable.ic_count_permissions, b.meta.currentTextColor)
                b.permissions.visibility = View.VISIBLE
                // Count slots already include spacing; the next metadata icon needs no extra gap.
                b.folderCounts.layoutParams = (b.folderCounts.layoutParams as ViewGroup.MarginLayoutParams).apply {
                    marginEnd = 0
                }
                // Reserve both count slots for files and pending/empty directory counts too.
                if (Prefs.folderCountsFor(ctx, file.scheme)) b.folderCounts.visibility = View.INVISIBLE
            }
            setMeta(
                node.indexEntry?.let { row ->
                    val text=SpannableStringBuilder()
                    row.totals?.let { text.append(Format.size(it.knownBytes)) }
                    val time=row.indexedMs
                    val date=if(time!=null) SpannableStringBuilder(Format.time(time,ctx)).apply {
                        setSpan(ForegroundColorSpan(ContextCompat.getColor(ctx,R.color.primary_text)),0,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else dateMeta(file)
                    if(date!=null) { if(text.isNotEmpty()) text.append("  "); text.append(date) }
                    if(row.totals==null) fileMeta(file) else text
                } ?: node.usage?.let { usageMeta(file, it.bytes) } ?: node.capacity ?: when {
                    file.isDir -> dateMeta(file)
                    else -> fileMeta(file)
                },
            )
            // A source that cannot report a size in its listing (media server photos) is asked
            // for this row's, in the background; the answer rewrites this row's meta line only.
            if (!node.indexBrowse && node.capacity == null && node.usage == null) {
                SizeProbes.request(b.meta, file) { bytes -> setMeta(fileMeta(file, bytes)) }
            }
            // ★★ Do **not touch `imageTintList` here** (bitten on 2026-08-19):
            // `ImageView.setImageTintList(null)` does not mean "no tint" — it actively applies
            // null as a tint to the drawable, setting `mHasDrawableTint = true`, so
            // `mDrawable.mutate().setTintList(null)` erases the `android:tint` from the drawable XML.
            // The `fillColor` of `ic_folder` / `ic_file_*` is all `@android:color/white`, and the colour
            // comes **solely** from that tint — erase it and the whole screen's icons turn white.
            // For any icon that needs a colour, make your own drawable with `android:tint` baked in
            // (see `ic_md_*`).
            // The size / margin reset for reuse is done in the whole block at the top of [VH.bind]
            // (the thumbnail route stretches the icon cell to thumbDp and even taller for posters);
            // here we only handle what this row itself should look like.
            val dpi = ctx.resources.displayMetrics.density
            val sharedSourceIcon = if (node.indexBrowse) null else FileIcons.sharedSourceIconRes(file)
            when {
                keepPreview -> {
                    if (!compact) iconVMargin(b.icon, dpi.toInt())
                    Thumbs.bind(b.icon, file, fixedSize = compact, indexed = node.indexBrowse)
                }
                // Labeled roots distinguish internal storage, / and removable media.
                // A picker locked to a server still uses that server's source icon.
                node.sourceIcon != null -> b.icon.setImageResource(node.sourceIcon)
                node.indexBrowse -> {
                    if (file.isDir) b.icon.setImageResource(FileIcons.directoryIconRes(file) ?: R.drawable.ic_folder)
                    else FileIcons.bindBase(b.icon, file)
                    if (thumbs && Thumbs.isHtml(file)) {
                        Thumbs.bind(b.icon, file, indexed = true)
                    } else if (thumbs && Thumbs.canThumbIndexed(file)) {
                        if (!compact) iconVMargin(b.icon, dpi.toInt())
                        val previewSize = if (compact) 0 else (thumbDp * dpi).toInt()
                        Thumbs.bind(b.icon, file, previewSize, fixedSize = compact, indexed = true)
                    }
                }
                node.label != null && !node.indexBrowse -> b.icon.setImageResource(
                    if (file.scheme == "file" && file.path == com.twig.app.PrivateSpace.directory(b.root.context).path)
                        R.drawable.ic_private_space else FileIcons.storageRootIconRes(file),
                )
                file.scheme.startsWith("git") && file.path == "/" ->
                    b.icon.setImageResource(R.drawable.ic_git)
                sharedSourceIcon != null -> b.icon.setImageResource(sharedSourceIcon)
                file.isDir -> {
                    // Directories on media servers are all virtual (albums / artists / libraries…), give them a distinguishable icon
                    val mediaIcon = FileIcons.mediaDirIcon(file)
                    b.icon.setImageResource(mediaIcon ?: FileIcons.directoryIconRes(file) ?: R.drawable.ic_folder)
                    // Known package directories reuse the installed-app icon cache; missing apps keep the folder icon.
                    val appPackage = com.twig.app.AppPackageFolders.packageOf(file)
                    if (appPackage != null) {
                        FileIcons.bindApp(b.icon, appPackage)
                    } else if (com.twig.app.SafFileSystem.isTreeRoot(file)) {
                        // Other providers' granted roots represent the provider app's data.
                        com.twig.app.SafFileSystem.providerApp(ctx, file)?.let {
                            FileIcons.bindApp(b.icon, it.pkg)
                        }
                    }
                    // If there's a cover, swap to it — **but only stretch to thumbnail size once the image arrives** (growPx):
                    // most directories don't have covers, and stretching to thumbnail size at bind time would make every
                    // folder icon on screen look huge ("they look big" was reported before).
                    // Movie / series posters are 2:3 portraits, so once stretched the row also grows accordingly.
                    if (appPackage == null && thumbs && Thumbs.canThumb(file)) {
                        // ★ Vertical margins must match the file branch: skip them and adjacent covers touch directly.
                        // Series / collections / playlists / media libraries **are all directories** going through this
                        // branch — movies are files, taking the branch below, hence the symptom "only the movie library has spacing".
                        if (!compact) iconVMargin(b.icon, dpi.toInt())
                        Thumbs.bind(b.icon, file, if (compact) 0 else (thumbDp * dpi).toInt(), fixedSize = compact)
                    }
                }
                else -> {
                    val hasThumbnail = thumbs && Thumbs.canThumb(file)
                    FileIcons.bind(b.icon, file, onTyped(this, file), useSavedDefault = true)
                    // Tree-style thumbnail (rows not handled by grid): the icon slot becomes a larger thumbnail;
                    // add minimum top/bottom margin so that thumbnails on adjacent rows don't touch when filenames are short
                    if (thumbs && Thumbs.isHtml(file)) {
                        Thumbs.bind(b.icon, file)
                    } else if (hasThumbnail) {
                        if (!compact) {
                            size(b.icon, thumbDp, dpi)
                            iconVMargin(b.icon, dpi.toInt())
                        }
                        // ★ Movies are **files** (Jellyfin's Movie entries have IsFolder=false), and their posters
                        // go through this branch instead of the directory branch above — without giving growPx,
                        // `maxH = maxOf(box.height, w)` crops 2:3 posters back to squares.
                        // Video / image thumbnails don't get this; the existing "crop if too tall" behaviour stands.
                        val grow = if (!compact && Thumbs.hasCover(file)) (thumbDp * dpi).toInt() else 0
                        Thumbs.bind(b.icon, file, grow, fixedSize = compact)
                    }
                }
            }
            if (node.reordering) {
                b.infoToggle.visibility = View.INVISIBLE
                b.check.visibility = View.GONE
                bindItemActions(node)
                return
            }

            bindPlaybackProgress(node)
            setIndicator(if (node.expandable) node.expanded else null)
            if (node.loading) {
                b.progress.visibility = View.VISIBLE
                setIndicator(null)
            }

            bindDirectoryCounts(node)
            bindGitLineStats(file)

            // Top-level storage nodes don't take part in multi-select; ordinary entries show a grey checkbox
            if (node.label == null && !node.loading) {
                b.check.visibility = View.VISIBLE
                bindSelection(node)
                b.check.setOnClickListener { cycleSelection(node) }
                b.check.setOnLongClickListener { selectRangeTo(node); true }
            } else {
                b.check.visibility = View.GONE
            }

            b.icon.setOnClickListener { (onIconClick ?: onClick)(node) }
            b.icon.setOnLongClickListener { onLongClick(node); true }
            if (node.expandable) b.indicator.setOnClickListener { onClick(node) }
            b.root.setOnClickListener { clickFileRow(node, ctx) }
            b.root.setOnLongClickListener { onLongClick(node); true }
        }

        private fun bindGroup(node: PaneViewModel.GroupNode) {
            b.name.text = node.label
            setMeta(null)
            b.icon.setImageResource(
                when (node.id) {
                    "index" -> R.drawable.ic_file_index
                    "websites" -> R.drawable.ic_website
                    "fav" -> R.drawable.ic_favorites
                    "cmp" -> R.drawable.ic_compare_fav
                    "lan" -> R.drawable.ic_lan
                    "nfs" -> R.drawable.ic_nfs
                    "ftp" -> R.drawable.ic_ftp
                    "dav" -> R.drawable.ic_webdav
                    "cloud" -> R.drawable.ic_cloud
                    "s3" -> R.drawable.ic_s3
                    "saf" -> R.drawable.ic_document_tree
                    // The group id "media" is shared by Jellyfin / Emby (the other two names exist only as defensive aliases), so
                    // here we use the neutral monitor icon — the play button with the official colours is on each
                    // server's own row below; the shapes differ so they won't be confused with Emby's green triangle
                    "media", "jellyfin", "emby" -> R.drawable.ic_media_server
                    "sftp" -> R.drawable.ic_sftp
                    else -> R.drawable.ic_storage
                },
            )
            setIndicator(node.expanded)
            b.check.visibility = View.GONE
            b.root.setOnClickListener { onClick(node) }
            b.root.setOnLongClickListener(if (node.sortable) View.OnLongClickListener {
                onLongClick(node)
                true
            } else null)
            b.root.isLongClickable = node.sortable
        }

        private fun bindServer(node: PaneViewModel.ServerNode) {
            val ctx = b.root.context
            val showQuota = node.conn.type == "cloud" && node.conn.domain in listOf("dropbox", "mega", "mediafire")
            val conn = node.conn
            b.name.text = if (conn.isDavCloud && conn.name.isBlank()) conn.user.ifBlank { conn.host }
                else conn.displayLabel()
            setMeta(
                if (node.connecting) {
                    ctx.getString(R.string.ftp_connecting)
                } else if (showQuota) {
                    node.info
                } else {
                    // When a custom name is set, the subtitle gives the full address; then append connection info (e.g. SMB version)
                    val address = if (conn.isDavCloud) conn.host else conn.label()
                    val addr = address.takeIf { conn.name.isNotBlank() && it != b.name.text.toString() }
                    listOfNotNull(addr, node.info).joinToString("  ")
                },
            )
            // Media servers use their dedicated source icons; ordinary connections,
            // including NFS, keep the generic server icon below their protocol group.
            b.icon.setImageResource(
                if (node.conn.isMediaServer() || node.conn.type == "cloud") FileIcons.connectionIcon(node.conn)
                else R.drawable.ic_server,
            )
            setIndicator(node.expanded)
            if (node.connecting) { b.progress.visibility = View.VISIBLE; setIndicator(null) }
            b.check.visibility = View.GONE
            bindItemActions(node)
        }

        private fun bindWebsite(node: PaneViewModel.WebsiteNode) {
            b.name.text = node.site.name
            setMeta(node.site.url)
            WebsiteIcons.bind(b.icon, node.site)
            setIndicator(null)
            b.check.visibility = View.GONE
            bindItemActions(node)
        }

        private fun bindAction(node: PaneViewModel.ActionNode) {
            b.name.text = node.label
            b.name.alpha = 0.6f
            setMeta(null)
            b.icon.setImageResource(if (node.informational) R.drawable.ic_info else R.drawable.ic_add)
            setIndicator(null)
            b.check.visibility = View.GONE
            b.root.setOnClickListener(if (node.informational) null else View.OnClickListener { onClick(node) })
            b.root.isClickable = !node.informational
            b.root.setOnLongClickListener { false }
        }

        /**
         * Three-segment row for app entries: the main title keeps only the app name (the version number and
         * .apk/.xapk suffix in the file name are for when you copy it out; squeezing them after the name in the
         * list is harder to read); the version stays at the right end of the title, capped at a third
         * of the available width with end ellipsis. The package name goes on the next line. Category directories ("installed" / "system") have no package
         * name, so they are unaffected.
         */
        private fun bindApp(file: XFile) {
            val fs = runCatching { FsRegistry.of(file) }.getOrNull()
                as? com.twig.app.AppsFileSystem ?: return
            val meta = fs.metaOf(file) ?: return
            b.name.text = meta.label
            if (meta.version.isNotEmpty()) {
                b.appVersion.visibility = View.VISIBLE
                b.appVersion.text = meta.version
            }
            b.sub.visibility = View.VISIBLE
            b.sub.text = meta.pkg
        }

        /**
         * A file row's "size  time" line, with the **size** coloured [R.color.row_meta] and the
         * timestamp muted to match the idle selection check.
         *
         * ★ The colour is a span rather than the TextView's textColor: `meta` is one view shared by
         * every row kind — a directory's timestamp, a favourite's full path, a server's address,
         * restic's lock state, a search pattern — so tinting the view brightens all of those too.
         * Size is the one thing this file manager is built around, and it is the only part that
         * earns the extra contrast.
         *
         * Returns null when the entry has neither (virtual git entries etc.), which hides the line.
         */
        private fun usageMeta(file: XFile, bytes: Long): CharSequence {
            val text = SpannableStringBuilder(Format.size(bytes))
            text.setSpan(ForegroundColorSpan(ContextCompat.getColor(b.root.context, R.color.row_meta)),
                0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            dateMeta(file)?.let { text.append("  ").append(it) }
            return text
        }

        private fun fileMeta(file: XFile, bytes: Long = SizeProbes.known(file)): CharSequence? {
            if (file.scheme == "trash") return dateMeta(file)
            // When size is unknown (media servers don't give byte counts for photos) don't show the whole segment, don't write "0 B"
            val known = if (bytes > 0) file.copy(size = bytes) else file
            val size = known.takeIf { it.size > 0 || it.size == 0L && it.lastModified > 0 }
                ?.let(Format::sizeOrNull)
            val time = dateMeta(file)
            if (size == null) return time
            val sb = SpannableStringBuilder(size)
            sb.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(b.root.context, R.color.row_meta)),
                0,
                sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            if (time != null) sb.append("  ").append(time)
            return sb
        }

        private fun dateMeta(file: XFile): CharSequence? {
            val time = if (file.scheme == "trash")
                (FsRegistry.of(file) as? com.twig.app.TrashFileSystem)?.deletedAt(file) ?: 0L
                else file.lastModified
            if (time <= 0) return null
            val color = b.meta.currentTextColor
            val muted = androidx.core.graphics.ColorUtils.setAlphaComponent(color,
                (android.graphics.Color.alpha(color) * IDLE_CHECK_ALPHA + 0.5f).toInt())
            return SpannableStringBuilder(Format.time(time, b.root.context)).apply {
                setSpan(ForegroundColorSpan(muted), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }



        private fun setCounts(count: DirectoryCounts.Count) {
            fun bindCount(view: android.widget.TextView, res: Int, number: Int) {
                bindMetadataIcon(view, res, b.meta.currentTextColor)
                view.text = if (number > 999) "999+" else number.toString()
                view.visibility = if (number == 0) View.INVISIBLE else View.VISIBLE
            }
            bindCount(b.directoryCount, R.drawable.ic_count_folder, count.directories)
            bindCount(b.fileCount, R.drawable.ic_count_file, count.files)
            b.folderCounts.contentDescription = b.root.context.getString(R.string.folder_counts_description,
                b.directoryCount.text, b.fileCount.text)
            b.folderCounts.visibility = View.VISIBLE
            b.metaRow.visibility = View.VISIBLE
        }

        private fun setMeta(text: CharSequence?) {
            if (text.isNullOrBlank()) {
                b.meta.visibility = View.GONE
            } else {
                b.meta.visibility = View.VISIBLE
                b.meta.text = text
            }
            b.metaRow.visibility = if (b.meta.visibility == View.VISIBLE || b.folderCounts.visibility == View.VISIBLE ||
                b.permissions.visibility == View.VISIBLE || b.gitLineStats.visibility != View.GONE)
                View.VISIBLE else View.GONE
        }

        /** expanded=null hides the chevron (not expandable), otherwise shows ▶/▼. */
        private fun setIndicator(expanded: Boolean?) {
            if (expanded == null) {
                b.indicator.visibility = View.INVISIBLE
            } else {
                b.indicator.visibility = View.VISIBLE
                b.indicator.setImageResource(
                    if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right,
                )
            }
        }

        private fun iconVMargin(v: View, px: Int) {
            val lp = v.layoutParams as LinearLayout.LayoutParams
            if (lp.topMargin != px || lp.bottomMargin != px) {
                lp.topMargin = px
                lp.bottomMargin = px
                v.layoutParams = lp
            }
        }

        private fun size(v: View, dp: Int, dpi: Float) {
            val lp = v.layoutParams
            lp.width = (dp * dpi).toInt()
            lp.height = (dp * dpi).toInt()
            v.layoutParams = lp
        }
    }

    companion object {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val gitStatsDispatcher = Dispatchers.IO.limitedParallelism(1)
        private val plainHex = Regex("[0-9A-Fa-f]{8,}")
        private val colonSeparatedHex = Regex("[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){7,}")
        /** Row icon edge length (dp), scales with the row-height tier; the action-column icons also use this so both sides match. */
        fun rowIconDp(density: Int): Int = intArrayOf(22, 26, 30)[density]

        private const val TYPE_ROW = 0
        private const val TYPE_INFO = 1
        private const val TYPE_CELL = 2
        private const val TYPE_SQLITE_DATA = 3
        private const val TYPE_SQLITE_INFO = 4

        private const val IDLE_CHECK_ALPHA = 0.6f

        /** Partial-refresh marker: only the selection state has changed, the rest of the row (especially icon / thumbnail) doesn't need rebinding. */
        private val PAYLOAD_SELECTION = Any()
        private val PAYLOAD_APP_ICON = Any()
        private val PAYLOAD_PLAYBACK_PROGRESS = Any()

        private val listExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    }
}
