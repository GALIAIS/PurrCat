package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolChoiceGrid
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal fun LazyListScope.injectionsControlTabItems(
    baseEngine: String,
    draft: InjectionsControlDraft,
    codexFeatures: List<CodexFeatureInfo> = DEFAULT_CODEX_FEATURE_CATALOG,
    onChange: (InjectionsControlDraft) -> Unit,
) {
    when (baseEngine) {
        "codex" -> codexInjectionsItems(draft.codex, codexFeatures) { onChange(draft.copy(codex = it)) }
        "claude" -> claudeInjectionsItems(draft.claude) { onChange(draft.copy(claude = it)) }
        "antigravity" -> agyInjectionsItems(draft.agy) { onChange(draft.copy(agy = it)) }
        "opencode2" -> openCodeInjectionsItems(draft.openCode) { onChange(draft.copy(openCode = it)) }
        "omp" -> ompInjectionsItems(draft.omp) { onChange(draft.copy(omp = it)) }
        else -> piInjectionsItems(draft.pi) { onChange(draft.copy(pi = it)) }
    }
}

private fun LazyListScope.codexInjectionsItems(
    draft: CodexInjectionsDraft,
    codexFeatures: List<CodexFeatureInfo>,
    onChange: (CodexInjectionsDraft) -> Unit,
) {
    item(key = "codex-inj-prompts") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Codex 内置系统提示块开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Text("选择 Codex 自动添加的提示内容和技能发现方式。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            TriStateControlRow("权限规则提示", "添加沙箱和审批规则", draft.includePermissionsInstructions) { onChange(draft.copy(includePermissionsInstructions = it)) }
            Hairline()
            TriStateControlRow("环境上下文", "添加工作目录和终端信息", draft.includeEnvironmentContext) { onChange(draft.copy(includeEnvironmentContext = it)) }
            Hairline()
            TriStateControlRow("环境时间戳", "加入当前时间，关闭后可能提高缓存命中率", draft.includeEnvironmentContextTime) { onChange(draft.copy(includeEnvironmentContextTime = it)) }
            Hairline()
            TriStateControlRow("协作模式指令", "添加计划模式和默认协作模式说明", draft.includeCollaborationModeInstructions) { onChange(draft.copy(includeCollaborationModeInstructions = it)) }
            Hairline()
            TriStateControlRow("应用和插件说明", "添加应用和连接器使用说明", draft.includeAppsInstructions) { onChange(draft.copy(includeAppsInstructions = it)) }
            Hairline()
            TriStateControlRow("隐藏技能描述", "减少系统提示词中的技能列表开销", draft.omitSkillDescriptions) { onChange(draft.copy(omitSkillDescriptions = it)) }
            Hairline()
            TriStateControlRow("跳过宿主技能扫描", "阻止 Codex 自动加载全局/项目 SKILL.md", draft.skipHostSkillDiscovery) { onChange(draft.copy(skipHostSkillDiscovery = it)) }
        }
    }
    }

    item(key = "codex-inj-sandbox") {
        CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Codex 运行沙箱、推理与容量上限", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("沙箱模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "danger-full-access" to "完全访问", "workspace-write" to "工作区可写", "read-only" to "只读"),
                    selected = draft.sandboxMode,
                    onSelect = { onChange(draft.copy(sandboxMode = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("回复详细程度", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "low" to "简洁", "medium" to "标准", "high" to "详尽"),
                    selected = draft.verbosity,
                    onSelect = { onChange(draft.copy(verbosity = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("审批裁决者（approvals_reviewer）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "user" to "用户", "guardian_subagent" to "Guardian"),
                    selected = draft.approvalsReviewer,
                    onSelect = { onChange(draft.copy(approvalsReviewer = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("服务速度档位（service_tier）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "fast" to "Fast", "flex" to "Flex", "priority" to "Priority"),
                    selected = draft.serviceTier,
                    onSelect = { onChange(draft.copy(serviceTier = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("推理摘要模式（model_reasoning_summary）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "auto" to "自动", "concise" to "简明", "detailed" to "详细", "none" to "关闭"),
                    selected = draft.reasoningSummary,
                    onSelect = { onChange(draft.copy(reasoningSummary = it)) },
                    compact = true,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("内置联网搜索（web_search）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                SegmentedPillBar(
                    options = listOf("" to "默认", "disabled" to "关闭", "cached" to "缓存", "live" to "实时"),
                    selected = draft.webSearchMode,
                    onSelect = { onChange(draft.copy(webSearchMode = it)) },
                    compact = true,
                )
            }
            ControlField("审查专用模型（review_model）", draft.reviewModel, { onChange(draft.copy(reviewModel = it)) }, placeholder = "留空跟随主模型", mono = true)
            ControlField("自定义上下文窗口", draft.contextWindow, { onChange(draft.copy(contextWindow = it)) }, placeholder = "如 272000 或 1048576", mono = true)
            ControlField("自动压缩阈值，单位为 Token", draft.autoCompactLimit, { onChange(draft.copy(autoCompactLimit = it)) }, placeholder = "留空由模型决定", mono = true)
            ControlField("单次工具输出 Token 上限", draft.toolOutputTokenLimit, { onChange(draft.copy(toolOutputTokenLimit = it)) }, placeholder = "如 16000", mono = true)
            Hairline()
            TriStateControlRow("隐藏推理摘要", "隐藏模型返回的推理摘要", draft.hideAgentReasoning) { onChange(draft.copy(hideAgentReasoning = it)) }
            TriStateControlRow("显示推理内容", "仅展示模型公开返回的内容", draft.showRawAgentReasoning) { onChange(draft.copy(showRawAgentReasoning = it)) }
            TriStateControlRow("允许登录 Shell", "控制 bash 是否以 login shell 启动", draft.allowLoginShell) { onChange(draft.copy(allowLoginShell = it)) }
            TriStateControlRow("遥测上报", "控制 Codex 匿名遥测开关", draft.analyticsEnabled) { onChange(draft.copy(analyticsEnabled = it)) }
            TriStateControlRow("启动时检查更新", "关闭可避免离线启动网络等待", draft.checkUpdates) { onChange(draft.copy(checkUpdates = it)) }
            TriStateControlRow("隐藏模型切换提示", "切换模型时省略上下文中的变更通知", draft.suppressModelChangeAnnouncements) { onChange(draft.copy(suppressModelChangeAnnouncements = it)) }
        }
    }
    }

    item(key = "codex-inj-features") {
        CrispCard {
            VisualCodexFeaturesEditor(
                catalog = codexFeatures,
                featuresJson = draft.featuresJson,
                onChangeJson = { onChange(draft.copy(featuresJson = it)) },
            )
        }
    }

    item(key = "codex-inj-json") {
        CrispCard {
            VisualTypedObjectEditor(
                title = "Codex 会话级任意配置覆写（config.*）",
                subtitle = "可视化写入任意 config.toml 点分路径键值，无需手写 JSON",
                jsonText = draft.configOverridesJson,
                expandDotPaths = false,
                onChangeJson = { onChange(draft.copy(configOverridesJson = it)) },
            )
        }
    }
}

private fun LazyListScope.claudeInjectionsItems(
    draft: ClaudeInjectionsDraft,
    onChange: (ClaudeInjectionsDraft) -> Unit,
) {
    item(key = "claude-inj-sources") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Claude Code 2.1 配置源与上下文加载", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("精确控制 settingSources、CLAUDE.md、自动记忆、--bare 裸机模式与遥测流量", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                val customSourcesEnabled = draft.settingSources != null
                SettingsToggleRow(
                    title = "自定义 settingSources 加载范围",
                    subtitle = if (customSourcesEnabled) "只加载所选配置源，可全部取消" else "默认加载用户、项目和本地配置",
                    checked = customSourcesEnabled,
                    onCheckedChange = { enabled ->
                        onChange(draft.copy(settingSources = if (enabled) listOf("user", "project", "local") else null))
                    },
                )
                if (customSourcesEnabled) {
                    val active = draft.settingSources.orEmpty()
                    SolChoiceGrid(
                        listOf("user" to "全局", "project" to "项目", "local" to "本地"),
                        isSelected = { it in active }, multiple = true,
                    ) { id ->
                        onChange(draft.copy(settingSources = if (id in active) active - id else active + id))
                    }
                }
                Hairline()
                TriStateControlRow("裸机模式（--bare）", "跳过 Hooks、插件、自动发现 MCP 与用户配置，极速纯净执行", draft.bareMode) { onChange(draft.copy(bareMode = it)) }
                TriStateControlRow("Fast Mode 快速模式", "开启低延迟快速推理档位（2.1+）", draft.fastMode) { onChange(draft.copy(fastMode = it)) }
                TriStateControlRow("精简输出模式（--brief）", "优先使用简洁短复述与工具结果", draft.briefMode) { onChange(draft.copy(briefMode = it)) }
                TriStateControlRow("Git 提交附带 Co-Authored-By", "关闭后不再自动追加 Claude 共同作者签名", draft.includeCoAuthoredBy) { onChange(draft.copy(includeCoAuthoredBy = it)) }
                TriStateControlRow("禁用 CLAUDE.md 自动加载", "强制不读取项目与全局 CLAUDE.md", draft.disableClaudeMds) { onChange(draft.copy(disableClaudeMds = it)) }
                TriStateControlRow("禁用 Auto-Memory 自动记忆", "设置 CLAUDE_CODE_DISABLE_AUTO_MEMORY=1", draft.disableAutoMemory) { onChange(draft.copy(disableAutoMemory = it)) }
                TriStateControlRow("原样发送提示词", "禁止 SDK 对用户输入做隐式改写或包裹", draft.verbatimPrompts) { onChange(draft.copy(verbatimPrompts = it)) }
                TriStateControlRow("严格 MCP 配置", "仅加载显式传入的 MCP 服务器，忽略项目隐式 MCP", draft.strictMcpConfig) { onChange(draft.copy(strictMcpConfig = it)) }
                TriStateControlRow("停用非必要遥测", "关闭遥测、错误上报与更新检查请求", draft.disableNonEssentialTraffic) { onChange(draft.copy(disableNonEssentialTraffic = it)) }
                TriStateControlRow("禁用提示缓存", "可用于排查第三方代理兼容性问题", draft.disablePromptCaching) { onChange(draft.copy(disablePromptCaching = it)) }
            }
        }
    }

    item(key = "claude-inj-budgets") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Claude Code 思考预算、推理强度与 Beta 特性", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Effort 推理深度档位（2.1+）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "low" to "低", "medium" to "中", "high" to "高", "max" to "Max"),
                        selected = draft.effortLevel,
                        onSelect = { onChange(draft.copy(effortLevel = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Thinking 思考模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "adaptive" to "自适应", "enabled" to "固定预算", "disabled" to "强制关闭"),
                        selected = draft.thinkingMode,
                        onSelect = { onChange(draft.copy(thinkingMode = it)) },
                        compact = true,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("思考 Token 上限", draft.maxThinkingTokens, { onChange(draft.copy(maxThinkingTokens = it)) }, placeholder = "如 16000", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("最大输出 Token", draft.maxOutputTokens, { onChange(draft.copy(maxOutputTokens = it)) }, placeholder = "如 64000", mono = true)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("自动压缩触发 %", draft.autoCompactPct, { onChange(draft.copy(autoCompactPct = it)) }, placeholder = "10-99", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("最大自主轮次", draft.maxTurns, { onChange(draft.copy(maxTurns = it)) }, placeholder = "留空不限", mono = true)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("任务 Token 预算", draft.taskBudget, { onChange(draft.copy(taskBudget = it)) }, placeholder = "如 200000", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("MCP 超时 (ms)", draft.mcpToolTimeoutMs, { onChange(draft.copy(mcpToolTimeoutMs = it)) }, placeholder = "7200000", mono = true)
                    }
                }
                VisualChipListEditor(
                    title = "Anthropic Beta 标志位",
                    items = parseControlLines(draft.betasText),
                    placeholder = "输入 Beta 标识，如 context-1m-2025-08-07",
                    onChange = { onChange(draft.copy(betasText = it.joinToString("\n"))) },
                )
            }
        }
    }

    item(key = "claude-inj-skills-sandbox") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Claude Code 技能、检查点与沙箱", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("技能加载方式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认全部", "allowlist" to "仅白名单", "none" to "禁用全部"),
                        selected = draft.skillsMode,
                        onSelect = { onChange(draft.copy(skillsMode = it)) },
                        compact = true,
                    )
                }
                if (draft.skillsMode == "allowlist") {
                    VisualChipListEditor(
                        title = "允许加载的技能白名单",
                        items = parseControlLines(draft.skillsListText),
                        placeholder = "输入技能名称，如 commit / review",
                        onChange = { onChange(draft.copy(skillsListText = it.joinToString("\n"))) },
                    )
                }
                Hairline()
                TriStateControlRow("建议下一步操作", "根据当前对话推荐后续操作", draft.promptSuggestions) { onChange(draft.copy(promptSuggestions = it)) }
                TriStateControlRow("子任务进度摘要", "定期汇总后台子任务进度", draft.agentProgressSummaries) { onChange(draft.copy(agentProgressSummaries = it)) }
                TriStateControlRow("写入前创建检查点", "开启时支持逐轮代码变更回退", draft.enableFileCheckpointing) { onChange(draft.copy(enableFileCheckpointing = it)) }
                TriStateControlRow("持久化会话日志", "关闭后，SDK 不保存会话日志", draft.persistSession) { onChange(draft.copy(persistSession = it)) }
                TriStateControlRow("返回 Hook 事件", "在消息流中包含 Hook 触发详情", draft.includeHookEvents) { onChange(draft.copy(includeHookEvents = it)) }
                TriStateControlRow("启用 SDK 沙箱", "按下方可视化沙箱规则限制命令与网络执行", draft.sandboxEnabled) { onChange(draft.copy(sandboxEnabled = it)) }
                VisualClaudeSandboxEditor(
                    sandboxJson = draft.sandboxConfigJson,
                    onChangeJson = { onChange(draft.copy(sandboxConfigJson = it)) },
                )
            }
        }
    }

    item(key = "claude-inj-settings-patch") {
        CrispCard {
            VisualTypedObjectEditor(
                title = "Claude SDK 任意设置合并覆写",
                subtitle = "可视化向 settings.json / SDK 运行态合并任意键值，无需手写 JSON",
                jsonText = draft.settingsPatchJson,
                onChangeJson = { onChange(draft.copy(settingsPatchJson = it)) },
            )
        }
    }
}

private fun LazyListScope.agyInjectionsItems(
    draft: AgyInjectionsDraft,
    onChange: (AgyInjectionsDraft) -> Unit,
) {
    item(key = "agy-inj-flags") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Antigravity 1.6 CLI / ACP 原生开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("完整对接 agy 1.6 进程隔离、推理深度、沙箱、斜杠命令、LaTeX、ripgrep 与遥测开关", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("推理深度覆盖（--effort）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高"),
                        selected = draft.effortOverride,
                        onSelect = { onChange(draft.copy(effortOverride = it)) },
                        compact = true,
                    )
                }
                Hairline()
                TriStateControlRow("强制沙箱隔离（--sandbox）", "在沙箱受限环境中运行终端与文件操作", draft.sandboxForce) { onChange(draft.copy(sandboxForce = it)) }
                TriStateControlRow("无后台常驻服务（--no-server）", "每次直接独立执行，不连接语言服务守护进程", draft.noServer) { onChange(draft.copy(noServer = it)) }
                TriStateControlRow("按会话隔离进程（--process-per-session）", "每个会话独立进程，避免跨会话状态串扰", draft.processPerSession) { onChange(draft.copy(processPerSession = it)) }
                TriStateControlRow("加载默认配置和技能", "关闭后跳过 agy 内置技能和自定义配置", draft.includeDefaultCustomizations) { onChange(draft.copy(includeDefaultCustomizations = it)) }
                TriStateControlRow("禁用斜杠命令提示", "在 Stream-JSON 模式下省略斜杠命令说明", draft.disableSlashCommands) { onChange(draft.copy(disableSlashCommands = it)) }
                TriStateControlRow("禁用遥测上报", "默认禁用遥测。关闭此选项后沿用 CLI 遥测设置", draft.disableTelemetry) { onChange(draft.copy(disableTelemetry = it)) }
                TriStateControlRow("ACP 自动审核", "在新会话中自动审查代码", draft.autoReview) { onChange(draft.copy(autoReview = it)) }
                TriStateControlRow("禁用内置 LaTeX 提示", "关闭 LaTeX 排版引导指令", draft.disableLatex) { onChange(draft.copy(disableLatex = it)) }
                TriStateControlRow("禁用内置 ripgrep", "改用系统 PATH 中的 rg 或纯 Go 扫描", draft.disableEmbeddedRipgrep) { onChange(draft.copy(disableEmbeddedRipgrep = it)) }
            }
        }
    }

    item(key = "agy-inj-limits") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Antigravity 阈值、超时与结构化输出", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("自动压缩阈值", draft.autoCompactOverride, { onChange(draft.copy(autoCompactOverride = it)) }, placeholder = "如 0.85 或 160000", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("命令输出占比 %", draft.cmdOutputPercentage, { onChange(draft.copy(cmdOutputPercentage = it)) }, placeholder = "1 - 100", mono = true)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("执行超时 (秒)", draft.printTimeoutSec, { onChange(draft.copy(printTimeoutSec = it)) }, placeholder = "如 600", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("自定义 User-Agent", draft.overrideUserAgent, { onChange(draft.copy(overrideUserAgent = it)) }, placeholder = "默认官方 UA", mono = true)
                    }
                }
                ControlField("结构化输出 Schema（--json-schema）", draft.jsonSchema, { onChange(draft.copy(jsonSchema = it)) }, placeholder = "留空正常对话；可填 JSON Schema 文件路径或内联 Schema", minLines = 2, mono = true)
            }
        }
    }

    item(key = "agy-inj-meta") {
        CrispCard {
            VisualTypedObjectEditor(
                title = "ACP session/new _meta.antigravity 自定义字段",
                subtitle = "可视化向 ACP 会话元数据注入任意布尔/数值/字符串开关",
                jsonText = draft.customMetaJson,
                onChangeJson = { onChange(draft.copy(customMetaJson = it)) },
            )
        }
    }
}

