package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.round

private fun formatClaudeResetTimestamp(obj: JSONObject, vararg keys: String): String? {
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        val raw = obj.opt(k)
        when (raw) {
            is Number -> {
                val n = raw.toLong()
                if (n > 0L) {
                    val ms = if (n < 100_000_000_000L) n * 1000L else n
                    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
                }
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val asNum = trimmed.toLongOrNull()
                if (asNum != null && asNum > 0L) {
                    val ms = if (asNum < 100_000_000_000L) asNum * 1000L else asNum
                    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
                }
                return trimmed.replace('T', ' ').substringBefore('.').removeSuffix("Z").take(16)
            }
        }
    }
    return null
}

internal fun parseClaudeRateLimitWindows(rl: JSONObject?): List<RateLimitSummary> {
    if (rl == null) return emptyList()
    val windows = mutableListOf<RateLimitSummary>()

    fun formatIsoReset(iso: String?): String? =
        iso?.takeIf { it.isNotBlank() }?.replace('T', ' ')?.substringBefore('.')?.removeSuffix("Z")?.take(16)

    fun parseOne(w: JSONObject?, label: String) {
        if (w == null || w.isNull("utilization")) return
        val util = w.optDouble("utilization", Double.NaN)
        if (util.isNaN() || util < 0.0) return
        val pct = round(util).toInt().coerceIn(0, 100)
        val precise = if (w.has("utilization_precise") && !w.isNull("utilization_precise")) {
            w.optDouble("utilization_precise", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }?.coerceIn(0.0, 100.0)
        } else null
        windows += RateLimitSummary(
            label = label,
            usedPercent = pct,
            resetsAt = formatIsoReset(w.str("resets_at")),
            usedPercentPrecise = precise,
        )
    }

    parseOne(rl.optJSONObject("five_hour"), "5 小时滚动配额")
    parseOne(rl.optJSONObject("seven_day"), "7 天总配额")
    parseOne(rl.optJSONObject("seven_day_sonnet"), "7 天 Sonnet 配额")
    parseOne(rl.optJSONObject("seven_day_opus"), "7 天 Opus 配额")
    parseOne(rl.optJSONObject("seven_day_oauth_apps"), "7 天 OAuth 应用配额")

    rl.optJSONArray("model_scoped")?.objects()?.forEach { mw ->
        val name = mw.str("display_name")?.takeIf { it.isNotBlank() } ?: return@forEach
        parseOne(mw, "7 天 $name 配额")
    }

    rl.optJSONObject("extra_usage")?.let { extra ->
        if (extra.optBoolean("is_enabled", false) && !extra.isNull("utilization")) {
            val util = extra.optDouble("utilization", Double.NaN)
            if (!util.isNaN() && util >= 0.0) {
                val used = extra.optDouble("used_credits", Double.NaN).takeIf { !it.isNaN() }
                val limit = extra.optDouble("monthly_limit", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
                val currency = extra.str("currency") ?: "USD"
                val suffix = if (used != null && limit != null) {
                    String.format(Locale.ROOT, " (%.2f/%.2f %s)", used, limit, currency)
                } else ""
                windows += RateLimitSummary(
                    label = "额外用量额度$suffix",
                    usedPercent = round(util).toInt().coerceIn(0, 100),
                    usedPercentPrecise = util.coerceIn(0.0, 100.0),
                )
            }
        }
    }

    return windows
}

internal fun extractClaudeCacheWrite1h(usage: JSONObject?): Long {
    if (usage == null) return 0L
    val nested = usage.optJSONObject("cache_creation")?.optLong("ephemeral_1h_input_tokens", 0L) ?: 0L
    if (nested > 0L) return nested
    return usage.optLong("cacheCreationEphemeral1hInputTokens", 0L).coerceAtLeast(0L)
}

internal fun formatClaudeStartupFailure(
    reason: String,
    detail: String,
    invalidConfigFile: JSONObject? = null,
): String {
    val cleanDetail = detail.trim().take(240)
    return when (reason) {
        "org_signin_ended" ->
            "Claude Code 组织登录已失效，请直接登录目标组织或个人账号。请勿先退出登录，以免清除本地凭据和 MCP 授权。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "consumer_terms_review_in_terminal" ->
            "请在终端运行 `claude` 并确认新版 Anthropic 使用条款。"
        "consumer_terms_accept_on_web" ->
            "账号需在 claude.ai 网页端确认新版使用条款后再继续。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "resume_target_not_found" ->
            "找不到 Claude Code 会话，请检查目录权限或新建会话。"
        "sideload_flags_disabled" ->
            "组织策略限制外部插件和 MCP，请停用自定义插件或 MCP 后重试。"
        "config_file_invalid" -> {
            val filePath = invalidConfigFile?.str("file_path") ?: invalidConfigFile?.str("path")
            val backupPath = invalidConfigFile?.str("backup_path")
            buildString {
                append("Claude Code 配置文件 JSON 格式损坏，需先修复后再启动")
                if (!filePath.isNullOrBlank()) append("：$filePath")
                if (!backupPath.isNullOrBlank()) append(" · 备份路径 $backupPath")
            }
        }
        "cli_version_too_old" ->
            "当前 Claude Code CLI 版本过低，已被组织策略拒绝，请在设置 → 运行环境中更新版本。"
        "org_pin_api_key_conflict", "provider_not_allowed", "org_pin_mismatch", "org_verify_failed" ->
            "Claude Code 认证方式与组织托管策略冲突 · $reason · $cleanDetail"
        "gateway_signin_required", "gateway_access_denied" ->
            "网关认证失败，请重新登录 · $reason · $cleanDetail"
        "cwd_unavailable", "temp_dir_unusable" ->
            "工作目录或临时目录不可用，请检查权限 · $reason · $cleanDetail"
        else -> "Claude Code 启动失败 · $reason · $cleanDetail"
    }
}


/** 解析 Claude Code 原生 `rate_limit_event` 实时推送事件（对齐 SDK 0.3.336 SDKRateLimitEvent）。 */
internal fun formatClaudeRateLimitEventNotice(message: JSONObject): Pair<String, Boolean>? {
    val info = message.optJSONObject("rate_limit_info") ?: message
    val status = info.str("status")?.lowercase().orEmpty()
    val overageStatus = info.str("overageStatus")?.lowercase() ?: info.str("overage_status")?.lowercase().orEmpty()
    val errorCode = info.str("errorCode")?.lowercase() ?: info.str("error_code")?.lowercase().orEmpty()
    val effectiveStatus = when {
        status in setOf("rejected", "blocked", "allowed_warning", "warning") -> status
        errorCode == "credits_required" -> "rejected"
        overageStatus in setOf("rejected", "blocked", "allowed_warning", "warning") -> overageStatus
        else -> status
    }
    if (effectiveStatus.isBlank() || effectiveStatus == "allowed") return null
    val isOverageOnly = status == "allowed" && overageStatus.isNotBlank() && overageStatus != "allowed"
    val limitType = info.str("rateLimitType") ?: info.str("rate_limit_type") ?: if (isOverageOnly) "overage" else ""
    val typeLabel = when (limitType) {
        "five_hour" -> "5 小时窗口"
        "seven_day" -> "7 天总窗口"
        "seven_day_sonnet" -> "7 天 Sonnet 窗口"
        "seven_day_opus" -> "7 天 Opus 窗口"
        "seven_day_overage_included" -> "7 天含额外用量窗口"
        "overage" -> "额外用量额度"
        else -> limitType.ifBlank { "订阅配额" }
    }
    val scopeSuffix = when (info.str("limitScope")?.lowercase() ?: info.str("limit_scope")?.lowercase()) {
        "group_pool" -> "·团队共享配额池"
        "channel" -> "·通道限额"
        else -> ""
    }
    val pct = info.optDouble("utilization", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }
        ?.let { " · 已用 ${round(it * if (it <= 1.0) 100.0 else 1.0).toInt().coerceIn(0, 100)}%" } ?: ""
    val reset = formatClaudeResetTimestamp(info, "resetsAt", "resets_at", "overageResetsAt", "overage_resets_at")
        ?.let { "，重置于 $it" } ?: ""
    val disabledReason = (info.str("overageDisabledReason") ?: info.str("overage_disabled_reason"))
        ?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
    val creditsHint = if (errorCode == "credits_required") "，需要补充点数" else ""
    val detail = "$typeLabel$scopeSuffix$pct$reset$disabledReason$creditsHint"
    return when (effectiveStatus) {
        "rejected", "blocked" -> "Claude 配额已触顶 · $detail" to true
        "allowed_warning", "warning" -> "Claude 配额接近上限 · $detail" to false
        else -> "Claude 配额状态 · $effectiveStatus · $detail" to false
    }
}

/** 解释 Claude Code Prompt Cache 断链原因（覆盖 16 项原生缓存失效诊断）。 */
internal fun formatClaudeCacheBreakReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "thinking_display_changed" -> "思考展示模式变更导致缓存失效"
        "tools_changed" -> "工具列表或 MCP 工具变更导致缓存失效"
        "system_prompt_changed" -> "系统提示词变更导致缓存失效"
        "model_changed" -> "模型切换导致缓存失效"
        "effort_changed" -> "推理强度变更导致缓存失效"
        "ttl_expired", "cache_expired" -> "Prompt Cache TTL 过期"
        "compact", "compaction" -> "上下文压缩重置前缀缓存"
        "mcp_servers_changed" -> "MCP 服务器配置变化导致缓存失效"
        "betas_changed" -> "Beta 特性头变化导致缓存失效"
        "fast_mode_changed" -> "Fast Mode 切换导致缓存失效"
        else -> "缓存重建 · $clean"
    }
}

