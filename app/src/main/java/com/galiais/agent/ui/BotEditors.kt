package com.galiais.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.galiais.agent.ui.ds.SolChip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolChoiceGrid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BotForm(
    title: String, confirm: String, dismiss: () -> Unit, submit: suspend () -> Unit,
    fields: @Composable ColumnScope.() -> Unit,
) {
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    GaliaisAlertDialog(title, { if (!saving) dismiss() }, confirm, onConfirm = {
        if (!saving) {
            saving = true
            scope.launch {
                try { submit() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { failure = e.message ?: "保存失败" }
                finally { saving = false }
            }
        }
    }, confirmEnabled = !saving) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            fields()
            failure?.let { BotHint(it, true) }
        }
    }
}

@Composable
internal fun BotEditor(app: GaliaisApplication, data: BotSpace, draft: BotProfile, onClose: () -> Unit, onSaved: () -> Unit) {
    val manager = app.conversations.bots
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val statuses by app.conversations.hub.statuses.collectAsState()
    val options = remember(statuses, settings.agentProfiles) {
        AgentCatalog.all().map { m ->
            m.id to if (app.conversations.hub.isInstalled(m.id)) m.name else "${m.name} · 未就绪"
        }
    }
    val original = remember(draft) { data.profiles.find { it.id == draft.id } }
    val avatars = remember(draft) { BotAvatarPool(data.profiles) }
    val initial = remember(draft) {
        when {
            draft.avatar.valid -> draft
            avatars.available -> draft.copy(avatar = avatars.draw())
            else -> null
        }
    }
    if (initial == null) {
        GaliaisAlertDialog("没有可用的头像", onClose, "关闭", onConfirm = onClose, dismissText = null) {
            BotHint("请先移除不再使用的 Bot")
        }
        return
    }
    var bot by remember(draft) { mutableStateOf(initial) }
    var remove by remember { mutableStateOf(false) }
    BotForm(if (original == null) "新建 Bot" else "编辑 Bot", "保存", onClose, {
        manager.saveProfile(data.env, bot.copy(name = bot.name.trim()), original)
        onSaved()
    }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BotPortrait(bot.avatar, 50.dp, Modifier.testTag("bot-avatar"))
            Column(Modifier.weight(1f)) {
                Text(bot.name.ifBlank { "未命名 Bot" }, style = SolTheme.typography.titleSmall, color = G.ink)
                BotRouteLabel(bot.route.engineId, bot.route.model)
            }
            CompactActionButton("换头像", { bot = bot.copy(avatar = avatars.draw()) },
                icon = GaliaisIcons.Refresh, ghost = true, enabled = avatars.available)
        }
        GaliaisTextField(bot.name, { bot = bot.copy(name = it) }, Modifier.fillMaxWidth().testTag("bot-name"),
            singleLine = true, label = { Text("名称") }, placeholder = { Text("如 研究员") })
        GaliaisTextField(bot.instructions, { bot = bot.copy(instructions = it) }, Modifier.fillMaxWidth(),
            label = { Text("职责与长期指令") }, minLines = 2, maxLines = 6)
        GaliaisTextField(bot.privateMemory, { bot = bot.copy(privateMemory = it) }, Modifier.fillMaxWidth(),
            label = { Text("私聊记忆") }, maxLines = 5)
        BotHint("职责用于所有房间，私聊记忆只在单独对话中使用。")
        RoleRouteConfigCard(app, "bot-${draft.id}", "模型配置", "仅应用到这位 Bot", settings,
            runtime.ready && app.conversations.hub.isInstalled(bot.route.engineId), options, draft = bot.route,
            onDraft = { bot = bot.copy(route = it) })
        if (original != null) {
            val used = data.rooms.any { bot.id in it.members }
            if (used) BotHint("删除前请先移除这位 Bot 所在的房间。")
            SecondaryPillButton("删除 Bot", { remove = true }, danger = true, enabled = !used)
        }
    }
    if (remove) BotForm("删除 Bot", "删除", { remove = false }, {
        manager.deleteProfile(data.env, bot.id)
        onClose()
    }) { BotHint("将移除这位 Bot 的职责、配置和私聊记忆。") }
}

