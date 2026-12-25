package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.jsonOf
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import org.json.JSONArray
import org.json.JSONObject

internal enum class ConfigFieldControl { TEXT, MULTILINE, NUMBER, BOOL, CHOICE, STRING_LIST, KV_MAP }

internal data class NativeConfigFieldSpec(
    val pointer: String,
    val title: String,
    val description: String = "",
    val control: ConfigFieldControl,
    val options: List<Pair<String, String>> = emptyList(),
    val presets: List<String> = emptyList(),
    val kvPresets: List<Pair<String, String>> = emptyList(),
    val placeholder: String = "",
)

internal data class NativeConfigSectionSpec(
    val title: String,
    val subtitle: String = "",
    val fields: List<NativeConfigFieldSpec>,
)

internal fun schemaForNativeConfig(baseEngine: String, relativePath: String): List<NativeConfigSectionSpec> {
    val rel = relativePath.lowercase()
    return when {
        baseEngine == "codex" && rel.endsWith("config.toml") -> CODEX_TOML_SCHEMA
        baseEngine == "claude" && (rel.endsWith("settings.json") || rel.endsWith("settings.local.json")) -> CLAUDE_SETTINGS_SCHEMA
        baseEngine == "antigravity" && (rel.endsWith("settings.json") || rel.endsWith("config.json")) -> AGY_SETTINGS_SCHEMA
        baseEngine == "pi" && rel.endsWith("settings.json") -> PI_SETTINGS_SCHEMA
        baseEngine == "opencode2" && (rel.endsWith("opencode.json") || rel.endsWith("opencode.jsonc")) -> OPENCODE_SCHEMA
        baseEngine == "omp" && (rel.endsWith("config.yml") || rel.endsWith("config.yaml") || rel.endsWith("settings.json")) -> OMP_SCHEMA
        else -> emptyList()
    }
}