/** 格式化 Claude Code `system/status` (`compact_result`/`compact_error`) 与兼容格式的压缩结果提示。 */
internal fun formatClaudeCompactResultNotice(message: JSONObject): Pair<String, Boolean>? {
    val status = (message.str("compact_result") ?: message.str("status"))?.lowercase().orEmpty()
    val err = message.str("compact_error") ?: message.str("error") ?: message.str("reason") ?: ""
    return when {
        status == "failed" || status == "error" || message.optBoolean("is_error", false) ->
            ("上下文自动压缩失败" + if (err.isNotBlank()) "：${err.take(160)}" else "") to true
        status == "success" || status == "succeeded" || status == "completed" -> {
            val before = message.optLong("pre_tokens", message.optLong("before_tokens", 0L))
            val after = message.optLong("post_tokens", message.optLong("after_tokens", 0L))
            val detail = if (before > 0L && after > 0L) " · ${before / 1000}k → ${after / 1000}k tokens" else ""
            "上下文已完成压缩$detail" to false
        }
        else -> null
    }
}

/** 格式化 Claude Code `system/model_refusal_no_fallback` 拒绝提示（对齐 SDK 0.3.336 字段）。 */
internal fun formatClaudeRefusalNoFallbackNotice(message: JSONObject): String {
    val category = message.str("api_refusal_category")?.takeIf { it.isNotBlank() }
    val explanation = message.str("api_refusal_explanation")?.takeIf { it.isNotBlank() }
        ?: message.str("content")?.takeIf { it.isNotBlank() }
        ?: message.str("reason")?.takeIf { it.isNotBlank() }
    val model = message.str("original_model")?.takeIf { it.isNotBlank() }
    return buildString {
        append("模型触发安全策略拒绝且无可用回退模型")
        if (model != null) append(" · $model")
        if (category != null) append(" · $category")

        if (explanation != null) append("：${explanation.take(180)}")
        append("。可长按上一条消息编辑后重新发送。")
    }
}

