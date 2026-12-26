package com.galiais.agent.engine

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Put the turn's patch before its reply. A native file item already contains that file's edits. */
internal fun List<TimelineItem>.withTurnEdits(
    changes: List<FileDiff>, userId: String?, cwd: String?, fallbackOnly: Boolean = false, preview: Boolean = false,
): List<TimelineItem> {
    if (changes.isEmpty()) return this
    val range = resolveTurnSliceRange(this, userId)
    val user = getOrNull(range.userIdx) as? TimelineItem.UserMessage
    if (userId != null && user?.id != userId) return this
    val prefix = cwd?.trimEnd('/')?.plus("/")
    fun local(path: String) = path.removePrefix(prefix ?: "").removePrefix("./")
    val missing = changes.filter { it.path.isNotBlank() }.associateByTo(linkedMapOf()) { local(it.path) }
    val id = "turn-diff-${user?.id ?: "initial"}"
    var insertAt = range.endExclusive
    var oldIndex = -1
    var result: MutableList<TimelineItem>? = null
    for (i in range.startIdx until range.endExclusive) {
        val item = this[i]
        if (item is TimelineItem.AgentMessage && (!preview || item.phase == "final_answer")) insertAt = i
        if (item !is TimelineItem.FileEdit) continue
        if (item.status != ItemStatus.COMPLETED) {
            if (preview && item.status == ItemStatus.RUNNING) item.changes.forEach { missing.remove(local(it.path)) }
            continue
        }
        if (item.id == id) oldIndex = i
        for (file in item.changes) {
            if (fallbackOnly && file.path.isNotBlank()) return this
            val name = local(file.path)
            val supplement = missing[name] ?: continue
            if (supplement.worktree && item.id != id) {
                // Keep the tool row intact. The full patch belongs to the turn, even after replay.
                missing[name] = supplement.copy(path = file.path)
                continue
            }
            missing.remove(name)
            if (file.worktree && !supplement.worktree) continue
            if ((file.diff.isBlank() || item.id == id && !preview && !fallbackOnly) &&
                supplement.diff.isNotBlank() && (file.diff != supplement.diff || file.worktree != supplement.worktree)) {
                val list = result ?: toMutableList().also { result = it }
                val prior = list[i] as TimelineItem.FileEdit
                list[i] = prior.copy(changes = prior.changes.map { if (it === file) supplement.copy(path = file.path) else it })
            }
        }
    }
    if (missing.isEmpty()) return result ?: this
    return (result ?: toMutableList()).apply {
        if (oldIndex < 0) add(insertAt, TimelineItem.FileEdit(id, missing.values.toList(), ItemStatus.COMPLETED))
        else {
            val old = this[oldIndex] as TimelineItem.FileEdit
            set(oldIndex, old.copy(changes = old.changes + missing.values))
        }
    }
}

/** The CLI may omit a turn patch or shell-step edits on reload. Only retain cached edits with an exact user or turn ID. */
internal fun List<TimelineItem>.restoreTurnEdits(previous: Map<String, TimelineItem>, cwd: String?): List<TimelineItem> {
    if (previous.values.none { it is TimelineItem.FileEdit && (it.id.startsWith("turn-diff-") || it.id.startsWith("shell-step-")) }) return this
    val byTurn = previous.values.filterIsInstance<TimelineItem.UserMessage>()
        .filter { it.turnId != null && (previous.containsKey("turn-diff-${it.id}") || previous.values.any { e -> e is TimelineItem.FileEdit && e.id.startsWith("shell-step-") }) }
        .associateBy { it.turnId }
    val users = indices.filter { this[it] is TimelineItem.UserMessage }
    val byId = users.mapTo(hashSetOf()) { this[it].id }
    val result = ArrayList<TimelineItem>(size)
    result.addAll(subList(0, users.firstOrNull() ?: size))
    for ((i, start) in users.withIndex()) {
        val user = this[start] as TimelineItem.UserMessage
        val next = users.getOrNull(i + 1) ?: size
        val turn = subList(start, next)
        val old = previous[user.id] as? TimelineItem.UserMessage ?: byTurn[user.turnId]?.takeIf {
            it.id !in byId && (getOrNull(next) as? TimelineItem.UserMessage)?.turnId != user.turnId
        }
        val sameTurn = old != null && !(old.turnId != null && user.turnId != null && old.turnId != user.turnId)
        val withSteps = if (!sameTurn) turn else {
            val presentIds = turn.mapTo(hashSetOf()) { it.id }
            val restoredTurn = ArrayList<TimelineItem>(turn.size)
            for (item in turn) {
                restoredTurn += item
                val stepId = "shell-step-${item.id}"
                if (stepId !in presentIds) {
                    (previous[stepId] as? TimelineItem.FileEdit)
                        ?.takeIf { it.status == ItemStatus.COMPLETED && it.changes.isNotEmpty() }
                        ?.let { restoredTurn += it; presentIds += stepId }
                }
            }
            restoredTurn
        }
        val edit = if (sameTurn) previous["turn-diff-${old.id}"] as? TimelineItem.FileEdit else null
        result.addAll(if (edit == null) withSteps else withSteps.withTurnEdits(edit.changes, user.id, cwd))
    }
    return result
}

