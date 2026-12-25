package com.galiais.agent.ui.files

import com.galiais.agent.ui.HorizontalDivider
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.SqliteColumnMeta
import com.galiais.agent.engine.fs.SqliteEditorEngine
import com.galiais.agent.engine.fs.SqliteQueryResult
import com.galiais.agent.engine.fs.SqliteSchemaSnapshot
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.KeepAliveTabHost
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.PrimaryPillButton
import com.galiais.agent.ui.SegmentedPillBar
import com.galiais.agent.ui.SelectableChip
import com.galiais.agent.ui.computeStringTableColumnWidthsDp
import com.galiais.agent.ui.expandTableColumnWidthsToFill
import com.galiais.agent.ui.galiaisTextFieldColors
import com.galiais.agent.ui.rememberMeasuredPlainTableHeaderWidthsDp
import com.galiais.agent.ui.resolveTableColumnWidthsDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** 升级版 SQLite 读写编辑器（Schema/DDL 视图 · 单元格编辑 · 增删行 · 读写 SQL · CSV/SQL 导出）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SqliteProEditorViewer(app: GaliaisApplication, file: File, writable: Boolean) {
    val scope = rememberCoroutineScope()
    var schema by remember(file) { mutableStateOf<SqliteSchemaSnapshot?>(null) }
    var selectedTable by remember(file) { mutableStateOf<String?>(null) }
    var tableColumns by remember(file) { mutableStateOf<List<SqliteColumnMeta>>(emptyList()) }
    var result by remember(file) { mutableStateOf<SqliteQueryResult?>(null) }
    var modeTab by remember(file) { mutableIntStateOf(0) } // 0=数据, 1=结构/DDL
    var sqlInput by remember(file) { mutableStateOf("") }
    var allowWriteSql by remember(file) { mutableStateOf(false) }
    var offset by remember(file) { mutableIntStateOf(0) }
    var error by remember(file) { mutableStateOf<String?>(null) }
    var reloadNonce by remember(file) { mutableIntStateOf(0) }
    var editingCell by remember(file, result) { mutableStateOf<Triple<Long, String, String?>?>(null) }
    var showInsertRow by remember(file, result) { mutableStateOf(false) }
    var queryId by remember(file) { mutableIntStateOf(0) }
    val editableTable = result?.editableTable(selectedTable, writable)

    fun loadTable(table: String, pageOffset: Int = 0) {
        if (table != selectedTable) return
        val request = ++queryId
        result = null
        tableColumns = emptyList()
        scope.launch {
            error = null
            runCatching {
                withContext(Dispatchers.IO) {
                    val cols = SqliteEditorEngine.getTableColumns(file, table)
                    val qr = SqliteEditorEngine.queryTablePage(file, table, limit = 100, offset = pageOffset)
                    cols to qr
                }
            }.onSuccess { (cols, qr) ->
                if (request != queryId || selectedTable != table) return@onSuccess
                tableColumns = cols; result = qr; offset = pageOffset
            }.onFailure { if (request == queryId) error = it.message }
        }
    }

    LaunchedEffect(file, reloadNonce) {
        val version = queryId
        runCatching { withContext(Dispatchers.IO) { SqliteEditorEngine.inspectSchema(file) } }
            .onSuccess { snap ->
                schema = snap
                if (version != queryId) return@onSuccess
                val target = selectedTable?.takeIf { t -> snap.tables.any { it.name == t } } ?: snap.tables.firstOrNull()?.name
                selectedTable = target
                result = null
                tableColumns = emptyList()
                if (target != null) {
                    if (sqlInput.isBlank()) sqlInput = "SELECT * FROM \"$target\" LIMIT 100"
                    loadTable(target, offset)
                }
            }
            .onFailure { error = "无法打开 SQLite：${it.message}" }
    }

    val hScroll = rememberScrollState()
    Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        schema?.let { s ->
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                items(s.tables, key = { it.name }) { t ->
                    SelectableChip("${t.name} · ${t.rowCount}", selected = selectedTable == t.name, onClick = {
                        selectedTable = t.name
                        sqlInput = "SELECT * FROM \"${t.name}\" LIMIT 100"
                        loadTable(t.name, 0)
                    })
                }
            }
            SegmentedPillBar(
                options = listOf(0 to "数据表", 1 to "结构 / 索引 / 触发器"),
                selected = modeTab,
                onSelect = { modeTab = it },
                compact = true,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!writable) Text("只读副本 · 可另存为", color = G.inkMuted)
                if (editableTable != null) {
                    CompactActionButton("新增行", icon = GaliaisIcons.Add, tonal = true, onClick = { showInsertRow = true })
                    CompactActionButton("导出 CSV", onClick = {
                        val tbl = selectedTable ?: return@CompactActionButton
                        scope.launch {
                            runCatching {
                                val out = File(file.parentFile ?: app.filesDir, "${file.nameWithoutExtension}_$tbl.csv")
                                val n = withContext(Dispatchers.IO) { SqliteEditorEngine.exportTableToCsv(file, tbl, out) }
                                out.name to n
                            }.onSuccess { (name, n) -> app.conversations.notify("已导出 $n 行到 $name") }
                                .onFailure { app.conversations.notify("导出失败：${it.message}") }
                        }
                    })
                }
                if (writable) CompactActionButton("导出 SQL", onClick = {
                    scope.launch {
                        runCatching {
                            val out = File(file.parentFile ?: app.filesDir, "${file.nameWithoutExtension}_dump.sql")
                            val n = withContext(Dispatchers.IO) { SqliteEditorEngine.exportDatabaseToSql(file, out) }
                            out.name to n
                        }.onSuccess { (name, n) -> app.conversations.notify("已导出 $n 条 SQL 记录至 $name") }
                            .onFailure { app.conversations.notify("导出失败：${it.message}") }
                    }
                })
            }
        }

        KeepAliveTabHost(
            activeTab = modeTab,
            tabOrder = listOf(0, 1),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { activeMode ->
            if (activeMode == 1) {
                SqliteSchemaObjectsView(schema = schema, columns = tableColumns, selectedTable = selectedTable, modifier = Modifier.fillMaxSize())
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GaliaisTextField(
                            value = sqlInput,
                            onValueChange = { sqlInput = it },
                            label = { Text(if (allowWriteSql) "读写 SQL" else "只读 SQL") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.weight(1f),
                        )
                        if (writable) SelectableChip(if (allowWriteSql) "可写" else "只读", selected = allowWriteSql, onClick = { allowWriteSql = !allowWriteSql })
                        PrimaryPillButton("执行", enabled = sqlInput.isNotBlank(), onClick = {
                            val request = ++queryId
                            val sql = sqlInput
                            val write = writable && allowWriteSql
                            result = null
                            scope.launch {
                                error = null
                                runCatching { withContext(Dispatchers.IO) { SqliteEditorEngine.executeSql(file, sql, write) } }
                                    .onSuccess { res ->
                                        if (request != queryId) return@onSuccess
                                        if (res.isMutation) {
                                            app.conversations.notify("SQL 执行完成，影响 ${res.affectedRows} 行 · ${res.elapsedMs} ms")
                                            reloadNonce++
                                        } else {
                                            result = res
                                        }
                                    }
                                    .onFailure { if (request == queryId) error = it.message }
                            }
                        })
                    }
                    error?.let { Text(it, color = G.danger, style = SolTheme.typography.bodySmall) }

                    val qr = result
                    if (qr != null && qr.columns.isNotEmpty()) {
                        val strRows = remember(qr.rows) { qr.rows.map { r -> r.map { it ?: "NULL" } } }
                        val fontScale = LocalDensity.current.fontScale.coerceIn(0.85f, 1.5f)
                        val headerStyle = SolTextRole.CodeCaption.style().copy(fontWeight = FontWeight.Bold)
                        val rawColWidthsDp = remember(qr.columns, strRows, fontScale) {
                            computeStringTableColumnWidthsDp(qr.columns, strRows, minColDp = 84f, maxColDp = 240f, fontScale = fontScale)
                        }
                        val measuredHeaderWidthsDp = rememberMeasuredPlainTableHeaderWidthsDp(qr.columns, headerStyle)
                        val measuredActionWidthDp = rememberMeasuredPlainTableHeaderWidthsDp(listOf("操作"), headerStyle).firstOrNull() ?: 0f
                        val actionColWidthDp = maxOf(52f * fontScale, measuredActionWidthDp + 14f)
                        val adjustedColWidthsDp = remember(rawColWidthsDp, measuredHeaderWidthsDp, fontScale) {
                            resolveTableColumnWidthsDp(
                                baseWidthsDp = rawColWidthsDp,
                                measuredHeaderWidthsDp = measuredHeaderWidthsDp,
                                horizontalPaddingDp = 16f,
                                maxHeaderColDp = 240f * fontScale,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("第 ${offset + 1} 至 ${offset + qr.rows.size} 行 · 点按单元格编辑", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                            if (offset > 0 && selectedTable != null) CompactActionButton("上一页", onClick = { loadTable(selectedTable!!, (offset - 100).coerceAtLeast(0)) })
                            if (qr.rows.size >= 100 && selectedTable != null) CompactActionButton("下一页", onClick = { loadTable(selectedTable!!, offset + 100) })
                        }
                        Surface(Modifier.weight(1f).fillMaxWidth(), shape = D.shape(10.dp), color = G.surface, border = BorderStroke(D.borderWidth, G.border)) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val dataBudgetDp = (maxWidth.value - actionColWidthDp).coerceAtLeast(0f)
                                val colWidths = remember(adjustedColWidthsDp, dataBudgetDp) {
                                    expandTableColumnWidthsToFill(adjustedColWidthsDp, dataBudgetDp).map { it.dp }
                                }
                                val actionColWidth = actionColWidthDp.dp
                                val totalWidth = remember(colWidths, actionColWidth, maxWidth) {
                                    val sum = colWidths.fold(0.dp) { acc, w -> acc + w } + actionColWidth
                                    if (sum >= maxWidth) sum else maxWidth
                                }
                                Column(Modifier.fillMaxSize()) {
                                    Box(Modifier.fillMaxWidth().horizontalScroll(hScroll)) {
                                        Row(Modifier.width(totalWidth).background(G.surfaceSubtle).padding(vertical = 7.dp)) {
                                            qr.columns.forEachIndexed { idx, col ->
                                                Text(col, style = headerStyle, color = G.ink, modifier = Modifier.width(colWidths.getOrElse(idx) { 110.dp }).padding(horizontal = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            Text("操作", style = headerStyle, color = G.inkMuted, modifier = Modifier.width(actionColWidth).padding(horizontal = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    HorizontalDivider(thickness = D.hairline, color = G.border)
                                    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                                        items(qr.rows.size, key = { it }) { rIdx ->
                                            val r = qr.rows[rIdx]
                                            val rowId = qr.rowIds.getOrNull(rIdx)
                                            Box(Modifier.fillMaxWidth().horizontalScroll(hScroll)) {
                                                Column(Modifier.width(totalWidth)) {
                                                    Row(Modifier.width(totalWidth).background(if (rIdx % 2 == 0) G.surface else G.surfaceSubtle.copy(alpha = 0.45f)).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                        qr.columns.forEachIndexed { cIdx, colName ->
                                                            val rawVal = r.getOrNull(cIdx)
                                                            Text(
                                                                text = rawVal ?: "NULL",
                                                                style = SolTextRole.CodeCaption.style(),
                                                                color = if (rawVal == null) G.inkSubtle else G.ink,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = Modifier
                                                                    .width(colWidths.getOrElse(cIdx) { 110.dp })
                                                                    .clickable(enabled = editableTable != null && qr.canEditCell(rIdx, cIdx)) {
                                                                        if (rowId != null) editingCell = Triple(rowId, colName, rawVal)
                                                                    }
                                                                    .padding(horizontal = 8.dp),
                                                            )
                                                        }
                                                        if (rowId != null && editableTable != null) {
                                                            Text("删", style = SolTextRole.Caption.style(), color = G.danger, modifier = Modifier.width(actionColWidth).clickable {
                                                                val tbl = editableTable
                                                                scope.launch {
                                                                    runCatching { withContext(Dispatchers.IO) { SqliteEditorEngine.deleteRows(file, tbl, listOf(rowId)) } }
                                                                        .onSuccess { app.conversations.notify("已删除 rowid=$rowId"); reloadNonce++ }
                                                                        .onFailure { app.conversations.notify("删除失败：${it.message}") }
                                                                }
                                                            }.padding(horizontal = 8.dp))
                                                        }
                                                    }
                                                    if (rIdx < qr.rows.lastIndex) HorizontalDivider(Modifier.width(totalWidth), thickness = D.hairline, color = G.border)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingCell?.let { (rowId, colName, oldVal) ->
        var valueText by remember(rowId, colName) { mutableStateOf(oldVal.orEmpty()) }
        var isNull by remember(rowId, colName) { mutableStateOf(oldVal == null) }
        GaliaisAlertDialog(
            onDismissRequest = { editingCell = null },
            title = "编辑单元格 · $colName · rowid=$rowId",
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableChip("设为 NULL", selected = isNull, onClick = { isNull = !isNull })
                    if (!isNull) {
                        GaliaisTextField(value = valueText, onValueChange = { valueText = it }, label = { Text("新值") }, maxLines = 5, shape = D.fieldShape, colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = {
                CompactActionButton("保存", primary = true, onClick = {
                    val tbl = editableTable ?: return@CompactActionButton
                    val nextVal = if (isNull) null else valueText
                    editingCell = null
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { SqliteEditorEngine.updateCell(file, tbl, rowId, colName, nextVal) } }
                            .onSuccess { app.conversations.notify("已更新单元格"); loadTable(tbl, offset) }
                            .onFailure { app.conversations.notify("更新失败：${it.message}") }
                    }
                })
            },
            dismissButton = { CompactActionButton("取消", ghost = true, onClick = { editingCell = null }) },
        )
    }

    if (showInsertRow && editableTable != null) {
        SqliteInsertRowDialog(
            table = editableTable,
            columns = tableColumns,
            onConfirm = { values ->
                val tbl = editableTable
                showInsertRow = false
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { SqliteEditorEngine.insertRow(file, tbl, values) } }
                        .onSuccess { newId -> app.conversations.notify("已新增行 rowid=$newId"); reloadNonce++ }
                        .onFailure { app.conversations.notify("新增失败：${it.message}") }
                }
            },
            onDismiss = { showInsertRow = false },
        )
    }
}

@Composable
private fun SqliteSchemaObjectsView(
    schema: SqliteSchemaSnapshot?,
    columns: List<SqliteColumnMeta>,
    selectedTable: String?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        schema?.let { s ->
            Text("页大小 ${s.pageSize} B · DB 版本 ${s.dbVersion} · 表 ${s.tables.size} · 视图 ${s.views.size} · 索引 ${s.indexes.size} · 触发器 ${s.triggers.size}", style = SolTextRole.CodeCaption.style(), color = G.accent)
            if (selectedTable != null && columns.isNotEmpty()) {
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("当前表列定义：$selectedTable", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink)
                        columns.forEach { c ->
                            Text(
                                "${c.name}  ${c.type.ifBlank { "ANY" }}" + (if (c.isPrimaryKey) " PK" else "") + (if (c.notNull) " NOT NULL" else ""),
                                style = SolTextRole.CodeCaption.style(), color = G.inkMuted,
                            )
                        }
                    }
                }
            }
            (s.tables + s.views + s.indexes + s.triggers).forEach { obj ->
                if (obj.sql.isNotBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surface, border = BorderStroke(D.hairline, G.border)) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${obj.type.uppercase()} · ${obj.name}", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink)
                            Text(obj.sql, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SqliteInsertRowDialog(
    table: String,
    columns: List<SqliteColumnMeta>,
    onConfirm: (Map<String, String?>) -> Unit,
    onDismiss: () -> Unit,
) {
    val draft = remember(table, columns) { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = "新增记录 · $table",
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("留空字段将作为 NULL 或使用默认值插入。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                columns.forEach { col ->
                    GaliaisTextField(
                        value = draft[col.name].orEmpty(),
                        onValueChange = { draft[col.name] = it },
                        label = { Text("${col.name} · ${col.type.ifBlank { "TEXT" }}") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            CompactActionButton("插入", primary = true, onClick = {
                val map = columns.mapNotNull { col ->
                    val v = draft[col.name]
                    if (v.isNullOrEmpty()) null else col.name to v
                }.toMap()
                onConfirm(map)
            })
        },
        dismissButton = { CompactActionButton("取消", ghost = true, onClick = onDismiss) },
    )
}