/** 格式化 Claude Code SDK `TerminalReason` 枚举（覆盖 0.3.346 全部 20 项官方终止原因）。 */
internal fun formatClaudeTerminalReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "completed", "background_requested" -> null
        "five_hour_line_reached" -> "已触达 5 小时滚动配额上限"
        "rapid_refill_breaker" -> "触发短时高频消费熔断保护"
        "budget_exhausted" -> "会话预算额度已耗尽"
        "blocking_limit" -> "触发订阅或组织阻塞限额"
        "max_turns" -> "已达到最大执行轮次上限"
        "prompt_too_long" -> "提示词或上下文长度超出模型上限"
        "image_error" -> "附带图片格式或大小无法处理"
        "hook_stopped" -> "生命周期 Hook 已中止本轮执行"
        "stop_hook_prevented" -> "Stop Hook 阻止了本轮继续"
        "aborted_tools" -> "工具调用已被中止"
        "aborted_streaming" -> "流式输出已中断"
        "tool_deferred" -> "工具调用已延迟处理"
        "tool_deferred_unavailable" -> "请求的延迟工具当前不可用"
        "malformed_tool_use_exhausted" -> "模型连续生成无效工具调用，已停止重试"
        "structured_output_retry_exhausted" -> "结构化输出校验多次失败，已停止重试"
        "turn_setup_failed" -> "轮次初始化失败"
        "api_error" -> "Anthropic API 请求异常"
        "model_error" -> "模型响应异常"
        else -> "终止原因：$clean"
    }
}