private val CODEX_TOML_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "模型与推理（Codex 0.179）",
        "控制默认模型、推理强度、摘要形态与上下文容量",
        listOf(
            NativeConfigFieldSpec("/model", "默认模型", "如 gpt-6.2-sol / gpt-6.3-astra / gpt-5.4", ConfigFieldControl.TEXT, placeholder = "留空按默认"),
            NativeConfigFieldSpec("/review_model", "代码审查专用模型", "review / 自动审查使用的模型", ConfigFieldControl.TEXT, placeholder = "留空跟随主模型"),
            NativeConfigFieldSpec("/model_provider", "默认 Provider ID", "如 openai 或自定义 provider 键名", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/model_reasoning_effort", "默认推理强度", "支持 Codex 0.179 全档位", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "none" to "关闭", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "Max", "ultra" to "Ultra", "persistent" to "持续"),
            ),
            NativeConfigFieldSpec(
                "/model_reasoning_summary", "推理摘要模式", "控制思考摘要展示风格", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "auto" to "自动", "concise" to "简明", "detailed" to "详细", "none" to "关闭"),
            ),
            NativeConfigFieldSpec(
                "/model_verbosity", "回复详略度", "model_verbosity", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "low" to "简洁", "medium" to "标准", "high" to "详尽"),
            ),
            NativeConfigFieldSpec(
                "/service_tier", "服务速度档位", "service_tier（0.179 支持 ultrafast）", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "fast" to "Fast", "flex" to "Flex", "priority" to "Priority", "ultrafast" to "Ultrafast"),
            ),
            NativeConfigFieldSpec("/model_context_window", "上下文窗口 Tokens", "model_context_window", ConfigFieldControl.NUMBER, placeholder = "如 272000"),
            NativeConfigFieldSpec("/model_auto_compact_token_limit", "自动压缩阈值 Tokens", "model_auto_compact_token_limit", ConfigFieldControl.NUMBER),
            NativeConfigFieldSpec("/tool_output_token_limit", "单次工具输出上限 Tokens", "tool_output_token_limit", ConfigFieldControl.NUMBER, placeholder = "如 16000"),
            NativeConfigFieldSpec("/hide_agent_reasoning", "隐藏推理摘要", "hide_agent_reasoning", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/show_raw_agent_reasoning", "展示原始推理内容", "show_raw_agent_reasoning", ConfigFieldControl.BOOL),
        ),
    ),
    NativeConfigSectionSpec(
        "权限、审批与沙箱",
        "控制命令审批策略、审校器及工作区可写范围",
        listOf(
            NativeConfigFieldSpec(
                "/approval_policy", "审批策略", "approval_policy", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "untrusted" to "严格", "on-failure" to "失败时", "on-request" to "按需", "never" to "从不"),
            ),
            NativeConfigFieldSpec(
                "/approvals_reviewer", "审批裁决者", "approvals_reviewer", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "user" to "用户", "guardian_subagent" to "Guardian"),
            ),
            NativeConfigFieldSpec(
                "/sandbox_mode", "沙箱模式", "sandbox_mode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "read-only" to "只读", "workspace-write" to "工作区可写", "danger-full-access" to "完全访问"),
            ),
            NativeConfigFieldSpec("/sandbox_workspace_write/network_access", "工作区沙箱允许联网", "sandbox_workspace_write.network_access", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/sandbox_workspace_write/writable_roots", "额外可写目录", "sandbox_workspace_write.writable_roots", ConfigFieldControl.STRING_LIST, placeholder = "/tmp/my-dir"),
            NativeConfigFieldSpec("/allow_login_shell", "允许登录 Shell", "allow_login_shell", ConfigFieldControl.BOOL),
        ),
    ),
    NativeConfigSectionSpec(
        "提示词、内置注入与工具",
        "控制基础提示词、压缩指令、联网搜索与遥测",
        listOf(
            NativeConfigFieldSpec("/instructions", "基础系统指令（instructions）", "覆盖默认基础系统提示词", ConfigFieldControl.MULTILINE),
            NativeConfigFieldSpec("/developer_instructions", "开发者补充指令", "developer_instructions", ConfigFieldControl.MULTILINE),
            NativeConfigFieldSpec("/compact_prompt", "上下文压缩提示词", "compact_prompt", ConfigFieldControl.MULTILINE),
            NativeConfigFieldSpec("/include_permissions_instructions", "注入权限规则说明", "include_permissions_instructions", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/include_environment_context", "注入环境上下文", "include_environment_context", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/include_environment_context_time", "环境上下文包含时间", "关闭可提高缓存命中率", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/include_collaboration_mode_instructions", "注入协作模式说明", "include_collaboration_mode_instructions", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/include_apps_instructions", "注入应用连接器说明", "include_apps_instructions", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec(
                "/web_search", "内置联网搜索", "web_search", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "disabled" to "关闭", "cached" to "缓存", "live" to "实时"),
            ),
            NativeConfigFieldSpec("/tools/web_search", "启用 tools.web_search", "tools.web_search", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/tools/view_image", "启用 tools.view_image", "tools.view_image", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/analytics/enabled", "遥测统计", "analytics.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/check_for_update_on_startup", "启动时检查更新", "check_for_update_on_startup", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec(
                "/history/persistence", "历史持久化策略", "history.persistence", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "save-all" to "全部保存", "none" to "不保存"),
            ),
        ),
    ),
)

