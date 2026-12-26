package com.galiais.agent.engine

import org.json.JSONObject

// Preserve structured editing inputs until a status-only result arrives. Other tools keep the small display limit.
private fun String.editTool() = substringAfterLast("__").substringAfterLast('.').lowercase()
private val editTools = setOf("galiais_file_edit", "galiais_file_create", "apply_patch", "edit_file", "write_file", "multiedit")
private val ctlEditActions = setOf("fileedit", "filecreate")

private fun ctlEditAction(args: Any?): String? {
    val obj = when (args) {
        is JSONObject -> args
        is String -> args.asObject()
        else -> null
    } ?: return null
    return obj.str("action")?.trim()?.lowercase()?.takeIf { it in ctlEditActions }
}

internal fun editToolInput(name: String, args: Any?): String {
    val tool = name.editTool()
    val keepLarge = tool in editTools || (tool == GALIAIS_CTL_TOOL && ctlEditAction(args) != null)
    return if (keepLarge) args.pretty(256_000) else args.pretty()
}

private fun String?.asObject(): JSONObject? = this?.takeIf { it.trimStart().startsWith("{") }?.let {
    runCatching { JSONObject(it) }.getOrNull()
}

internal fun TimelineItem.ToolCall.successfulToolResult(): Boolean =
    verifiedToolResult(result) != null && input.asObject()?.let { it.optBoolean("dryRun") || it.optBoolean("dry_run") } != true

private fun verifiedToolResult(output: String?): JSONObject? {
    var data = output.asObject()
    repeat(3) {
        val obj = data ?: return@repeat
        if (!obj.optBoolean("ok", true) || !obj.optBoolean("success", true) || obj.optBoolean("isError") ||
            obj.optBoolean("is_error") || !obj.isNull("error") || obj.optBoolean("unchanged") ||
            obj.optInt("exitCode", 0) != 0 || obj.optInt("exit_code", 0) != 0 ||
            !obj.optBoolean("edited", true) || !obj.optBoolean("created", true)) return null
        data = obj.obj("data") ?: obj.obj("result") ?: obj.obj("structuredContent") ?: obj
    }
    return data ?: JSONObject()
}

/** Only confirmed editor calls become edits. Never search arbitrary shell scripts or log text for patches. */
internal fun TimelineItem.ToolCall.confirmedEdit(output: String? = result): TimelineItem {
    if (status != ItemStatus.COMPLETED) return this
    val rawTool = name.editTool()
    val rawArgs = input.asObject()
    val ctlAction = if (rawTool == GALIAIS_CTL_TOOL) ctlEditAction(rawArgs) else null
    val tool = when (ctlAction) {
        "fileedit" -> "galiais_file_edit"
        "filecreate" -> "galiais_file_create"
        else -> rawTool
    }
    if (tool !in editTools) return this
    val args = if (ctlAction != null) rawArgs?.obj("params") ?: rawArgs else rawArgs
    if (args?.optBoolean("dryRun") == true || args?.optBoolean("dry_run") == true) return this
    val data = verifiedToolResult(output) ?: return this
    if (tool == "apply_patch") {
        val patch = args?.str("patch") ?: args?.str("input") ?: input
        val files = parseAppliedPatch(patch)
        return if (files.isEmpty()) this else TimelineItem.FileEdit(id, files, status)
    }
    val path = data.cleanStr("path") ?: args?.cleanStr("path") ?: args?.cleanStr("file_path")
        ?: args?.cleanStr("filePath") ?: return this
    val create = tool == "galiais_file_create" || tool == "write_file"
    val diff = data.str("diff")?.takeIf { it.isNotBlank() }
    val changes = when {
        diff != null -> listOf(FileDiff(path, if (create && !data.optBoolean("overwritten")) "add" else "update", diff))
        data.optBoolean("overwritten") -> listOf(FileDiff(path, "update", ""))
        args == null -> return this
        args.has("startLine") && !args.has("oldText") -> listOf(FileDiff(path, "update", ""))
        else -> acpFileDiffs(if (create) "write" else "edit", args, emptyList()).map { it.copy(path = path) }
    }
    return if (changes.isEmpty()) this else TimelineItem.FileEdit(id, changes, status)
}

/** A direct apply_patch input is not a Git diff. Keep context and diff lines, including multiple files. */
private fun parseAppliedPatch(raw: String): List<FileDiff> {
    val lines = raw.trim().lines()
    if (lines.first() != "*** Begin Patch" || lines.last() != "*** End Patch") return emptyList()
    val files = mutableListOf<FileDiff>()
    var i = 1
    while (i < lines.lastIndex) {
        val header = lines[i++]
        val kind = when {
            header.startsWith("*** Add File: ") -> "add"
            header.startsWith("*** Delete File: ") -> "delete"
            header.startsWith("*** Update File: ") -> "update"
            else -> return emptyList()
        }
        var path = header.substringAfter(": ").trim()
        if (kind == "update" && lines[i].startsWith("*** Move to: ")) path = lines[i++].substringAfter(": ").trim()
        if (path.isBlank()) return emptyList()
        val body = StringBuilder()
        while (i < lines.lastIndex && !lines[i].startsWith("*** ")) {
            val line = lines[i++]
            if (line.isNotEmpty() && line.first() !in "+- " && !line.startsWith("@@")) return emptyList()
            body.appendLine(line)
        }
        if (lines[i] == "*** End of File") i++
        files += FileDiff(path, kind, body.toString())
    }
    return files
}
