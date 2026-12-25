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

/** The CLI may omit a turn patch on reload. Only retain a cached patch with an exact user or turn ID. */
internal fun List<TimelineItem>.restoreTurnEdits(previous: Map<String, TimelineItem>, cwd: String?): List<TimelineItem> {
    if (previous.values.none { it is TimelineItem.FileEdit && it.id.startsWith("turn-diff-") }) return this
    val byTurn = previous.values.filterIsInstance<TimelineItem.UserMessage>()
        .filter { it.turnId != null && previous.containsKey("turn-diff-${it.id}") }.associateBy { it.turnId }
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
        val edit = old?.let { previous["turn-diff-${it.id}"] as? TimelineItem.FileEdit }
        result.addAll(if (edit == null || (old.turnId != null && user.turnId != null && old.turnId != user.turnId)) turn
            else turn.withTurnEdits(edit.changes, user.id, cwd))
    }
    return result
}

internal fun JSONObject.codexChanges() = arr("changes").objects().mapNotNull {
    val path = it.str("path")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
    val kind = it.obj("kind")?.str("type") ?: (it.opt("kind") as? String) ?: "update"
    val body = it.str("diff").orEmpty()
    val patch = when {
        body.isBlank() || body.startsWith("diff --git ") || body.startsWith("@@") || body.startsWith("--- ") -> body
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
    val extra = linkedMapOf<String, TimelineItem.FileEdit>()
    for (item in items) {
        if (item.id.isBlank()) continue
        val index = indexes[item.id]
        if (index != null && index < range.startIdx) continue
        val old = index?.let { result[it] } ?: extra[item.id]
        val merged = item.preserveToolDetails(old, preserveStatus = true)
        val edit = (if (merged is TimelineItem.ToolCall) merged.confirmedEdit() else merged) as? TimelineItem.FileEdit ?: continue
        if (edit.status != ItemStatus.COMPLETED || edit.changes.isEmpty()) continue
        if (index == null) extra[item.id] = edit
        else if (old is TimelineItem.FileEdit || old is TimelineItem.ToolCall) result[index] = edit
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

/** The SDK reports the applied hunks with the result, including repeated replacements. */
internal fun TimelineItem.FileEdit.claudeResult(
    status: ItemStatus, message: JSONObject, result: JSONObject, singleResult: Boolean,
): TimelineItem.FileEdit {
    if (this.status == ItemStatus.DECLINED) return this
    val finished = copy(status = status)
    if (status != ItemStatus.COMPLETED) return finished
    val details = result.obj("tool_use_result") ?: result.obj("toolUseResult")
        ?: if (singleResult) message.obj("tool_use_result") ?: message.obj("toolUseResult") else null
    if (details == null) return finished
    val path = details.str("filePath") ?: details.str("file_path") ?: changes.firstOrNull()?.path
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
    } else return finished
    val kind = if (details.str("type") == "create" || hunks.singleOrNull()?.optInt("oldStart") == 0) "add" else "update"
    return finished.copy(changes = listOf(FileDiff(path, kind, diff)))
}

/** Match only a complete path component in a successful command, never a tool output or a user message. */
internal fun completedShellProjects(items: List<TimelineItem>, projects: List<String>): List<String>? {
    val commands = items.mapNotNull { item ->
        when (item) {
            is TimelineItem.CommandRun -> if (item.status == ItemStatus.COMPLETED && (item.exitCode ?: 0) == 0)
                item.cwd.orEmpty() + "\n" + item.command else null
            is TimelineItem.ToolCall -> item.input.takeIf {
                item.status == ItemStatus.COMPLETED && item.name.substringAfterLast("__").substringAfterLast('.').lowercase() in
                    setOf("exec_command", "exec", "bash", "shell", "apply_patch", "galiais_file_edit", "galiais_file_create") && item.successfulToolResult()
            }
            else -> null
        }
    }
    if (commands.isEmpty()) return null
    return projects.filter { project ->
        val segment = Regex("""(?:^|[/\s'":=])${Regex.escape(project)}(?=$|[/\s'";&|])""")
        commands.any { segment.containsMatchIn(it) }
    }
}

/** Shell writes have no file event. Compare only the same local project and only for an unambiguous turn. */
internal class ShellTurnEdits(private val repo: ConversationRepository) {
    private data class Start(val cwd: String, val env: String, val baseline: Deferred<JSONObject?>)
    private val starts = mutableMapOf<ConversationKey, Start>()

    fun clear(key: ConversationKey) { starts.remove(key) }
    fun reset() = starts.clear()

    // Collect in parallel with attach. Never let a cancelled or unavailable Git probe cancel a send.
    suspend fun beforeDispatch(key: ConversationKey) {
        starts[key]?.baseline?.await()
    }

    private suspend fun request(cwd: String, before: JSONObject? = null, projects: List<String>? = null) = try {
        repo.runtime.hubRequest("git/turnFiles", jsonOf(
            "cwd" to cwd, "before" to before, "capture" to (before == null),
            "projects" to projects?.let { JSONArray(it) }, "discard" to (before != null && projects == null),
        ), 5_000)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null // Git is optional, and the Hub may be offline.
    }

    fun transition(key: ConversationKey, state: ConversationState, restoring: Boolean) {
        val start = starts.remove(key)
        val cwd = state.summary.cwd?.trimEnd('/') ?: return
        if (state.desktop != null || !repo.runtime.hubAvailable || !cwd.startsWith('/')) return
        fun overlaps(dir: String?) = dir != null &&
            (dir.trimEnd('/') == cwd || dir.startsWith("$cwd/") || cwd.startsWith("${dir.trimEnd('/')}/"))
        fun shared() = repo.conversations.value.any { (k, v) ->
            k != key && v.running && v.desktop == null && overlaps(v.summary.cwd)
        }
        if (state.running) {
            val conflicts = starts.filterValues { overlaps(it.cwd) }.keys
            conflicts.forEach(::clear)
            if (conflicts.isNotEmpty() || restoring || !(key.engine.isCodexFamily || key.engine.isClaudeFamily)) return
            if (shared()) return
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
                settle(key, start, user, actions, ::shared)
            } finally {
                if (starts[key] === start) starts.remove(key)
            }
        }
    }

    private suspend fun settle(key: ConversationKey, start: Start, user: TimelineItem.UserMessage,
                               actions: List<TimelineItem>, shared: () -> Boolean) {
        val cwd = start.cwd
        val before = start.baseline.await() ?: return
        if (repo.orchestrationEnv != start.env || before.length() == 0) return
        val projects = completedShellProjects(actions, before.arr("projects").strings())
        if (projects == null && !before.has("token")) return
        val raw = request(cwd, before, projects)?.str("diff")?.takeIf { projects != null && it.isNotBlank() } ?: return
        val changes = withContext(Dispatchers.Default) { splitMultiFileDiff(raw).map { it.copy(worktree = true) } }
        val current = repo.state(key) ?: return
        if (starts[key] !== start || shared() || current.running || current.desktop != null ||
            current.summary.cwd?.trimEnd('/') != cwd || repo.orchestrationEnv != start.env ||
            current.items.lastOrNull { it is TimelineItem.UserMessage }?.id != user.id) return
        val items = current.items.withTurnEdits(changes, user.id, cwd)
        if (items !== current.items) repo.update(key) { it.copy(items = items) }
    }
}
