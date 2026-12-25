package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.UiComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.SwarmAttentionItem
import com.galiais.agent.engine.SwarmEdge
import com.galiais.agent.engine.SwarmListItem
import com.galiais.agent.engine.SwarmMember
import com.galiais.agent.engine.SwarmMessage
import com.galiais.agent.engine.SwarmNarratorStatus
import com.galiais.agent.engine.SwarmRef
import com.galiais.agent.engine.SwarmScreenshotFrame
import com.galiais.agent.engine.SwarmSnapshot
import com.galiais.agent.engine.SwarmSystemAlert
import com.galiais.agent.engine.SwarmWorkstream
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal fun swarmStatusLabel(status: String): String = when (status.lowercase()) {
    "working" -> "运行中"
    "waiting" -> "休眠等待"
    "stopped" -> "已停止"
    "killed" -> "已结束"
    else -> status.ifBlank { "未知" }
}

@Composable
private fun swarmStatusColor(status: String): Color = when (status.lowercase()) {
    "working" -> G.accent
    "waiting" -> G.codex
    "stopped" -> G.warning
    "killed" -> G.inkMuted
    else -> G.inkMuted
}

internal fun swarmWorkstreamStateLabel(state: String): String = when (state.lowercase()) {
    "active" -> "推进中"
    "blocked" -> "受阻"
    "done" -> "已完成"
    "paused" -> "暂停"
    "queued" -> "排队中"
    else -> state.ifBlank { "排队中" }
}

@Composable
private fun swarmWorkstreamColor(state: String): Color = when (state.lowercase()) {
    "active" -> G.accent
    "blocked" -> G.danger
    "done" -> G.codex
    "paused" -> G.warning
    else -> G.inkMuted
}

internal fun swarmRoleLabel(role: String): String = when (role.lowercase()) {
    "coordinator" -> "协调者"
    "narrator" -> "叙事员"
    "monitor" -> "监控员"
    else -> "成员"
}

internal fun swarmFormatShortTime(rawIso: String, timeMs: Long): String {
    val iso = rawIso.trim()
    val tIdx = iso.indexOf('T')
    if (tIdx >= 0 && iso.length >= tIdx + 9) {
        return iso.substring(tIdx + 1, tIdx + 9)
    }
    if (timeMs > 0L) {
        val sec = (timeMs / 1000L) % 86400L
        val hh = (sec / 3600L).toString().padStart(2, '0')
        val mm = ((sec % 3600L) / 60L).toString().padStart(2, '0')
        val ss = (sec % 60L).toString().padStart(2, '0')
        return "$hh:$mm:$ss"
    }
    return ""
}

internal fun swarmMemberToInspectTarget(member: SwarmMember): SubagentInspectTarget =
    SubagentInspectTarget(
        hintId = member.conversationId.takeIf(String::isNotBlank),
        title = member.name,
        role = member.role.takeIf(String::isNotBlank),
        prompt = member.activity.takeIf(String::isNotBlank),
    )

private val swarmTools = setOf("swarm", "post_message", "read_board", "swarm_wait")

internal fun showSwarmActivity(active: Int, waiting: Int, unread: Int, alerts: Boolean): Boolean =
    active > 0 || waiting > 0 || unread > 0 || alerts

@Composable
internal fun SwarmChatHeader(
    app: GaliaisApplication,
    key: ConversationKey,
    ready: Boolean,
    state: ConversationState?,
    sessionUi: ChatSessionUiState,
) {
    // 看板打开后由详情负责查询，关闭时再恢复摘要轮询。
    if (!sessionUi.showSwarmBoard) {
        val hasSignal = remember(state?.items) {
            state?.items?.any {
                it is TimelineItem.ToolCall && it.name.trim().removePrefix("Run ").trim().lowercase() in swarmTools
            } == true
        }
        SwarmSessionProbe(app, key, ready, state?.running == true, hasSignal, sessionUi)
    }
    sessionUi.swarmSnapshot?.let { snapshot ->
        val summary = snapshot.summary
        if (showSwarmActivity(summary.active, summary.waiting, summary.unread,
                summary.alertCount > 0 || snapshot.systemAttention.isNotEmpty())) {
            SwarmActiveTopBanner(snapshot = snapshot, onOpenBoard = { sessionUi.showSwarmBoard = true })
        }
    }
}

@Composable
internal fun SwarmSessionProbe(
    app: GaliaisApplication,
    key: ConversationKey,
    runtimeReady: Boolean,
    sessionRunning: Boolean,
    hasSwarmToolSignal: Boolean,
    sessionUi: ChatSessionUiState,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(key, runtimeReady, sessionRunning, hasSwarmToolSignal, lifecycle) {
        if (!key.engine.isAntigravityFamily) {
            sessionUi.swarmSnapshot = null
            return@LaunchedEffect
        }
        if (!runtimeReady) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val fresh = try {
                    app.conversations.hub.agySwarm(key, tail = 80)
                } catch (_: Exception) {
                    ensureActive()
                    // Keep the last snapshot on transport failure.
                    sessionUi.swarmSnapshot
                }
                ensureActive()
                if (fresh == null || !fresh.sameWindowAs(sessionUi.swarmSnapshot)) sessionUi.swarmSnapshot = fresh
                if (fresh == null && !hasSwarmToolSignal) break
                val fast = sessionRunning || (fresh?.summary?.active ?: 0) > 0
                if (!fast && (fresh?.summary?.waiting ?: 0) == 0) break
                delay(if (fast) 3_500L else 12_000L)
            }
        }
    }
}

