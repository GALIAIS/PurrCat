package com.galiais.agent.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.RevertFileSpec
import com.galiais.agent.ui.ds.SolTextRole

internal data class TurnEditImpact(
    val turnNumber: Int,
    val laterTurnCount: Int,
    val editedFiles: List<FileChangeSummary>,
) {
    val hasFileEdits: Boolean get() = editedFiles.isNotEmpty()
}

/**
 * 汇总从指定轮次起（含后续轮次）所有被编辑过的文件：
 * - 按路径保序去重；
 * - 累加新增/删除行数；
 * - 按时间正序拼接同一文件的多轮 diff，便于底层逆序逐条回放。
 */
internal fun aggregateEditedFilesFromBlocks(
    blocks: List<TurnBlock>,
    fromIndex: Int,
): List<FileChangeSummary> {
    if (fromIndex < 0 || fromIndex >= blocks.size) return emptyList()
    val byPath = LinkedHashMap<String, MutableList<FileChangeSummary>>()
    for (idx in fromIndex until blocks.size) {
        for (file in blocks[idx].editedFiles) {
            val cleanPath = file.path.trim()
            if (cleanPath.isEmpty()) continue
            byPath.getOrPut(cleanPath) { mutableListOf() } += file
        }
    }
    return byPath.map { (path, group) ->
        var added = 0
        var removed = 0
        val diffs = ArrayList<FileDiff>()
        for (entry in group) {
            added += entry.added
            removed += entry.removed
            diffs.addAll(entry.diffs)
        }
        FileChangeSummary(path = path, added = added, removed = removed, diffs = diffs)
    }
}

internal fun FileChangeSummary.primaryDiffKind(): String =
    diffs.firstOrNull()?.kind?.trim()?.lowercase()?.ifBlank { "update" } ?: "update"

internal fun FileChangeSummary.toRevertFileSpec(): RevertFileSpec =
    RevertFileSpec(path = path, kind = primaryDiffKind(), diffs = diffs)

internal fun buildSelectedRevertSpecs(
    editedFiles: List<FileChangeSummary>,
    enabled: Boolean,
    selectedPaths: Set<String>,
): List<RevertFileSpec> {
    if (!enabled || editedFiles.isEmpty() || selectedPaths.isEmpty()) return emptyList()
    return editedFiles.filter { it.path in selectedPaths }.map { it.toRevertFileSpec() }
}

internal fun isFullRevertSelection(
    editedFiles: List<FileChangeSummary>,
    selectedPaths: Set<String>,
): Boolean = editedFiles.isNotEmpty() && editedFiles.all { it.path in selectedPaths }

internal fun turnFileRevertSummaryHint(
    showFileRevert: Boolean,
    enabled: Boolean,
    allowPerFileSelection: Boolean,
    selectedCount: Int,
    forEditResend: Boolean,
): String = when {
    !showFileRevert || !enabled ->
        if (forEditResend) "本地工作区文件不会被修改。" else "本地工作区文件不会还原。"
    !allowPerFileSelection ->
        "已勾选同时通过远端检查点恢复此轮之后修改的文件。"
    selectedCount > 0 ->
        "已勾选同时撤回 $selectedCount 个编辑文件。"
    else ->
        if (forEditResend) "未勾选需要撤回的文件，本地工作区文件不会被修改。"
        else "未勾选需要撤回的文件，本地工作区文件不会还原。"
}

