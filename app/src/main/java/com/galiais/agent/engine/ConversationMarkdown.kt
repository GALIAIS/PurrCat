package com.galiais.agent.engine

internal fun formatConversationMarkdown(state: ConversationState): String {
    val key = state.summary.key
    val sb = StringBuilder()
    sb.appendLine("# ${state.summary.title}")
    sb.appendLine()
    sb.appendLine("- **引擎**：${key.engine.label}")
    state.model?.let { sb.appendLine("- **模型**：`$it`") }
    state.summary.cwd?.let { sb.appendLine("- **工作目录**：`$it`") }
    state.tokenUsage?.let { sb.appendLine("- **Token 用量**：${it.compactLabel()}") }
    sb.appendLine()
    sb.appendLine("---")
    sb.appendLine()
    for (item in state.items) {
        when (item) {
            is TimelineItem.UserMessage -> {
                sb.appendLine("## 用户")
                if (item.imageCount > 0) sb.appendLine("_附带 ${item.imageCount} 张图片_")
                sb.appendLine(com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(item.text))
                sb.appendLine()
            }
            is TimelineItem.AgentMessage -> {
                sb.appendLine("## ${key.engine.label}")
                sb.appendLine(item.text)
                sb.appendLine()
            }
            is TimelineItem.Reasoning -> {
                if (item.summaryText.isNotBlank()) {
                    sb.appendLine("<details><summary>推理摘要</summary>")
                    sb.appendLine()
                    sb.appendLine(item.summaryText)
                    sb.appendLine()
                    sb.appendLine("</details>")
                    sb.appendLine()
                }
            }
            is TimelineItem.Plan -> {
                sb.appendLine("### 执行计划")
                sb.appendLine(item.text)
                sb.appendLine()
            }
            is TimelineItem.CommandRun -> {
                sb.appendLine("### 终端命令 `${item.command}`" + (item.exitCode?.let { " · 退出码 $it" } ?: ""))
                if (item.output.isNotBlank()) {
                    sb.appendLine("```")
                    sb.appendLine(item.output.takeLast(8000))
                    sb.appendLine("```")
                }
                sb.appendLine()
            }
            is TimelineItem.FileEdit -> {
                sb.appendLine("### 文件修改")
                for (c in item.changes) {
                    sb.appendLine("#### `${c.path}` · ${c.kind}")
                    sb.appendLine("```diff")
                    sb.appendLine(c.diff)
                    sb.appendLine("```")
                }
                sb.appendLine()
            }
            is TimelineItem.ToolCall -> {
                sb.appendLine("### 工具调用 `${item.name}`")
                if (item.input.isNotBlank()) {
                    sb.appendLine("```json")
                    sb.appendLine(item.input.take(4000))
                    sb.appendLine("```")
                }
                sb.appendLine()
            }
            is TimelineItem.Delegation -> {
                val heading = item.description?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                sb.appendLine("### 跨 Agent 委派 → ${item.target.label}$heading")
                val meta = buildList {
                    item.model?.takeIf { it.isNotBlank() }?.let { add("模型：$it") }
                    item.effort?.takeIf { it.isNotBlank() }?.let { add("强度：$it") }
                    item.durationMs?.let { add("耗时：${formatDelegationDuration(it)}") }
                    if (item.toolCount > 0) add("工具：${item.toolCount}")
                    if (item.fileEditCount > 0) add("文件：${item.fileEditCount}")
                }
                if (meta.isNotEmpty()) sb.appendLine("_${meta.joinToString(" · ")}_")
                sb.appendLine(item.task)
                item.result?.let { sb.appendLine().appendLine(it) }
                sb.appendLine()
            }
            is TimelineItem.InteractionReceipt -> {
                sb.appendLine("### ${item.title}")
                for ((k, v) in item.entries) {
                    sb.appendLine("- **$k**：$v")
                }
                sb.appendLine()
            }
            is TimelineItem.Notice -> {
                sb.appendLine("> ${item.text}")
                sb.appendLine()
            }
        }
    }
    return sb.toString().trim()
}