internal fun normalizeCodexPath(raw: String): String = when {
    raw.startsWith("file://localhost/") -> raw.removePrefix("file://localhost")
    raw.startsWith("file:///") -> raw.removePrefix("file://")
    else -> raw
}

/** 避免 `thread/resume` 首报 `idle` 或轮末 `idle` 抢先于 `turn/completed` 到达时误将 `running` 清零并丢弃轮前文件基线。 */
internal fun resolveCodexThreadStatusRunning(
    statusType: String,
    currentRunning: Boolean,
    activeTurnId: String?,
    preparingSend: Boolean,
): Boolean = when {
    statusType == "active" -> true
    statusType == "notLoaded" -> false
    preparingSend && currentRunning -> true
    activeTurnId != null && currentRunning -> true
    else -> false
}

internal fun JSONObject.codexChanges() = arr("changes").objects().mapNotNull {
    val kindObj = it.obj("kind")
    val rawPath = it.str("path")?.takeIf(String::isNotBlank)
        ?: kindObj?.str("move_path")?.takeIf(String::isNotBlank)
        ?: return@mapNotNull null
    val path = normalizeCodexPath(rawPath)
    val kind = kindObj?.str("type") ?: (it.opt("kind") as? String) ?: "update"
    val body = it.str("diff").orEmpty()
    val looksUnified = body.startsWith("diff --git ") ||
        body.startsWith("@@ ") ||
        (body.startsWith("--- ") && body.contains("\n+++ "))
    val patch = when {
        body.isBlank() || looksUnified -> body
        kind == "add" -> unifiedDiff(path, "", body)
        kind == "delete" -> unifiedDiff(path, body, "")
        else -> body
    }
    FileDiff(path, kind, patch)
}

internal fun ConversationState.receiveCodexDiff(turnId: String?, raw: String?): ConversationState {
    val user = items.lastOrNull { it is TimelineItem.UserMessage } as? TimelineItem.UserMessage
    val expectedId = activeTurnId ?: user?.turnId
    if (turnId != null && expectedId != null && turnId != expectedId) return this
    val diff = raw?.takeIf { it.isNotBlank() }
    if (running) return copy(turnDiff = diff)
    if (turnId == null || user?.turnId != turnId) return this
    return copy(turnDiff = diff, items = items.withTurnEdits(splitMultiFileDiff(diff.orEmpty()), user.id, summary.cwd))
}

/** A completed turn can carry edits whose individual completion events never arrived. */
internal fun List<TimelineItem>.withFinalEdits(items: List<TimelineItem>, turnId: String?): List<TimelineItem> {
    if (items.isEmpty()) return this
    val range = resolveTurnSliceRange(this)
    val user = getOrNull(range.userIdx) as? TimelineItem.UserMessage ?: return this
    if (user.turnId != null && turnId != null && user.turnId != turnId) return this
    val indexes = indices.associateBy { this[it].id }
    val result = toMutableList()
    val extra = linkedMapOf<String, TimelineItem>()
    for (item in items) {
        if (item.id.isBlank()) continue
        val index = indexes[item.id]
        if (index != null && index < range.startIdx) continue
        val old = index?.let { result[it] } ?: extra[item.id]
        val merged = item.preserveToolDetails(old, preserveStatus = true)
        val receipt = if (merged is TimelineItem.ToolCall) merged.confirmedEdit() else merged
        // A command can be present only in the terminal turn payload after reconnect.
        if (receipt is TimelineItem.FileEdit) {
            if (receipt.status != ItemStatus.COMPLETED || receipt.changes.isEmpty()) continue
        } else if (receipt.shellCommandInput() == null || old is TimelineItem.FileEdit) continue
        if (index == null) extra[item.id] = receipt
        else if (old is TimelineItem.FileEdit || old is TimelineItem.ToolCall || old is TimelineItem.CommandRun) result[index] = receipt
    }
    val reply = result.indexOfLast { it is TimelineItem.AgentMessage }
    result.addAll(if (reply >= range.startIdx) reply else size, extra.values)
    return result
}