private fun LazyListScope.piInjectionsItems(
    draft: PiInjectionsDraft,
    onChange: (PiInjectionsDraft) -> Unit,
) {
    item(key = "pi-inj-thinking") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Pi 0.74 推理与队列控制", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("直接映射 Pi CLI 启动参数与 RPC 会话设置，可在原生配置编辑器管理 SYSTEM.md 与 models.json。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("默认思考强度（--thinking）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "off" to "关", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高"),
                        selected = draft.thinkingLevel,
                        onSelect = { onChange(draft.copy(thinkingLevel = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("插话调度模式（steeringMode）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "one-at-a-time" to "逐条插入", "all" to "合并注入"),
                        selected = draft.steeringMode,
                        onSelect = { onChange(draft.copy(steeringMode = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("队列追问模式（followUpMode）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "one-at-a-time" to "逐条执行", "all" to "合并执行"),
                        selected = draft.followUpMode,
                        onSelect = { onChange(draft.copy(followUpMode = it)) },
                        compact = true,
                    )
                }
            }
        }
    }

    item(key = "pi-inj-flags") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Pi 扩展、技能、上下文与离线开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                TriStateControlRow("禁用所有工具（--no-tools）", "纯对话裸模模式，不挂载任何内置或扩展工具", draft.noTools) { onChange(draft.copy(noTools = it)) }
                TriStateControlRow("禁用内置工具（--no-builtin-tools）", "仅保留自定义扩展工具，剥离官方默认工具集", draft.noBuiltinTools) { onChange(draft.copy(noBuiltinTools = it)) }
                TriStateControlRow("禁用扩展发现（--no-extensions）", "启动时不加载全局/项目 extensions 插件", draft.noExtensions) { onChange(draft.copy(noExtensions = it)) }
                TriStateControlRow("禁用技能发现（--no-skills）", "跳过自动读取全局与项目 SKILL.md", draft.noSkills) { onChange(draft.copy(noSkills = it)) }
                TriStateControlRow("禁用提示词模板（--no-prompt-templates）", "不扫描加载自定义 prompt templates", draft.noPromptTemplates) { onChange(draft.copy(noPromptTemplates = it)) }
                TriStateControlRow("禁用上下文文件（--no-context-files）", "不自动注入 AGENTS.md / CLAUDE.md 上下文", draft.noContextFiles) { onChange(draft.copy(noContextFiles = it)) }
                TriStateControlRow("离线模式（--offline）", "禁用联网包同步与更新检查", draft.offline) { onChange(draft.copy(offline = it)) }
                TriStateControlRow("详细调试输出（--verbose）", "启动与运行过程输出完整诊断日志", draft.verbose) { onChange(draft.copy(verbose = it)) }
            }
        }
    }
}

