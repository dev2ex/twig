package com.twig.app.ui.pane

import android.app.Activity
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.twig.app.R
import com.twig.app.sqlite.SqliteSession
import com.twig.core.XFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.twig.app.ui.MenuAct
import com.twig.app.ui.SaveAsDialog
import com.twig.app.ui.share.PickerActivity
import com.twig.app.ui.sqlite.SqliteBlobDialog
import com.twig.app.ui.sqlite.SqliteCellDialog
import com.twig.app.ui.pane.SqliteDataNode
import com.twig.app.ui.sqlite.SqliteHighlight
import com.twig.app.ui.pane.SqliteNode
import com.twig.app.ui.pane.SqliteQueryNode
import com.twig.app.ui.sqlite.SqliteRowDraft
import com.twig.app.ui.sqlite.SqliteRowDrawer
import com.twig.app.ui.pane.SqliteSearchNode
import com.twig.app.ui.pane.SqliteTableNode
import com.twig.app.ui.item
import com.twig.app.ui.showActionMenu
import com.twig.app.ui.showNameInput

internal class PaneSqliteActions(
    private val pane: PaneFragment,
    private val rows: () -> List<PaneViewModel.Node>,
    private val scrollToQuery: (String) -> Unit,
) {
    fun promptSqliteSql(node: PaneViewModel.FileNode, initial: String? = null, table: String? = null) {
        val history = com.twig.app.sqlite.SqliteQueryHistory(pane.requireContext())
        val input = EditText(pane.requireContext()).apply {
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
        val dialog = AlertDialog.Builder(pane.requireContext()).setTitle(R.string.sqlite_sql_query).setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setNeutralButton(R.string.history_title, null)
            .setPositiveButton(R.string.sqlite_sql_run, null).create()
        val stopHighlight = SqliteHighlight.edit(input, pane.viewLifecycleOwner.lifecycleScope)
        dialog.setOnDismissListener { stopHighlight() }
        dialog.showNameInput(input)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val sql = input.text.toString().trim()
            val statement = try {
                com.twig.app.sqlite.SqliteSql.statement(pane.requireContext(), sql, allowWrites = true)
            } catch (e: IllegalArgumentException) {
                input.error = e.message
                return@setOnClickListener
            }
            if (statement.writes) {
                if (!com.twig.app.sqlite.SqliteSession.supportsSqlWrites(node.file)) {
                    input.error = pane.getString(R.string.sqlite_sql_write_local)
                    return@setOnClickListener
                }
                AlertDialog.Builder(pane.requireContext())
                    .setMessage(pane.getString(R.string.sqlite_sql_write_confirm, node.file.name))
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
                        pane.viewLifecycleOwner.lifecycleScope.launch {
                            try {
                                val affected = pane.viewModel.executeSqliteWrite(node, statement.sql)
                                if (input.isAttachedToWindow && pane.isAdded) {
                                    dialog.dismiss()
                                    pane.toast(pane.getString(R.string.sqlite_sql_changes, affected))
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (input.isAttachedToWindow && pane.isAdded) {
                                    input.error = pane.getString(R.string.viewer_save_failed, e.message.orEmpty())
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
                scrollToQuery(node.key)
                pane.viewModel.startSqliteSql(node, sql)
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val recent = history.recent(node.file)
            if (recent.isEmpty()) pane.toast(pane.getString(R.string.history_empty))
            else AlertDialog.Builder(pane.requireContext()).setTitle(R.string.sqlite_sql_query)
                .setItems(recent.map { SqliteHighlight.text(pane.requireContext(), it) }.toTypedArray()) { _, index -> input.setText(recent[index]); input.setSelection(input.length()) }
                .setNeutralButton(R.string.history_clear) { _, _ -> history.clear(node.file) }
                .setNegativeButton(R.string.dialog_cancel, null).show()
        }
    }

    fun sqliteQueryMenu(node: SqliteQueryNode) {
        val source = rows().filterIsInstance<PaneViewModel.FileNode>().firstOrNull { it.key == node.owner } ?: return
        val actions = ArrayList<MenuAct>()
        actions.item(pane.getString(R.string.sqlite_sql_edit), R.drawable.ic_edit) { promptSqliteSql(source, node.sql) }
        actions.item(pane.getString(R.string.sqlite_sql_rerun), R.drawable.ic_refresh) { pane.viewModel.startSqliteSql(source, node.sql) }
        node.state?.let { state ->
            actions.item(pane.getString(R.string.sqlite_export_csv), R.drawable.ic_save) {
                exportSqliteCsv(SqliteDataNode(node.owner, node.depth + 1, state))
            }
        }
        actions.item(pane.getString(if (node.running) R.string.dialog_cancel else R.string.dialog_close), R.drawable.ic_close) {
            pane.viewModel.closeSqliteQuery(node)
        }
        showActionMenu(pane.requireContext(), pane.getString(R.string.sqlite_sql_result), actions)
    }

    var lastSqliteQuery = ""
        private set

    fun promptSqliteSearch(node: PaneViewModel.FileNode, initial: String = lastSqliteQuery, table: String? = null) {
        val input = EditText(pane.requireContext()).apply {
            hint = pane.getString(R.string.sqlite_search_hint)
            setText(initial)
            setSelection(text.length)
        }
        AlertDialog.Builder(pane.requireContext())
            .setTitle(listOfNotNull(pane.getString(R.string.action_search), table).joinToString(" · "))
            .setView(input)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) {
                    lastSqliteQuery = query
                    pane.viewModel.startSqliteSearch(node, query, table)
                }
            }.show()
    }

    fun sqliteSearchMenu(node: SqliteSearchNode) {
        val source = rows().filterIsInstance<PaneViewModel.FileNode>().firstOrNull { it.key == node.owner } ?: return
        val actions = ArrayList<MenuAct>()
        actions.item(pane.getString(R.string.action_search), R.drawable.ic_search) { promptSqliteSearch(source, node.query, node.table) }
        if (node.table != null) {
            val table = rows().filterIsInstance<SqliteTableNode>()
                .firstOrNull { it.owner == node.owner && it.state.table.name == node.table }
            if (table != null) actions.item(pane.getString(R.string.sqlite_export_csv), R.drawable.ic_save) {
                val state = rows().filterIsInstance<SqliteDataNode>()
                    .firstOrNull { it.owner == node.owner && it.state.query == node.query && it.state.table.name == node.table }?.state
                    ?: table.state.copy(query = node.query, sort = null)
                exportSqliteCsv(table.copy(state = state))
            }
        }
        actions.item(pane.getString(R.string.action_refresh), R.drawable.ic_refresh) { pane.viewModel.startSqliteSearch(source, node.query, node.table) }
        actions.item(pane.getString(R.string.dialog_close), R.drawable.ic_close) { pane.viewModel.closeSqliteSearch(node) }
        showActionMenu(pane.requireContext(), pane.getString(R.string.search_result_title, node.matches), actions)
    }

    private var sqliteFilterJob: kotlinx.coroutines.Job? = null

    fun showSqliteFilter(node: SqliteDataNode, column: Int) {
        val spec = node.state.table.visibleColumns.getOrNull(column) ?: return
        if (spec.type.contains("BLOB", ignoreCase = true)) return
        val actions = ArrayList<MenuAct>()
        actions.item(pane.getString(R.string.sqlite_filter_values), R.drawable.ic_filter) { showSqliteFilterValues(node, column) }
        actions.item(pane.getString(R.string.sqlite_filter_keyword), R.drawable.ic_search) { promptSqliteFilter(node, column, keyword = true) }
        actions.item(pane.getString(R.string.sqlite_filter_custom), R.drawable.ic_edit) { promptSqliteFilter(node, column, keyword = false) }
        if (node.state.filters.any { it.column == spec.name }) {
            actions.item(pane.getString(R.string.sqlite_filter_clear), R.drawable.ic_close) { pane.viewModel.sqliteFilter(node, column, emptyList()) }
        }
        showActionMenu(pane.requireContext(), pane.getString(R.string.sqlite_filter_title, spec.name), actions)
    }

    private fun promptSqliteFilter(node: SqliteDataNode, column: Int, keyword: Boolean) {
        val spec = node.state.table.visibleColumns.getOrNull(column) ?: return
        val current = node.state.filters.firstOrNull { it.column == spec.name }?.condition
        val input = EditText(pane.requireContext()).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            hint = if (keyword) pane.getString(R.string.sqlite_filter_keyword) else ">= 18 / LIKE '%abc%' / IS NULL"
            setText(if (keyword) current?.keyword.orEmpty() else current?.expression.orEmpty())
            setSelection(text.length)
        }
        val content = LinearLayout(pane.requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
            addView(TextView(context).apply { setText(if (keyword) R.string.sqlite_filter_keyword_hint else R.string.sqlite_filter_custom_hint) })
            addView(input)
        }
        val builder = AlertDialog.Builder(pane.requireContext())
            .setTitle(pane.getString(R.string.sqlite_filter_title, spec.name))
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
                    input.error = pane.getString(R.string.sqlite_filter_invalid)
                } else {
                    pane.viewModel.sqliteFilter(node, column, emptyList(), condition)
                    dialog.dismiss()
                }
            }
            if (!keyword) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val operators = com.twig.app.sqlite.SqliteOperator.entries
                AlertDialog.Builder(pane.requireContext())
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
        val loading = AlertDialog.Builder(pane.requireContext())
            .setTitle(pane.getString(R.string.sqlite_filter_title, spec.name))
            .setMessage(R.string.sqlite_loading)
            .setNegativeButton(R.string.dialog_cancel, null).create()
        loading.setOnDismissListener { sqliteFilterJob?.cancel() }
        loading.show()
        sqliteFilterJob = pane.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val options = pane.viewModel.sqliteFilterOptions(node, column) ?: return@launch
                val selected = node.state.filters.firstOrNull { it.column == spec.name }?.values.orEmpty()
                // Retain selected values that have fallen out of the top ten after another filter changed.
                val values = (options.map { it.value } + selected).distinct()
                val labels = values.map { value ->
                    val text = when {
                        value.kind == 'n' -> "NULL"
                        value.kind == 't' && value.text.isEmpty() -> pane.getString(R.string.sqlite_filter_empty_text)
                        else -> value.text.replace('\n', ' ').replace('\r', ' ').take(160) +
                            if (value.text.length > 160) "…" else ""
                    }
                    text + (options.firstOrNull { it.value == value }?.let { " · ${it.count}" } ?: "") +
                        if (value.truncated) " " + pane.getString(R.string.sqlite_filter_oversized) else ""
                }
                val list = android.widget.ListView(pane.requireContext()).apply {
                    choiceMode = android.widget.ListView.CHOICE_MODE_MULTIPLE
                    adapter = object : ArrayAdapter<String>(context,
                        android.R.layout.simple_list_item_multiple_choice, labels) {
                        override fun areAllItemsEnabled() = values.none { it.truncated }
                        override fun isEnabled(position: Int) = !values[position].truncated
                    }
                    values.forEachIndexed { index, value -> setItemChecked(index, value in selected) }
                }
                val builder = AlertDialog.Builder(pane.requireContext())
                    .setTitle(pane.getString(R.string.sqlite_filter_title, spec.name))
                    .setNegativeButton(R.string.dialog_cancel, null)
                    .setNeutralButton(R.string.sqlite_filter_clear) { _, _ -> pane.viewModel.sqliteFilter(node, column, emptyList()) }
                    .setPositiveButton(R.string.dialog_ok) { _, _ ->
                        pane.viewModel.sqliteFilter(node, column, values.filterIndexed { index, _ -> list.isItemChecked(index) })
                    }
                if (values.isEmpty()) builder.setMessage(R.string.sqlite_no_rows) else builder.setView(list)
                loading.setOnDismissListener(null)
                loading.dismiss()
                builder.show()
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { pane.toast(e.message?.takeIf { message -> message.isNotBlank() } ?: pane.getString(R.string.sqlite_read_failed)) }
            finally { loading.setOnDismissListener(null); loading.dismiss() }
        }
    }

    private var sqliteCellJob: kotlinx.coroutines.Job? = null
    private var sqliteRowDrawer: SqliteRowDrawer? = null
    private var sqliteBlobSelection: ((XFile) -> Unit)? = null
    private val sqliteBlobPicker = pane.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val selected = sqliteBlobSelection
        sqliteBlobSelection = null
        if (result.resultCode != Activity.RESULT_OK || selected == null) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val scheme = data.getStringExtra(PickerActivity.EXTRA_PICKED_SCHEME) ?: return@registerForActivityResult
        val path = data.getStringExtra(PickerActivity.EXTRA_PICKED_PATH) ?: return@registerForActivityResult
        selected(XFile(scheme, path, false, displayName = data.getStringExtra(PickerActivity.EXTRA_PICKED_NAME)))
    }

    private val saveAsDialog = SaveAsDialog(pane)

    fun exportSqliteCsv(node: SqliteNode) {
        val columns = node.state.table.visibleColumns.map { it.name }
        val selected = BooleanArray(columns.size) { true }
        val dialog = AlertDialog.Builder(pane.requireContext())
            .setTitle(R.string.sqlite_export_columns)
            .setMultiChoiceItems(columns.toTypedArray(), selected) { alert, _, _ ->
                (alert as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = selected.any { it }
            }
            .setNeutralButton(R.string.action_select_all, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.sqlite_export_csv) { _, _ ->
                val names = columns.filterIndexed { index, _ -> selected[index] }.toSet()
                val writer = pane.viewModel.sqliteCsvWriter(node, names) ?: return@setPositiveButton
                val name = if (node.state.execution == null) node.state.table.name else pane.getString(R.string.sqlite_sql_result)
                saveAsDialog.offerStream(name.take(100) + ".csv", write = writer) {
                    pane.viewModel.refreshOnResume()
                    pane.host?.siblingOf(pane)?.viewModel?.refreshOnResume()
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

    fun showSqliteCell(node: SqliteDataNode, row: Int, column: Int) {
        sqliteCellJob?.cancel()
        sqliteCellJob = pane.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val draft = try {
                    pane.viewModel.sqliteRowEditor(node, row)
                } catch (_: android.database.sqlite.SQLiteBlobTooBigException) {
                    null
                }
                if (draft != null) {
                    openSqliteRowDrawer(node, column, draft)
                    return@launch
                }
                openSqliteCellDetails(node, row, column)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { pane.toast(e.message?.takeIf { it.isNotBlank() } ?: pane.getString(R.string.sqlite_read_failed)) }
        }
    }

    fun showNewSqliteRow(node: SqliteNode, column: Int = 0) {
        sqliteCellJob?.cancel()
        sqliteCellJob = pane.viewLifecycleOwner.lifecycleScope.launch {
            try {
                val draft = pane.viewModel.sqliteNewRowEditor(node) ?: return@launch
                openSqliteRowDrawer(node, column, draft)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { pane.toast(e.message?.takeIf { it.isNotBlank() } ?: pane.getString(R.string.sqlite_read_failed)) }
        }
    }

    private fun openSqliteRowDrawer(node: SqliteNode, column: Int, draft: SqliteRowDraft) {
        sqliteRowDrawer?.dismiss()
        sqliteRowDrawer = SqliteRowDrawer(pane.requireActivity(), pane.viewLifecycleOwner, pane.viewLifecycleOwner.lifecycleScope,
            node.state.table, column, draft,
            pickFile = { selected ->
                sqliteBlobSelection = selected
                try {
                    sqliteBlobPicker.launch(PickerActivity.pathIntentAny(
                        pane.requireContext(), pane.getString(R.string.sqlite_blob_select_file)))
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
        val value = pane.viewModel.sqliteCell(node, row, column) ?: return
        val title = node.state.table.visibleColumns[column].name
        if (value.kind == 'b') {
            val reader = pane.viewModel.sqliteBlobReader(node, row, column, value.length) ?: return
            showSqliteBlob(title, value.length, reader)
        } else SqliteCellDialog.show(pane.requireContext(), title, value)
    }

    private fun showSqliteBlob(title: String, size: Long, reader: suspend (Long, Int) -> ByteArray) {
        SqliteBlobDialog.show(pane.requireContext(), title, size, pane.viewLifecycleOwner.lifecycleScope,
            onSave = {
                saveAsDialog.offer(title.take(60) + ".bin", size, reader) {
                    pane.viewModel.refreshOnResume()
                    pane.host?.siblingOf(pane)?.viewModel?.refreshOnResume()
                }
            }, read = reader)
    }

    fun destroyView() {
        sqliteBlobSelection = null
        sqliteRowDrawer?.dismiss()
        sqliteRowDrawer = null
        saveAsDialog.destroy()
    }
}