internal fun missingClaudeEdit(id: String, status: ItemStatus, message: JSONObject, result: JSONObject, single: Boolean): TimelineItem.FileEdit? {
    if (status != ItemStatus.COMPLETED || id.isBlank() || id == "null") return null
    val edit = TimelineItem.FileEdit(id, emptyList(), ItemStatus.RUNNING).claudeResult(status, message, result, single)
    return edit.takeIf { it.changes.any { file -> file.diff.contains("\n@@ ") } }
}

/** The SDK reports the applied hunks with the result, including repeated replacements and notebook edits. */
internal fun TimelineItem.FileEdit.claudeResult(
    status: ItemStatus, message: JSONObject, result: JSONObject, singleResult: Boolean,
): TimelineItem.FileEdit {
    if (this.status == ItemStatus.DECLINED) return this
    val finished = copy(status = status)
    if (status != ItemStatus.COMPLETED) return finished
    val details = result.obj("tool_use_result") ?: result.obj("toolUseResult")
        ?: if (singleResult) message.obj("tool_use_result") ?: message.obj("toolUseResult") else null
    if (details == null) return finished
    if (details.optBoolean("staged", false)) {
        return finished.copy(changes = changes.map { it.copy(diff = "") })
    }
    val path = details.str("filePath") ?: details.str("file_path") ?: details.str("notebook_path") ?: changes.firstOrNull()?.path
    if (path.isNullOrBlank()) return finished
    val hunks = details.arr("structuredPatch").objects()
    val diff = if (hunks.isNotEmpty()) buildString {
        append("--- a/$path\n+++ b/$path\n")
        for (h in hunks) {
            val lines = h.arr("lines").strings()
            if (lines.isEmpty() || !h.has("oldStart") || !h.has("newStart")) return finished
            append("@@ -${h.optInt("oldStart")},${h.optInt("oldLines")} +${h.optInt("newStart")},${h.optInt("newLines")} @@\n")
            for (line in lines) append(line).append('\n')
        }
    } else if (details.str("type") == "create" && details.isNull("originalFile") && details.opt("content") is String) {
        unifiedDiff(path, "", details.getString("content"))
    } else if (details.opt("originalFile") is String && details.opt("content") is String) {
        unifiedDiff(path, details.getString("originalFile"), details.getString("content"))
    } else if (details.has("old_source") || details.has("new_source")) {
        unifiedDiff(path, details.str("old_source").orEmpty(), details.str("new_source").orEmpty())
    } else if (details.opt("original_file") is String && details.opt("updated_file") is String) {
        unifiedDiff(path, details.getString("original_file"), details.getString("updated_file"))
    } else if (details.str("type") == "update" && changes.isNotEmpty()) {
        return finished.copy(changes = changes.map { it.copy(path = path, kind = "update") })
    } else return finished
    val editMode = details.str("edit_mode")?.lowercase()
    val kind = when {
        editMode == "delete" -> "delete"
        editMode == "insert" || details.str("type") == "create" || hunks.singleOrNull()?.optInt("oldStart") == 0 -> "add"
        else -> "update"
    }
    return finished.copy(changes = listOf(FileDiff(path, kind, diff)))
}

private val shellTools = setOf(
    "exec_command", "exec", "bash", "shell", "write_stdin", "apply_patch", "galiais_file_edit",
    "galiais_file_create", GALIAIS_CTL_TOOL,
)

