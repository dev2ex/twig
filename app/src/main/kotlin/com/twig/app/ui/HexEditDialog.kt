package com.twig.app.ui

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.content.Context
import android.graphics.Typeface
import android.graphics.Rect
import android.text.InputFilter
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.BackgroundColorSpan
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.text.TextUtils
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.twig.app.R
import com.twig.app.TextCodec
import kotlinx.coroutines.*
import java.nio.charset.Charset
import java.util.Locale

/** Bounded editing buffer with synchronized, byte-aligned before/after previews. */
internal class HexEditDialog(
    baseContext: Context,
    private val scope: CoroutineScope,
    private val size: Long,
    at: Long,
    count: Long,
    private val read: suspend (Long, Int) -> ByteArray,
    private val failure: (Throwable) -> Unit,
    private val apply: (Long, Long, ByteArray) -> Unit,
    private val initialByte: Int = 0,
    private val initialTextMode: Boolean = false,
) {
    private val palette = CodeColorTheme.resolve(baseContext)
    private val context = ContextThemeWrapper(baseContext,
        if (ColorUtils.calculateLuminance(palette.bg) > 0.5) androidx.appcompat.R.style.Theme_AppCompat_Light_Dialog_Alert
        else androidx.appcompat.R.style.Theme_AppCompat_Dialog_Alert)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private val expanded = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val offsetDigits = HexLayout.offsetDigits(size.coerceAtMost(Long.MAX_VALUE - HexEditData.MAX_BYTES) + HexEditData.MAX_BYTES)
    private val addressColor = palette.colors[HexPane.COLOR_DIM]
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(12))
    }
    private val legend = TextView(context).apply {
        id = R.id.hex_edit_changes; textSize = 12f; setTextColor(palette.fg)
        setPadding(0, 0, 0, dp(6)); visibility = View.GONE
    }
    private val before = Preview(R.string.hex_edit_old, R.id.hex_edit_old)
    private val location = TextView(context).apply {
        id = R.id.hex_edit_location
        text = context.getString(R.string.hex_edit_location, context.getString(R.string.hex_edit_range), at.toString(16).uppercase(Locale.ROOT), count)
        textSize = 18f; setTypeface(null, Typeface.BOLD); setTextColor(palette.fg)
        setPadding(dp(16), dp(16), dp(16), dp(8))
    }
    private val insert = CheckBox(context).apply {
        id = R.id.hex_edit_insert; setText(R.string.hex_edit_insert); setTextColor(palette.fg)
        buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.colors[HexPane.COLOR_ASCII], addressColor))
    }
    private val charsets = (listOf("UTF-8", "UTF-16LE", "UTF-16BE", "US-ASCII", "ISO-8859-1") + TextCodec.CANDIDATES).distinct()
    private val encoding = Spinner(context, Spinner.MODE_DROPDOWN).apply {
        id = R.id.hex_edit_encoding
        adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, charsets) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getView(position, convertView, parent).also {
                    (it as TextView).setTextColor(palette.fg)
                    it.textSize = 14f
                    if (expanded) {
                        it.gravity = android.view.Gravity.CENTER_VERTICAL
                        it.setPadding(dp(8), 0, dp(8), 0)
                    }
                }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                super.getDropDownView(position, convertView, parent).also {
                    (it as TextView).setTextColor(palette.fg)
                    it.textSize = 14f
                }
        }
        backgroundTintList = ColorStateList.valueOf(addressColor)
        setPopupBackgroundDrawable(ColorDrawable(palette.bg))
        contentDescription = context.getString(R.string.settings_text_charsets)
    }
    private val input = HexEditGrid(context).apply {
        id = R.id.hex_edit_input
        fileOffset = at
        offsetDigits = this@HexEditDialog.offsetDigits
        addressColor = this@HexEditDialog.addressColor
        setTextColor(palette.fg)
        characterColor = palette.colors[HexPane.COLOR_ASCII]
        setBackgroundColor(palette.bg)
        filters = arrayOf(InputFilter.LengthFilter(256 * 1024))
        setHint(R.string.hex_new_bytes)
    }
    private val after = EditablePreview()
    private val status = TextView(context).apply {
        setTextColor(palette.colors[0]); textSize = 12f; setPadding(0, dp(4), 0, dp(4))
        setText(R.string.hex_invalid_edit)
        visibility = View.INVISIBLE
    }
    val dialog: AlertDialog
    private var original = ByteArray(0)
    private val originalStart = at
    private val originalCount = count
    private var rangeReady = false
    private var controlsChanging = false
    private var readJob: Job? = null
    private var renderJob: Job? = null
    private var closed = false
    private val bpr = 8
    private var validBytes: ByteArray? = null
    private var displayedText: String? = null
    private var displayedBytes: ByteArray? = null
    private var syncingScroll = false
    private var alignment: HexEditDiff.Alignment? = null
    private val previewWidth get() = maxOf(before.contentWidth, input.contentWidth)
    private val options = LinearLayout(context).apply {
        gravity = android.view.Gravity.CENTER_VERTICAL; isBaselineAligned = false
    }
    private var titleBar: LinearLayout? = null
    private var previews: LinearLayout? = null
    private var layoutPending = false
    private var fitWidth = 0
    private var fitDirty = true
    private var previewScale = 1f
    private val charset get() = Charset.forName(charsets[encoding.selectedItemPosition.coerceAtLeast(0)])

    init {
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleLayout() }
        before.horizontal.setOnScrollChangeListener { _, x, _, _, _ ->
            syncScroll { after.horizontal.scrollTo(x, 0) }
        }
        after.horizontal.setOnScrollChangeListener { _, x, _, _, _ ->
            syncScroll { before.horizontal.scrollTo(x, 0) }
        }
        before.list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) syncScroll {
                    val map = alignment ?: return@syncScroll
                    val byte = before.scrollOffset().toDouble() / before.lineHeight * bpr
                    after.vertical.scrollTo(0, (map.editedOffset(byte) / bpr * input.rowHeight).toInt())
                }
            }
        })
        after.vertical.setOnScrollChangeListener { _, _, y, _, _ ->
            syncOriginalScroll(y)
        }
        if (expanded) { insert.textSize = 14f; insert.setPadding(0, 0, dp(8), 0) }
        options.addView(insert, LinearLayout.LayoutParams(-2, if (expanded) dp(48) else -2))
        options.addView(TextView(context).apply {
            setText(R.string.settings_text_charsets); textSize = 14f; setTextColor(palette.fg)
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }, LinearLayout.LayoutParams(-2, if (expanded) dp(48) else -2))
        options.addView(encoding, LinearLayout.LayoutParams(if (expanded) dp(144) else 0,
            if (expanded) dp(48) else -2, if (expanded) 0f else 1f))
        val title: View
        val body: View
        if (expanded) {
            content.setPadding(dp(8), 0, dp(8), dp(12))
            legend.setSingleLine(); legend.ellipsize = TextUtils.TruncateAt.END
            legend.setPadding(dp(8), 0, 0, 0)
            options.addView(legend, LinearLayout.LayoutParams(0, -2, 1f))
            content.addView(options)
            val columns = object : LinearLayout(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                    val naturalHeight = if (orientation == HORIZONTAL) maxOf(before.naturalHeight, after.naturalHeight)
                        else before.naturalHeight + after.naturalHeight
                    if (naturalHeight < measuredHeight) super.onMeasure(widthMeasureSpec,
                        MeasureSpec.makeMeasureSpec(naturalHeight, MeasureSpec.EXACTLY))
                }
            }
            previews = columns
            columns.addView(before.root); columns.addView(after.root)
            content.addView(columns, LinearLayout.LayoutParams(-1, 0, 1f))
            location.textSize = 16f; location.setSingleLine(); location.ellipsize = TextUtils.TruncateAt.END
            location.gravity = android.view.Gravity.CENTER_VERTICAL
            location.setPadding(dp(8), 0, 0, 0)
            title = LinearLayout(context).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 0, dp(8), 0)
                addView(location, LinearLayout.LayoutParams(0, dp(48), 1f))
                titleBar = this
            }
            body = content
        } else {
            content.addView(legend)
            content.addView(before.root, LinearLayout.LayoutParams(-1, -2))
            content.addView(View(context), LinearLayout.LayoutParams(1, dp(8)))
            content.addView(options)
            content.addView(after.root, LinearLayout.LayoutParams(-1, -2))
            title = location
            body = ScrollView(context).apply { isFillViewport = false; addView(content) }
        }
        content.addView(status)
        dialog = AlertDialog.Builder(context).setCustomTitle(title).setView(body)
            .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).create()
        dialog.setOnDismissListener { closed = true; readJob?.cancel(); renderJob?.cancel() }
        dialog.setOnShowListener {
            dialog.window?.decorView?.background?.mutate()?.setTint(palette.bg)
            dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel)?.setBackgroundColor(palette.bg)
            val buttonColors = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(addressColor, palette.colors[HexPane.COLOR_ASCII]))
            for (which in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE))
                dialog.getButton(which).setTextColor(buttonColors)
            if (expanded) {
                dialog.window?.apply {
                    setBackgroundDrawable(ColorDrawable(palette.bg))
                    setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
                dialog.findViewById<View>(androidx.appcompat.R.id.buttonPanel)?.visibility = View.GONE
                for (which in intArrayOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
                    val button = dialog.getButton(which)
                    (button.parent as ViewGroup).removeView(button)
                    button.minWidth = dp(48)
                    button.textSize = 14f
                    button.setPadding(dp(8), 0, dp(8), 0)
                    (title as LinearLayout).addView(button, LinearLayout.LayoutParams(-2, dp(48)))
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                input.finishComposition()
                val bytes = parseInput() ?: return@setOnClickListener
                if (!rangeReady) return@setOnClickListener
                if (bytes.contentEquals(original)) { dialog.dismiss(); return@setOnClickListener }
                dialog.dismiss()
                apply(originalStart, originalCount, bytes)
            }
            loadRange()
        }
        input.doAfterTextChanged { if (!controlsChanging) render() }
        insert.setOnCheckedChangeListener { _, checked -> input.finishComposition(); input.insertMode = checked }
        input.onInsertToggle = { insert.isChecked = !insert.isChecked }
        input.onColumnChange = { text -> switchMode(text) }
        encoding.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (!rangeReady) return
                if (input.textMode) {
                    input.finishComposition()
                    val bytes = validBytes
                    if (bytes != null) showText(bytes)
                }
                render()
            }
        }

    }

    fun show() { dialog.show() }
    private inline fun syncScroll(action: () -> Unit) {
        if (syncingScroll) return
        syncingScroll = true
        try { action() } finally { syncingScroll = false }
    }
    private fun syncOriginalScroll(y: Int = after.vertical.scrollY) = syncScroll {
        val map = alignment ?: return@syncScroll
        val byte = y.toDouble() / input.rowHeight * bpr
        val target = (map.originalOffset(byte) / bpr * before.lineHeight).toInt()
        before.list.scrollBy(0, target - before.scrollOffset())
    }
    private fun updatePreviewWidth() {
        fitDirty = true
        content.requestLayout()
        scheduleLayout()
    }

    private fun scheduleLayout() {
        if (closed || layoutPending) return
        layoutPending = true
        content.post { layoutPending = false; if (!closed) updateLayout() }
    }

    /** Apply geometry after layout or data changes, never while measuring child views. */
    private fun updateLayout() {
        val available = content.width - content.paddingLeft - content.paddingRight
        if (available <= 0) return
        if (!expanded) { fitPreview(available); return }
        before.setTableWidth(previewWidth)
        after.setTableWidth(previewWidth)
        val group = previews ?: return
        val wide = available >= dp(600)
        val panelWidth = minOf(if (wide) available / 2 else available, previewWidth + if (wide) dp(8) else 0)
        group.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        group.gravity = android.view.Gravity.LEFT or android.view.Gravity.TOP
        for (panel in listOf(before.root, after.root)) {
            val height = if (wide) -1 else 0
            val weight = if (wide) 0f else 1f
            val params = panel.layoutParams as LinearLayout.LayoutParams
            if (params.width != panelWidth || params.height != height || params.weight != weight)
                panel.layoutParams = LinearLayout.LayoutParams(panelWidth, height, weight)
        }
        before.root.setPadding(0, 0, if (wide) dp(8) else 0, if (wide) 0 else dp(8))
        val occupied = if (wide) panelWidth * 2 else available
        setWidth(options, occupied)
        titleBar?.let { setWidth(it, if (wide) occupied + content.paddingLeft + content.paddingRight else content.width) }
    }

    private fun setWidth(view: View, width: Int) {
        if (view.layoutParams.width != width) view.layoutParams = view.layoutParams.apply { this.width = width }
    }
    private fun fitPreview(available: Int) {
        val gutter = dp(6) + before.list.verticalScrollbarWidth + 2
        if (available <= gutter) return
        if (fitDirty || fitWidth != available) {
            fitDirty = false
            fitWidth = available
            val row = after.vertical.scrollY.toDouble() / input.rowHeight
            val baseWidth = maxOf(before.baseContentWidth, input.baseContentWidth)
            var scale = minOf(1f, (available - gutter).toFloat() / (baseWidth - gutter).coerceAtLeast(1))
            // Font hinting rounds glyph widths. Check the actual result rather than deriving
            // the next base width from a previously rounded, scaled rendering.
            for (attempt in 0..7) {
                input.setDisplayScale(scale)
                before.updateMetrics()
                after.updateMetrics()
                val width = previewWidth
                if (width <= available || attempt == 7) break
                scale *= (available - gutter).toFloat() / (width - gutter).coerceAtLeast(1) * 0.99f
            }
            previewScale = scale
            after.vertical.post {
                if (!closed && previewScale == scale) {
                    after.vertical.scrollTo(0, (row * input.rowHeight).toInt())
                    syncOriginalScroll()
                }
            }
        }
        before.setTableWidth(minOf(available, previewWidth))
        after.setTableWidth(minOf(available, previewWidth))
    }
    private fun byteTable() = object : LinearLayout(context) {
        init { orientation = VERTICAL }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            // HorizontalScrollView otherwise measures its child with an unspecified width.
            super.onMeasure(MeasureSpec.makeMeasureSpec(layoutParams.width, MeasureSpec.EXACTLY), heightMeasureSpec)
        }
    }
    private fun error(message: String?) {
        if (message != null) status.text = message
        status.visibility = if (message != null) View.VISIBLE else if (expanded) View.GONE else View.INVISIBLE
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = rangeReady && message == null && validBytes != null
    }
    private fun loadRange() {
        readJob?.cancel(); renderJob?.cancel()
        rangeReady = false; validBytes = null; input.isEnabled = false
        val start = originalStart
        val count = originalCount
        if (start !in 0..size || count !in 0..(size - start)) {
            error(context.getString(R.string.hex_invalid_edit)); return
        }
        if (count > HexEditData.MAX_BYTES) {
            error(context.getString(R.string.hex_edit_limit, HexEditData.MAX_BYTES)); return
        }
        error(context.getString(R.string.info_loading))
        readJob = scope.launch {
            try {
                val bytes = read(start, count.toInt())
                ensureActive()
                if (closed) return@launch
                original = bytes
                rangeReady = true; input.isEnabled = true
                input.requestFocus()
                controlsChanging = true
                input.setBuffer(HexEditData.hex(bytes), initialByte * 3)
                controlsChanging = false
                render()
                if (initialTextMode) input.selectColumn(true, initialByte)
                input.post {
                    if (!closed) dialog.window?.let { window ->
                        WindowInsetsControllerCompat(window, input).show(WindowInsetsCompat.Type.ime())
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (!closed) { dialog.dismiss(); failure(e) } }
        }
    }

    private fun parseInput(): ByteArray? = try {
        (if (input.textMode) {
            val text = input.text.toString()
            if (text == displayedText) displayedBytes ?: HexEditData.encode(text, charset)
            else HexEditData.encode(text, charset)
        }
        else HexEditorSession.parseBytes(input.text.toString())).also { require(it.size <= HexEditData.MAX_BYTES) }
    } catch (_: IllegalArgumentException) {
        validBytes = null
        error(context.getString(if (input.textMode) R.string.hex_edit_encode_error else R.string.hex_invalid_edit))
        null
    }
    private fun showText(bytes: ByteArray) {
        displayedText = HexEditData.decode(bytes, charset)
        displayedBytes = bytes
        controlsChanging = true
        try { input.setBuffer(displayedText!!) } finally { controlsChanging = false }
    }
    private fun switchMode(text: Boolean): Boolean {
        if (input.textMode == text) return true
        input.finishComposition()
        val bytes = parseInput() ?: return false
        input.textMode = text
        if (text) showText(bytes) else {
            controlsChanging = true
            try { input.setBuffer(HexEditData.hex(bytes)) } finally { controlsChanging = false }
        }
        input.setHint(if (text) R.string.hex_edit_text_hint else R.string.hex_new_bytes)
        render()
        return true
    }
    private fun render() {
        renderJob?.cancel()
        alignment = null
        if (!rangeReady || closed) return
        val bytes = parseInput() ?: run { after.update(null); return }
        if (input.textMode) { displayedText = input.text.toString(); displayedBytes = bytes }
        after.update(bytes)
        validBytes = bytes
        error(null)
        val cs = charset
        val old = original
        val width = bpr
        renderJob = scope.launch {
            delay(60)
            val (tokens, changes, map) = withContext(Dispatchers.Default) {
                val changes = HexEditDiff.compare(old, bytes) { ensureActive() }
                Triple(HexEditData.textTokens(old, cs) { ensureActive() }, changes,
                    changes.alignment { ensureActive() })
            }
            if (closed) return@launch
            alignment = map
            before.update(old, tokens, changes.original, width)
            updatePreviewWidth()
            before.list.post { if (!closed && alignment === map) syncOriginalScroll() }
            input.setChanges(changes.edited)
            val labels = listOf(
                context.getString(R.string.hex_edit_added, changes.added) to HexEditDiff.ADD_BG,
                context.getString(R.string.hex_edit_deleted, changes.deleted) to HexEditDiff.DELETE_BG,
                context.getString(R.string.hex_edit_modified, changes.modified) to HexEditDiff.MODIFY_BG)
            val text = SpannableString(labels.joinToString("  ") { it.first })
            var start = 0
            for ((label, color) in labels) {
                text.setSpan(BackgroundColorSpan(color), start, start + label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                start += label.length + 2
            }
            legend.text = text
            legend.visibility = if (changes.added + changes.deleted + changes.modified > 0) View.VISIBLE else View.GONE
        }
    }

    private inner class EditablePreview {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; id = R.id.hex_edit_new }
        private val heading = TextView(context).apply { textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(palette.fg) }
        private val ruler = TextView(context).apply {
            id = R.id.hex_edit_ruler
            typeface = Typeface.MONOSPACE; textSize = 14f; setTextColor(addressColor)
            includeFontPadding = false; setSingleLine(); textDirection = View.TEXT_DIRECTION_LTR
            text = " ".repeat(offsetDigits + 2) + "00 01 02 03 04 05 06 07"
        }
        private val table = byteTable()
        val horizontal = LayoutInflater.from(context).inflate(R.layout.view_hex_edit_table, root, false) as HorizontalScrollView
        val vertical = LayoutInflater.from(context).inflate(R.layout.view_hex_edit_scroll, table, false) as ScrollView
        val naturalHeight get() = root.measuredHeight - vertical.measuredHeight + input.rowCount * input.rowHeight
        fun setTableWidth(width: Int) {
            if (table.layoutParams.width != width) table.layoutParams = table.layoutParams.apply { this.width = width }
        }
        fun updateMetrics() {
            ruler.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, input.textSize)
            ruler.layoutParams = ruler.layoutParams.apply { height = input.rowHeight }
        }
        init {
            horizontal.isFillViewport = false
            if (!expanded) horizontal.isHorizontalScrollBarEnabled = false
            root.addView(heading)
            table.addView(ruler, LinearLayout.LayoutParams(-1, input.rowHeight))
            vertical.addView(input, FrameLayout.LayoutParams(-1, -2))
            table.addView(vertical, if (expanded) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, input.rowHeight))
            val columns = offsetDigits + 2 + 8 * 3 - 1 + 3 + 8 * 2
            horizontal.addView(table, FrameLayout.LayoutParams(kotlin.math.ceil(ruler.paint.measureText("0") * columns).toInt() + dp(6), if (expanded) -1 else -2))
            root.addView(horizontal, if (expanded) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, -2))
            input.onRowsChanged = {
                if (!expanded) {
                    val height = input.rowHeight * input.rowCount.coerceIn(1, 8)
                    if (vertical.layoutParams.height != height) vertical.layoutParams = LinearLayout.LayoutParams(-1, height)
                }
            }
            if (expanded) vertical.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top < oldBottom - oldTop) {
                    val caret = input.caretBoundsIfVisible(Rect(horizontal.scrollX, vertical.scrollY,
                        horizontal.scrollX + horizontal.width, vertical.scrollY + oldBottom - oldTop))
                    if (caret != null && caret.bottom > vertical.scrollY + vertical.height)
                        vertical.scrollTo(0, caret.bottom - vertical.height)
                }
            }
        }
        fun update(value: ByteArray?) {
            heading.text = context.getString(R.string.hex_edit_preview_title, context.getString(R.string.hex_edit_new), value?.size ?: 0)
            input.update(value, charset)
            updatePreviewWidth()
        }
    }

    private inner class Preview(private val title: Int, id: Int) {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val heading = TextView(context).apply { setText(title); textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(palette.fg) }
        private val ruler = TextView(context).apply {
            this.id = R.id.hex_edit_ruler
            typeface = Typeface.MONOSPACE; textSize = 14f; setTextColor(addressColor)
            includeFontPadding = false; setSingleLine(); ellipsize = null
            textDirection = View.TEXT_DIRECTION_LTR
            setPadding(0, 0, dp(6), 0)
        }
        private val table = byteTable()
        val horizontal = LayoutInflater.from(context).inflate(R.layout.view_hex_edit_table, root, false) as HorizontalScrollView
        val list = (LayoutInflater.from(context).inflate(R.layout.view_hex_edit_preview, table, false) as RecyclerView).apply {
            this.id = id
            layoutManager = LinearLayoutManager(context)
            isNestedScrollingEnabled = false; itemAnimator = null
        }
        private var bytes = ByteArray(0)
        private var changes = ByteArray(0)
        private var tokens = emptyMap<Int, List<HexEditData.TextToken>>()
        private var rows: List<String> = emptyList()
        private var width = 8
        var lineHeight = maxOf(dp(22), (android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_SP, 14f, context.resources.displayMetrics) * 20 / 14).toInt())
            private set
        var contentWidth = 0
            private set
        var baseContentWidth = 0
            private set
        val naturalHeight get() = root.measuredHeight - list.measuredHeight + rows.size.coerceAtLeast(1) * lineHeight
        fun setTableWidth(width: Int) {
            if (table.layoutParams.width != width) table.layoutParams = table.layoutParams.apply { this.width = width }
        }
        fun updateMetrics() {
            ruler.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, input.textSize)
            lineHeight = input.rowHeight
            ruler.layoutParams = ruler.layoutParams.apply { height = lineHeight }
            if (!expanded) list.layoutParams = list.layoutParams.apply { height = lineHeight * rows.size.coerceIn(1, 8) }
            contentWidth = measureWidth(ruler.paint)
            rowAdapter.notifyDataSetChanged()
        }
        fun scrollOffset(): Int {
            val manager = list.layoutManager as LinearLayoutManager
            val first = manager.findFirstVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION) return 0
            return first * lineHeight - (manager.findViewByPosition(first)?.top ?: 0)
        }
        private val rowAdapter = object : RecyclerView.Adapter<Holder>() {
            override fun getItemCount() = rows.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder = Holder(TextView(context).apply {
                typeface = Typeface.MONOSPACE; textSize = 14f; setTextColor(palette.fg)
                includeFontPadding = false; setSingleLine(); ellipsize = null
                textDirection = View.TEXT_DIRECTION_LTR
                setPadding(0, 0, dp(6), 0)
                layoutParams = RecyclerView.LayoutParams(-1, this@Preview.lineHeight)
            })
            override fun onBindViewHolder(holder: Holder, position: Int) {
                holder.text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ruler.textSize)
                holder.text.layoutParams = holder.text.layoutParams.apply { height = lineHeight }
                val start = position * width
                val end = minOf(start + width, bytes.size)
                val hex = HexEditData.hex(bytes.copyOfRange(start, end)).padEnd(width * 3 - 1)
                val address = (originalStart + start).toString(16).uppercase(Locale.ROOT).padStart(offsetDigits, '0')
                val prefix = "$address  "
                val text = SpannableString("$prefix$hex │ ${rows[position]}")
                text.setSpan(ForegroundColorSpan(addressColor), 0, address.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val textStart = prefix.length + hex.length + 3
                if (textStart < text.length) text.setSpan(ForegroundColorSpan(palette.colors[HexPane.COLOR_ASCII]),
                    textStart, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text.setSpan(ForegroundColorSpan((addressColor and 0x00FFFFFF) or HexPane.DIVIDER_ALPHA),
                    prefix.length + hex.length + 1, textStart - 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                for (index in start until end) {
                    val color = HexEditDiff.background(changes.getOrElse(index) { HexEditDiff.SAME })
                    if (color != 0) text.setSpan(BackgroundColorSpan(color), prefix.length + (index - start) * 3,
                        prefix.length + (index - start) * 3 + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                var character = textStart
                for (token in tokens[position].orEmpty()) {
                    val color = HexEditDiff.background(HexEditDiff.kind(changes, token.byte, token.endByte))
                    if (color != 0 && token.text.isNotEmpty()) text.setSpan(BackgroundColorSpan(color), character,
                        character + token.text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    character += token.text.length
                }
                holder.text.text = text
            }
        }
        private fun updateRuler() {
            ruler.text = " ".repeat(offsetDigits + 2) +
                HexEditData.hex(ByteArray(width) { it.toByte() })
        }
        init {
            horizontal.isFillViewport = false
            if (!expanded) horizontal.isHorizontalScrollBarEnabled = false
            root.addView(heading)
            table.addView(ruler, LinearLayout.LayoutParams(-1, lineHeight))
            table.addView(list, if (expanded) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, lineHeight))
            val columns = offsetDigits + 2 + 8 * 3 - 1 + 3 + 8 * 2
            val tableWidth = kotlin.math.ceil(ruler.paint.measureText("0") * columns).toInt() + dp(6)
            horizontal.addView(table, FrameLayout.LayoutParams(tableWidth, if (expanded) -1 else -2))
            root.addView(horizontal, if (expanded) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, -2))
            list.adapter = rowAdapter
            var downX = 0f
            var downY = 0f
            val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            list.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x; downY = event.y
                        if (list.canScrollVertically(-1) || list.canScrollVertically(1)) list.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = kotlin.math.abs(event.x - downX)
                        val dy = kotlin.math.abs(event.y - downY)
                        if (dx > slop && dx > dy) list.parent.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
        fun update(value: ByteArray, text: List<HexEditData.TextToken>, kinds: ByteArray, bpr: Int) {
            bytes = value; changes = kinds; width = bpr
            tokens = text.groupBy { it.byte / width }
            rows = List((value.size + width - 1) / width) { row -> tokens[row].orEmpty().joinToString("") { it.text } }
            heading.text = context.getString(R.string.hex_edit_preview_title, context.getString(title), value.size)
            updateRuler()
            contentWidth = measureWidth(ruler.paint)
            baseContentWidth = measureWidth(android.text.TextPaint(ruler.paint).apply {
                textSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                    14f, context.resources.displayMetrics)
            })
            if (!expanded) list.layoutParams = LinearLayout.LayoutParams(-1, lineHeight * rows.size.coerceIn(1, 8))
            rowAdapter.notifyDataSetChanged()
        }
        private fun measureWidth(paint: android.graphics.Paint): Int {
            val prefix = "0".repeat(offsetDigits) + "  " + HexEditData.hex(ByteArray(width)) + " │ "
            return kotlin.math.ceil(maxOf(paint.measureText(prefix + "00"),
                rows.maxOfOrNull { paint.measureText(prefix + it) } ?: 0f)).toInt() + dp(6) + list.verticalScrollbarWidth
        }
    }
    private class Holder(val text: TextView) : RecyclerView.ViewHolder(text)
}
