package com.galiais.agent.ui

import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.galiais.agent.ui.ds.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import kotlinx.coroutines.launch

@Composable
internal fun BotRoomScreen(
    app: GaliaisApplication, snackbar: SnackbarHostState, id: String, back: () -> Unit, open: (ConversationKey) -> Unit,
    target: String? = null, openRoom: ((String) -> Unit)? = null,
) {
    val manager = app.conversations.bots
    val state by manager.state.collectAsState()
    val data = state.space
    val room = data?.rooms?.find { it.id == id }
    val action = rememberBotAction(snackbar)
    var settings by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<BotRoom?>(null) }
    SubPageScaffold(room?.title ?: "Bot 房间", back, snackbar, scrollable = false, actions = {
        if (room != null) CompactActionButton("管理", { settings = true }, icon = GaliaisIcons.Gear)
    }) {
        if (room == null) {
            BotHint(state.failure ?: if (data == null) "读取房间中" else "当前环境中没有此房间")
            return@SubPageScaffold
        }
        val history = remember(data.rounds, id) { data.rounds.filter { it.room == id } }
        val index = remember(target, id) {
            if (target == null || history.none { it.id == target }) 0
            else history.asReversed().takeWhile { it.id != target }.sumOf { it.steps.size + 1 }
        }
        val list = rememberLazyListState(initialFirstVisibleItemIndex = index)
        var reply by rememberSaveable(id) { mutableStateOf("") }
        var selected by rememberSaveable(id) { mutableStateOf(emptyList<String>()) }
        var beforeQuote by rememberSaveable(id) { mutableStateOf(emptyList<String>()) }
        val requests by app.conversations.requests.collectAsState()
        val pending = remember(requests) { requests.mapNotNull { it.conversation }.toSet() }
        val busy = history.any { it.active }
        val reduced = LocalReducedMotion.current
        val scope = rememberCoroutineScope()
        val fade = remember(reduced) { tween<Float>(SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reduced)) }
        fun LazyItemScope.arrival() = if (reduced) Modifier else Modifier.animateItem(
            fadeInSpec = fade, placementSpec = null, fadeOutSpec = null,
        )
        val latest = history.lastOrNull()?.id
        LaunchedEffect(latest) {
            if (history.isNotEmpty() && list.firstVisibleItemIndex == 0) list.scrollToItem(0)
        }
        if (history.isEmpty()) {
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BotPortraits(data, room.members, 50.dp)
                Text(room.members.joinToString(" · ") { data.profile(it).name }, style = SolTheme.typography.titleMedium,
                    color = G.ink, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                BotCaption(room.cwd, lines = 2)
                if (room.notes.isNotBlank()) BotHint(room.notes.take(200))
                BotHint(if (room.members.size == 1) "发送消息，或设定执行时间" else "默认发给全体，输入 @名称 点名")
            }
        } else {
            Box(Modifier.weight(1f)) {
                LazyColumn(state = list, reverseLayout = true,
                    modifier = Modifier.fillMaxSize().testTag("bot-room-history"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // Reverse layout keeps the newest answer by the composer. Compose only visible speakers.
                    for (task in history.asReversed()) {
                        items(task.steps.size, key = { i -> "${task.id}/${task.steps[task.steps.lastIndex - i].bot}" },
                            contentType = { "answer" }) { i ->
                            val position = task.steps.lastIndex - i
                            val step = task.steps[position]
                            BotAnswer(app, task, position, data.profile(step.bot).avatar, step.key in pending, arrival(), action, open, quote = {
                                if (reply.isBlank()) beforeQuote = selected
                                reply = "${step.name} · ${step.text}".take(8000)
                                selected = listOf(step.bot)
                            }, pin = if (busy) null else ({
                                edit = room.copy(notes = listOf(room.notes, "${step.name} · ${step.text}")
                                    .filter(String::isNotBlank).joinToString("\n"))
                            }))
                        }
                        item(key = task.id, contentType = "prompt") {
                            BotQuestion(task, pending, arrival(), action, onStop = { action { manager.stop(data.env, task.id) } },
                                onRetry = if (busy) null else ({ action { manager.retry(data.env, task.id) } }))
                        }
                    }
                }
                val away by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 100 } }
                if (away) ScrollToBottomFab({
                    scope.launch { if (reduced) list.scrollToItem(0) else list.animateScrollToItem(0) }
                }, Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), running = busy)
            }
        }
        BotComposer(app, data, room, selected, { selected = it }, reply, {
            reply = ""
            selected = beforeQuote
        }, action) {
            selected = emptyList()
            reply = ""
            if (history.isNotEmpty()) list.scrollToItem(0)
        }
        if (settings) GaliaisAlertDialog("房间管理", { settings = false }, "关闭", { settings = false }, dismissText = null) {
            BotPortraits(data, room.members, 36.dp)
            Text(room.members.joinToString(" · ") { data.profile(it).name }, color = G.ink, style = SolTheme.typography.titleSmall)
            BotHint(room.cwd)
            if (room.notes.isNotEmpty()) BotHint(room.notes)
            if (busy) BotHint("结束任务后可以编辑或删除房间。")
            if (openRoom != null) SecondaryPillButton("换成员另建房间", {
                settings = false
                edit = BotRoom(title = "", cwd = room.cwd, members = room.members, mode = room.mode)
            })
            SecondaryPillButton("编辑房间与记忆", { settings = false; edit = room }, enabled = !busy)
            SecondaryPillButton("删除房间", { settings = false; delete = true }, enabled = !busy, danger = true)
        }
        edit?.let { r -> BotRoomEditor(app, data, r, { edit = null }) { next ->
            edit = null
            if (next.id != room.id) openRoom?.invoke(next.id)
        } }
        if (delete) GaliaisConfirmDialog("删除房间", "将移除房间消息、记忆和定时任务。Bot 和原会话会保留。", "删除",
            danger = true, onConfirm = { action { manager.deleteRoom(data.env, id); delete = false; back() } },
            onDismiss = { delete = false })
    }
}