private fun LazyListScope.openCodeInjectionsItems(
    draft: OpenCodeInjectionsDraft,
    onChange: (OpenCodeInjectionsDraft) -> Unit,
) {
    item(key = "oc-inj-core") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("OpenCode 2.x 权限、压缩与会话参数", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("通过 OPENCODE_CONFIG_CONTENT 实时覆写 opencode.json / jsonc，无需手动编辑 JSON。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("小模型（small_model）", draft.smallModel, { onChange(draft.copy(smallModel = it)) }, placeholder = "如 openai/gpt-4o-mini", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("默认 Agent", draft.defaultAgent, { onChange(draft.copy(defaultAgent = it)) }, placeholder = "build / plan", mono = true)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("会话分享模式（share）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "manual" to "手动", "auto" to "自动", "disabled" to "禁用"),
                        selected = draft.share,
                        onSelect = { onChange(draft.copy(share = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("编辑文件权限（permission.edit）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "allow" to "自动允许", "ask" to "询问确认", "deny" to "拒绝"),
                        selected = draft.permissionEdit,
                        onSelect = { onChange(draft.copy(permissionEdit = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("终端命令权限（permission.bash）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "allow" to "自动允许", "ask" to "询问确认", "deny" to "拒绝"),
                        selected = draft.permissionBash,
                        onSelect = { onChange(draft.copy(permissionBash = it)) },
                        compact = true,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("联网抓取权限（permission.webfetch）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "allow" to "自动允许", "ask" to "询问确认", "deny" to "拒绝"),
                        selected = draft.permissionWebfetch,
                        onSelect = { onChange(draft.copy(permissionWebfetch = it)) },
                        compact = true,
                    )
                }
                Hairline()
                TriStateControlRow("自动压缩上下文（compaction.auto）", "达到上下文阈值自动压缩历史对话", draft.autoCompact) { onChange(draft.copy(autoCompact = it)) }
                TriStateControlRow("裁剪旧工具输出（compaction.prune）", "压缩时自动剪裁陈旧工具结果节省 Token", draft.pruneCompact) { onChange(draft.copy(pruneCompact = it)) }
                TriStateControlRow("禁止自动更新检查（autoupdate=false）", "离线或稳定版本环境建议开启", draft.disableAutoupdate) { onChange(draft.copy(disableAutoupdate = it)) }
            }
        }
    }

    item(key = "oc-inj-patch") {
        CrispCard {
            VisualTypedObjectEditor(
                title = "OpenCode 任意配置补丁（OPENCODE_CONFIG_CONTENT）",
                subtitle = "可视化合并任意 opencode.json / jsonc 字段",
                jsonText = draft.configPatchJson,
                onChangeJson = { onChange(draft.copy(configPatchJson = it)) },
            )
        }
    }
}

private fun LazyListScope.ompInjectionsItems(
    draft: OmpInjectionsDraft,
    onChange: (OmpInjectionsDraft) -> Unit,
) {
    item(key = "omp-inj-core") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("OMP (Oh-My-Pi) 推理与启动开关", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("控制 OMP 思考深度、审批、上下文、Hooks 与 Skills；配置文件支持 YAML 可视化编辑。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("思考深度（--thinking）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "off" to "关", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高"),
                        selected = draft.thinkingLevel,
                        onSelect = { onChange(draft.copy(thinkingLevel = it)) },
                        compact = true,
                    )
                }
                Hairline()
                TriStateControlRow("自动批准全部操作（--auto-approve）", "跳过工具审批确认，适合全自动任务", draft.autoApprove) { onChange(draft.copy(autoApprove = it)) }
                TriStateControlRow("禁用上下文文件（--no-context-files）", "不自动加载项目 AGENTS.md / 规则文件", draft.disableContextFiles) { onChange(draft.copy(disableContextFiles = it)) }
                TriStateControlRow("禁用 Hooks（--no-hooks）", "跳过内置与用户生命周期钩子脚本", draft.disableHooks) { onChange(draft.copy(disableHooks = it)) }
                TriStateControlRow("禁用技能发现（--no-skills）", "跳过全局与项目 SKILL.md 注入", draft.disableSkills) { onChange(draft.copy(disableSkills = it)) }
            }
        }
    }

    item(key = "omp-inj-patch") {
        CrispCard {
            VisualTypedObjectEditor(
                title = "OMP 扩展运行参数（JSON 覆写）",
                subtitle = "注入 OMP_CONFIG_PATCH 环境变量供脚本或运行时读取",
                jsonText = draft.configPatchJson,
                onChangeJson = { onChange(draft.copy(configPatchJson = it)) },
            )
        }
    }
}

private fun parseKvMap(raw: String, sep: Char): Map<String, String> {
    val out = linkedMapOf<String, String>()
    raw.split('\n').forEach { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
        val idx = trimmed.indexOf(sep)
        if (idx > 0) {
            val k = trimmed.substring(0, idx).trim()
            val v = trimmed.substring(idx + 1).trim()
            if (k.isNotEmpty()) out[k] = v
        }
    }
    return out
}

private fun formatKvMap(entries: Map<String, String>, sep: String): String =
    entries.entries.joinToString("\n") { (k, v) -> "$k$sep$v" }

internal fun LazyListScope.toolsControlTabItems(
    baseEngine: String,
    draft: ToolsControlDraft,
    capturedTools: List<String>,
    onChange: (ToolsControlDraft) -> Unit,
) {
    val defaultToolPresets = capturedTools.distinct()

    item(key = "tools-policy") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("内置与 MCP 工具管控策略", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(
                    "可视化点选允许、屏蔽或全禁用任意工具；支持 mcp__foo__* 通配符",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                SegmentedPillBar(
                    options = listOf(
                        "default" to "默认全部",
                        "allowlist" to "仅白名单",
                        "blocklist" to "屏蔽黑名单",
                        "none" to "禁用全部",
                    ),
                    selected = draft.mode,
                    onSelect = { onChange(draft.copy(mode = it)) },
                    compact = true,
                )
                if (draft.mode == "allowlist") {
                    VisualChipListEditor(
                        title = "允许保留的工具（白名单）",
                        items = parseControlLines(draft.allowedToolsText),
                        presets = defaultToolPresets,
                        placeholder = "输入工具名或通配符，如 mcp__*",
                        onChange = { onChange(draft.copy(allowedToolsText = it.joinToString("\n"))) },
                    )
                }
                if (draft.mode == "blocklist") {
                    VisualChipListEditor(
                        title = "屏蔽隐藏的工具（黑名单）",
                        items = parseControlLines(draft.disallowedToolsText),
                        presets = defaultToolPresets,
                        placeholder = "输入工具名或通配符，如 WebSearch",
                        onChange = { onChange(draft.copy(disallowedToolsText = it.joinToString("\n"))) },
                    )
                }
                Hairline()
                SettingsToggleRow(
                    title = "禁用 $APP_NAME 动态跨 Agent 委派工具",
                    subtitle = "移除内置委派工具，仅保留模型原有工具集",
                    checked = draft.disableDynamicDelegationTools,
                    onCheckedChange = { onChange(draft.copy(disableDynamicDelegationTools = it)) },
                )
            }
        }
    }

    item(key = "tools-desc-aliases") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                VisualKeyValueEditor(
                    title = "线级改写内置工具描述（突破原生不可改限制）",
                    subtitle = "给指定工具追加约束说明；以「=」开头表示完整替换原工具说明",
                    entries = parseKvMap(draft.toolDescriptionPatchesText, '='),
                    keyLabel = "工具名",
                    valueLabel = "追加或 =完整替换说明",
                    keyPlaceholder = if (baseEngine == "codex") "exec_command" else "Bash",
                    valuePlaceholder = "禁止执行 rm -rf 或 =自定义完整说明",
                    onChange = { onChange(draft.copy(toolDescriptionPatchesText = formatKvMap(it, "="))) },
                )
                if (baseEngine == "claude") {
                    Hairline()
                    VisualKeyValueEditor(
                        title = "Claude 工具别名映射",
                        subtitle = "将原生工具名重命名暴露给模型",
                        entries = parseKvMap(draft.toolAliasesText, '='),
                        keyLabel = "原工具名",
                        valueLabel = "新别名",
                        keyPlaceholder = "Bash",
                        valuePlaceholder = "Shell",
                        onChange = { onChange(draft.copy(toolAliasesText = formatKvMap(it, "="))) },
                    )
                }
            }
        }
    }
}