private val CLAUDE_SETTINGS_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "模型、思考与输出（Claude Code 2.1.354）",
        "直接管理 settings.json 核心行为选项",
        listOf(
            NativeConfigFieldSpec("/model", "默认模型", "如 claude-sonnet-4-6 / opus", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/effortLevel", "推理档位", "effortLevel", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "Max"),
            ),
            NativeConfigFieldSpec("/alwaysThinkingEnabled", "默认开启深度思考", "alwaysThinkingEnabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/fastMode", "快速模式", "fastMode", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/language", "首选回复语言", "language，如 zh-CN / en", ConfigFieldControl.TEXT, placeholder = "zh-CN"),
            NativeConfigFieldSpec("/outputStyle", "输出风格模板", "outputStyle", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/autoUpdatesChannel", "自动更新通道", "autoUpdatesChannel", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "latest" to "最新", "stable" to "稳定"),
            ),
        ),
    ),
    NativeConfigSectionSpec(
        "权限规则（可视化增删）",
        "无需手写 JSON 数组，逐项增删规则",
        listOf(
            NativeConfigFieldSpec(
                "/permissions/defaultMode", "默认权限模式", "permissions.defaultMode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "default" to "询问", "acceptEdits" to "自动编辑", "plan" to "计划", "dontAsk" to "仅放行", "auto" to "AI审校", "bypassPermissions" to "完全访问"),
            ),
            NativeConfigFieldSpec(
                "/permissions/disableBypassPermissionsMode", "禁用完全访问模式", "设为 disable 可彻底锁死 bypass", ConfigFieldControl.CHOICE,
                options = listOf("" to "允许", "disable" to "强制禁用"),
            ),
            NativeConfigFieldSpec(
                "/permissions/allow", "自动允许规则（allow）", "支持工具名与通配符，如 Bash(git *)", ConfigFieldControl.STRING_LIST,
                placeholder = "如 Bash(npm test)",
            ),
            NativeConfigFieldSpec(
                "/permissions/ask", "强制询问规则（ask）", "命中后总是弹窗确认", ConfigFieldControl.STRING_LIST,
                placeholder = "如 Bash(docker *)",
            ),
            NativeConfigFieldSpec(
                "/permissions/deny", "永久拒绝规则（deny）", "最高优先级禁止调用", ConfigFieldControl.STRING_LIST,
                placeholder = "如 Read(secrets/**)",
            ),
            NativeConfigFieldSpec("/permissions/additionalDirectories", "额外授权目录", "permissions.additionalDirectories", ConfigFieldControl.STRING_LIST, placeholder = "/home/agent/shared"),
        ),
    ),
    NativeConfigSectionSpec(
        "沙箱、界面与环境变量",
        "管理沙箱策略、提交署名与内置 env 注入",
        listOf(
            NativeConfigFieldSpec("/sandbox/enabled", "启用 Claude 沙箱", "sandbox.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/sandbox/autoAllowBashIfSandboxed", "沙箱内自动放行 Bash", "sandbox.autoAllowBashIfSandboxed", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/sandbox/allowUnsandboxedCommands", "允许回退非沙箱命令", "sandbox.allowUnsandboxedCommands", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/sandbox/excludedCommands", "沙箱豁免命令", "sandbox.excludedCommands", ConfigFieldControl.STRING_LIST, placeholder = "如 git / docker"),
            NativeConfigFieldSpec(
                "/forceLoginMethod", "强制登录方式", "forceLoginMethod", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "claudeai" to "Claude 订阅", "console" to "Console 计费", "gateway" to "云网关 OIDC"),
            ),
            NativeConfigFieldSpec("/pluginRedirects", "插件重定向映射（pluginRedirects）", "将旧插件 ID 映射到新目标", ConfigFieldControl.KV_MAP),
            NativeConfigFieldSpec("/includeCoAuthoredBy", "Git 提交附带 Co-Authored-By", "includeCoAuthoredBy", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/respectGitignore", "搜索遵守 .gitignore", "respectGitignore", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/showTurnDuration", "显示轮次耗时", "showTurnDuration", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/spinnerTipsEnabled", "加载动画提示", "spinnerTipsEnabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/cleanupPeriodDays", "旧会话自动清理天数", "cleanupPeriodDays", ConfigFieldControl.NUMBER, placeholder = "30"),
            NativeConfigFieldSpec("/plansDirectory", "计划文件存放目录", "plansDirectory", ConfigFieldControl.TEXT, placeholder = ".claude/plans"),
            NativeConfigFieldSpec("/env", "内置环境变量（env）", "启动会话时自动注入", ConfigFieldControl.KV_MAP),
        ),
    ),
)