private fun TimelineItem.shellCommandInput(): String? = when (this) {
    is TimelineItem.CommandRun -> if (status == ItemStatus.COMPLETED && (exitCode ?: 0) == 0)
        normalizeCodexPath(cwd.orEmpty()) + "\n" + command else null
    is TimelineItem.ToolCall -> input.takeIf {
        status == ItemStatus.COMPLETED && kind !in setOf("delegation", "delegationSteer", "automation", "automationSteer") &&
            name.substringAfterLast("__").substringAfterLast('.').lowercase() in shellTools && successfulToolResult()
    }
    else -> null
}

/** Match only a complete path component in a successful command, never a tool output or a user message. */
internal fun completedShellProjects(items: List<TimelineItem>, projects: List<String>): List<String>? {
    val commands = items.mapNotNull { item ->
        if (item is TimelineItem.FileEdit && item.status == ItemStatus.COMPLETED && item.id.startsWith("shell-step-"))
            item.changes.joinToString("\n") { it.path }
        else item.shellCommandInput()
    }
    if (commands.isEmpty()) return null
    return projects.filter { project ->
        val segment = Regex("""(?:^|[/\s'":=])${Regex.escape(project)}(?=$|[/\s'";&|])""")
        commands.any { segment.containsMatchIn(it) }
    }
}

/** 在对应命令节点之后内联插入本步捕获的文件变更（实时显示 `+N -M`，同时避开已由原生编辑工具展示的同内容变更）。 */
internal fun List<TimelineItem>.insertShellStepEdit(
    anchorId: String,
    changes: List<FileDiff>,
    userId: String?,
    cwd: String?,
): List<TimelineItem> {
    if (anchorId.isBlank() || changes.isEmpty()) return this
    val range = resolveTurnSliceRange(this, userId)
    val user = getOrNull(range.userIdx) as? TimelineItem.UserMessage
    if (userId != null && user?.id != userId) return this
    val prefix = cwd?.trimEnd('/')?.plus("/")
    fun local(path: String) = normalizeCodexPath(path).removePrefix(prefix ?: "").removePrefix("./")
    fun diffFingerprint(diff: String): String =
        diff.lineSequence()
            .filter { (it.startsWith("+") && !it.startsWith("+++ ")) || (it.startsWith("-") && !it.startsWith("--- ")) }
            .joinToString("\n")
    // 跳过与本轮已存在的原生 FileEdit 完全一致的路径+变更内容，防止原生 apply_patch/Edit 后紧跟非只读命令时重复显示。
    val nativeByPath = mutableMapOf<String, MutableSet<String>>()
    val nativePaths = mutableMapOf<String, String>()
    for (i in range.startIdx until range.endExclusive) {
        val item = this[i]
        if (item !is TimelineItem.FileEdit || item.status != ItemStatus.COMPLETED) continue
        if (item.id.startsWith("turn-diff-") || item.id.startsWith("shell-step-")) continue
        for (file in item.changes) {
            if (file.worktree || file.path.isBlank()) continue
            nativePaths[local(file.path)] = file.path
            nativeByPath.getOrPut(local(file.path)) { hashSetOf() } += diffFingerprint(file.diff)
        }
    }
    val filtered = changes.mapNotNull { file ->
        val name = local(file.path)
        if (name.isBlank() || diffFingerprint(file.diff) in nativeByPath[name].orEmpty()) null
        else nativePaths[name]?.let { file.copy(path = it) } ?: file
    }
    if (filtered.isEmpty()) return this
    val stepId = "shell-step-$anchorId"
    val out = toMutableList()
    val existingIdx = (range.startIdx until range.endExclusive).firstOrNull { out[it].id == stepId }
    if (existingIdx != null) {
        val prev = out[existingIdx] as? TimelineItem.FileEdit ?: return this
        val byPath = linkedMapOf<String, FileDiff>()
        prev.changes.forEach { byPath[local(it.path)] = it }
        filtered.forEach { byPath[local(it.path)] = it }
        out[existingIdx] = prev.copy(changes = byPath.values.toList(), status = ItemStatus.COMPLETED)
        return out
    }
    val anchorIdx = (range.startIdx until range.endExclusive).indexOfLast { out[it].id == anchorId }
        .let { if (it >= 0) range.startIdx + it else -1 }
    val insertAt = if (anchorIdx >= 0) anchorIdx + 1 else {
        (range.startIdx until range.endExclusive).firstOrNull {
            val item = out[it]
            item is TimelineItem.AgentMessage && item.phase == "final_answer"
        } ?: range.endExclusive
    }
    out.add(insertAt, TimelineItem.FileEdit(stepId, filtered, ItemStatus.COMPLETED))
    return out
}

