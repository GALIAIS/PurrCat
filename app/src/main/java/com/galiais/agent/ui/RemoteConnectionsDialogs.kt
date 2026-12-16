package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.RemoteQrParser
import com.galiais.agent.engine.ParsedRemoteQr
import com.galiais.agent.engine.RemoteEndpointConfig
import com.galiais.agent.engine.RemoteEndpointKind
import com.galiais.agent.engine.SshHostConfig

private class DesktopConnectionForm(initial: RemoteEndpointConfig) {
    val config = mutableStateOf(initial)
    val port = mutableStateOf(initial.sshPort.toString())
    val clearToken = mutableStateOf(false)
}

@Composable
internal fun AddRemoteEndpointDialog(
    initial: RemoteEndpointConfig? = null,
    onDismiss: () -> Unit,
    onSave: suspend (RemoteEndpointConfig, Boolean, Boolean) -> Unit,
) {
    val editing = !initial?.id.isNullOrBlank()
    val defaultKind = initial?.kind ?: RemoteEndpointKind.CODEX_WS
    var kind by remember(initial) { mutableStateOf(defaultKind) }
    // Keep unsubmitted text local to its protocol, including incomplete port numbers.
    val forms = remember(initial) { mutableMapOf<RemoteEndpointKind, DesktopConnectionForm>() }
    val lastMethod = remember(initial) { mutableMapOf<String, RemoteEndpointKind>() }
    val form = forms.getOrPut(kind) {
        DesktopConnectionForm(initial?.takeIf { it.kind == kind }
            ?: RemoteEndpointConfig(engine = kind.engine, kind = kind, name = ""))
    }
    var draft by form.config
    var port by form.port
    var clearToken by form.clearToken
    var error by remember(initial, kind) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    val idle = saving == null

    fun update(next: RemoteEndpointConfig) {
        draft = next
        error = null
    }

    fun submit(activate: Boolean) {
        if (saving != null) return
        val config = try {
            val sshPort = if (kind.ssh) port.toIntOrNull() ?: kotlin.error("请填写 SSH 端口") else 22
            draft.copy(
                name = draft.name.trim().ifEmpty { kind.label },
                sshHost = draft.sshHost.trim(), sshUser = draft.sshUser.trim(), sshPort = sshPort,
                sshIdentityFile = draft.sshIdentityFile.trim(), remoteCwd = draft.remoteCwd.trim(),
                sessionId = draft.sessionId.trim(), url = draft.url.trim(), socketPath = draft.socketPath.trim(),
                bearerToken = draft.bearerToken.trim(), localOnlyGuard = true,
                accountAuth = kind == RemoteEndpointKind.CLAUDE_CCR && draft.bearerToken.isBlank() &&
                    (!draft.hasToken || clearToken),
            ).validated().also {
                require(!clearToken || it.bearerToken.isEmpty()) { "请先移除地址中的令牌" }
            }
        } catch (e: Exception) {
            error = e.message ?: "请检查连接参数"
            return
        }
        error = null
        saving = activate
        scope.launch {
            try {
                onSave(config, activate, clearToken)
                onDismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "保存失败，请检查连接参数"
            } finally {
                saving = null
            }
        }
    }

    GaliaisSheetScaffold(
        title = when {
            editing -> "编辑桌面连接"
            initial != null -> "确认桌面连接"
            else -> "添加桌面连接"
        },
        subtitle = if (kind.executable) "可先保存，验证通过后再切换到电脑。" else "仅保存配对资料，不能直接运行会话。",
        onDismiss = { if (saving == null) onDismiss() },
        footer = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { Text(it.take(320), color = G.danger, style = SolTheme.typography.bodySmall, maxLines = 4) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (kind.executable) {
                        SecondaryPillButton(if (saving == false) "保存中" else "仅保存", enabled = idle,
                            modifier = Modifier.weight(1f), onClick = { submit(false) })
                    }
                    PrimaryPillButton(
                        when {
                            saving == true -> "正在验证"
                            saving == false && !kind.executable -> "保存中"
                            kind.executable -> "验证并连接"
                            else -> "保存资料"
                        },
                        enabled = idle, modifier = Modifier.weight(1.35f), onClick = { submit(kind.executable) },
                    )
                }
            }
        },
    ) {
        if (!editing && kind.executable) {
            SegmentedPillBar(
                options = listOf("codex" to "Codex", "claude" to "Claude", "antigravity" to "Antigravity"),
                selected = kind.engine, enabled = idle,
                onSelect = { engine ->
                    if (idle && engine != kind.engine) {
                        lastMethod[kind.engine] = kind
                        kind = lastMethod[engine] ?: RemoteEndpointKind.entries.first { it.engine == engine && it.executable }
                    }
                },
            )
            val methods = RemoteEndpointKind.entries.filter { it.engine == kind.engine && it.executable }
            if (methods.size > 1) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    methods.forEach { method ->
                        SelectableChip(method.label.substringAfter(" "), selected = method == kind,
                            enabled = idle, onClick = { kind = method })
                    }
                }
            }
        } else {
            Text(kind.label, style = SolTheme.typography.titleSmall, color = G.ink)
        }
        Text(kind.subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        GaliaisTextField(value = draft.name, onValueChange = { update(draft.copy(name = it)) }, enabled = idle,
            label = { Text("显示名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        when (kind) {
            RemoteEndpointKind.CODEX_WS, RemoteEndpointKind.CLAUDE_CCR -> {
                val isClaude = kind == RemoteEndpointKind.CLAUDE_CCR
                if (isClaude) {
                    GaliaisTextField(value = draft.sessionId, onValueChange = { update(draft.copy(sessionId = it)) },
                        label = { Text("会话 ID") }, singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth())
                }
                GaliaisTextField(value = draft.url, onValueChange = { update(draft.copy(url = it)) }, enabled = idle,
                    label = { Text(if (isClaude) "API 地址，留空使用官方服务" else "WebSocket 地址") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                if (draft.hasToken) {
                    SettingsToggleRow(title = "清除已保存的令牌", subtitle = "更换地址后请重新填写令牌或清除原值",
                        checked = clearToken, enabled = idle, onCheckedChange = { if (idle) { clearToken = it; update(draft.copy(bearerToken = "")) } })
                }
                if (!clearToken) {
                    GaliaisTextField(
                        value = draft.bearerToken, onValueChange = { update(draft.copy(bearerToken = it)) },
                        label = { Text(when {
                            draft.hasToken -> "令牌，留空保留原值"
                            isClaude -> "令牌，留空复用 Claude 账号"
                            else -> "认证令牌"
                        }) },
                        singleLine = true, enabled = idle, visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            RemoteEndpointKind.CODEX_DAEMON -> GaliaisTextField(
                value = draft.socketPath, onValueChange = { update(draft.copy(socketPath = it)) },
                label = { Text("套接字路径，留空使用默认路径") }, singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth(),
            )
            RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST -> {
                Text("公钥指纹  ${draft.desktopHostFingerprint}", style = SolTextRole.CodeCaption.style(), color = G.ink)
                Text("请与电脑端核对指纹后保存。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            RemoteEndpointKind.ANTIGRAVITY_REMOTE_CONTROL -> Unit
            else -> {
                GaliaisTextField(value = draft.sshHost, onValueChange = { update(draft.copy(sshHost = it)) },
                    label = { Text("SSH 主机或别名") }, singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GaliaisTextField(value = draft.sshUser, onValueChange = { update(draft.copy(sshUser = it)) },
                        label = { Text("用户名") }, singleLine = true, enabled = idle, modifier = Modifier.weight(1f))
                    GaliaisTextField(value = port, onValueChange = { port = it; error = null },
                        label = { Text("端口") }, singleLine = true, enabled = idle, modifier = Modifier.weight(0.6f))
                }
                GaliaisTextField(value = draft.remoteCwd, onValueChange = { update(draft.copy(remoteCwd = it)) },
                    label = { Text("电脑端项目目录") }, singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth())
                GaliaisTextField(value = draft.sshIdentityFile, onValueChange = { update(draft.copy(sshIdentityFile = it)) },
                    label = { Text("本机密钥路径，可留空") }, singleLine = true, enabled = idle, modifier = Modifier.fillMaxWidth())
                Text("使用密钥或 SSH 配置登录，不支持交互式密码。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                if (draft.remoteBinary.isNotBlank()) {
                    Text("远端程序  ${draft.remoteBinary}", style = SolTextRole.CodeCaption.style(), color = G.ink)
                }
            }
        }
    }
}

@Composable
internal fun QuickSshDesktopDialog(
    hosts: List<SshHostConfig>,
    onDismiss: () -> Unit,
    onCreate: (RemoteEndpointConfig) -> Unit,
) {
    var selectedHostId by remember(hosts) { mutableStateOf(hosts.firstOrNull()?.id.orEmpty()) }
    var selectedEngine by remember { mutableStateOf("codex") }
    var remoteCwd by remember(selectedHostId) {
        mutableStateOf(hosts.firstOrNull { it.id == selectedHostId }?.defaultPath.orEmpty())
    }
    val chosenHost = hosts.firstOrNull { it.id == selectedHostId }

    GaliaisAlertDialog(
        title = "从已保存 SSH 主机快连桌面",
        onDismissRequest = onDismiss,
        confirmButton = {
            PrimaryPillButton("下一步", enabled = chosenHost != null, onClick = {
                val h = chosenHost ?: return@PrimaryPillButton
                val kind = when (selectedEngine) {
                    "claude" -> RemoteEndpointKind.CLAUDE_SSH
                    "antigravity" -> RemoteEndpointKind.ANTIGRAVITY_SSH
                    else -> RemoteEndpointKind.CODEX_SSH
                }
                val engTitle = when (selectedEngine) {
                    "claude" -> "Claude"
                    "antigravity" -> "Antigravity"
                    else -> "Codex"
                }
                val identityPath = h.keyName.trim().takeIf { h.authType == "key" && it.isNotBlank() }
                    ?.let { if (it.startsWith("/")) it else "~/.ssh/$it" }
                    .orEmpty()
                onCreate(
                    RemoteEndpointConfig(
                        engine = selectedEngine,
                        kind = kind,
                        name = "$engTitle · ${h.name.ifBlank { h.host }}",
                        sshHost = h.host,
                        sshUser = h.user,
                        sshPort = h.port,
                        sshIdentityFile = identityPath,
                        remoteCwd = remoteCwd.trim(),
                        localOnlyGuard = true,
                    ),
                )
            })
        },
        dismissButton = { SecondaryPillButton("取消", onClick = onDismiss) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("选择电脑端 Agent 引擎", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.Medium, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("codex" to "Codex", "claude" to "Claude Code", "antigravity" to "Antigravity").forEach { (id, label) ->
                    SelectableChip(
                        text = label,
                        selected = selectedEngine == id,
                        onClick = { selectedEngine = id },
                    )
                }
            }
            Text("选择已保存的电脑 SSH 主机", style = SolTheme.typography.labelMedium, fontWeight = FontWeight.Medium, color = G.ink)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                hosts.forEach { h ->
                    val label = h.name.ifBlank { "${h.user}@${h.host}" }
                    SelectableChip(
                        text = label,
                        selected = selectedHostId == h.id,
                        onClick = { selectedHostId = h.id },
                    )
                }
            }
            chosenHost?.let { h ->
                Text(
                    "${h.user}@${h.host}:${h.port}",
                    style = SolTextRole.CodeCaption.style(),
                    color = G.inkMuted,
                )
            }
            GaliaisTextField(
                value = remoteCwd,
                onValueChange = { remoteCwd = it },
                label = { Text("电脑端工作目录") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
internal fun QrParsedActionDialog(
    parsed: ParsedRemoteQr.OpenWeb,
    onDismiss: () -> Unit,
    onOpenWebFallback: ((String) -> Unit)? = null,
    onOpenBrowser: (String) -> Unit,
) {
    val isCodexPair = parsed.engine == "codex" && parsed.webUrl.startsWith("https://chatgpt.com/codex/pair?")
    GaliaisAlertDialog(
        title = parsed.label,
        onDismissRequest = onDismiss,
        confirmButton = {
            if (RemoteQrParser.officialWebService(parsed.webUrl) == parsed.engine) {
                PrimaryPillButton(if (isCodexPair) "前往 ChatGPT 验证" else "打开官方页面", onClick = {
                    if (RemoteQrParser.officialWebService(parsed.webUrl) == parsed.engine) onOpenBrowser(parsed.webUrl)
                })
            }
        },
        dismissButton = {
            if (isCodexPair && onOpenWebFallback != null) {
                SecondaryPillButton("浏览器打开", onClick = {
                    if (RemoteQrParser.officialWebService(parsed.webUrl) == parsed.engine) onOpenWebFallback(parsed.webUrl)
                })
            } else {
                SecondaryPillButton("关闭", onClick = onDismiss)
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(parsed.detail, style = SolTheme.typography.bodySmall, color = G.ink)
            Text(parsed.webUrl.substringBefore('?').substringBefore('#'), style = SolTextRole.CodeCaption.style(), color = G.accent)
            if (isCodexPair) {
                Text("若 ChatGPT 应用登录报错（login_failed），请改用浏览器打开。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }
        }
    }
}