private val AGY_SETTINGS_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "工作区与执行（Antigravity 1.6.1）",
        "管理信任工作区、执行模式、模型档位与遥测",
        listOf(
            NativeConfigFieldSpec("/trustedWorkspaces", "信任的工作区列表", "trustedWorkspaces", ConfigFieldControl.STRING_LIST, placeholder = "/home/agent/project"),
            NativeConfigFieldSpec("/model", "默认模型", "model", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/effort", "默认推理档位", "effort", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "none" to "关闭", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "Max"),
            ),
            NativeConfigFieldSpec(
                "/mode", "默认执行模式", "mode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "accept-edits" to "自动编辑", "auto" to "自动审批", "plan" to "计划"),
            ),
            NativeConfigFieldSpec("/sandbox", "默认启用沙箱", "sandbox", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/autoReview", "自动审查代码", "autoReview", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/disableSlashCommands", "禁用斜杠命令", "disableSlashCommands", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/telemetry/enabled", "启用遥测", "telemetry.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/tools/exclude", "屏蔽的内置工具", "tools.exclude", ConfigFieldControl.STRING_LIST, placeholder = "输入工具名"),
            NativeConfigFieldSpec("/context/includeDirectories", "上下文额外目录", "context.includeDirectories", ConfigFieldControl.STRING_LIST, placeholder = "/home/agent/docs"),
        ),
    ),
)

private val PI_SETTINGS_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "Pi Coding Agent（0.74）",
        "可视化配置默认模型、思考档位、队列、压缩与重试",
        listOf(
            NativeConfigFieldSpec("/defaultProvider", "默认服务商", "defaultProvider，如 google / anthropic / openai", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec("/defaultModel", "默认模型", "defaultModel", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/defaultThinkingLevel", "默认思考档位", "defaultThinkingLevel", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "off" to "关闭", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高"),
            ),
            NativeConfigFieldSpec(
                "/steeringMode", "中途引导模式", "steeringMode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "one-at-a-time" to "逐条", "all" to "合并全部"),
            ),
            NativeConfigFieldSpec(
                "/followUpMode", "后续排队模式", "followUpMode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "one-at-a-time" to "逐条", "all" to "合并全部"),
            ),
            NativeConfigFieldSpec("/quietStartup", "安静启动", "quietStartup", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/hideThinkingBlock", "隐藏思考块", "hideThinkingBlock", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/compaction/enabled", "自动压缩上下文", "compaction.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/compaction/reserveTokens", "压缩预留 Tokens", "compaction.reserveTokens", ConfigFieldControl.NUMBER, placeholder = "16384"),
            NativeConfigFieldSpec("/compaction/keepRecentTokens", "压缩保留最近 Tokens", "compaction.keepRecentTokens", ConfigFieldControl.NUMBER, placeholder = "20000"),
            NativeConfigFieldSpec("/retry/enabled", "失败自动重试", "retry.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/retry/maxRetries", "最大重试次数", "retry.maxRetries", ConfigFieldControl.NUMBER, placeholder = "3"),
            NativeConfigFieldSpec("/shellPath", "自定义 Shell 路径", "shellPath", ConfigFieldControl.TEXT, placeholder = "/bin/bash"),
            NativeConfigFieldSpec("/enabledModels", "常用模型轮换列表", "enabledModels", ConfigFieldControl.STRING_LIST, placeholder = "anthropic/claude-sonnet-4-6"),
        ),
    ),
)