/** Shell writes have no file event. Compare only the same local project and only for an unambiguous turn. */
internal class ShellTurnEdits(
    private val repo: ConversationRepository,
    private val incrementalDebounceMs: Long = 350L,
    private val incrementalMaxWaitMs: Long = 1_200L,
) {
    private class Start(val cwd: String, val env: String, val baseline: Deferred<JSONObject?>) {
        var incrementalTimer: Job? = null
        var incrementalActive: Job? = null
        var pendingAnchorId: String? = null
        var firstPendingAtMs: Long = 0L

        fun cancelIncremental() {
            incrementalTimer?.cancel()
            incrementalTimer = null
            pendingAnchorId = null
            firstPendingAtMs = 0L
        }
    }

    private val starts = mutableMapOf<ConversationKey, Start>()

    fun clear(key: ConversationKey) {
        starts.remove(key)?.cancelIncremental()
    }

    fun reset() {
        starts.values.forEach { it.cancelIncremental() }
        starts.clear()
    }

    // Collect in parallel with attach. Never let a cancelled or unavailable Git probe cancel a send.
    suspend fun beforeDispatch(key: ConversationKey) {
        starts[key]?.baseline?.await()
    }

    private fun normalizeCwd(raw: String?): String? =
        raw?.let(::normalizeCodexPath)?.trimEnd('/')?.takeIf { it.startsWith('/') }

    private fun overlaps(a: String?, b: String): Boolean {
        val dir = normalizeCwd(a) ?: return false
        return dir == b || dir.startsWith("$b/") || b.startsWith("$dir/")
    }

    private fun isShared(key: ConversationKey, cwd: String): Boolean =
        repo.conversations.value.any { (k, v) ->
            k != key && v.running && v.desktop == null && overlaps(v.summary.cwd, cwd)
        }

    private suspend fun request(
        cwd: String,
        before: JSONObject? = null,
        projects: List<String>? = null,
        incremental: Boolean = false,
    ) = try {
        val params = jsonOf(
            "cwd" to cwd, "before" to before, "capture" to (before == null),
            "projects" to projects?.let { JSONArray(it) }, "discard" to (before != null && projects == null && !incremental),
        )
        if (incremental) params.put("incremental", true)
        repo.runtime.hubRequest("git/turnFiles", params, 5_000)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null // Git is optional, and the Hub may be offline.
    }

    /** 命令在运行中成功完成时，节流探查本步增量文件差异并即时插到对应命令下方展示。 */
    fun onCommandCompleted(key: ConversationKey, item: TimelineItem, readOnlyCommand: Boolean = false) {
        if (readOnlyCommand || item.id.isBlank()) return
        if (item.shellCommandInput() == null) return
        val start = starts[key] ?: return
        val state = repo.state(key) ?: return
        if (!state.running || state.desktop != null || !repo.runtime.hubAvailable) return
        if (normalizeCwd(state.summary.cwd) != start.cwd || repo.orchestrationEnv != start.env || isShared(key, start.cwd)) return
        val now = System.currentTimeMillis()
        start.pendingAnchorId = item.id
        if (start.firstPendingAtMs == 0L) start.firstPendingAtMs = now
        val remainingCap = (incrementalMaxWaitMs - (now - start.firstPendingAtMs)).coerceAtLeast(0L)
        val waitMs = minOf(incrementalDebounceMs, remainingCap)
        start.incrementalTimer?.cancel()
        start.incrementalTimer = repo.scope.launch {
            if (waitMs > 0L) delay(waitMs)
            val anchorId = start.pendingAnchorId ?: return@launch
            start.pendingAnchorId = null
            start.firstPendingAtMs = 0L
            start.incrementalActive?.join()
            if (starts[key] !== start) return@launch
            val job = repo.scope.launch { probeIncremental(key, start, anchorId) }
            start.incrementalActive = job
            job.join()
            if (start.incrementalActive === job) start.incrementalActive = null
        }
    }

    private suspend fun probeIncremental(key: ConversationKey, start: Start, anchorId: String) {
        val cwd = start.cwd
        val before = start.baseline.await() ?: return
        if (starts[key] !== start || repo.orchestrationEnv != start.env || !before.has("token")) return
        val live = repo.state(key) ?: return
        if (!live.running || live.desktop != null || isShared(key, cwd) || normalizeCwd(live.summary.cwd) != cwd) return
        val range = resolveTurnSliceRange(live.items)
        val user = live.items.getOrNull(range.userIdx) as? TimelineItem.UserMessage ?: return
        val actions = live.items.subList(range.startIdx, range.endExclusive)
        val projects = completedShellProjects(actions, before.arr("projects").strings()) ?: return
        val raw = request(cwd, before, projects, incremental = true)?.str("diff")?.takeIf { it.isNotBlank() } ?: return
        val changes = withContext(Dispatchers.Default) { splitMultiFileDiff(raw) }
        if (changes.isEmpty()) return
        val current = repo.state(key) ?: return
        if (starts[key] !== start || !current.running || current.desktop != null || isShared(key, cwd) ||
            normalizeCwd(current.summary.cwd) != cwd || repo.orchestrationEnv != start.env ||
            current.items.lastOrNull { it is TimelineItem.UserMessage }?.id != user.id) return
        val updated = current.items.insertShellStepEdit(anchorId, changes, user.id, cwd)
        if (updated !== current.items) repo.update(key) { it.copy(items = updated) }
    }

    fun transition(key: ConversationKey, state: ConversationState, restoring: Boolean) {
        val start = starts.remove(key)
        start?.cancelIncremental()
        val cwd = normalizeCwd(state.summary.cwd) ?: return
        if (state.desktop != null || !repo.runtime.hubAvailable) return
        if (state.running) {
            val conflicts = starts.filterValues { overlaps(it.cwd, cwd) }.keys
            conflicts.forEach(::clear)
            if (conflicts.isNotEmpty() || restoring || !(key.engine.isCodexFamily || key.engine.isClaudeFamily)) return
            if (isShared(key, cwd)) return
            starts[key] = Start(cwd, repo.orchestrationEnv, repo.scope.async { request(cwd) })
            return
        }
        if (start == null || restoring || start.cwd != cwd || repo.orchestrationEnv != start.env) return
        val range = resolveTurnSliceRange(state.items)
        val user = state.items.getOrNull(range.userIdx) as? TimelineItem.UserMessage ?: return
        val actions = state.items.subList(range.startIdx, range.endExclusive)
        starts[key] = start
        repo.scope.launch {
            try {
                settle(key, start, user, actions)
            } finally {
                if (starts[key] === start) starts.remove(key)
            }
        }
    }

    private suspend fun settle(
        key: ConversationKey,
        start: Start,
        user: TimelineItem.UserMessage,
        actions: List<TimelineItem>,
    ) {
        val cwd = start.cwd
        start.cancelIncremental()
        withTimeoutOrNull(1_500L) { start.incrementalActive?.join() }
        val before = start.baseline.await() ?: return
        if (repo.orchestrationEnv != start.env || before.length() == 0) return
        val latestActions = repo.state(key)?.let { cur ->
            val range = resolveTurnSliceRange(cur.items, user.id)
            if (cur.items.getOrNull(range.userIdx)?.id == user.id) cur.items.subList(range.startIdx, range.endExclusive) else null
        } ?: actions
        val projects = completedShellProjects(latestActions, before.arr("projects").strings())
        if (projects == null && !before.has("token")) return
        val raw = request(cwd, before, projects)?.str("diff")?.takeIf { projects != null && it.isNotBlank() } ?: return
        val changes = withContext(Dispatchers.Default) { splitMultiFileDiff(raw).map { it.copy(worktree = true) } }
        val current = repo.state(key) ?: return
        if (starts[key] !== start || isShared(key, cwd) || current.running || current.desktop != null ||
            normalizeCwd(current.summary.cwd) != cwd || repo.orchestrationEnv != start.env ||
            current.items.lastOrNull { it is TimelineItem.UserMessage }?.id != user.id) return
        val items = current.items.withTurnEdits(changes, user.id, cwd)
        if (items !== current.items) repo.update(key) { it.copy(items = items) }
    }
}
