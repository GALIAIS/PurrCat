package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.ZoneId

@Composable
private fun PlanInput(label: String, value: String, change: (String) -> Unit) {
    GaliaisTextField(value = value, onValueChange = { change(it.take(1024)) },
        label = { Text(label) }, singleLine = true, shape = D.fieldShape,
        colors = galiaisTextFieldColors(), modifier = Modifier.fillMaxWidth())
}

@Composable
private fun <T> Choices(values: List<Pair<T, String>>, selected: T, choose: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        values.forEach { (key, label) -> SelectableChip(text = label, selected = key == selected, onClick = { choose(key) }) }
    }
}

@Composable
private fun TargetFields(app: GaliaisApplication, p: MaintenancePlan, cwd: String, set: (MaintenancePlan) -> Unit) {
    Choices(CheckKind.entries.map { it to it.label }, p.kind) {
        if (p.kind != it) set(p.copy(kind = it, target = when (it) {
            CheckKind.FILE -> cwd
            CheckKind.USAGE -> "usage"
            else -> ""
        }, file = "", repairs = 0, onCommit = false, dailyLimitMicros = null))
    }
    when (p.kind) {
        CheckKind.FILE -> {
            PlanInput("Git 仓库根目录", p.target) { set(p.copy(target = it)) }
            PlanInput("文件相对路径", p.file) { set(p.copy(file = it)) }
            SettingsToggleRow("提交后检查", "运行环境在线时监听当前分支", p.onCommit, { set(p.copy(onCommit = it)) })
        }
        CheckKind.USAGE -> Text("仅汇总此环境的当日账本，按美元估算。缺少计价会单独提示。",
            style = SolTheme.typography.bodySmall, color = G.inkMuted)
        CheckKind.PLUGIN -> {
            val snapshot by app.extensions.hostPlugins.collectAsState()
            Choices(snapshot.plugins.filter { it.enabled }.map { it.id to it.name }, p.target) { set(p.copy(target = it)) }
            PlanInput("插件标识", p.target) { set(p.copy(target = it)) }
        }
        CheckKind.COMPUTER -> {
            val hosts by app.computerUse.hosts.collectAsState()
            Choices(hosts.map { it.id to it.name }, p.target) { set(p.copy(target = it)) }
            PlanInput("已配对电脑标识", p.target) { set(p.copy(target = it)) }
            CompactActionButton(text = "读取配对列表", onClick = { app.computerUse.refreshHostsAsync() })
        }
    }
}

private fun MaintenancePlan.preview(st: SettingsState) = buildString {
    appendLine(when (kind) {
        CheckKind.FILE -> "读取 $target 当前分支已提交的 $file，检查缺失、空内容、冲突标记和 JSON 格式。"
        CheckKind.USAGE -> "汇总当日用量，超过 ${(dailyLimitMicros ?: 0L) / 1e6} 美元时提醒。"
        CheckKind.PLUGIN -> "核对 $target 的版本、状态和已授予权限。不会执行插件命令。"
        CheckKind.COMPUTER -> "向已配对电脑 $target 发送连通检查，核对配对身份和设备回执。"
    })
    appendLine("每 $intervalHours 小时 · $zone · ${UiTimeFormat.formatFullDateTime(expires)} 到期")
    appendLine(listOfNotNull(if (charging) "充电时" else "电量充足时", "非计费网络".takeIf { unmetered },
        "提交后加查".takeIf { onCommit }).joinToString(" · "))
    appendLine("错过的检查合并补跑。系统可能延后执行，运行环境离线时等待重连。")
    if (repairs == 0) append("只读检查，不执行项目脚本，不调用模型。")
    else {
        val role = st.worker()
        val engine = EngineKind.of(role.engineId)
        val provider = role.providerId ?: st.defaultProviderIdFor(engine)
        val model = role.model ?: st.defaultModelFor(engine) ?: "默认模型"
        appendLine("修复由 ${engine.label} · ${st.provider(provider)?.name ?: "官方服务"} · $model 执行。")
        appendLine("每天最多 $repairs 轮，每次修复限时 $timeoutMinutes 分钟。项目内容可能发送给服务商并产生费用。")
        appendLine("Agent 可在隔离工作树内修改文件和请求工具权限。工作树无法限制联网或凭据访问。仅允许交付所选文件，合并需单独确认。")
        if (dailyLimitMicros != null) append("当前执行器无法保证金额上限，启用后仅巡检。")
    }
}.trim()