/** 会话顶部紧凑集群状态条：当前 Antigravity 会话启用多代理集群时展示，一键打开完整看板。 */
@Composable
@UiComposable
internal fun SwarmActiveTopBanner(
    snapshot: SwarmSnapshot,
    onOpenBoard: () -> Unit,
) {
    val hasAlert = snapshot.systemAttention.isNotEmpty()
    val bg = if (hasAlert) G.dangerTint else G.accentContainer.copy(alpha = if (G.dark) 0.28f else 0.55f)
    val borderColor = if (hasAlert) G.danger.copy(alpha = 0.45f) else G.accent.copy(alpha = 0.35f)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .clip(D.shape(10.dp))
            .clickable(role = Role.Button, onClick = onOpenBoard),
        shape = D.shape(10.dp),
        color = bg,
        border = BorderStroke(D.borderWidth, borderColor),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (snapshot.summary.active > 0) {
                PulsingDot(if (hasAlert) G.danger else G.accent, size = 7.dp)
            } else {
                SolIcon(GaliaisIcons.Layers, contentDescription = null, tint = if (hasAlert) G.danger else G.accent, modifier = Modifier.size(15.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    snapshot.title.ifBlank { "多代理集群" },
                    style = SolTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusText = buildString {
                    append("运行 ${snapshot.summary.active}")
                    if (snapshot.summary.waiting > 0) append(" · 等待 ${snapshot.summary.waiting}")
                    append(" · 消息 ${snapshot.summary.totalMessages}")
                    if (hasAlert) append(" · 告警 ${snapshot.systemAttention.size}")
                }
                Text(
                    statusText,
                    style = SolTheme.typography.labelSmall,
                    color = if (hasAlert) G.danger else G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TagPill(
                text = "集群看板",
                fg = if (hasAlert) G.danger else G.accent,
                bg = G.surface,
            )
        }
    }
}

/** 右侧子代理抽屉顶部的集群实时摘要卡。 */
@Composable
@UiComposable
internal fun SwarmDrawerSummaryCard(
    snapshot: SwarmSnapshot,
    onOpenBoard: () -> Unit,
) {
    val hasAlert = snapshot.systemAttention.isNotEmpty()
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(12.dp))
            .clickable(role = Role.Button, onClick = onOpenBoard),
        shape = D.shape(12.dp),
        color = if (hasAlert) G.dangerTint else G.surfaceSubtle.copy(alpha = 0.65f),
        border = BorderStroke(D.borderWidth, if (hasAlert) G.danger.copy(alpha = 0.45f) else G.accent.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SolIcon(GaliaisIcons.Layers, contentDescription = null, tint = if (hasAlert) G.danger else G.accent, modifier = Modifier.size(16.dp))
                Text(
                    snapshot.title.ifBlank { "多代理集群" },
                    style = SolTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TagPill("打开看板", fg = G.onAccent, bg = G.accent)
            }
            val headline = snapshot.view?.headline?.takeIf(String::isNotBlank)
                ?: snapshot.plan?.goal?.title?.takeIf(String::isNotBlank)
                ?: "成员 ${snapshot.summary.totalWorkers} · 消息 ${snapshot.summary.totalMessages}"
            Text(headline, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                TagPill("运行 ${snapshot.summary.active}", fg = G.accent, bg = G.accentContainer)
                if (snapshot.summary.waiting > 0) {
                    TagPill("等待 ${snapshot.summary.waiting}", fg = G.codex, bg = G.surface)
                }
                if (snapshot.summary.totalMessages > 0) {
                    TagPill("#${snapshot.head}", fg = G.inkMuted, bg = G.surface)
                }
                if (hasAlert) {
                    TagPill("告警 ${snapshot.systemAttention.size}", fg = G.danger, bg = G.surface)
                }
            }
        }
    }
}