@Composable
private fun BotComposer(
    app: GaliaisApplication, data: BotSpace, room: BotRoom, selected: List<String>, select: (List<String>) -> Unit,
    reply: String, clearReply: () -> Unit, action: BotAction, sent: suspend () -> Unit,
) {
    val manager = app.conversations.bots
    val ready by app.conversations.initialSyncDone.collectAsState()
    var mode by rememberSaveable(room.id, room.mode) { mutableStateOf(room.mode) }
    var text by rememberSaveable(room.id) { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var roster by remember { mutableStateOf(false) }
    var schedule by remember { mutableStateOf(false) }
    val recipients = selected.ifEmpty { room.members }
    val mentioned = remember(text, selected, room, data.profiles) {
        if ('@' in text && selected.isEmpty() && room.members.size > 1)
            runCatching { data.targets(room, text, selected) }.getOrNull()?.takeIf { it != room.members }
        else null
    }
    CrispCard(padding = PaddingValues(10.dp), verticalSpacing = 7.dp, background = G.surfaceElevated) {
        if (mentioned != null) BotCaption("点名 · " + mentioned.joinToString("、") { data.profile(it).name }, lines = 2)
        if (reply.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(reply, style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.weight(1f), maxLines = 2)
            CompactActionButton("取消引用", clearReply, ghost = true)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val target = when {
                recipients.size == 1 -> data.profile(recipients.first()).name
                selected.isEmpty() -> "全体"
                else -> "${selected.size} 位成员"
            }
            val label = if (recipients.size > 1) "$target · ${mode.label}" else target
            Box(Modifier.weight(1f)) {
                SolButton(label, { roster = true },
                    variant = SolButtonVariant.Tonal, size = SolSize.Sm,
                    leadingIcon = if (recipients.size == 1) GaliaisIcons.AtSign else mode.symbol,
                    trailingIcon = GaliaisIcons.ChevronDown)
            }
            if (!room.allowEdits && reply.isEmpty()) CompactActionButton("定时", { schedule = true },
                icon = GaliaisIcons.Clock, ghost = true, enabled = text.isNotBlank() && !sending)
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(text, { text = it }, Modifier.weight(1f).testTag("bot-message"), enabled = !sending,
                placeholder = { Text(if (ready) "发送消息" else "请先启动环境") }, maxLines = 5)
            SolButton("发送", {
                if (!sending) {
                    sending = true
                    action {
                        try {
                            manager.send(data.env, room.id, text, mode, selected, reply)
                            text = ""
                            sent()
                        } finally { sending = false }
                    }
                }
            }, enabled = ready && text.isNotBlank() && !sending, loading = sending, leadingIcon = GaliaisIcons.Send)
        }
    }
    if (roster) {
        var choices by remember { mutableStateOf(selected) }
        var next by remember { mutableStateOf(mode) }
        GaliaisAlertDialog("选择发言成员", { roster = false }, "确认", {
            select(choices)
            mode = next
            roster = false
        }) {
            BotHint("不选默认全体，发言顺序按选择顺序排列")
            MemberChoices(data, room.members, choices) { choices = it }
            if (choices.isNotEmpty()) CompactActionButton("恢复全体", { choices = emptyList() }, ghost = true, icon = GaliaisIcons.Undo)
            if (room.allowEdits) BotHint("协作编辑按顺序执行。")
            else if (room.members.size > 1) {
                BotModeChoices(next) { next = it }
                BotOrderPreview(data, choices.ifEmpty { room.members }, next)
            }
        }
    }
    if (schedule) {
        var minutes by remember { mutableStateOf("") }
        var repeat by remember { mutableStateOf(false) }
        BotForm("定时任务", "创建", { schedule = false }, {
            val n = minutes.toLongOrNull() ?: error("请输入有效的分钟数")
            manager.schedule(data.env, room.id, text, mode, selected, n, repeat)
            text = ""
            schedule = false
            select(emptyList())
        }) {
            BotHint(text.take(300))
            val names = runCatching { data.targets(room, text, selected).joinToString("、") { data.profile(it).name } }
            BotHint(names.getOrElse { it.message ?: "请核对成员" }, names.isFailure)
            BotHint("仅在应用进程和运行环境可用时执行。错过多次只补一次。可能产生模型费用。")
            GaliaisTextField(minutes, { minutes = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("多少分钟后执行") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            SettingsToggleRow("按此间隔重复", "可在任务页暂停或删除。", repeat, { repeat = it })
        }
    }
}