internal fun LazyListScope.wireControlTabItems(
    baseEngine: String,
    draft: WireControlDraft,
    onChange: (WireControlDraft) -> Unit,
) {
    item(key = "wire-official") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请求转发与线级接管", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                if (baseEngine == "antigravity") {
                    Text(
                        "开启后官方账号经本地路由改写请求头与请求体；自定义服务商自动走本地网关",
                        style = SolTheme.typography.bodySmall,
                        color = G.inkMuted,
                    )
                } else if (baseEngine == "codex" || baseEngine == "claude") {
                    SettingsToggleRow(
                        title = "官方账号也启用本地透明拦截",
                        subtitle = "开启后官方账号也经本机网关转发，支持提示词、工具描述、模型与采样强改；认证头仍直发官方",
                        checked = draft.enableForOfficial,
                        onCheckedChange = { onChange(draft.copy(enableForOfficial = it)) },
                    )
                } else {
                    Text("自定义服务商自动经本地网关应用下方所有覆写", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
    }

    item(key = "wire-model-sampling") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("模型、推理与采样参数强改", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("即使 Agent CLI 本身隐藏或锁定模型与推理档位，也可在此线级强行覆写。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                ControlField(
                    label = "强制上游模型名（modelOverride）",
                    value = draft.modelOverride,
                    onValueChange = { onChange(draft.copy(modelOverride = it)) },
                    placeholder = "留空沿用当前模型；如 gpt-5.4 / claude-opus-4-6",
                    mono = true,
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("强制线级推理档位（reasoningEffortOverride）", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "none" to "关", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "Max"),
                        selected = draft.reasoningEffortOverride,
                        onSelect = { onChange(draft.copy(reasoningEffortOverride = it)) },
                        compact = true,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("Temperature", draft.temperature, { onChange(draft.copy(temperature = it)) }, placeholder = "0.0 - 2.0", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("Top-P", draft.topP, { onChange(draft.copy(topP = it)) }, placeholder = "0.0 - 1.0", mono = true)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ControlField("Top-K", draft.topK, { onChange(draft.copy(topK = it)) }, placeholder = "整数", mono = true)
                    }
                    Box(Modifier.weight(1f)) {
                        ControlField("最大输出 Token", draft.maxOutputTokens, { onChange(draft.copy(maxOutputTokens = it)) }, placeholder = "如 16384", mono = true)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("tool_choice 工具选择模式", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                    SegmentedPillBar(
                        options = listOf("" to "默认", "auto" to "自动", "required" to "必选工具", "none" to "禁用调用"),
                        selected = draft.toolChoice,
                        onSelect = { onChange(draft.copy(toolChoice = it)) },
                        compact = true,
                    )
                }
                TriStateControlRow("并行工具调用", "强制允许或禁止单轮并发发起多个工具调用", draft.parallelToolCalls) { onChange(draft.copy(parallelToolCalls = it)) }
                VisualChipListEditor(
                    title = "停止词（stop_sequences）",
                    items = parseStrictLines(draft.stopSequencesText),
                    placeholder = "输入停止词片段",
                    onChange = { onChange(draft.copy(stopSequencesText = it.joinToString("\n"))) },
                )
            }
        }
    }

    item(key = "wire-headers-body") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("HTTP 请求头与 JSON 请求体可视化改写", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("按表单添加或删减任意请求头与请求体字段；认证头自动受保护。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                VisualKeyValueEditor(
                    title = "附加 / 覆写 HTTP 请求头",
                    entries = parseKvMap(draft.extraHeadersText, ':'),
                    keyLabel = "Header 名",
                    valueLabel = "Header 值",
                    keyPlaceholder = "x-custom-trace",
                    valuePlaceholder = "galiais",
                    onChange = { onChange(draft.copy(extraHeadersText = formatKvMap(it, ": "))) },
                )
                Hairline()
                VisualChipListEditor(
                    title = "移除 HTTP 请求头",
                    items = parseControlLines(draft.removeHeadersText),
                    placeholder = "输入要移除的 Header 名",
                    onChange = { onChange(draft.copy(removeHeadersText = it.joinToString("\n"))) },
                )
                Hairline()
                VisualTypedObjectEditor(
                    title = "请求体深层合并补丁（支持任意点分嵌套路径）",
                    subtitle = "默认可视化表单，按需点右上角查看源码 JSON",
                    jsonText = draft.bodyPatchJson,
                    onChangeJson = { onChange(draft.copy(bodyPatchJson = it)) },
                )
                Hairline()
                VisualChipListEditor(
                    title = "删除请求体字段（点分路径）",
                    items = parseControlLines(draft.deleteBodyKeysText),
                    placeholder = "如 metadata.user_id",
                    onChange = { onChange(draft.copy(deleteBodyKeysText = it.joinToString("\n"))) },
                )
            }
        }
    }
}