/** 原生 Compose 多代理集群实时看板（总览 / 看板 / 成员 / 关系图）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
fun SwarmBoardSheet(
    app: GaliaisApplication,
    key: ConversationKey,
    initialSnapshot: SwarmSnapshot? = null,
    sessionRunning: Boolean = false,
    onInspectMember: (SubagentInspectTarget) -> Unit,
    onInsertDraft: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var snapshot by remember(key) { mutableStateOf(initialSnapshot) }
    var recentSwarms by remember(key) { mutableStateOf<List<SwarmListItem>>(emptyList()) }
    var loading by remember(key) { mutableStateOf(initialSnapshot == null) }
    var errorMsg by remember(key) { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }

    var tab by rememberSaveable(key.route) {
        mutableStateOf(
            when {
                initialSnapshot == null -> "overview"
                initialSnapshot.view != null || initialSnapshot.plan != null || initialSnapshot.screenshots.isNotEmpty() -> "overview"
                initialSnapshot.messages.isNotEmpty() -> "board"
                else -> "overview"
            },
        )
    }
    var selectedChannel by rememberSaveable(key.route) { mutableStateOf("") }
    var selectedMemberFilter by rememberSaveable(key.route) { mutableStateOf("") }
    var boardQuery by rememberSaveable(key.route) { mutableStateOf("") }
    var highlightedSeq by remember { mutableStateOf<Int?>(null) }
    var pendingJumpSeq by remember { mutableStateOf<Int?>(null) }
    var showKilled by rememberSaveable(key.route) { mutableStateOf(false) }

    val boardListState = rememberLazyListState()

    val runtime by app.runtime.snapshot.collectAsState()
    val ready = runtime.ready && app.runtime.hubAvailable
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(key, ready, sessionRunning, refreshTick, lifecycle) {
        if (!ready) {
            loading = false
            errorMsg = "运行环境未就绪，连接后自动刷新"
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var first = true
            while (isActive) {
                loading = first && snapshot == null
                try {
                    val fresh = app.conversations.hub.agySwarm(key, tail = 300)
                    ensureActive()
                    val loadRecent = fresh == null && (first || snapshot != null)
                    if (fresh == null || !fresh.sameWindowAs(snapshot)) snapshot = fresh
                    errorMsg = null
                    if (loadRecent) recentSwarms = app.conversations.hub.agySwarmList(key.engine.id, limit = 8)
                } catch (err: Exception) {
                    ensureActive()
                    if (snapshot == null) errorMsg = err.message ?: "读取集群状态失败"
                } finally {
                    loading = false
                }
                first = false
                val summary = snapshot?.summary
                if (!sessionRunning && (summary?.active ?: 0) == 0 && (summary?.waiting ?: 0) == 0) break
                delay(2_500L)
            }
        }
    }

    fun jumpToSeq(seq: Int) {
        if (seq <= 0) return
        val snap = snapshot
        if (snap != null) {
            val targetMsg = snap.messages.firstOrNull { it.seq == seq }
            if (targetMsg != null) {
                if (selectedChannel.isNotEmpty() && targetMsg.channel != selectedChannel) selectedChannel = ""
                if (selectedMemberFilter.isNotEmpty() && targetMsg.agent != selectedMemberFilter) selectedMemberFilter = ""
            }
        }
        boardQuery = ""
        highlightedSeq = seq
        pendingJumpSeq = seq
        tab = "board"
    }

    val snap = snapshot
    val subtitle = remember(snap) {
        if (snap == null) "实时追踪共享看板、成员状态与交互关系"
        else buildString {
            append("运行 ${snap.summary.active} · 等待 ${snap.summary.waiting}")
            if (snap.summary.stopped > 0) append(" · 停止 ${snap.summary.stopped}")
            append(" · 消息 ${snap.summary.totalMessages}")
        }
    }

    GaliaisSheetScaffold(
        title = snap?.title?.ifBlank { "多代理集群" } ?: "多代理集群看板",
        subtitle = subtitle,
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = {
            CompactActionButton(
                text = "刷新",
                tonal = true,
                enabled = ready && !loading,
                onClick = { refreshTick++ },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 340.dp, max = 640.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (loading && snap == null) {
                GaliaisProgressBar(progress = null)
                Text("正在读取多代理集群状态…", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else if (snap == null) {
                SwarmEmptyState(
                    errorMsg = errorMsg,
                    recentSwarms = recentSwarms,
                    onInsertLaunchPrompt = {
                        onDismiss()
                        onInsertDraft("/swarm ")
                    },
                    onRetry = if (ready) { { refreshTick++ } } else null,
                )
            } else {
                if (snap.systemAttention.isNotEmpty()) {
                    SwarmSystemAlertStrip(
                        alerts = snap.systemAttention,
                        onInspectMember = { alert ->
                            val mem = snap.members.firstOrNull { it.name == alert.member }
                            onDismiss()
                            onInspectMember(
                                mem?.let(::swarmMemberToInspectTarget) ?: SubagentInspectTarget(
                                    hintId = alert.conversationId.takeIf(String::isNotBlank),
                                    title = alert.member.ifBlank { "集群成员" },
                                    prompt = alert.detail.ifBlank { alert.text },
                                ),
                            )
                        },
                    )
                }

                SegmentedPillBar(
                    options = listOf(
                        "overview" to "总览",
                        "board" to "看板 · ${snap.summary.totalMessages}",
                        "members" to "成员 · ${snap.summary.totalWorkers}",
                        "graph" to "关系图",
                    ),
                    selected = tab,
                    onSelect = { tab = it },
                    compact = true,
                )

                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (tab) {
                        "overview" -> SwarmOverviewTab(
                            snap = snap,
                            onJumpToSeq = ::jumpToSeq,
                            onInspectMember = { member ->
                                onDismiss()
                                onInspectMember(swarmMemberToInspectTarget(member))
                            },
                            onInsertFeedback = { target ->
                                onDismiss()
                                onInsertDraft("@$target user feedback: ")
                            },
                        )
                        "board" -> SwarmBoardTab(
                            snap = snap,
                            listState = boardListState,
                            selectedChannel = selectedChannel,
                            onSelectChannel = { selectedChannel = it },
                            selectedMember = selectedMemberFilter,
                            onSelectMember = { selectedMemberFilter = it },
                            query = boardQuery,
                            onQueryChange = { boardQuery = it },
                            highlightedSeq = highlightedSeq,
                            pendingJumpSeq = pendingJumpSeq,
                            onJumpConsumed = { pendingJumpSeq = null },
                            onJumpToSeq = ::jumpToSeq,
                            onReplyMember = { memberName ->
                                onDismiss()
                                onInsertDraft("@$memberName ")
                            },
                        )
                        "members" -> SwarmMembersTab(
                            snap = snap,
                            showKilled = showKilled,
                            onToggleShowKilled = { showKilled = it },
                            onInspectMember = { member ->
                                onDismiss()
                                onInspectMember(swarmMemberToInspectTarget(member))
                            },
                            onMentionMember = { memberName ->
                                onDismiss()
                                onInsertDraft("@$memberName ")
                            },
                            onFilterBoardByMember = { memberName ->
                                selectedMemberFilter = memberName
                                tab = "board"
                            },
                        )
                        else -> SwarmGraphTab(
                            snap = snap,
                            onFilterBoardByMember = { memberName ->
                                selectedMemberFilter = memberName
                                tab = "board"
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
@UiComposable
private fun SwarmEmptyState(
    errorMsg: String?,
    recentSwarms: List<SwarmListItem>,
    onInsertLaunchPrompt: () -> Unit,
    onRetry: (() -> Unit)?,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "empty-card") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SolIcon(GaliaisIcons.Layers, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                        Text(
                            if (errorMsg != null) "读取集群状态失败" else "当前会话未启动多代理集群",
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                        )
                    }
                    Text(
                        errorMsg ?: "在聊天输入框发送 /swarm 及目标描述，即可拉起共享消息看板的多代理协同集群，并在此实时查看成员状态、分工进展、截图时间线与交互图。",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton("插入 /swarm 指令", onClick = onInsertLaunchPrompt)
                        if (errorMsg != null && onRetry != null) {
                            SecondaryPillButton("重试", onClick = onRetry)
                        }
                    }
                }
            }
        }
        if (recentSwarms.isNotEmpty()) {
            item(key = "recent-header") {
                SectionLabel("本机近期集群记录 · ${recentSwarms.size}")
            }
            items(recentSwarms, key = { "recent:${it.swarmId}" }) { item ->
                CrispCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(item.title, style = SolTheme.typography.bodyMedium, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "成员 ${item.memberCount} · 活跃 ${item.liveWorkerCount} · ${item.coordinatorId.take(12)}",
                                style = SolTextRole.CodeCaption.style(),
                                color = G.inkMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TagPill(
                            if (item.liveWorkerCount > 0) "活跃" else "历史",
                            fg = if (item.liveWorkerCount > 0) G.accent else G.inkMuted,
                            bg = if (item.liveWorkerCount > 0) G.accentContainer else G.surfaceSubtle,
                        )
                    }
                }
            }
        }
    }
}

@Composable
@UiComposable
private fun SwarmSystemAlertStrip(
    alerts: List<SwarmSystemAlert>,
    onInspectMember: (SwarmSystemAlert) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        alerts.take(3).forEach { alert ->
            val isQuota = alert.kind == "quota"
            val fg = if (isQuota) G.warning else G.danger
            val bg = if (isQuota) G.warningTint else G.dangerTint
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(D.shape(10.dp))
                    .clickable(role = Role.Button) { onInspectMember(alert) },
                shape = D.shape(10.dp),
                color = bg,
                border = BorderStroke(D.borderWidth, fg.copy(alpha = 0.4f)),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = fg, modifier = Modifier.size(15.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            alert.text,
                            style = SolTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (alert.detail.isNotBlank()) {
                            Text(
                                alert.detail,
                                style = SolTheme.typography.bodySmall,
                                color = G.inkMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    TagPill("查看轨迹", fg = fg, bg = G.surface)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmRefChipRow(
    refs: List<SwarmRef>,
    membersByName: Map<String, SwarmMember>,
    onJumpToSeq: (Int) -> Unit,
    onInspectMember: (SwarmMember) -> Unit,
) {
    if (refs.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        refs.take(8).forEach { ref ->
            if (ref.seq > 0) {
                TagPill(
                    text = "#${ref.seq}",
                    fg = if (ref.verified) G.accent else G.inkMuted,
                    bg = if (ref.verified) G.accentContainer else G.surfaceSubtle,
                    onClick = { onJumpToSeq(ref.seq) },
                )
            } else if (ref.member.isNotBlank()) {
                val member = membersByName[ref.member]
                TagPill(
                    text = "@${ref.member}",
                    fg = G.codex,
                    bg = G.surfaceSubtle,
                    onClick = member?.let { m -> { onInspectMember(m) } },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmOverviewTab(
    snap: SwarmSnapshot,
    onJumpToSeq: (Int) -> Unit,
    onInspectMember: (SwarmMember) -> Unit,
    onInsertFeedback: (String) -> Unit,
) {
    val membersByName = remember(snap.members) { snap.members.associateBy { it.name } }
    val view = snap.view
    val plan = snap.plan
    val goal = view?.goal ?: plan?.goal

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. 目标与进度主卡片
        item(key = "goal-hero") {
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            goal?.title?.ifBlank { snap.title } ?: snap.title,
                            style = SolTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            modifier = Modifier.weight(1f),
                        )
                        if (view != null && view.phaseLabel.isNotBlank()) {
                            val phaseBadge = if (view.phaseIndex > 0 && view.phaseTotal > 0) {
                                "${view.phaseIndex}/${view.phaseTotal} · ${view.phaseLabel}"
                            } else view.phaseLabel
                            TagPill(phaseBadge, fg = G.accent, bg = G.accentContainer)
                        }
                    }
                    val goalDesc = goal?.line?.takeIf(String::isNotBlank)
                        ?: view?.headline?.takeIf(String::isNotBlank)
                    if (!goalDesc.isNullOrBlank()) {
                        Text(goalDesc, style = SolTheme.typography.bodySmall, color = G.ink)
                    }
                    val runningSummary = view?.runningSummary
                    if (!runningSummary.isNullOrBlank()) {
                        Text(runningSummary, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    if (view != null && view.phaseIndex > 0 && view.phaseTotal > 0) {
                        SolLinearProgress(
                            progress = (view.phaseIndex.toFloat() / view.phaseTotal.toFloat()).coerceIn(0f, 1f),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    SwarmNarratorStatusRow(
                        narrator = snap.narrator,
                        feedbackAckText = view?.feedbackAckText.orEmpty(),
                        onInsertFeedback = {
                            onInsertFeedback(snap.narrator?.name?.ifBlank { "narrator" } ?: "coordinator")
                        },
                    )
                }
            }
        }

        // 2. 需要用户关注的重点事项（Narrator Attention）
        if (view != null && view.attention.isNotEmpty()) {
            item(key = "sec-attention") { SectionLabel("重点关注 · ${view.attention.size}") }
            items(view.attention, key = { "att:${it.id}" }) { att ->
                SwarmAttentionCard(
                    item = att,
                    membersByName = membersByName,
                    onJumpToSeq = onJumpToSeq,
                    onInspectMember = onInspectMember,
                )
            }
        }

        // 3. 截图进展时间线
        if (snap.screenshots.isNotEmpty()) {
            item(key = "sec-reel") { SectionLabel("进度截图 · ${snap.screenshots.size}") }
            item(key = "reel-strip") {
                SwarmScreenshotReel(frames = snap.screenshots, onJumpToSeq = onJumpToSeq)
            }
        }

        // 4. 工作流 / 分组进展（优先 Narrator View，降级至 Coordinator plan.json，最终兜底成员活体摘要）
        if (view != null && (view.threads.isNotEmpty() || view.workstreams.isNotEmpty())) {
            val wsById = view.workstreams.associateBy { it.id }
            val assignedIds = hashSetOf<String>()
            if (view.threads.isNotEmpty()) {
                item(key = "sec-threads") { SectionLabel("任务分组 · ${view.threads.size}") }
                items(view.threads, key = { "thr:${it.id}" }) { thread ->
                    val threadWs = thread.workstreams.mapNotNull { wsById[it] }
                    thread.workstreams.forEach(assignedIds::add)
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(thread.title.ifBlank { thread.id }, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            if (thread.goal.isNotBlank()) {
                                Text(thread.goal, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            }
                            if (thread.now.isNotBlank()) {
                                Text("当前：${thread.now}", style = SolTheme.typography.bodySmall, color = G.accent)
                            }
                            threadWs.forEach { ws ->
                                Hairline()
                                SwarmWorkstreamInline(
                                    ws = ws,
                                    membersByName = membersByName,
                                    onJumpToSeq = onJumpToSeq,
                                    onInspectMember = onInspectMember,
                                )
                            }
                        }
                    }
                }
            }
            val remainingWs = view.workstreams.filter { it.id !in assignedIds }
            if (remainingWs.isNotEmpty()) {
                item(key = "sec-ws") { SectionLabel("工作流 · ${remainingWs.size}") }
                items(remainingWs, key = { "ws:${it.id}" }) { ws ->
                    CrispCard {
                        SwarmWorkstreamInline(
                            ws = ws,
                            membersByName = membersByName,
                            onJumpToSeq = onJumpToSeq,
                            onInspectMember = onInspectMember,
                        )
                    }
                }
            }
        } else if (plan != null && (plan.threads.isNotEmpty() || plan.tasks.isNotEmpty())) {
            if (plan.threads.isNotEmpty()) {
                item(key = "sec-plan-threads") { SectionLabel("计划分组 · ${plan.threads.size}") }
                items(plan.threads, key = { "pthr:${it.id}" }) { thread ->
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(thread.title.ifBlank { thread.id }, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                            if (thread.goal.isNotBlank()) {
                                Text(thread.goal, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                thread.tasks.forEach { taskOwner ->
                                    val m = membersByName[taskOwner]
                                    val statusColor = swarmStatusColor(m?.status ?: "waiting")
                                    TagPill(
                                        text = if (m != null) "@$taskOwner · ${swarmStatusLabel(m.status)}" else "@$taskOwner",
                                        fg = statusColor,
                                        bg = G.surfaceSubtle,
                                        onClick = m?.let { mem -> { onInspectMember(mem) } },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (plan.tasks.isNotEmpty()) {
                item(key = "sec-plan-tasks") { SectionLabel("成员分工 · ${plan.tasks.size}") }
                items(plan.tasks.entries.toList(), key = { "ptask:${it.key}" }) { (owner, desc) ->
                    val m = membersByName[owner]
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("@$owner", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = G.ink, modifier = Modifier.weight(1f))
                                if (m != null) {
                                    TagPill(swarmStatusLabel(m.status), fg = swarmStatusColor(m.status), bg = G.surfaceSubtle, onClick = { onInspectMember(m) })
                                }
                            }
                            Text(desc, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            val memberActivity = m?.activity
                            if (!memberActivity.isNullOrBlank()) {
                                Text(memberActivity, style = SolTextRole.CodeCaption.style(), color = G.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        } else {
            val taskMembers = snap.members.filter { !it.isRoleWorker }
            if (taskMembers.isNotEmpty()) {
                item(key = "sec-live-workers") { SectionLabel("成员实时进展 · ${taskMembers.size}") }
                items(taskMembers, key = { "ovm:${it.name}" }) { m ->
                    CrispCard {
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) { onInspectMember(m) },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(swarmStatusColor(m.status)))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(m.name, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                                Text(
                                    m.activity.ifBlank { "${swarmStatusLabel(m.status)} · 步数 ${m.steps} · 发言 ${m.posts}" },
                                    style = SolTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TagPill(swarmStatusLabel(m.status), fg = swarmStatusColor(m.status), bg = G.surfaceSubtle)
                        }
                    }
                }
            }
        }

        // 5. 里程碑与风险
        if (view != null && view.milestones.isNotEmpty()) {
            item(key = "sec-milestones") { SectionLabel("已达成里程碑 · ${view.milestones.size}") }
            items(view.milestones, key = { "ms:${it.id}" }) { ms ->
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                            SolIcon(GaliaisIcons.CheckCircle, contentDescription = null, tint = G.codex, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                            Text(ms.text, style = SolTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                        }
                        SwarmRefChipRow(ms.refs, membersByName, onJumpToSeq, onInspectMember)
                    }
                }
            }
        }
        if (view != null && view.risks.isNotEmpty()) {
            item(key = "sec-risks") { SectionLabel("风险提示 · ${view.risks.size}") }
            items(view.risks, key = { "rk:${it.id}" }) { rk ->
                CrispCard(background = G.warningTint, borderColor = G.warning.copy(alpha = 0.35f)) {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                            SolIcon(GaliaisIcons.AlertTriangle, contentDescription = null, tint = G.warning, modifier = Modifier.padding(top = 2.dp).size(14.dp))
                            Text(rk.text, style = SolTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                        }
                        SwarmRefChipRow(rk.refs, membersByName, onJumpToSeq, onInspectMember)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmNarratorStatusRow(
    narrator: SwarmNarratorStatus?,
    feedbackAckText: String,
    onInsertFeedback: () -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (narrator != null && narrator.state != "absent") {
            val label = when {
                narrator.state == "working" -> "叙事员更新中"
                narrator.stale && narrator.lag > 0 -> "总览滞后 ${narrator.lag} 条"
                narrator.state == "watching" -> "叙事员已同步"
                narrator.state == "paused" -> "叙事员已暂停"
                else -> "叙事员：${narrator.state}"
            }
            val fg = when {
                narrator.stale -> G.warning
                narrator.state == "working" -> G.accent
                else -> G.inkMuted
            }
            TagPill(label, fg = fg, bg = G.surfaceSubtle)
        }
        if (feedbackAckText.isNotBlank()) {
            TagPill("已响应反馈：${feedbackAckText.take(24)}", fg = G.codex, bg = G.surfaceSubtle)
        }
        TagPill("发送反馈", fg = G.accent, bg = G.accentContainer, onClick = onInsertFeedback)
    }
}

@Composable
@UiComposable
private fun SwarmAttentionCard(
    item: SwarmAttentionItem,
    membersByName: Map<String, SwarmMember>,
    onJumpToSeq: (Int) -> Unit,
    onInspectMember: (SwarmMember) -> Unit,
) {
    val fg = when (item.severity.lowercase()) {
        "high" -> G.danger
        "med" -> G.warning
        else -> G.accent
    }
    val bg = when (item.severity.lowercase()) {
        "high" -> G.dangerTint
        "med" -> G.warningTint
        else -> G.surface
    }
    CrispCard(background = bg, borderColor = fg.copy(alpha = 0.35f)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill(item.kind.uppercase(), fg = fg, bg = G.surface)
                Text(
                    item.title.ifBlank { item.shortTitle },
                    style = SolTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.ink,
                    modifier = Modifier.weight(1f),
                )
            }
            val body = item.why.ifBlank { item.shortLine }
            if (body.isNotBlank()) {
                Text(body, style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            SwarmRefChipRow(item.refs, membersByName, onJumpToSeq, onInspectMember)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmWorkstreamInline(
    ws: SwarmWorkstream,
    membersByName: Map<String, SwarmMember>,
    onJumpToSeq: (Int) -> Unit,
    onInspectMember: (SwarmMember) -> Unit,
) {
    val stateColor = swarmWorkstreamColor(ws.state)
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                ws.title.ifBlank { ws.shortTitle.ifBlank { ws.id } },
                style = SolTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = G.ink,
                modifier = Modifier.weight(1f),
            )
            TagPill(swarmWorkstreamStateLabel(ws.state), fg = stateColor, bg = G.surfaceSubtle)
        }
        if (ws.progressTotal > 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SolLinearProgress(
                    progress = (ws.progressDone.toFloat() / ws.progressTotal.toFloat()).coerceIn(0f, 1f),
                    modifier = Modifier.weight(1f),
                )
                Text("${ws.progressDone}/${ws.progressTotal}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
            }
        }
        val note = ws.note.ifBlank { ws.shortLine }
        if (note.isNotBlank()) {
            Text(note, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
        if (ws.owners.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ws.owners.forEach { owner ->
                    val m = membersByName[owner]
                    TagPill(
                        "@$owner",
                        fg = swarmStatusColor(m?.status ?: "waiting"),
                        bg = G.surfaceSubtle,
                        onClick = m?.let { mem -> { onInspectMember(mem) } },
                    )
                }
            }
        }
        SwarmRefChipRow(ws.refs, membersByName, onJumpToSeq, onInspectMember)
    }
}

@Composable
@UiComposable
private fun SwarmScreenshotReel(
    frames: List<SwarmScreenshotFrame>,
    onJumpToSeq: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        frames.forEach { frame ->
            val msgImage = remember(frame.path) { toolLocalImage(frame.path, requireExtension = false) }
            CrispCard(
                modifier = Modifier.width(210.dp),
                padding = PaddingValues(8.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (msgImage != null) {
                        ViewedImagesGalleryStrip(images = listOf(msgImage), live = false)
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(88.dp)
                                .clip(D.shape(8.dp))
                                .background(G.surfaceSubtle),
                            contentAlignment = Alignment.Center,
                        ) {
                            SolIcon(GaliaisIcons.Image, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(22.dp))
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (frame.seq > 0) {
                            TagPill("#${frame.seq}", fg = G.accent, bg = G.accentContainer, onClick = { onJumpToSeq(frame.seq) })
                        }
                        Text(
                            frame.caption.ifBlank { frame.path.substringAfterLast('/') },
                            style = SolTheme.typography.labelSmall,
                            color = G.ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmBoardTab(
    snap: SwarmSnapshot,
    listState: LazyListState,
    selectedChannel: String,
    onSelectChannel: (String) -> Unit,
    selectedMember: String,
    onSelectMember: (String) -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    highlightedSeq: Int?,
    pendingJumpSeq: Int?,
    onJumpConsumed: () -> Unit,
    onJumpToSeq: (Int) -> Unit,
    onReplyMember: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val membersByName = remember(snap.members) { snap.members.associateBy { it.name } }
    val filtered = remember(snap.messages, selectedChannel, selectedMember, query) {
        val q = query.trim().lowercase()
        snap.messages.filter { msg ->
            if (selectedChannel.isNotEmpty() && msg.channel != selectedChannel) return@filter false
            if (selectedMember.isNotEmpty() && msg.agent != selectedMember && selectedMember !in msg.mentions) return@filter false
            if (q.isEmpty()) return@filter true
            if (q.startsWith("#") && msg.seq.toString() == q.removePrefix("#")) return@filter true
            msg.text.lowercase().contains(q) ||
                msg.agent.lowercase().contains(q) ||
                msg.channel.lowercase().contains(q) ||
                msg.mentions.any { it.lowercase().contains(q) }
        }
    }

    LaunchedEffect(pendingJumpSeq, filtered.size) {
        val target = pendingJumpSeq ?: return@LaunchedEffect
        val idx = filtered.indexOfFirst { it.seq == target }
        if (idx >= 0) {
            listState.animateScrollToItem(idx)
        }
        onJumpConsumed()
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SearchBar(value = query, onValueChange = onQueryChange, placeholder = "搜索看板消息、#序号 或 @成员…")

        // 频道过滤条
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val allSelected = selectedChannel.isEmpty()
            TagPill(
                text = "全部 (${snap.summary.totalMessages})",
                fg = if (allSelected) G.onAccent else G.ink,
                bg = if (allSelected) G.accent else G.surfaceSubtle,
                onClick = { onSelectChannel("") },
            )
            snap.channels.forEach { ch ->
                val active = selectedChannel == ch.name
                val label = buildString {
                    append("#${ch.name}")
                    if (ch.count > 0) append(" · ${ch.count}")
                    if (ch.archived) append(" (已归档)")
                }
                TagPill(
                    text = label,
                    fg = if (active) G.onAccent else if (ch.archived) G.inkMuted else G.ink,
                    bg = if (active) G.accent else G.surfaceSubtle,
                    onClick = { onSelectChannel(if (active) "" else ch.name) },
                )
            }
        }

        // 成员过滤提示 / 快捷清除
        if (selectedMember.isNotEmpty() || filtered.size > 6) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (selectedMember.isNotEmpty()) {
                    TagPill(
                        text = "成员：@$selectedMember ×",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = { onSelectMember("") },
                    )
                }
                Spacer(Modifier.weight(1f))
                if (filtered.isNotEmpty()) {
                    CompactActionButton(text = "最新", tonal = true, onClick = {
                        scope.launch { listState.animateScrollToItem((filtered.size - 1).coerceAtLeast(0)) }
                    })
                }
            }
        }

        if (filtered.isEmpty()) {
            CrispCard {
                Text(
                    if (snap.messages.isEmpty()) "共享看板暂无发言记录。" else "当前筛选条件下暂无匹配消息。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filtered, key = { "msg:${it.seq}" }) { msg ->
                    if (msg.control != null) {
                        SwarmControlEventRow(msg = msg)
                    } else {
                        SwarmMessageCard(
                            msg = msg,
                            sender = membersByName[msg.agent],
                            showChannelBadge = selectedChannel.isEmpty() && msg.channel != "main",
                            highlighted = highlightedSeq == msg.seq,
                            onFilterSender = { onSelectMember(if (selectedMember == msg.agent) "" else msg.agent) },
                            onJumpToSeq = onJumpToSeq,
                            onReply = { onReplyMember(msg.agent) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
@UiComposable
private fun SwarmControlEventRow(msg: SwarmMessage) {
    val ctrl = msg.control ?: return
    val desc = when (ctrl.op.lowercase()) {
        "create" -> buildString {
            append("@${msg.agent} 创建了频道 #${ctrl.channel}")
            if (ctrl.topic.isNotBlank()) append(" · ${ctrl.topic}")
        }
        "archive" -> "@${msg.agent} 归档了频道 #${ctrl.channel}"
        "subscribe" -> "@${msg.agent} 将 ${ctrl.members.joinToString(", ") { "@$it" }} 加入 #${ctrl.channel}"
        "unsubscribe" -> "@${msg.agent} 将 ${ctrl.members.joinToString(", ") { "@$it" }} 移出 #${ctrl.channel}"
        else -> msg.text.ifBlank { "@${msg.agent} · ${ctrl.op} #${ctrl.channel}" }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(D.shape(8.dp))
            .background(G.surfaceSubtle.copy(alpha = 0.55f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("#${msg.seq}", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
        Text(desc, style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmMessageCard(
    msg: SwarmMessage,
    sender: SwarmMember?,
    showChannelBadge: Boolean,
    highlighted: Boolean,
    onFilterSender: () -> Unit,
    onJumpToSeq: (Int) -> Unit,
    onReply: () -> Unit,
) {
    var expanded by rememberSaveable(msg.seq) { mutableStateOf(msg.text.length <= 420) }
    val shortTime = remember(msg.time, msg.timeMs) { swarmFormatShortTime(msg.time, msg.timeMs) }
    val border = if (highlighted) G.accent else G.border
    val bg = if (highlighted) G.accentContainer.copy(alpha = if (G.dark) 0.28f else 0.45f) else G.surface

    CrispCard(
        background = bg,
        borderColor = border,
        padding = PaddingValues(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("#${msg.seq}", style = SolTextRole.CodeCaption.style(), fontWeight = FontWeight.SemiBold, color = G.accent)
                TagPill(
                    text = "@${msg.agent}",
                    fg = if (sender?.role == "coordinator") G.onAccent else G.ink,
                    bg = if (sender?.role == "coordinator") G.accent else G.surfaceSubtle,
                    onClick = onFilterSender,
                )
                if (sender != null && sender.role != "worker" && sender.role != "coordinator") {
                    TagPill(swarmRoleLabel(sender.role), fg = G.inkMuted, bg = G.surfaceSubtle)
                }
                if (showChannelBadge) {
                    TagPill("#${msg.channel}", fg = G.codex, bg = G.surfaceSubtle)
                }
                Spacer(Modifier.weight(1f))
                if (shortTime.isNotBlank()) {
                    Text(shortTime, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
            }

            if (msg.all || msg.mentions.isNotEmpty() || msg.channelMentions.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (msg.all) TagPill("→ @all", fg = G.warning, bg = G.warningTint)
                    msg.mentions.take(6).forEach { m ->
                        TagPill("→ @$m", fg = G.accent, bg = G.accentContainer)
                    }
                    msg.channelMentions.take(4).forEach { ch ->
                        TagPill("→ @#$ch", fg = G.codex, bg = G.surfaceSubtle)
                    }
                }
            }

            val bodyText = if (expanded || msg.text.length <= 420) msg.text else msg.text.take(420).trimEnd() + "…"
            Text(bodyText, style = SolTheme.typography.bodySmall, color = G.ink)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (msg.citations.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        msg.citations.take(6).forEach { citeSeq ->
                            TagPill("#$citeSeq", fg = G.accent, bg = G.accentContainer, onClick = { onJumpToSeq(citeSeq) })
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (msg.text.length > 420) {
                    CompactActionButton(text = if (expanded) "收起" else "展开", onClick = { expanded = !expanded })
                }
                if (msg.agent.isNotBlank() && msg.agent != "coordinator") {
                    CompactActionButton(text = "提及", tonal = true, onClick = onReply)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmMembersTab(
    snap: SwarmSnapshot,
    showKilled: Boolean,
    onToggleShowKilled: (Boolean) -> Unit,
    onInspectMember: (SwarmMember) -> Unit,
    onMentionMember: (String) -> Unit,
    onFilterBoardByMember: (String) -> Unit,
) {
    val killedCount = remember(snap.members) { snap.members.count { it.killed } }
    val visibleMembers = remember(snap.members, showKilled) {
        snap.members.filter { showKilled || !it.killed }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TagPill("运行 ${snap.summary.active}", fg = G.accent, bg = G.accentContainer)
            TagPill("等待 ${snap.summary.waiting}", fg = G.codex, bg = G.surfaceSubtle)
            if (snap.summary.stopped > 0) {
                TagPill("停止 ${snap.summary.stopped}", fg = G.warning, bg = G.warningTint)
            }
            Spacer(Modifier.weight(1f))
            if (killedCount > 0) {
                TagPill(
                    text = if (showKilled) "隐藏已结束 ($killedCount)" else "显示已结束 ($killedCount)",
                    fg = G.inkMuted,
                    bg = G.surfaceSubtle,
                    onClick = { onToggleShowKilled(!showKilled) },
                )
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(visibleMembers, key = { "mem:${it.name}" }) { member ->
                val stColor = swarmStatusColor(member.status)
                CrispCard(
                    borderColor = if (member.failure != null) G.danger.copy(alpha = 0.45f) else G.border,
                    padding = PaddingValues(10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (member.status == "working") {
                                PulsingDot(stColor, size = 8.dp)
                            } else {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(stColor))
                            }
                            Text(
                                member.name,
                                style = SolTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (member.killed) G.inkMuted else G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (member.name == snap.selfMember) {
                                TagPill("当前", fg = G.onAccent, bg = G.accent)
                            }
                            TagPill(swarmRoleLabel(member.role), fg = G.inkMuted, bg = G.surfaceSubtle)
                            Spacer(Modifier.weight(1f))
                            TagPill(swarmStatusLabel(member.status), fg = stColor, bg = G.surfaceSubtle)
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (member.model.isNotBlank()) {
                                TagPill(member.model, fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                            if (member.workspace.isNotBlank() && member.workspace != "inherit") {
                                TagPill("工作区:${member.workspace}", fg = G.codex, bg = G.surfaceSubtle)
                            }
                            TagPill("步数 ${member.steps}", fg = G.inkMuted, bg = G.surfaceSubtle)
                            TagPill("发言 ${member.posts}", fg = G.inkMuted, bg = G.surfaceSubtle, onClick = { onFilterBoardByMember(member.name) })
                            if (member.unread > 0 && !member.killed) {
                                TagPill("未读 ${member.unread}", fg = G.warning, bg = G.warningTint)
                            }
                            member.channels.filter { it != "main" && it != "*" }.take(3).forEach { ch ->
                                TagPill("#$ch", fg = G.codex, bg = G.surfaceSubtle)
                            }
                        }

                        if (member.activity.isNotBlank()) {
                            Text(
                                member.activity,
                                style = SolTextRole.CodeCaption.style(),
                                color = if (member.status == "working") G.accent else G.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        member.failure?.let { fail ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(D.shape(8.dp))
                                    .background(if (fail.kind == "quota") G.warningTint else G.dangerTint)
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SolIcon(
                                    GaliaisIcons.AlertTriangle,
                                    contentDescription = null,
                                    tint = if (fail.kind == "quota") G.warning else G.danger,
                                    modifier = Modifier.size(13.dp),
                                )
                                Text(
                                    fail.text,
                                    style = SolTheme.typography.labelSmall,
                                    color = G.ink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Spacer(Modifier.weight(1f))
                            if (!member.killed && member.name != snap.selfMember) {
                                CompactActionButton(text = "@提及", onClick = { onMentionMember(member.name) })
                            }
                            if (member.conversationId.isNotBlank()) {
                                CompactActionButton(text = "查看轨迹", tonal = true, onClick = { onInspectMember(member) })
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 根据消息列表前 `maxSeq` 条动态聚合交互边，支持关系图实时态与时间线回放。 */
internal fun computeSwarmGraphEdges(
    snap: SwarmSnapshot,
    maxSeq: Int?,
    expandAll: Boolean,
): List<SwarmEdge> {
    if (maxSeq == null && expandAll) return snap.edges
    val roleNames = snap.members.filter { it.isRoleWorker }.map { it.name }.toSet()
    val nonRoleNames = snap.members.filter { !it.isRoleWorker }.map { it.name }
    val limit = maxSeq ?: Int.MAX_VALUE
    val counts = linkedMapOf<String, Triple<Int, Int, Int>>() // total, direct, viaAll
    for (msg in snap.messages) {
        if (msg.seq > limit || msg.control != null) continue
        val from = msg.agent
        if (from.isBlank() || from in roleNames) continue
        val directTargets = msg.mentions.filter { it != from && it !in roleNames }.distinct()
        for (to in directTargets) {
            val k = "$from\u0000$to"
            val cur = counts[k] ?: Triple(0, 0, 0)
            counts[k] = Triple(cur.first + 1, cur.second + 1, cur.third)
        }
        if (expandAll && msg.all) {
            for (to in nonRoleNames) {
                if (to == from || to in directTargets) continue
                val k = "$from\u0000$to"
                val cur = counts[k] ?: Triple(0, 0, 0)
                counts[k] = Triple(cur.first + 1, cur.second, cur.third + 1)
            }
        }
    }
    return counts.entries.map { (k, v) ->
        val parts = k.split('\u0000', limit = 2)
        SwarmEdge(from = parts[0], to = parts[1], count = v.first, direct = v.second, viaAll = v.third)
    }.sortedByDescending { it.count }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
@UiComposable
private fun SwarmGraphTab(
    snap: SwarmSnapshot,
    onFilterBoardByMember: (String) -> Unit,
) {
    var hideInactive by remember { mutableStateOf(false) }
    var expandAll by remember { mutableStateOf(true) }
    var replaySeq by remember(snap.swarmId) { mutableStateOf<Int?>(null) }
    var playing by remember(snap.swarmId) { mutableStateOf(false) }

    val replaySteps = remember(snap.messages) {
        snap.messages.filter { it.control == null }.map { it.seq }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(playing, replaySteps, lifecycle) {
        if (!playing || replaySteps.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var curIdx = replaySeq?.let { seq -> replaySteps.indexOfFirst { it >= seq }.takeIf { it >= 0 } } ?: 0
            while (isActive && playing) {
                replaySeq = replaySteps[curIdx]
                delay(550L)
                curIdx++
                if (curIdx >= replaySteps.size) {
                    playing = false
                    replaySeq = null
                }
            }
        }
    }

    val edges = remember(snap, replaySeq, expandAll) {
        computeSwarmGraphEdges(snap, maxSeq = replaySeq, expandAll = expandAll)
    }
    val activeNodeNames = remember(edges) {
        buildSet { edges.forEach { add(it.from); add(it.to) } }
    }
    val nodes = remember(snap.members, hideInactive, activeNodeNames) {
        val base = snap.members.filter { !it.isRoleWorker }
        if (!hideInactive) base else base.filter { !it.killed && (it.status == "working" || it.name in activeNodeNames) }
    }

    val textMeasurer = rememberTextMeasurer()
    val nodeTextStyle = SolTextRole.CodeCaption.style().copy(fontWeight = FontWeight.SemiBold)
    val accentColor = G.accent
    val codexColor = G.codex
    val warningColor = G.warning
    val mutedColor = G.inkMuted
    val surfaceColor = G.surface
    val inkColor = G.ink
    val borderColor = G.border

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "graph-controls") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TagPill(
                    text = if (hideInactive) "仅活跃节点 ✓" else "显示全部节点",
                    fg = if (hideInactive) G.onAccent else G.ink,
                    bg = if (hideInactive) G.accent else G.surfaceSubtle,
                    onClick = { hideInactive = !hideInactive },
                )
                TagPill(
                    text = if (expandAll) "展开 @all ✓" else "仅点对点 @提及",
                    fg = if (expandAll) G.onAccent else G.ink,
                    bg = if (expandAll) G.accent else G.surfaceSubtle,
                    onClick = { expandAll = !expandAll },
                )
                if (replaySteps.size > 1) {
                    TagPill(
                        text = if (playing) "暂停回放" else "回放演变",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = {
                            if (playing) {
                                playing = false
                            } else {
                                if (replaySeq == null) replaySeq = replaySteps.first()
                                playing = true
                            }
                        },
                    )
                    if (replaySeq != null) {
                        TagPill(
                            text = "进度 #$replaySeq / #${snap.head} · 回到实时",
                            fg = G.warning,
                            bg = G.warningTint,
                            onClick = { playing = false; replaySeq = null },
                        )
                    }
                }
            }
        }

        item(key = "graph-canvas") {
            CrispCard(padding = PaddingValues(8.dp)) {
                if (nodes.isEmpty()) {
                    Text("当前无可视化节点。", style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.padding(12.dp))
                } else {
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(276.dp),
                    ) {
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val rx = (size.width * 0.35f).coerceAtLeast(48f)
                        val ry = (size.height * 0.34f).coerceAtLeast(42f)
                        val sortedNodes = nodes.sortedBy { if (it.role == "coordinator") 0 else 1 }
                        val pos = linkedMapOf<String, Offset>()
                        val count = sortedNodes.size
                        sortedNodes.forEachIndexed { idx, m ->
                            if (count == 1) {
                                pos[m.name] = Offset(cx, cy)
                            } else {
                                val angle = -PI / 2.0 + (2.0 * PI * idx / count)
                                pos[m.name] = Offset(
                                    x = cx + (rx * cos(angle)).toFloat(),
                                    y = cy + (ry * sin(angle)).toFloat(),
                                )
                            }
                        }

                        val maxWeight = (edges.maxOfOrNull { it.count } ?: 1).coerceAtLeast(1)
                        val nodeRadius = 22.dp.toPx()

                        for (e in edges) {
                            val p1 = pos[e.from] ?: continue
                            val p2 = pos[e.to] ?: continue
                            val dx = p2.x - p1.x
                            val dy = p2.y - p1.y
                            val dist = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
                            val ux = dx / dist
                            val uy = dy / dist
                            val start = Offset(p1.x + ux * nodeRadius, p1.y + uy * nodeRadius)
                            val end = Offset(p2.x - ux * nodeRadius, p2.y - uy * nodeRadius)
                            val mid = Offset((start.x + end.x) / 2f, (start.y + end.y) / 2f)
                            val nx = -uy
                            val ny = ux
                            val curveOffset = 18.dp.toPx()
                            val ctrl = Offset(mid.x + nx * curveOffset, mid.y + ny * curveOffset)

                            val ratio = (e.count.toFloat() / maxWeight.toFloat()).coerceIn(0.15f, 1f)
                            val strokeWidth = (1.4f + ratio * 2.8f).dp.toPx()
                            val lineColor = (if (e.direct > 0) accentColor else codexColor).copy(alpha = 0.32f + ratio * 0.52f)

                            val path = Path().apply {
                                moveTo(start.x, start.y)
                                quadraticTo(ctrl.x, ctrl.y, end.x, end.y)
                            }
                            drawPath(path, color = lineColor, style = Stroke(width = strokeWidth, cap = StrokeCap.Round))

                            // 末端箭头
                            val arrowAngle = atan2(end.y - ctrl.y, end.x - ctrl.x)
                            val arrowLen = 7.dp.toPx()
                            val a1 = Offset(
                                end.x - arrowLen * cos(arrowAngle - 0.45f),
                                end.y - arrowLen * sin(arrowAngle - 0.45f),
                            )
                            val a2 = Offset(
                                end.x - arrowLen * cos(arrowAngle + 0.45f),
                                end.y - arrowLen * sin(arrowAngle + 0.45f),
                            )
                            drawLine(lineColor, start = end, end = a1, strokeWidth = strokeWidth, cap = StrokeCap.Round)
                            drawLine(lineColor, start = end, end = a2, strokeWidth = strokeWidth, cap = StrokeCap.Round)
                        }

                        // 绘制节点胶囊
                        for (m in sortedNodes) {
                            val center = pos[m.name] ?: continue
                            val stColor = when (m.status.lowercase()) {
                                "working" -> accentColor
                                "waiting" -> codexColor
                                "stopped" -> warningColor
                                else -> mutedColor
                            }
                            val labelText = m.name.take(14)
                            val measured = textMeasurer.measure(labelText, style = nodeTextStyle.copy(color = inkColor))
                            val padH = 10.dp.toPx()
                            val padV = 5.dp.toPx()
                            val pillW = measured.size.width + padH * 2f + 10.dp.toPx()
                            val pillH = measured.size.height + padV * 2f
                            val topLeft = Offset(center.x - pillW / 2f, center.y - pillH / 2f)

                            drawRoundRect(
                                color = surfaceColor,
                                topLeft = topLeft,
                                size = Size(pillW, pillH),
                                cornerRadius = CornerRadius(pillH / 2f, pillH / 2f),
                            )
                            drawRoundRect(
                                color = if (m.status == "working") stColor else borderColor,
                                topLeft = topLeft,
                                size = Size(pillW, pillH),
                                cornerRadius = CornerRadius(pillH / 2f, pillH / 2f),
                                style = Stroke(width = if (m.status == "working") 1.6.dp.toPx() else 1.dp.toPx()),
                            )
                            drawCircle(
                                color = stColor,
                                radius = 3.5.dp.toPx(),
                                center = Offset(topLeft.x + 8.dp.toPx(), center.y),
                            )
                            drawText(
                                textLayoutResult = measured,
                                topLeft = Offset(topLeft.x + 15.dp.toPx(), center.y - measured.size.height / 2f),
                            )
                        }
                    }
                }
            }
        }

        if (edges.isNotEmpty()) {
            item(key = "edges-header") { SectionLabel("交互频次排行 · ${edges.size}") }
            items(edges.take(12), key = { "edge:${it.from}->${it.to}" }) { edge ->
                CrispCard(padding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TagPill("@${edge.from}", fg = G.ink, bg = G.surfaceSubtle, onClick = { onFilterBoardByMember(edge.from) })
                        Text("→", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                        TagPill("@${edge.to}", fg = G.accent, bg = G.accentContainer, onClick = { onFilterBoardByMember(edge.to) })
                        Spacer(Modifier.weight(1f))
                        val breakdown = if (edge.viaAll > 0 && edge.direct > 0) {
                            "${edge.count} 次 (直呼 ${edge.direct})"
                        } else if (edge.viaAll > 0) {
                            "${edge.count} 次 (@all)"
                        } else {
                            "${edge.count} 次"
                        }
                        Text(breakdown, style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                    }
                }
            }
        }
    }
}
