package com.galiais.agent.engine

import kotlinx.coroutines.*
import org.json.JSONObject

/** Put the turn's patch before its reply. A native file item already contains that file's edits. */
internal fun List<TimelineItem>.withTurnEdits(
    changes: List<FileDiff>, userId: String?, cwd: String?, fallbackOnly: Boolean = false,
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
        if (item is TimelineItem.AgentMessage) insertAt = i
        if (item !is TimelineItem.FileEdit || item.status != ItemStatus.COMPLETED) continue
        if (item.id == id) oldIndex = i
        for (file in item.changes) {
            if (fallbackOnly && file.path.isNotBlank()) return this
            val supplement = missing.remove(local(file.path)) ?: continue
            if (file.diff.isBlank() && supplement.diff.isNotBlank()) {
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

/** The SDK reports the applied hunks with the result, including repeated replacements. */
internal fun TimelineItem.FileEdit.claudeResult(
    status: ItemStatus, message: JSONObject, result: JSONObject, singleResult: Boolean,
): TimelineItem.FileEdit {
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
    } else if (details.opt("originalFile") is String && details.opt("content") is String) {
        unifiedDiff(path, details.getString("originalFile"), details.getString("content"))
    } else return finished
    val kind = if (details.str("type") == "create" || hunks.singleOrNull()?.optInt("oldStart") == 0) "add" else "update"
    return finished.copy(changes = listOf(FileDiff(path, kind, diff)))
}

/** Shell writes have no file event. Compare only the same local project and only for an unambiguous turn. */
internal class ShellTurnEdits(private val repo: ConversationRepository) {
    private data class Start(val cwd: String, val env: String, val baseline: Deferred<JSONObject?>)
    private val starts = mutableMapOf<ConversationKey, Start>()

    fun clear(key: ConversationKey) { starts.remove(key)?.baseline?.cancel() }

    private suspend fun request(cwd: String, before: JSONObject? = null) = try {
        repo.runtime.hubRequest("git/turnFiles", jsonOf("cwd" to cwd, "before" to before), 5_000)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null // Git is optional, and the Hub may be offline.
    }

    fun transition(key: ConversationKey, state: ConversationState, restoring: Boolean) {
        val start = starts.remove(key)
        val cwd = state.summary.cwd ?: return
        if (state.desktop != null || !repo.runtime.hubAvailable || !cwd.startsWith('/')) return
        fun overlaps(dir: String?) = dir != null &&
            (dir == cwd || dir.startsWith("$cwd/") || cwd.startsWith("$dir/"))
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
        if (state.items.subList(range.startIdx, range.endExclusive).none {
            (it is TimelineItem.CommandRun && it.status == ItemStatus.COMPLETED) ||
                (it is TimelineItem.ToolCall && it.status == ItemStatus.COMPLETED &&
                    it.name.substringAfterLast('.') in setOf("exec_command", "exec", "apply_patch", "galiais_file_edit"))
        }) return
        repo.scope.launch {
            val before = start.baseline.await() ?: return@launch
            if (repo.orchestrationEnv != start.env) return@launch
            val raw = request(cwd, before)?.str("diff")?.takeIf { it.isNotBlank() } ?: return@launch
            val changes = withContext(Dispatchers.Default) { splitMultiFileDiff(raw) }
            val current = repo.state(key) ?: return@launch
            if (shared() || current.running || current.desktop != null || current.summary.cwd != cwd || repo.orchestrationEnv != start.env ||
                current.items.lastOrNull { it is TimelineItem.UserMessage }?.id != user.id) return@launch
            val items = current.items.withTurnEdits(changes, user.id, cwd)
            if (items !== current.items) repo.update(key) { it.copy(items = items) }
        }
    }
}
