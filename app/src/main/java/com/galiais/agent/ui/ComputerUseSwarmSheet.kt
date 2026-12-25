package com.galiais.agent.ui

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.PcSwarmAllocation
import com.galiais.agent.engine.PcSwarmCursor
import com.galiais.agent.engine.PcSwarmGroup
import com.galiais.agent.engine.PcSwarmGroupPolicy
import com.galiais.agent.engine.PcSwarmState
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.launch

private val SWARM_COLORS = listOf("#38BDF8", "#22C55E", "#F59E0B", "#A855F7", "#F43F5E", "#14B8A6", "#6366F1", "#EC4899")
private val ENGINE_OPTIONS = listOf("codex" to "Codex", "claude" to "Claude", "gemini" to "Gemini", "agy" to "AGY", "custom" to "自定义")
private val BADGE_STYLES = listOf("pill" to "完整胶囊", "compact" to "紧凑", "dot" to "仅圆点", "hidden" to "隐藏标签")

internal fun parseSwarmColor(hex: String, fallback: Color = Color(0xFF38BDF8)): Color =
    runCatching { Color(AndroidColor.parseColor(hex.ifBlank { "#38BDF8" })) }.getOrDefault(fallback)

/**
 * 多光标集群全自由度控制台（默认 16 光标、无数量上限、多服务商配额、多编队与单光标细粒度定制）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PcSwarmControlSheet(
    app: GaliaisApplication,
    host: PcHostInfo,
    swarm: PcSwarmState,
    providers: List<CustomProvider>,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableStateOf("scale") } // "scale" | "groups" | "cursors"
    var busy by remember { mutableStateOf(false) }

    var totalText by remember(swarm.totalCursors) { mutableStateOf(swarm.totalCursors.toString()) }
    var concurrencyText by remember(swarm.concurrencyLimit) { mutableStateOf(swarm.concurrencyLimit.toString()) }
    var strategy by rememberSaveable { mutableStateOf("exact") }

    val allocDraft = remember(swarm.hostId, swarm.allocations) {
        mutableStateListOf<PcSwarmAllocation>().apply { addAll(swarm.allocations) }
    }

    LaunchedEffect(host.id) {
        runCatching { app.computerUse.refreshSwarm(host.id) }
    }

    fun runAction(successMsg: String, block: suspend () -> Unit) {
        busy = true
        scope.launch {
            try {
                block()
                if (successMsg.isNotBlank()) app.conversations.notify(successMsg)
            } catch (e: Exception) {
                app.conversations.notify("集群操作失败：${e.message}")
            } finally {
                busy = false
            }
        }
    }

    GaliaisSheetScaffold(
        title = "多光标集群控制台",
        subtitle = "${host.name} · 当前 ${swarm.totalCursors} 光标（无上限）· 并发 ${if (swarm.concurrencyLimit == 0) "不限" else swarm.concurrencyLimit} · 在线 ${swarm.activeCursors}",
        onDismiss = onDismiss,
        headerAction = {
            TagPill(
                text = if (busy) "同步中…" else "刷新",
                fg = G.accent,
                bg = G.accentContainer,
                onClick = { if (!busy) runAction("") { app.computerUse.refreshSwarm(host.id) } },
            )
        },
        footer = {
            SecondaryPillButton(
                text = "清空桌面光标",
                enabled = !busy,
                onClick = { runAction("已清空桌面虚拟光标与窗口锁") { app.computerUse.clearSwarmDesktop(host.id) } },
                modifier = Modifier.weight(1f),
            )
            PrimaryPillButton(
                text = "全部恢复",
                enabled = !busy,
                onClick = { runAction("已恢复全部光标与编队") { app.computerUse.controlSwarmGroup(host.id, "group_resume", "") } },
                modifier = Modifier.weight(1f),
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SegmentedPillBar(
                options = listOf(
                    "scale" to "规模与配额",
                    "groups" to "分组编队 (${swarm.groups.size})",
                    "cursors" to "光标明细 (${swarm.cursors.size})",
                ),
                selected = tab,
                onSelect = { tab = it },
            )

            when (tab) {
                "scale" -> SwarmScaleAndProvidersTab(
                    totalText = totalText,
                    onTotalChange = { totalText = it.filter(Char::isDigit) },
                    concurrencyText = concurrencyText,
                    onConcurrencyChange = { concurrencyText = it.filter(Char::isDigit) },
                    strategy = strategy,
                    onStrategyChange = { strategy = it },
                    allocDraft = allocDraft,
                    providers = providers,
                    groups = swarm.groups,
                    busy = busy,
                    onApplyScale = { total, conc ->
                        runAction("已更新规模：$total 光标 / 并发 ${if (conc == 0) "不限" else conc}") {
                            app.computerUse.configureSwarm(host.id, totalCursors = total, concurrencyLimit = conc)
                        }
                    },
                    onApplyAllocations = {
                        runAction("已按「$strategy」应用多服务商配额") {
                            app.computerUse.setSwarmAllocations(host.id, allocDraft.toList(), strategy = strategy)
                        }
                    },
                    onRebalance = {
                        runAction("已重新均衡光标配额") {
                            app.computerUse.rebalanceSwarm(host.id, strategy = strategy)
                        }
                    },
                )
                "groups" -> SwarmGroupsTab(
                    swarm = swarm,
                    busy = busy,
                    onSaveGroup = { g ->
                        runAction("已保存编队「${g.groupName}」") { app.computerUse.upsertSwarmGroup(host.id, g) }
                    },
                    onDeleteGroup = { gid ->
                        runAction("已删除编队") { app.computerUse.deleteSwarmGroup(host.id, gid) }
                    },
                    onControlGroup = { act, gid, msg ->
                        runAction(msg) { app.computerUse.controlSwarmGroup(host.id, act, gid) }
                    },
                )
                else -> SwarmCursorsTab(
                    swarm = swarm,
                    providers = providers,
                    busy = busy,
                    onUpdateCursor = { id, label, color, gid, pid, pname, eng, model, role, priority, paused, speed, badge ->
                        runAction("已更新光标 $label") {
                            app.computerUse.updateSwarmCursor(
                                hostId = host.id,
                                agentId = id,
                                label = label,
                                color = color,
                                groupId = gid,
                                providerId = pid,
                                providerName = pname,
                                engine = eng,
                                model = model,
                                role = role,
                                priority = priority,
                                paused = paused,
                                speed = speed,
                                badgeStyle = badge,
                            )
                        }
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwarmScaleAndProvidersTab(
    totalText: String,
    onTotalChange: (String) -> Unit,
    concurrencyText: String,
    onConcurrencyChange: (String) -> Unit,
    strategy: String,
    onStrategyChange: (String) -> Unit,
    allocDraft: MutableList<PcSwarmAllocation>,
    providers: List<CustomProvider>,
    groups: List<PcSwarmGroup>,
    busy: Boolean,
    onApplyScale: (Int, Int) -> Unit,
    onApplyAllocations: () -> Unit,
    onRebalance: () -> Unit,
) {
    CrispCard(padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("光标数量与并发（默认 16 · 不设上限）", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(8, 16, 32, 64, 128).forEach { preset ->
                    SelectableChip(
                        text = "$preset 光标",
                        selected = totalText.toIntOrNull() == preset,
                        onClick = { onTotalChange(preset.toString()) },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = totalText,
                    onValueChange = onTotalChange,
                    label = { Text("总光标数 (>=1)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = concurrencyText,
                    onValueChange = onConcurrencyChange,
                    label = { Text("并发上限 (0=不限)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactActionButton(
                    text = "并发设为不限",
                    tonal = true,
                    onClick = { onConcurrencyChange("0") },
                )
                CompactActionButton(
                    text = "应用规模设置",
                    primary = true,
                    enabled = !busy && (totalText.toIntOrNull() ?: 0) >= 1,
                    onClick = {
                        val total = (totalText.toIntOrNull() ?: 16).coerceAtLeast(1)
                        val conc = (concurrencyText.toIntOrNull() ?: 0).coerceAtLeast(0)
                        onApplyScale(total, conc)
                    },
                )
            }
        }
    }

    CrispCard(padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("多服务商 / 引擎配额分配", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text("自由决定每个服务商与模型负责多少个光标", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                CompactActionButton(
                    text = "+ 新增配额",
                    primary = true,
                    onClick = {
                        val firstProv = providers.firstOrNull()
                        allocDraft.add(
                            PcSwarmAllocation(
                                providerId = firstProv?.id ?: "openai",
                                providerName = firstProv?.name ?: "OpenAI / Codex",
                                engine = "codex",
                                model = firstProv?.models?.firstOrNull().orEmpty(),
                                count = 4,
                                weight = 1.0,
                                groupId = groups.firstOrNull()?.groupId.orEmpty(),
                                role = "",
                            ),
                        )
                    },
                )
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("exact" to "按精确数量", "proportional" to "按权重比例", "even" to "平均分配", "preserve" to "保留已有").forEach { (k, label) ->
                    SelectableChip(text = label, selected = strategy == k, onClick = { onStrategyChange(k) })
                }
            }

            if (allocDraft.isEmpty()) {
                Text("尚未配置服务商配额。点击「+ 新增配额」指定每个服务商/引擎/模型接管多少光标，或直接由 Agent 运行时按需领用。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                allocDraft.forEachIndexed { idx, alloc ->
                    if (idx > 0) Hairline()
                    AllocationEditorRow(
                        alloc = alloc,
                        providers = providers,
                        groups = groups,
                        onChange = { allocDraft[idx] = it },
                        onDelete = { allocDraft.removeAt(idx) },
                    )
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryPillButton(
                    text = "动态重平衡",
                    enabled = !busy && allocDraft.isNotEmpty(),
                    onClick = onRebalance,
                    modifier = Modifier.weight(1f),
                )
                PrimaryPillButton(
                    text = "保存并分配",
                    enabled = !busy,
                    onClick = onApplyAllocations,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AllocationEditorRow(
    alloc: PcSwarmAllocation,
    providers: List<CustomProvider>,
    groups: List<PcSwarmGroup>,
    onChange: (PcSwarmAllocation) -> Unit,
    onDelete: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                alloc.providerName.ifBlank { alloc.providerId.ifBlank { "自定义服务商" } },
                style = SolTheme.typography.labelLarge,
                color = G.ink,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TagPill("已分 ${alloc.assignedCount}", fg = G.accent, bg = G.accentContainer)
            CompactActionButton(text = "移除", danger = true, onClick = onDelete)
        }
        if (providers.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                providers.take(8).forEach { p ->
                    SelectableChip(
                        text = p.name.ifBlank { p.id },
                        selected = alloc.providerId == p.id,
                        onClick = {
                            onChange(
                                alloc.copy(
                                    providerId = p.id,
                                    providerName = p.name.ifBlank { p.id },
                                    model = alloc.model.ifBlank { p.models.firstOrNull().orEmpty() },
                                ),
                            )
                        },
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            ENGINE_OPTIONS.forEach { (eng, label) ->
                SelectableChip(text = label, selected = alloc.engine == eng, onClick = { onChange(alloc.copy(engine = eng)) })
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(
                value = alloc.count.toString(),
                onValueChange = { v -> onChange(alloc.copy(count = v.filter(Char::isDigit).toIntOrNull() ?: 0)) },
                label = { Text("负责光标数") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            GaliaisTextField(
                value = alloc.model,
                onValueChange = { onChange(alloc.copy(model = it)) },
                label = { Text("模型（可选）") },
                singleLine = true,
                modifier = Modifier.weight(1.4f),
            )
            GaliaisTextField(
                value = alloc.role,
                onValueChange = { onChange(alloc.copy(role = it)) },
                label = { Text("分工角色") },
                singleLine = true,
                modifier = Modifier.weight(1.2f),
            )
        }
        if (groups.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SelectableChip(text = "未分组", selected = alloc.groupId.isBlank(), onClick = { onChange(alloc.copy(groupId = "")) })
                groups.forEach { g ->
                    SelectableChip(text = g.groupName, selected = alloc.groupId == g.groupId, onClick = { onChange(alloc.copy(groupId = g.groupId)) })
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwarmGroupsTab(
    swarm: PcSwarmState,
    busy: Boolean,
    onSaveGroup: (PcSwarmGroup) -> Unit,
    onDeleteGroup: (String) -> Unit,
    onControlGroup: (action: String, groupId: String, msg: String) -> Unit,
) {
    var editingId by remember { mutableStateOf("") }
    var nameText by remember { mutableStateOf("") }
    var colorHex by remember { mutableStateOf(SWARM_COLORS.first()) }
    var concText by remember { mutableStateOf("0") }
    var speedText by remember { mutableStateOf("1.0") }
    var isolation by remember { mutableStateOf("window") }
    var targetPoolText by remember { mutableStateOf("") }

    CrispCard(padding = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (editingId.isBlank()) "新建编队 / 分组" else "编辑编队 ($editingId)",
                style = SolTheme.typography.titleSmall,
                color = G.ink,
                fontWeight = FontWeight.SemiBold,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = nameText,
                    onValueChange = { nameText = it },
                    label = { Text("编队名称（如 网页采集队）") },
                    singleLine = true,
                    modifier = Modifier.weight(1.5f),
                )
                GaliaisTextField(
                    value = concText,
                    onValueChange = { concText = it.filter(Char::isDigit) },
                    label = { Text("组并发(0不限)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = speedText,
                    onValueChange = { speedText = it },
                    label = { Text("速度倍率 (0.25~4)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = targetPoolText,
                    onValueChange = { targetPoolText = it },
                    label = { Text("窗口池关键词（逗号分隔）") },
                    singleLine = true,
                    modifier = Modifier.weight(1.6f),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("window" to "按窗口隔离", "tab" to "按标签页隔离", "shared" to "共享协作").forEach { (k, label) ->
                    SelectableChip(text = label, selected = isolation == k, onClick = { isolation = k })
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SWARM_COLORS.forEach { hex ->
                    val selected = colorHex.equals(hex, ignoreCase = true)
                    TagPill(
                        text = if (selected) "● 选中" else "●",
                        fg = Color.White,
                        bg = parseSwarmColor(hex),
                        onClick = { colorHex = hex },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editingId.isNotBlank()) {
                    SecondaryPillButton(
                        text = "取消编辑",
                        onClick = {
                            editingId = ""
                            nameText = ""
                            targetPoolText = ""
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                PrimaryPillButton(
                    text = if (editingId.isBlank()) "创建编队" else "保存编队",
                    enabled = !busy && nameText.isNotBlank(),
                    onClick = {
                        val gid = editingId.ifBlank { "grp-${System.currentTimeMillis() % 100000}" }
                        val pool = targetPoolText.split(',', '，').map(String::trim).filter(String::isNotBlank)
                        onSaveGroup(
                            PcSwarmGroup(
                                groupId = gid,
                                groupName = nameText.trim(),
                                groupColor = colorHex,
                                groupPolicy = PcSwarmGroupPolicy(
                                    concurrency = concText.toIntOrNull() ?: 0,
                                    speedMultiplier = (speedText.toDoubleOrNull() ?: 1.0).coerceIn(0.25, 4.0),
                                    isolation = isolation,
                                    targetPool = pool,
                                ),
                            ),
                        )
                        editingId = ""
                        nameText = ""
                        targetPoolText = ""
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (swarm.groups.isEmpty()) {
        CrispCard(padding = PaddingValues(12.dp)) {
            Text("当前暂无编队。创建分组后可将不同服务商与光标编成独立小队，支持整组暂停、恢复、调速与窗口隔离。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    } else {
        swarm.groups.forEach { grp ->
            CrispCard(padding = PaddingValues(12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(12.dp).clip(CircleShape).background(parseSwarmColor(grp.groupColor)))
                        Column(Modifier.weight(1f)) {
                            Text(grp.groupName, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                            Text(
                                "成员 ${grp.memberCount} · 隔离 ${grp.groupPolicy.isolation} · 速度 ${grp.groupPolicy.speedMultiplier}x · 并发 ${if (grp.groupPolicy.concurrency == 0) "不限" else grp.groupPolicy.concurrency}",
                                style = SolTextRole.CodeCaption.style(),
                                color = G.inkMuted,
                            )
                        }
                        TagPill(
                            text = if (grp.paused) "已暂停" else "运行中",
                            fg = if (grp.paused) G.danger else G.success,
                            bg = if (grp.paused) G.danger.copy(alpha = 0.14f) else G.successTint,
                        )
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactActionButton(
                            text = if (grp.paused) "恢复编队" else "暂停编队",
                            tonal = true,
                            enabled = !busy,
                            onClick = {
                                val act = if (grp.paused) "group_resume" else "group_pause"
                                onControlGroup(act, grp.groupId, if (grp.paused) "已恢复编队 ${grp.groupName}" else "已暂停编队 ${grp.groupName}")
                            },
                        )
                        CompactActionButton(
                            text = "清空组光标",
                            enabled = !busy,
                            onClick = { onControlGroup("group_clear", grp.groupId, "已清空编队 ${grp.groupName} 桌面光标") },
                        )
                        CompactActionButton(
                            text = "编辑",
                            onClick = {
                                editingId = grp.groupId
                                nameText = grp.groupName
                                colorHex = grp.groupColor
                                concText = grp.groupPolicy.concurrency.toString()
                                speedText = grp.groupPolicy.speedMultiplier.toString()
                                isolation = grp.groupPolicy.isolation
                                targetPoolText = grp.groupPolicy.targetPool.joinToString(", ")
                            },
                        )
                        CompactActionButton(
                            text = "删除",
                            danger = true,
                            enabled = !busy,
                            onClick = { onDeleteGroup(grp.groupId) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwarmCursorsTab(
    swarm: PcSwarmState,
    providers: List<CustomProvider>,
    busy: Boolean,
    onUpdateCursor: (
        agentId: String,
        label: String,
        color: String,
        groupId: String,
        providerId: String,
        providerName: String,
        engine: String,
        model: String,
        role: String,
        priority: Int,
        paused: Boolean,
        speed: Double,
        badgeStyle: String,
    ) -> Unit,
) {
    var filterGroupId by remember { mutableStateOf("ALL") }
    var expandedAgentId by remember { mutableStateOf<String?>(null) }

    if (swarm.groups.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SelectableChip(text = "全部 (${swarm.cursors.size})", selected = filterGroupId == "ALL", onClick = { filterGroupId = "ALL" })
            SelectableChip(text = "未分组", selected = filterGroupId == "", onClick = { filterGroupId = "" })
            swarm.groups.forEach { g ->
                SelectableChip(text = "${g.groupName} (${g.memberCount})", selected = filterGroupId == g.groupId, onClick = { filterGroupId = g.groupId })
            }
        }
    }

    val filtered = remember(swarm.cursors, filterGroupId) {
        when (filterGroupId) {
            "ALL" -> swarm.cursors
            "" -> swarm.cursors.filter { it.groupId.isBlank() }
            else -> swarm.cursors.filter { it.groupId == filterGroupId }
        }
    }

    filtered.forEach { cur ->
        val expanded = expandedAgentId == cur.agentId
        CrispCard(padding = PaddingValues(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(11.dp).clip(CircleShape).background(parseSwarmColor(cur.color)))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${cur.label} (${cur.agentId})",
                            style = SolTheme.typography.labelLarge,
                            color = G.ink,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val meta = listOfNotNull(
                            cur.providerName.ifBlank { cur.providerId }.takeIf(String::isNotBlank),
                            cur.engine.takeIf(String::isNotBlank),
                            cur.model.takeIf(String::isNotBlank),
                            cur.role.takeIf(String::isNotBlank),
                            "${cur.speed}x",
                            cur.badgeStyle,
                        ).joinToString(" · ")
                        Text(meta.ifBlank { "默认自由分配 · ${cur.speed}x" }, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TagPill(
                        text = if (cur.paused) "暂停" else if (cur.online) "在线" else "就绪",
                        fg = if (cur.paused) G.danger else if (cur.online) G.success else G.inkMuted,
                        bg = if (cur.paused) G.danger.copy(alpha = 0.14f) else if (cur.online) G.successTint else G.surface,
                        onClick = {
                            if (!busy) {
                                onUpdateCursor(cur.agentId, cur.label, cur.color, cur.groupId, cur.providerId, cur.providerName, cur.engine, cur.model, cur.role, cur.priority, !cur.paused, cur.speed, cur.badgeStyle)
                            }
                        },
                    )
                    CompactActionButton(
                        text = if (expanded) "收起" else "定制",
                        tonal = expanded,
                        onClick = { expandedAgentId = if (expanded) null else cur.agentId },
                    )
                }

                if (expanded) {
                    CursorDetailEditor(
                        cur = cur,
                        groups = swarm.groups,
                        providers = providers,
                        busy = busy,
                        onSave = { lbl, col, gid, pid, pname, eng, mdl, role, prio, paused, spd, badge ->
                            onUpdateCursor(cur.agentId, lbl, col, gid, pid, pname, eng, mdl, role, prio, paused, spd, badge)
                            expandedAgentId = null
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CursorDetailEditor(
    cur: PcSwarmCursor,
    groups: List<PcSwarmGroup>,
    providers: List<CustomProvider>,
    busy: Boolean,
    onSave: (String, String, String, String, String, String, String, String, Int, Boolean, Double, String) -> Unit,
) {
    var label by remember(cur.agentId) { mutableStateOf(cur.label) }
    var color by remember(cur.agentId) { mutableStateOf(cur.color) }
    var groupId by remember(cur.agentId) { mutableStateOf(cur.groupId) }
    var providerId by remember(cur.agentId) { mutableStateOf(cur.providerId) }
    var providerName by remember(cur.agentId) { mutableStateOf(cur.providerName) }
    var engine by remember(cur.agentId) { mutableStateOf(cur.engine) }
    var model by remember(cur.agentId) { mutableStateOf(cur.model) }
    var role by remember(cur.agentId) { mutableStateOf(cur.role) }
    var priorityText by remember(cur.agentId) { mutableStateOf(cur.priority.toString()) }
    var speedText by remember(cur.agentId) { mutableStateOf(cur.speed.toString()) }
    var badgeStyle by remember(cur.agentId) { mutableStateOf(cur.badgeStyle) }

    Hairline()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(value = label, onValueChange = { label = it }, label = { Text("名称徽章") }, singleLine = true, modifier = Modifier.weight(1.3f))
            GaliaisTextField(value = role, onValueChange = { role = it }, label = { Text("角色") }, singleLine = true, modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(value = model, onValueChange = { model = it }, label = { Text("模型") }, singleLine = true, modifier = Modifier.weight(1.4f))
            GaliaisTextField(
                value = speedText,
                onValueChange = { speedText = it },
                label = { Text("速度") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(0.7f),
            )
            GaliaisTextField(
                value = priorityText,
                onValueChange = { priorityText = it.filter { ch -> ch.isDigit() || ch == '-' } },
                label = { Text("优先级") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(0.7f),
            )
        }
        if (providers.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                providers.take(6).forEach { p ->
                    SelectableChip(
                        text = p.name.ifBlank { p.id },
                        selected = providerId == p.id,
                        onClick = {
                            providerId = p.id
                            providerName = p.name.ifBlank { p.id }
                            if (model.isBlank()) model = p.models.firstOrNull().orEmpty()
                        },
                    )
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            ENGINE_OPTIONS.forEach { (eng, txt) ->
                SelectableChip(text = txt, selected = engine == eng, onClick = { engine = eng })
            }
        }
        if (groups.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SelectableChip(text = "未分组", selected = groupId.isBlank(), onClick = { groupId = "" })
                groups.forEach { g ->
                    SelectableChip(text = g.groupName, selected = groupId == g.groupId, onClick = { groupId = g.groupId; color = g.groupColor })
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            BADGE_STYLES.forEach { (st, txt) ->
                SelectableChip(text = txt, selected = badgeStyle == st, onClick = { badgeStyle = st })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            SWARM_COLORS.forEach { hex ->
                TagPill(
                    text = if (color.equals(hex, ignoreCase = true)) "● 选中" else "●",
                    fg = Color.White,
                    bg = parseSwarmColor(hex),
                    onClick = { color = hex },
                )
            }
        }
        PrimaryPillButton(
            text = "保存单光标配置",
            enabled = !busy,
            onClick = {
                onSave(
                    label.trim().ifBlank { cur.agentId },
                    color,
                    groupId,
                    providerId,
                    providerName,
                    engine,
                    model.trim(),
                    role.trim(),
                    priorityText.toIntOrNull() ?: 0,
                    cur.paused,
                    (speedText.toDoubleOrNull() ?: 1.0).coerceIn(0.25, 4.0),
                    badgeStyle,
                )
            },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