@Composable
internal fun TurnFileRevertSelector(
    editedFiles: List<FileChangeSummary>,
    cwd: String?,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    selectedPaths: Set<String>,
    onSelectedPathsChange: (Set<String>) -> Unit,
    allowPerFileSelection: Boolean = true,
) {
    if (editedFiles.isEmpty()) return
    val effectiveSelected = editedFiles.filter { it.path in selectedPaths }
    val selectedCount = effectiveSelected.size
    val hasSelectedAdded = effectiveSelected.any { it.primaryDiffKind() == "add" }

    Surface(
        shape = D.shape(10.dp),
        color = G.surfaceSubtle,
        border = BorderStroke(0.75.dp, if (enabled) G.accent.copy(alpha = 0.45f) else G.border),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsToggleRow(
                title = "同时撤回编辑的文件",
                subtitle = if (allowPerFileSelection) {
                    "勾选要还原到此轮前的文件（共 ${editedFiles.size} 个）"
                } else {
                    "通过远端检查点恢复此轮之后修改的文件（共 ${editedFiles.size} 个）"
                },
                checked = enabled,
                onCheckedChange = { next ->
                    onEnabledChange(next)
                    if (next && selectedCount == 0) {
                        onSelectedPathsChange(editedFiles.mapTo(LinkedHashSet()) { it.path })
                    }
                },
            )
            AnimatedVisibility(visible = enabled && allowPerFileSelection) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Hairline()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "已选 $selectedCount/${editedFiles.size} 个文件",
                            style = SolTheme.typography.labelSmall,
                            color = if (selectedCount > 0) G.inkMuted else G.warning,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (selectedCount < editedFiles.size) {
                                Text(
                                    text = "全选",
                                    style = SolTheme.typography.labelSmall,
                                    color = G.accent,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(D.shape(6.dp))
                                        .clickable(role = Role.Button) {
                                            onSelectedPathsChange(editedFiles.mapTo(LinkedHashSet()) { it.path })
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                            if (selectedCount > 0) {
                                Text(
                                    text = "清空",
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                    modifier = Modifier
                                        .clip(D.shape(6.dp))
                                        .clickable(role = Role.Button) {
                                            onSelectedPathsChange(emptySet())
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        editedFiles.forEach { file ->
                            val checked = file.path in selectedPaths
                            TurnFileRevertRow(
                                file = file,
                                cwd = cwd,
                                checked = checked,
                                onToggle = {
                                    val next = LinkedHashSet(selectedPaths)
                                    if (checked) next.remove(file.path) else next.add(file.path)
                                    onSelectedPathsChange(next)
                                },
                            )
                        }
                    }
                    Text(
                        text = when {
                            selectedCount == 0 -> "未勾选任何文件，本次仅回退会话记录。"
                            hasSelectedAdded -> "撤回前会自动备份当前文件；新建文件将被移出工作区。"
                            else -> "撤回前会自动备份当前文件，支持安全恢复。"
                        },
                        style = SolTheme.typography.labelSmall,
                        color = if (selectedCount == 0) G.warning else G.inkSubtle,
                    )
                }
            }
        }
    }
}

@Composable
private fun TurnFileRevertRow(
    file: FileChangeSummary,
    cwd: String?,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val rel = stripCwdPrefix(file.path, cwd).trimStart('/')
    val slash = rel.lastIndexOf('/')
    val parent = if (slash >= 0) rel.substring(0, slash) else ""
    val name = if (slash >= 0) rel.substring(slash + 1) else rel
    val kind = file.primaryDiffKind()
    val (kindLabel, kindFg, kindBg) = when (kind) {
        "add" -> Triple("新建", G.success, G.successTint)
        "delete" -> Triple("删除", G.danger, G.dangerTint)
        else -> Triple("修改", G.accent, G.accentContainer)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(8.dp))
            .background(if (checked) G.surface else G.surface.copy(alpha = 0.45f))
            .border(
                0.75.dp,
                if (checked) G.accent.copy(alpha = 0.35f) else G.border.copy(alpha = 0.6f),
                D.shape(8.dp),
            )
            .clickable(role = Role.Checkbox, onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(D.shape(5.dp))
                .background(if (checked) G.accent else G.surface)
                .border(1.dp, if (checked) G.accent else G.borderStrong, D.shape(5.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) {
                SolIcon(
                    GaliaisIcons.Check,
                    contentDescription = null,
                    tint = G.onAccent,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(D.shape(4.dp))
                        .background(kindBg)
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = kindLabel,
                        style = SolTheme.typography.labelSmall,
                        color = kindFg,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Text(
                    text = name,
                    style = SolTextRole.Code.style(),
                    color = if (checked) G.ink else G.inkMuted,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (parent.isNotEmpty()) {
                Text(
                    text = parent,
                    style = SolTheme.typography.labelSmall,
                    color = G.inkSubtle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (file.added > 0 || file.removed > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (file.added > 0) {
                    Text(
                        text = "+${file.added}",
                        style = SolTextRole.Code.style(),
                        color = G.success,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (file.removed > 0) {
                    Text(
                        text = "-${file.removed}",
                        style = SolTextRole.Code.style(),
                        color = G.danger,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