internal fun LazyListScope.runtimeControlTabItems(
    baseEngine: String,
    draft: RuntimeControlDraft,
    onChange: (RuntimeControlDraft) -> Unit,
) {
    item(key = "runtime-cli-env") {
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("CLI 启动参数与进程环境变量接管", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(
                    when (baseEngine) {
                        "codex" -> "可视化管理 Codex 启动参数与环境变量，修改后重载生效"
                        "claude" -> "参数透传至 Claude SDK，环境变量在会话初始化即生效"
                        "antigravity" -> "追加到 agy 启动参数并注入进程环境，修改后重载生效"
                        else -> "追加进程启动参数并注入环境变量，修改后重载生效"
                    },
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                VisualChipListEditor(
                    title = "附加 CLI 启动参数",
                    items = parseStrictLines(draft.extraCliArgsText),
                    placeholder = "输入单个参数，如 --verbose 或 --config=key=val",
                    onChange = { onChange(draft.copy(extraCliArgsText = it.joinToString("\n"))) },
                )
                Hairline()
                VisualKeyValueEditor(
                    title = "注入进程环境变量",
                    entries = parseKvMap(draft.extraEnvText, '='),
                    keyLabel = "变量名",
                    valueLabel = "变量值",
                    keyPlaceholder = "MY_CUSTOM_FLAG",
                    valuePlaceholder = "1",
                    onChange = { onChange(draft.copy(extraEnvText = formatKvMap(it, "="))) },
                )
                Hairline()
                VisualChipListEditor(
                    title = "移除继承的环境变量",
                    items = parseControlLines(draft.unsetEnvText),
                    placeholder = "输入要清除的环境变量名",
                    onChange = { onChange(draft.copy(unsetEnvText = it.joinToString("\n"))) },
                )
            }
        }
    }
}