@Composable
internal fun MaintenanceEditor(app: GaliaisApplication, original: MaintenancePlan, cwd: String, close: () -> Unit) {
    val settings by app.settings.state.collectAsState()
    val manager = app.conversations.maintenance
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(original) }
    var days by remember { mutableIntStateOf(30) }
    var limit by remember(original) { mutableStateOf(original.dailyLimitMicros?.let { (it / 1e6).toString() }.orEmpty()) }
    var preview by remember { mutableStateOf<MaintenancePlan?>(null) }
    var feedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    fun update(p: MaintenancePlan) { draft = p; feedback = ""; preview = null }
    fun submit(trial: Boolean) {
        if (busy) return
        busy = true
        feedback = ""
        scope.launch {
            try {
                val approved = preview
                val amount = limit.trim().takeIf { it.isNotBlank() && (draft.repairs > 0 || draft.kind == CheckKind.USAGE) }
                    ?.let { runCatching { it.toBigDecimal().movePointRight(6).longValueExact() }.getOrNull() ?: error("请输入有效的美元金额") }
                val p = draft.copy(dailyLimitMicros = amount, expires = System.currentTimeMillis() + days * DAY,
                    zone = ZoneId.systemDefault().id, route = if (draft.repairs > 0) settings.workerFingerprint() else "")
                p.validate(System.currentTimeMillis())
                when {
                    trial -> feedback = manager.trial(p).message
                    approved == null -> preview = p
                    else -> { manager.enable(approved); close() }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (err: Exception) { feedback = err.message ?: "操作未完成" }
            finally { busy = false }
        }
    }
    GaliaisAlertDialog(title = if (preview == null) "维护计划" else "授权范围",
        onDismissRequest = { if (!busy) { if (preview != null) preview = null else close() } },
        confirmText = if (preview == null) "预览计划" else "确认启用", confirmEnabled = !busy,
        dismissText = if (preview == null) "取消" else "返回编辑", onConfirm = { submit(false) }) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            val check = preview
            if (check != null) {
                Text(check.preview(settings), style = SolTheme.typography.bodyMedium, color = G.ink)
            } else {
                TargetFields(app, draft, cwd, ::update)
                Hairline()
                Choices(listOf(1 to "每小时", 6 to "6 小时", 12 to "12 小时", 24 to "每天", 168 to "每周"),
                    draft.intervalHours) { update(draft.copy(intervalHours = it)) }
                Choices(listOf(7 to "有效 7 天", 30 to "30 天", 90 to "90 天"), days) { days = it }
                SettingsToggleRow("仅充电时", "电量低或设备过热时自动延后", draft.charging, { update(draft.copy(charging = it)) })
                SettingsToggleRow("仅非计费网络", "等待网络条件满足后执行", draft.unmetered, { update(draft.copy(unmetered = it)) })
                if (draft.kind == CheckKind.FILE) {
                    SettingsToggleRow("允许自动修复", "仅限信任项目，可能产生费用", draft.repairs > 0,
                        { update(draft.copy(repairs = if (it) 1 else 0)) })
                    if (draft.repairs > 0) {
                        Choices((1..3).map { it to "每天 $it 轮" }, draft.repairs) { update(draft.copy(repairs = it)) }
                        Choices(listOf(5, 15, 30, 60).map { it to "$it 分钟" }, draft.timeoutMinutes) { update(draft.copy(timeoutMinutes = it)) }
                    }
                }
                if (draft.kind == CheckKind.USAGE || draft.repairs > 0) {
                    PlanInput(if (draft.repairs > 0) "严格日限额，美元，可留空" else "告警金额，美元", limit) { limit = it }
                    if (draft.repairs > 0 && limit.isNotBlank()) Text("无法保证金额上限，将暂停模型调用",
                        style = SolTheme.typography.bodySmall, color = G.warning)
                }
                CompactActionButton(text = if (draft.kind == CheckKind.COMPUTER) "试连电脑" else "只读试跑",
                    enabled = !busy, onClick = { submit(true) })
            }
            if (feedback.isNotBlank()) Text(feedback, style = SolTheme.typography.bodySmall, color = G.ink)
        }
    }
}

@Composable
internal fun ProjectBudgetDialog(app: GaliaisApplication, cwd: String, dismiss: () -> Unit) {
    val repo = app.conversations
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(cwd) }
    var rounds by remember { mutableStateOf("") }
    var amount by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var project by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val environment = remember { repo.orchestrationEnv }
    val settings by app.settings.state.collectAsState()
    LaunchedEffect(target) {
        project = ""
        summary = ""
        error = ""
        try {
            val id = repo.executionJournal.resources(target).getString("project")
            val spending = repo.agentStore.spending(environment, id)
            rounds = spending.policy.calls?.toString().orEmpty()
            amount = spending.policy.micros?.let { java.math.BigDecimal.valueOf(it, 6).stripTrailingZeros().toPlainString() }.orEmpty()
            summary = "今日 ${spending.used} 轮 · 估算 ${spending.micros / 1e6} 美元 · ${spending.unknown} 轮待核算"
            project = id
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "无法读取项目，请确认运行环境和目录" }
    }
    GaliaisAlertDialog("项目预算", onDismissRequest = dismiss, confirmText = "保存", confirmEnabled = project.isNotEmpty(),
        onConfirm = {
            scope.launch {
                try {
                    val calls = rounds.trim().takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: error("请输入有效轮次") }
                    val micros = amount.trim().takeIf { it.isNotEmpty() }?.let {
                        runCatching { it.toBigDecimal().movePointRight(6).longValueExact() }.getOrNull() ?: error("请输入有效金额")
                    }
                    val expected = project
                    check(repo.executionJournal.resources(target).getString("project") == expected &&
                        environment == repo.orchestrationEnv) { "项目已变化，请重新打开" }
                    repo.agentStore.setLimit(environment, expected, ProjectBudget(calls, micros))
                    dismiss()
                } catch (cancel: CancellationException) { throw cancel }
                catch (err: Exception) { error = err.message.orEmpty() }
            }
        }) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Choices((settings.projects + cwd).distinct().map { it to projectDisplayName(it) }, target) {
                project = ""
                target = it
            }
            Text(target, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            if (summary.isNotEmpty()) Text(summary, style = SolTheme.typography.labelMedium, color = G.ink)
            PlanInput("每日编排轮次，可留空", rounds) { rounds = it }
            PlanInput("严格日限额，美元，可留空", amount) { amount = it }
            Text("规划、工单、审查、返工和委派共用轮次。单轮可能包含多次模型请求。达到上限后停止新增派发。",
                style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (amount.isNotBlank()) Text("当前执行器无法保证金额上限。保存后将暂停此项目的编排模型调用。",
                style = SolTheme.typography.bodySmall, color = G.warning)
            if (error.isNotBlank()) Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
        }
    }
}
