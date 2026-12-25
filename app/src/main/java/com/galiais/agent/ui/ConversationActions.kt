package com.galiais.agent.ui

import androidx.compose.runtime.*
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal enum class CollaborationAction(val title: String) {
    COMPARE("多个 Agent 对比"), BOTS("Bot 中心"), BOARD("Super-Agent 编排看板")
}

internal fun collaborationActions(ready: Boolean, bots: Boolean, agents: Int) = buildList {
    if (ready && agents >= 2) add(CollaborationAction.COMPARE)
    if (bots) add(CollaborationAction.BOTS)
    if (ready) add(CollaborationAction.BOARD)
}

@Composable
internal fun ConversationHomeMenu(
    app: GaliaisApplication, ready: Boolean, loading: Boolean, cwd: String, agents: Int,
    onOpenDesktops: (() -> Unit)?, onOpenBots: (() -> Unit)?, onBoard: () -> Unit,
    onCompare: () -> Unit, onArchive: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ConversationOverflowMenu("更多", open, { open = it }) {
        val actions = collaborationActions(ready, onOpenBots != null, agents)
        var expanded by remember(open, actions) { mutableStateOf(false) }
        if (expanded) {
            GaliaisMenuRow("返回更多", { expanded = false }, icon = GaliaisIcons.ArrowLeft)
        } else {
            onOpenDesktops?.let { GaliaisMenuRow("连接桌面 Agent", { open = false; it() }, icon = GaliaisIcons.Monitor) }
        }
        if (actions.size > 1 && !expanded) {
            GaliaisMenuRow("多 Agent 协作", { expanded = true }, icon = GaliaisIcons.Users)
        } else {
            actions.forEach { action ->
                val (icon, launch) = when (action) {
                    CollaborationAction.COMPARE -> GaliaisIcons.Layers to onCompare
                    CollaborationAction.BOTS -> GaliaisIcons.Bot to checkNotNull(onOpenBots)
                    CollaborationAction.BOARD -> GaliaisIcons.GitBranch to onBoard
                }
                GaliaisMenuRow(action.title, { open = false; launch() }, icon = icon)
            }
        }
        if (expanded) return@ConversationOverflowMenu
        if (ready) {
            GaliaisMenuRow("已归档会话", { open = false; onArchive() }, icon = GaliaisIcons.Archive)
            GaliaisMenuRow(
                title = if (syncing) "同步 Antigravity 中…" else "同步原生 Antigravity 会话",
                icon = GaliaisIcons.Refresh, enabled = !syncing,
                onClick = {
                    open = false
                    syncing = true
                    scope.launch {
                        try {
                            val imported = app.conversations.hub.syncAgyNativeSessions(cwd)
                            app.conversations.refresh()
                            app.conversations.notify(if (imported > 0) "已从原生 agy 同步 $imported 条新会话" else "Antigravity 会话已是最新")
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            app.conversations.notify("同步 Antigravity 失败：${error.message}")
                        } finally {
                            syncing = false
                        }
                    }
                },
            )
        }
        GaliaisMenuRow("刷新会话列表", { open = false; app.conversations.refresh() }, icon = GaliaisIcons.Refresh, enabled = ready && !loading)
    }
}