@Composable
internal fun MemberChoices(data: BotSpace, candidates: List<String>, selected: List<String>, onSelect: (List<String>) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        candidates.forEach { id ->
            val name = data.profile(id).name
            val index = selected.indexOf(id)
            SolChip(if (index < 0) name else "${index + 1} · $name",
                { onSelect(if (index < 0) selected + id else selected - id) },
                leadingIcon = if (index < 0) GaliaisIcons.Bot else GaliaisIcons.Check,
                selected = index >= 0, role = Role.Checkbox)
        }
    }
}

@Composable
internal fun BotOrderPreview(data: BotSpace, members: List<String>, mode: BotMode) {
    if (members.size < 2 || mode == BotMode.PARALLEL) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BotPortraits(data, members, 26.dp)
        val label = if (mode == BotMode.PANEL) "主持 · ${data.profile(members.first()).name}"
            else members.joinToString(" → ") { data.profile(it).name }
        BotCaption(label, Modifier.weight(1f), lines = 2)
    }
}

@Composable
internal fun BotModeChoices(mode: BotMode, change: (BotMode) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (choice in BotMode.entries) SolChip(choice.label, { change(choice) },
            leadingIcon = choice.symbol, selected = choice == mode, role = Role.RadioButton)
    }
    BotHint(when (mode) {
        BotMode.PARALLEL -> "各自回答，同轮互不可见。"
        BotMode.RELAY -> "按编号依次发言，每位都能看到前面的回答。"
        BotMode.PANEL -> "第一位担任主持人，等其他成员回答后汇总结论。"
    })
}

@Composable
internal fun BotRoomEditor(
    app: GaliaisApplication, data: BotSpace, draft: BotRoom, onDismiss: () -> Unit, onSaved: (BotRoom) -> Unit,
) {
    val settings by app.settings.state.collectAsState()
    val original = remember(draft) { data.rooms.find { it.id == draft.id } }
    var room by remember(draft) { mutableStateOf(draft) }
    BotForm(if (original == null) "新建房间" else "房间设置", "保存", onDismiss, {
        val name = room.title.trim().ifEmpty { room.members.joinToString("、") { data.profile(it).name }.take(80) }
        val next = room.copy(title = name, mode = if (room.allowEdits) BotMode.RELAY else room.mode)
        app.conversations.bots.saveRoom(data.env, next, original)
        onSaved(next)
    }) {
        GaliaisTextField(room.title, { room = room.copy(title = it) }, Modifier.fillMaxWidth().testTag("bot-room-name"),
            label = { Text("房间名") }, placeholder = { Text("留空使用成员名") }, singleLine = true)
        if (original == null) {
            if (room.members.isNotEmpty()) BotHint("新房间从空白记录开始，旧房间不受影响。")
            SectionLabel("按发言顺序选择成员")
            MemberChoices(data, data.profiles.map { it.id }, room.members) { room = room.copy(members = it) }
            SectionLabel("项目")
            val projects = (settings.projects + settings.defaultCwd).distinct()
            SolChoiceGrid(projects.map { it to it }, isSelected = { it == room.cwd }, compact = true) { room = room.copy(cwd = it) }
            SettingsToggleRow("协作编辑", "仅支持 Codex 和 Claude Code。按顺序执行，沿用引擎审批。", room.allowEdits,
                { room = room.copy(allowEdits = it) })
        } else {
            BotHint(room.members.joinToString(" · ") { data.profile(it).name } + "\n" + room.cwd)
            BotHint("更换成员、项目或权限时，请另建房间。新房间不带入旧记录。")
        }
        if (!room.allowEdits) {
            if (room.members.size > 1) {
                BotModeChoices(room.mode) { room = room.copy(mode = it) }
                BotOrderPreview(data, room.members, room.mode)
            }
            if (room.members.any { EngineKind.of(data.profile(it).route.engineId).isPiFamily }) {
                BotHint("Pi 使用自身的工具权限。讨论指令不能限制它访问项目，请仅在可信项目使用。", true)
            }
        }
        GaliaisTextField(room.notes, { room = room.copy(notes = it) }, Modifier.fillMaxWidth(),
            label = { Text("房间记忆") }, minLines = 2, maxLines = 6)
        BotHint("房间记忆和近期消息会提供给本房间内被点名的成员。")
    }
}