private val OPENCODE_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "OpenCode 2 核心配置",
        "模型、分享策略、自动压缩与工具权限全可视化配置",
        listOf(
            NativeConfigFieldSpec("/model", "主模型", "格式 provider/model", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec("/small_model", "轻量辅助模型", "用于标题/摘要等轻任务", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec("/default_agent", "默认 Agent 角色", "default_agent", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec(
                "/share", "会话分享策略", "share", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "manual" to "手动", "auto" to "自动", "disabled" to "禁用"),
            ),
            NativeConfigFieldSpec("/autoupdate", "自动更新", "autoupdate", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/compaction/auto", "自动压缩上下文", "compaction.auto", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/compaction/prune", "修剪旧工具输出", "compaction.prune", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/permission/edit", "文件编辑权限", "permission.edit", ConfigFieldControl.CHOICE, options = listOf("" to "默认", "allow" to "允许", "ask" to "询问", "deny" to "拒绝")),
            NativeConfigFieldSpec("/permission/bash", "Shell 命令权限", "permission.bash", ConfigFieldControl.CHOICE, options = listOf("" to "默认", "allow" to "允许", "ask" to "询问", "deny" to "拒绝")),
            NativeConfigFieldSpec("/permission/webfetch", "网页抓取权限", "permission.webfetch", ConfigFieldControl.CHOICE, options = listOf("" to "默认", "allow" to "允许", "ask" to "询问", "deny" to "拒绝")),
            NativeConfigFieldSpec("/instructions", "附加指令文件路径", "instructions", ConfigFieldControl.STRING_LIST, placeholder = "AGENTS.md"),
            NativeConfigFieldSpec("/disabled_providers", "禁用服务商列表", "disabled_providers", ConfigFieldControl.STRING_LIST, placeholder = "输入 provider ID"),
        ),
    ),
)

private val OMP_SCHEMA = listOf(
    NativeConfigSectionSpec(
        "OMP（Oh-My-Pi）核心配置",
        "支持 YAML / JSON 可视化编辑",
        listOf(
            NativeConfigFieldSpec("/model", "默认模型", "model", ConfigFieldControl.TEXT),
            NativeConfigFieldSpec("/thinking/enabled", "启用思考模式", "thinking.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec(
                "/thinking/level", "思考档位", "thinking.level", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "off" to "关闭", "minimal" to "最低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高"),
            ),
            NativeConfigFieldSpec(
                "/tools/approvalMode", "工具审批模式", "tools.approvalMode", ConfigFieldControl.CHOICE,
                options = listOf("" to "默认", "auto" to "自动", "always-ask" to "总是询问", "yolo" to "全部放行"),
            ),
            NativeConfigFieldSpec("/tools/blocked", "屏蔽的工具列表", "tools.blocked", ConfigFieldControl.STRING_LIST, placeholder = "输入工具名"),
            NativeConfigFieldSpec("/compaction/enabled", "自动压缩上下文", "compaction.enabled", ConfigFieldControl.BOOL),
            NativeConfigFieldSpec("/compaction/reserveTokens", "压缩预留 Tokens", "compaction.reserveTokens", ConfigFieldControl.NUMBER, placeholder = "16384"),
        ),
    ),
)

private fun parseStringListFromField(field: JSONObject?): List<String> {
    if (field == null) return emptyList()
    val raw = field.optString("jsonValue", "").ifBlank { field.optString("value", "") }
    val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
}

private fun parseKvMapFromFields(fields: List<JSONObject>, prefix: String): Map<String, String> {
    val normPrefix = prefix.trimEnd('/') + "/"
    return buildMap {
        fields.forEach { f ->
            val p = f.optString("pointer")
            if (p.startsWith(normPrefix)) {
                val key = p.removePrefix(normPrefix).replace("~1", "/").replace("~0", "~")
                if (!key.contains("/")) put(key, f.optString("value", ""))
            }
        }
    }
}

