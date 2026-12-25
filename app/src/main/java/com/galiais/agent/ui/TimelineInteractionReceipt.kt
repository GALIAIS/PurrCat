package com.galiais.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** 结构化提问、Elicitation 表单与方案审批的时间线回执卡：确保用户提交选择后在对话流中清晰留痕。 */
@Composable
fun InteractionReceiptCard(
    item: TimelineItem.InteractionReceipt,
    initiallyExpanded: Boolean = item.entries.size <= 3 && item.entries.isNotEmpty(),
) {
    var open by rememberSaveable(item.id) { mutableStateOf(initiallyExpanded) }
    val declined = item.status == ItemStatus.DECLINED
    val icon = when (item.kind) {
        "elicitation" -> GaliaisIcons.Plug
        "plan_decision" -> GaliaisIcons.ListCheck
        else -> GaliaisIcons.Comments
    }
    val accent = if (declined) G.warning else G.success
    val tint = if (declined) G.warningTint else G.successTint

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = D.shape(11.dp),
        color = G.surfaceSubtle.copy(alpha = 0.65f),
        border = BorderStroke(D.borderWidth, if (declined) G.warning.copy(alpha = 0.35f) else G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { m -> if (item.entries.isNotEmpty()) m.clickable(interactionSource = null, indication = null, role = Role.Button) { open = !open } else m }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SolIcon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(13.5.dp))
                TagPill(
                    when (item.kind) {
                        "elicitation" -> "表单回执"
                        "plan_decision" -> "方案确认"
                        else -> "已选答案"
                    },
                    fg = accent,
                    bg = tint,
                )
                Text(
                    item.title,
                    style = SolTheme.typography.labelMedium,
                    color = G.ink,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (item.entries.isNotEmpty()) {
                    AnimatedChevron(expanded = open, tint = G.inkSubtle, size = 13.dp)
                }
            }
            if (item.entries.isNotEmpty()) {
                AnimatedExpandable(expanded = open) {
                    Column(Modifier.fillMaxWidth()) {
                        Hairline()
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            item.entries.forEach { (k, v) ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        k,
                                        style = SolTheme.typography.labelSmall,
                                        color = G.inkMuted,
                                        modifier = Modifier.widthIn(min = 52.dp, max = 120.dp),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        v,
                                        style = SolTheme.typography.bodySmall,
                                        color = G.ink,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
