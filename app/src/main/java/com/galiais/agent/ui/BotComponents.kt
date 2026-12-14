package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*

internal val BotMode.symbol: ImageVector
    get() = when (this) {
        BotMode.PARALLEL -> GaliaisIcons.SplitHorizontal
        BotMode.RELAY -> GaliaisIcons.GitBranch
        BotMode.PANEL -> GaliaisIcons.Sparkles
    }

@Composable
internal fun BotCaption(text: String, modifier: Modifier = Modifier, lines: Int = 1) {
    Text(text, modifier, style = SolTheme.typography.bodySmall, color = G.inkMuted,
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun BotPortraits(data: BotSpace, members: List<String>, size: Dp = 30.dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(-(size * .20f)), verticalAlignment = Alignment.CenterVertically) {
        members.take(3).forEach { id ->
            Box(Modifier.background(G.surface, CircleShape).padding(1.dp)) {
                BotPortrait(data.profile(id).avatar, size)
            }
        }
    }
}

@Composable
internal fun BotRouteLabel(engine: String, model: String?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        AgentAppIcon(EngineKind.of(engine), 16.dp, Modifier.clearAndSetSemantics { })
        BotCaption("${EngineKind.of(engine).label} · ${model ?: "默认模型"}")
    }
}

@Composable
internal fun BotRoundStatus(task: BotRound, pending: Set<ConversationKey>) {
    when {
        task.steps.any { it.phase.active && it.key in pending } ->
            SolBadge("待处理", tone = SolTone.Warning, leadingIcon = GaliaisIcons.Bell)
        task.active -> SolBadge(if (task.steps.all { it.phase == BotPhase.QUEUED }) "排队中" else "进行中",
            tone = SolTone.Accent, leadingIcon = GaliaisIcons.Activity)
        task.completed -> SolBadge("已完成", tone = SolTone.Success, leadingIcon = GaliaisIcons.Check)
        task.steps.any { it.phase == BotPhase.INTERRUPTED } -> SolBadge("需核对", tone = SolTone.Warning)
        task.steps.any { it.phase == BotPhase.FAILED } -> SolBadge("未完成", tone = SolTone.Danger)
        else -> SolBadge("已停止", leadingIcon = GaliaisIcons.Stop)
    }
}

@Composable
internal fun BotRoundProgress(task: BotRound) {
    val count = remember(task) { task.steps.count { it.phase == BotPhase.DONE } }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SolIcon(task.mode.symbol, null, Modifier.size(16.dp), G.accent)
        BotCaption(if (task.steps.size == 1) task.steps.first().name else task.mode.label, Modifier.weight(1f, fill = false))
        SolLinearProgress(count.toFloat() / task.steps.size, Modifier.weight(1f).height(4.dp),
            trackColor = G.surfaceFilled, color = if (task.completed) G.success else G.accent)
        BotCaption("$count/${task.steps.size} 已完成")
    }
}

@Composable
internal fun BotWelcome(title: String, detail: String, icon: ImageVector, actions: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).background(G.accentContainer, CircleShape), contentAlignment = Alignment.Center) {
            SolIcon(icon, null, Modifier.size(28.dp), G.onAccentContainer)
        }
        Text(title, style = SolTheme.typography.titleMedium, color = G.ink)
        Text(detail, style = SolTheme.typography.bodySmall, color = G.inkMuted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        actions()
    }
}