private fun parseCodexFeaturesJsonFromFields(fields: List<JSONObject>): String {
    val obj = JSONObject()
    fields.forEach { f ->
        val p = f.optString("pointer")
        if (p.startsWith("/features/")) {
            val name = p.removePrefix("/features/").replace("~1", "/").replace("~0", "~")
            if (!name.contains("/") && f.optString("kind") == "boolean") {
                obj.put(name, f.optString("value") == "true")
            }
        }
    }
    return if (obj.length() == 0) "" else obj.toString(2)
}

/** 结构化配置文件全可视化表单：自动按最新 Agent Schema 分组渲染，并保留任意未知字段可视化编辑。 */
@Composable
internal fun NativeConfigVisualEditorBody(
    baseEngine: String,
    relativePath: String,
    fields: List<JSONObject>,
    codexFeatures: List<CodexFeatureInfo>,
    busy: Boolean,
    onApplyEdits: (List<JSONObject>) -> Unit,
    onOpenFieldDialog: (JSONObject) -> Unit,
) {
    val sections = remember(baseEngine, relativePath) { schemaForNativeConfig(baseEngine, relativePath) }
    val byPointer = remember(fields) { fields.associateBy { it.optString("pointer") } }
    val coveredPointers = remember(sections) {
        buildSet {
            sections.forEach { s -> s.fields.forEach { add(it.pointer) } }
        }
    }
    val coveredPrefixes = remember(sections) {
        buildList {
            sections.forEach { s -> s.fields.filter { it.control == ConfigFieldControl.KV_MAP }.forEach { add(it.pointer.trimEnd('/') + "/") } }
            if (baseEngine == "codex" && relativePath.lowercase().endsWith("config.toml")) add("/features/")
        }
    }
    var extraQuery by remember { mutableStateOf("") }
    var showInternalProviders by remember { mutableStateOf(false) }

    fun editOp(pointer: String, kind: String, value: String, remove: Boolean = false): JSONObject =
        jsonOf("pointer" to pointer, "kind" to kind, "value" to value, "remove" to remove)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        sections.forEach { section ->
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(section.title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                    if (section.subtitle.isNotBlank()) {
                        Text(section.subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    section.fields.forEachIndexed { idx, spec ->
                        if (idx > 0) Hairline()
                        val cur = byPointer[spec.pointer]
                        when (spec.control) {
                            ConfigFieldControl.BOOL -> {
                                val boolVal: Boolean? = cur?.let { it.optString("value") == "true" }
                                TriStateControlRow(spec.title, spec.description, boolVal) { next ->
                                    if (next == null) onApplyEdits(listOf(editOp(spec.pointer, "boolean", "false", remove = true)))
                                    else onApplyEdits(listOf(editOp(spec.pointer, "boolean", next.toString(), remove = false)))
                                }
                            }
                            ConfigFieldControl.CHOICE -> {
                                val selected = cur?.optString("value").orEmpty()
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Text(spec.title, style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                                    if (spec.description.isNotBlank()) Text(spec.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        spec.options.forEach { (optVal, optLabel) ->
                                            SelectableChip(
                                                text = optLabel,
                                                selected = selected == optVal,
                                                enabled = !busy,
                                                onClick = {
                                                    if (optVal.isEmpty()) onApplyEdits(listOf(editOp(spec.pointer, "string", "", remove = true)))
                                                    else onApplyEdits(listOf(editOp(spec.pointer, "string", optVal, remove = false)))
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                            ConfigFieldControl.STRING_LIST -> {
                                val list = remember(cur) { parseStringListFromField(cur) }
                                VisualChipListEditor(
                                    title = spec.title,
                                    subtitle = spec.description,
                                    items = list,
                                    presets = spec.presets,
                                    placeholder = spec.placeholder.ifBlank { "输入后点添加" },
                                    enabled = !busy,
                                    onChange = { next ->
                                        if (next.isEmpty()) onApplyEdits(listOf(editOp(spec.pointer, "json", "[]", remove = true)))
                                        else onApplyEdits(listOf(editOp(spec.pointer, "json", JSONArray(next).toString(), remove = false)))
                                    },
                                )
                            }
                            ConfigFieldControl.KV_MAP -> {
                                val map = remember(fields, spec.pointer) { parseKvMapFromFields(fields, spec.pointer) }
                                VisualKeyValueEditor(
                                    title = spec.title,
                                    subtitle = spec.description,
                                    entries = map,
                                    presets = spec.kvPresets,
                                    enabled = !busy,
                                    onChange = { next ->
                                        val ops = mutableListOf<JSONObject>()
                                        map.keys.filterNot { it in next }.forEach { removed ->
                                            val esc = removed.replace("~", "~0").replace("/", "~1")
                                            ops += editOp("${spec.pointer}/$esc", "string", "", remove = true)
                                        }
                                        next.forEach { (k, v) ->
                                            if (map[k] != v) {
                                                val esc = k.replace("~", "~0").replace("/", "~1")
                                                ops += editOp("${spec.pointer}/$esc", "string", v, remove = false)
                                            }
                                        }
                                        if (ops.isNotEmpty()) onApplyEdits(ops)
                                    },
                                )
                            }
                            ConfigFieldControl.TEXT, ConfigFieldControl.MULTILINE, ConfigFieldControl.NUMBER -> {
                                val savedVal = cur?.optString("value").orEmpty()
                                var localDraft by remember(spec.pointer, savedVal) { mutableStateOf(savedVal) }
                                val changed = localDraft != savedVal
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ControlField(
                                        label = spec.title,
                                        value = localDraft,
                                        onValueChange = { next ->
                                            localDraft = if (spec.control == ConfigFieldControl.NUMBER) next.filter { it.isDigit() || it == '.' || it == '-' } else next
                                        },
                                        placeholder = spec.placeholder.ifBlank { spec.description },
                                        minLines = if (spec.control == ConfigFieldControl.MULTILINE) 3 else 1,
                                        singleLine = spec.control != ConfigFieldControl.MULTILINE,
                                        mono = true,
                                    )
                                    if (changed || savedVal.isNotEmpty()) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (changed) {
                                                SolButton(
                                                    text = "应用此项",
                                                    size = SolSize.Sm,
                                                    variant = SolButtonVariant.Tonal,
                                                    enabled = !busy,
                                                    onClick = {
                                                        val trimmed = localDraft.trim()
                                                        if (trimmed.isEmpty()) {
                                                            onApplyEdits(listOf(editOp(spec.pointer, "string", "", remove = true)))
                                                        } else if (spec.control == ConfigFieldControl.NUMBER) {
                                                            onApplyEdits(listOf(editOp(spec.pointer, "json", trimmed, remove = false)))
                                                        } else {
                                                            onApplyEdits(listOf(editOp(spec.pointer, "string", localDraft, remove = false)))
                                                        }
                                                    },
                                                )
                                            }
                                            if (savedVal.isNotEmpty()) {
                                                TagPill(
                                                    text = "清除回默认",
                                                    fg = G.danger,
                                                    bg = G.dangerTint,
                                                    onClick = if (!busy) ({ onApplyEdits(listOf(editOp(spec.pointer, "string", "", remove = true))) }) else null,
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
        }

        // Codex config.toml 专属：全量动态 Feature Flags 开关卡片
        if (baseEngine == "codex" && relativePath.lowercase().endsWith("config.toml")) {
            val featJson = remember(fields) { parseCodexFeaturesJsonFromFields(fields) }
            CrispCard {
                VisualCodexFeaturesEditor(
                    catalog = codexFeatures,
                    featuresJson = featJson,
                    enabled = !busy,
                    onChangeJson = { nextJson ->
                        val prevObj = runCatching { if (featJson.isBlank()) JSONObject() else JSONObject(featJson) }.getOrNull() ?: JSONObject()
                        val nextObj = runCatching { if (nextJson.isBlank()) JSONObject() else JSONObject(nextJson) }.getOrNull() ?: JSONObject()
                        val ops = mutableListOf<JSONObject>()
                        prevObj.keys().forEach { k ->
                            if (!nextObj.has(k)) ops += editOp("/features/$k", "boolean", "false", remove = true)
                        }
                        nextObj.keys().forEach { k ->
                            val v = nextObj.optBoolean(k)
                            if (!prevObj.has(k) || prevObj.optBoolean(k) != v) ops += editOp("/features/$k", "boolean", v.toString(), remove = false)
                        }
                        if (ops.isNotEmpty()) onApplyEdits(ops)
                    },
                )
            }
        }

        // 其余未覆盖字段 + 新增任意字段（完全自定义任何 Agent 新版本字段）
        val remaining = remember(fields, coveredPointers, coveredPrefixes, showInternalProviders) {
            fields.filter { f ->
                val p = f.optString("pointer")
                if (p in coveredPointers) return@filter false
                if (coveredPrefixes.any { p.startsWith(it) }) return@filter false
                if (!showInternalProviders && (p.startsWith("/model_providers/galiais") || p.startsWith("/model_providers/solbraid"))) return@filter false
                true
            }
        }
        val hiddenInternalCount = remember(fields) {
            fields.count {
                val p = it.optString("pointer")
                p.startsWith("/model_providers/galiais") || p.startsWith("/model_providers/solbraid")
            }
        }
        val filteredRemaining = remember(remaining, extraQuery) {
            val q = extraQuery.trim().lowercase()
            if (q.isEmpty()) remaining else remaining.filter {
                it.optString("pointer").lowercase().contains(q) || it.optString("value").lowercase().contains(q)
            }
        }
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (sections.isEmpty()) "全部配置字段（${remaining.size}）" else "其余自定义与扩展字段（${remaining.size}）",
                            style = SolTheme.typography.titleSmall,
                            color = G.ink,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text("支持编辑任何未列出的新版本、第三方或插件配置项", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                    SolButton(
                        text = "+ 新增字段",
                        size = SolSize.Sm,
                        variant = SolButtonVariant.Tonal,
                        enabled = !busy,
                        onClick = { onOpenFieldDialog(jsonOf("pointer" to "/", "kind" to "string", "valueType" to "string", "value" to "")) },
                    )
                }
                if (hiddenInternalCount > 0) {
                    TagPill(
                        text = if (showInternalProviders) "隐藏内部网关临时段" else "显示 $hiddenInternalCount 项内部网关自动段",
                        fg = G.inkMuted,
                        bg = G.surfaceSubtle,
                        onClick = { showInternalProviders = !showInternalProviders },
                    )
                }
                if (remaining.size > 5) {
                    GaliaisTextField(
                        value = extraQuery,
                        onValueChange = { extraQuery = it },
                        placeholder = { Text("搜索字段路径或值…") },
                        singleLine = true,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                filteredRemaining.forEach { field ->
                    val ptr = field.optString("pointer")
                    val valType = field.optString("valueType", field.optString("kind"))
                    val sensitive = Regex("(?i)key|token|secret|password").containsMatchIn(ptr)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(8.dp))
                            .background(G.surfaceSubtle)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(ptr, style = SolTheme.typography.labelMedium, color = G.ink, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (valType != "boolean") {
                                Text(
                                    if (sensitive) "••••••" else field.optString("value").take(140),
                                    style = SolTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    fontFamily = Mono,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (valType == "boolean") {
                            GaliaisSwitch(
                                checked = field.optString("value") == "true",
                                enabled = !busy,
                                onCheckedChange = { next -> onApplyEdits(listOf(editOp(ptr, "boolean", next.toString(), remove = false))) },
                            )
                        } else {
                            TagPill(
                                text = "编辑",
                                fg = G.accent,
                                bg = G.accentContainer,
                                onClick = if (!busy) ({ onOpenFieldDialog(field) }) else null,
                            )
                        }
                    }
                }
            }
        }
    }
}