/** 格式化 Claude Code `SDKPermissionDenial[]`（含 0.3.346 `auto_mode_unchecked` 诊断）。 */
internal fun formatClaudePermissionDenials(denials: JSONArray?): String? {
    if (denials == null || denials.length() == 0) return null
    val parts = mutableListOf<String>()
    for (d in denials.objects()) {
        val tool = d.str("tool_name")?.takeIf { it.isNotBlank() } ?: continue
        val unchecked = when (d.str("auto_mode_unchecked")) {
            "no_check_in_session" -> "自动审批未在本会话启用"
            "no_verdict" -> "自动审批未得出明确判定"
            "nobody_to_ask" -> "无交互确认通道"
            else -> null
        }
        parts += if (unchecked != null) "$tool（$unchecked）" else tool
        if (parts.size >= 3) break
    }
    if (parts.isEmpty()) return null
    val more = if (denials.length() > parts.size) " 等 ${denials.length()} 项" else ""
    return "权限被拒绝：${parts.joinToString("、")}$more"
}

/** 检查 Claude Code `result.permission_denials` 是否包含 `auto_mode_unchecked` 拒绝项。 */
internal fun hasClaudeAutoModeUncheckedDenial(message: JSONObject): Boolean =
    message.optJSONArray("permission_denials")?.objects()?.any { !it.str("auto_mode_unchecked").isNullOrBlank() } == true

/** 格式化 Claude Code `SDKTaskNotificationMessage.task_type` 标签前缀。 */
internal fun formatClaudeTaskTypePrefix(taskType: String?): String = when (taskType?.trim()?.lowercase(Locale.ROOT)) {
    "local_bash" -> "后台命令"
    "local_agent" -> "后台子代理"
    "remote_agent" -> "远程子代理"
    "in_process_teammate" -> "协作队友"
    "local_workflow" -> "后台工作流"
    "monitor_mcp" -> "MCP 监听任务"
    "dream" -> "记忆整理任务"
    else -> "后台任务"
}

/** 统一格式化 Claude Code `result` 终态提示（覆盖启动失败、网络重试失败、`terminal_reason` 与 `permission_denials`）。 */
internal fun formatClaudeResultNotice(
    message: JSONObject,
    failed: Boolean,
    detail: String,
    startupFailure: String?,
    retryCount: Int,
    formatNetworkReason: (String) -> String,
): Pair<String, Boolean>? {
    val cleanTerm = message.str("terminal_reason")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    val termHint = formatClaudeTerminalReason(cleanTerm)
    val denialHint = formatClaudePermissionDenials(message.optJSONArray("permission_denials"))
    val hasUncheckedDenials = hasClaudeAutoModeUncheckedDenial(message)
    if (failed) {
        val base = when {
            startupFailure != null -> formatClaudeStartupFailure(startupFailure, detail, message.optJSONObject("invalid_config_file"))
            retryCount > 0 -> "${formatNetworkReason(detail)}，已自动重试 $retryCount 次仍失败：$detail"
            detail.isBlank() && denialHint != null -> if (termHint != null) "Claude Code $termHint · $denialHint" else "Claude Code 自动审批拦截 · $denialHint"
            termHint != null && detail.isNotBlank() && !detail.contains(termHint) -> "Claude Code 本轮失败（$termHint）：$detail"
            termHint != null -> "Claude Code 本轮失败：$termHint"
            else -> "Claude Code 本轮失败：$detail"
        }
        val full = if (denialHint != null && !base.contains(denialHint)) "$base\n$denialHint" else base
        return full to true
    }
    val effectiveDenial = denialHint?.takeIf { termHint != null || hasUncheckedDenials }
    val nonErrParts = listOfNotNull(termHint, effectiveDenial)
    if (nonErrParts.isEmpty()) return null
    val isWarnErr = cleanTerm in setOf(
        "five_hour_line_reached", "rapid_refill_breaker", "budget_exhausted", "blocking_limit",
        "tool_deferred_unavailable", "prompt_too_long", "image_error", "turn_setup_failed",
        "api_error", "model_error", "malformed_tool_use_exhausted", "structured_output_retry_exhausted", "max_turns",
    )
    return ("Claude Code 本轮已结束 · " + nonErrParts.joinToString("；")) to isWarnErr
}
