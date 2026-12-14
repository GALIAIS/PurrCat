package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.lerp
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

/** The same member keeps its markings after a rename or a change of model. */
@Composable
internal fun BotPortrait(id: String, route: RoleRouteConfig, diameter: Dp = 40.dp) {
    val engine = EngineKind.of(route.engineId)
    if (!D.yarnCat) {
        AgentAppIcon(engine, diameter, Modifier.clearAndSetSemantics { })
        return
    }
    val g = G
    val seed = id.hashCode() and Int.MAX_VALUE
    val pigment = when (seed % 5) {
        0 -> g.claude
        1 -> g.codex
        2 -> g.success
        3 -> g.warning
        else -> g.accent
    }
    val paper = lerp(g.surface, pigment, if (g.dark) .27f else .14f)
    val face = lerp(g.surfaceElevated, pigment, .10f)
    val patch = lerp(face, pigment, .68f)
    val ink = g.ink
    val blush = lerp(face, g.danger, .54f)
    Spacer(Modifier.size(diameter).background(paper, CircleShape).drawWithCache {
        val head = Path().apply {
            moveTo(7f, 21f)
            cubicTo(7f, 16f, 6f, 8f, 8.5f, 7.5f)
            cubicTo(10f, 7f, 16f, 11f, 18f, 13f)
            quadraticTo(24f, 11f, 30f, 13f)
            cubicTo(33f, 10f, 38f, 7f, 39.5f, 7.5f)
            cubicTo(42f, 8f, 41f, 17f, 41f, 21f)
            cubicTo(47f, 33f, 37f, 40f, 24f, 40f)
            cubicTo(11f, 40f, 1f, 33f, 7f, 21f)
            close()
        }
        val spot = Path().apply {
            moveTo(8f, 20f)
            quadraticTo(7f, 10f, 9f, 8f)
            lineTo(18f, 13f)
            quadraticTo(25f, 15f, 20f, 22f)
            cubicTo(17f, 27f, 9f, 26f, 8f, 20f)
        }
        val smile = Path().apply {
            moveTo(20f, 30f)
            quadraticTo(22f, 32f, 24f, 29f)
            quadraticTo(26f, 32f, 28f, 30f)
        }
        val pen = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val unit = size.minDimension / 48f
        onDrawBehind {
            scale(unit, unit, Offset.Zero) {
                drawPath(head, face)
                if (seed % 3 == 0) {
                    for (x in 19..29 step 5) drawLine(patch, Offset(x.toFloat(), 13f),
                        Offset(x.toFloat(), if (x == 24) 19f else 17f), 3f, StrokeCap.Round)
                } else {
                    scale(if (seed % 3 == 1) 1f else -1f, 1f, Offset(24f, 24f)) { drawPath(spot, patch) }
                }
                drawPath(head, ink, style = pen)
                for (side in -1..1 step 2) {
                    val x = 24f + 7f * side
                    drawLine(ink, Offset(x, 23f), Offset(x, 25f), 2.8f, StrokeCap.Round)
                    drawCircle(blush, 2f, Offset(24f + 11f * side, 28f))
                    drawLine(ink, Offset(24f + 13f * side, 30f), Offset(24f + 20f * side, 29f), 1.4f, StrokeCap.Round)
                    drawLine(ink, Offset(24f + 13f * side, 33f), Offset(24f + 19f * side, 35f), 1.4f, StrokeCap.Round)
                }
                drawCircle(ink, 1.5f, Offset(24f, 27.5f))
                drawPath(smile, ink, style = pen)
            }
        }
    })
}

@Composable
internal fun BotPortraits(data: BotSpace, members: List<String>, size: Dp = 30.dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(-(size * .20f)), verticalAlignment = Alignment.CenterVertically) {
        members.take(3).forEach { id ->
            Box(Modifier.background(G.surface, CircleShape).padding(1.dp)) {
                BotPortrait(id, data.profile(id).route, size)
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
