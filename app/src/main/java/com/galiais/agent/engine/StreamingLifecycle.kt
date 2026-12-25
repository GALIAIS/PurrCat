package com.galiais.agent.engine

import com.galiais.agent.newId
import org.json.JSONObject

internal fun codexHistoryItemIsStreaming(turnStatus: String, item: JSONObject, lastItem: Boolean): Boolean =
    turnStatus == "inProgress" && lastItem && item.isNull("completedAtMs") &&
        item.optString("status") !in setOf("completed", "failed", "interrupted") &&
        item.optString("type") in setOf("agentMessage", "reasoning", "plan")

/** A completed block may receive trailing text, but must never become live again. */
internal fun TimelineItem.appendStreamingText(delta: String, summaryIndex: Int? = null): TimelineItem = when (this) {
    is TimelineItem.UserMessage -> copy(text = text + delta)
    is TimelineItem.AgentMessage -> if (turnBoundaryReached) this else {
        val raw = text + delta
        val cleaned = stripSyntheticAssistantTurnBleed(raw)
        copy(text = cleaned, turnBoundaryReached = cleaned.length < raw.length)
    }
    is TimelineItem.Reasoning -> if (summaryIndex != null) {
        val parts = summaryParts.orEmpty()
        copy(summaryParts = parts + (summaryIndex to (parts[summaryIndex].orEmpty() + delta)))
    } else copy(text = text + if (text.endsWith("\n\n")) delta.trimStart('\n') else delta)
    else -> this
}

internal fun TimelineItem.finishStreaming(endedAt: Long): TimelineItem = when {
    this is TimelineItem.AgentMessage && streaming -> copy(streaming = false, timestampMs = timestampMs ?: endedAt)
    this is TimelineItem.Reasoning && streaming -> copy(streaming = false, completedAtMs = completedAtMs ?: endedAt)
    this is TimelineItem.Plan && streaming -> copy(streaming = false)
    else -> this
}

/** Both native protocols close one turn. Codex file previews need a confirmed receipt or patch. */
internal fun ConversationState.settleNativeTurn(
    durationMs: Long?,
    failed: Boolean,
    endedAt: Long = System.currentTimeMillis(),
    turnId: String? = null,
    finalEdits: List<TimelineItem> = emptyList(),
    patch: String? = null,
): ConversationState {
    val codex = summary.key.engine.isCodexFamily
    val duration = durationMs ?: turnStartedAt?.let { (endedAt - it).coerceAtLeast(0L) }
    val source = items.withFinalEdits(finalEdits, turnId)
    val userIndex = source.indexOfLast { it is TimelineItem.UserMessage }
    val user = source.getOrNull(userIndex) as? TimelineItem.UserMessage
    val durations = if (duration == null || (user == null && turnId == null)) turnDurations else buildMap {
        putAll(turnDurations)
        if (turnId != null) put(turnId, duration)
        if (user != null) put(user.id, duration)
    }
    val status = if (failed) ItemStatus.FAILED else ItemStatus.COMPLETED
    val closed = source.mapIndexedNotNull { index, item ->
        when {
            index == userIndex && user != null && duration != null -> user.copy(durationMs = duration)
            item is TimelineItem.ToolCall && item.status == ItemStatus.RUNNING -> item.copy(status = status)
            !codex && item is TimelineItem.CommandRun && item.status == ItemStatus.RUNNING -> item.copy(status = status)
            !codex && item is TimelineItem.FileEdit && item.status == ItemStatus.RUNNING -> item.copy(status = status)
            codex && item is TimelineItem.Plan -> item.copy(
                streaming = false, title = extractPlanTitle(item.text, item.filePath),
                status = if (item.requestFeedback) ItemStatus.RUNNING else ItemStatus.COMPLETED,
            )
            codex && item is TimelineItem.Reasoning && index > userIndex && item.summaryText.isBlank() && item.text.isBlank() -> null
            !codex && item is TimelineItem.Reasoning && item.completedAtMs == null -> item.copy(streaming = false, completedAtMs = endedAt)
            else -> item.finishStreaming(endedAt)
        }
    }
    val normalized = normalizeSoftErrorTimelineItems(deduplicateTurnReasoningAndReplies(closed))
    return copy(
        running = false, activeTurnId = null, turnStartedAt = null, focusText = null,
        claudeBackgroundedToolIds = emptySet(), turnDurations = durations,
        items = if (patch.isNullOrBlank()) normalized else normalized.withTurnEdits(splitMultiFileDiff(patch), user?.id, summary.cwd),
    )
}

/** Anthropic indices are scoped to a message; a tool block also ends preceding text. */
internal fun claudeStreamBoundaryMatches(
    itemId: String,
    messageId: String,
    eventType: String,
    index: Int,
    streamIndexResolver: ((String) -> Int?)? = null,
): Boolean {
    val prefix = "$messageId:"
    if (!itemId.startsWith(prefix)) return false
    if (eventType == "message_stop") return true
    val blockIndex = streamIndexResolver?.invoke(itemId)
        ?: itemId.removePrefix(prefix).toIntOrNull()
        ?: return false
    return when (eventType) {
        "content_block_start" -> blockIndex < index
        "content_block_stop" -> blockIndex == index
        else -> false
    }
}

/**
 * 对齐 Claude Code 拆分 `assistant` 帧与流式 `stream_event` 的块 ID 分配器：
 * Claude SDK 会将同一条 API 响应（相同 `message.id`）中的 `[thinking, tool_use, text]`
 * 拆分为多条各自只有一个元素的 `assistant` 信封（`content[0]` 的数组下标均为 `0`）。
 * 若使用 `"$messageId:$index"`，后续 `text` 必然以 `"$messageId:0"` 覆盖并擦除前面的 `thinking`。
 *
 * 本分配器按 `(messageId, blockType)` 单调编号（`"$messageId:thinking:0"`、`"$messageId:text:0"`），
 * 使实时流式、实时落盘与历史回放三条路径生成的条目 ID 严格 1:1 对齐且永不碰撞。
 */
internal class ClaudeBlockIdTracker(private val maxTrackedMessages: Int = 128) {
    private class MessageState {
        val streamOrdinalByType = mutableMapOf<String, Int>()
        val commitOrdinalByType = mutableMapOf<String, Int>()
        val streamIndexToId = mutableMapOf<Int, String>()
        val idToStreamIndex = mutableMapOf<String, Int>()
        val uuidBlockIds = mutableMapOf<Pair<String, Int>, String>()
    }

    private val states = LinkedHashMap<String, MessageState>()

    private fun stateFor(messageId: String): MessageState {
        states[messageId]?.let { return it }
        if (states.size >= maxTrackedMessages) {
            val oldest = states.keys.firstOrNull()
            if (oldest != null) states.remove(oldest)
        }
        return MessageState().also { states[messageId] = it }
    }

    fun allocateStreamBlock(messageId: String, streamIndex: Int, blockType: String): String {
        val st = stateFor(messageId)
        st.streamIndexToId[streamIndex]?.let { return it }
        val ord = st.streamOrdinalByType[blockType] ?: 0
        st.streamOrdinalByType[blockType] = ord + 1
        val id = "$messageId:$blockType:$ord"
        st.streamIndexToId[streamIndex] = id
        st.idToStreamIndex[id] = streamIndex
        return id
    }

    fun resolveStreamBlock(messageId: String, streamIndex: Int, fallbackBlockType: String): String {
        val st = stateFor(messageId)
        st.streamIndexToId[streamIndex]?.let { return it }
        return allocateStreamBlock(messageId, streamIndex, fallbackBlockType)
    }

    fun recordToolBlock(messageId: String, streamIndex: Int, toolUseId: String) {
        if (messageId.isBlank() || toolUseId.isBlank()) return
        val st = stateFor(messageId)
        st.streamIndexToId[streamIndex] = toolUseId
        st.idToStreamIndex[toolUseId] = streamIndex
    }

    fun allocateCommittedBlock(
        messageId: String,
        msgUuid: String?,
        blockType: String,
        blockPositionInEnvelope: Int,
    ): String {
        val st = stateFor(messageId)
        val uuidKey = msgUuid?.takeIf { it.isNotBlank() }?.let { it to blockPositionInEnvelope }
        if (uuidKey != null) {
            st.uuidBlockIds[uuidKey]?.let { return it }
        }
        val ord = st.commitOrdinalByType[blockType] ?: 0
        st.commitOrdinalByType[blockType] = ord + 1
        val id = "$messageId:$blockType:$ord"
        if (uuidKey != null) st.uuidBlockIds[uuidKey] = id
        return id
    }

    fun streamIndexOf(messageId: String, itemId: String): Int? =
        states[messageId]?.idToStreamIndex?.get(itemId)

    fun streamItemIdsForMessage(messageId: String): Map<Int, String> =
        states[messageId]?.streamIndexToId?.toMap().orEmpty()

    fun dropStreamBlocksFrom(messageId: String, fromBlockIndex: Int) {
        val st = states[messageId] ?: return
        val removed = st.streamIndexToId.filterKeys { it >= fromBlockIndex }
        for ((idx, id) in removed) {
            st.streamIndexToId.remove(idx)
            st.idToStreamIndex.remove(id)
        }
        if (fromBlockIndex <= 0 && st.commitOrdinalByType.isEmpty()) {
            states.remove(messageId)
        }
    }

    fun removeMessage(messageId: String): Set<String> {
        val st = states.remove(messageId) ?: return emptySet()
        return st.streamIndexToId.values.toSet()
    }

    fun clear() {
        states.clear()
    }
}

/**
 * 从尚未闭合的流式 `input_json_delta` 片段中安全提取指定字符串字段（容错未闭合引号与常见转义），
 * 让 Claude Code 工具调用在流式参数生成阶段即可实时展示命令、文件路径或搜索词。
 */
internal fun extractPartialJsonStringField(partialJson: String, vararg keys: String): String? {
    if (partialJson.isBlank() || keys.isEmpty()) return null
    for (key in keys) {
        val needle = "\"$key\""
        var searchFrom = 0
        while (searchFrom < partialJson.length) {
            val idx = partialJson.indexOf(needle, searchFrom)
            if (idx < 0) break
            var cursor = idx + needle.length
            while (cursor < partialJson.length && partialJson[cursor].isWhitespace()) cursor++
            if (cursor >= partialJson.length || partialJson[cursor] != ':') {
                searchFrom = idx + needle.length
                continue
            }
            cursor++
            while (cursor < partialJson.length && partialJson[cursor].isWhitespace()) cursor++
            if (cursor >= partialJson.length || partialJson[cursor] != '"') {
                searchFrom = idx + needle.length
                continue
            }
            cursor++
            val sb = StringBuilder()
            var escaped = false
            while (cursor < partialJson.length && sb.length < 320) {
                val ch = partialJson[cursor++]
                if (escaped) {
                    when (ch) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"', '\\', '/' -> sb.append(ch)
                        'u' -> {
                            if (cursor + 4 <= partialJson.length) {
                                val hex = partialJson.substring(cursor, cursor + 4)
                                hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                                cursor += 4
                            } else {
                                break
                            }
                        }
                        else -> sb.append(ch)
                    }
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    break
                } else {
                    sb.append(ch)
                }
            }
            val value = sb.toString().trim()
            if (value.isNotEmpty()) return value
            searchFrom = cursor
        }
    }
    return null
}

/** ACP can echo the submitted prompt without an ID. Hold only an ambiguous prefix
 * until the stream matches the prompt, diverges, or reaches a message boundary. */
internal class AcpUserStream(private val localId: String? = null, private val prompt: String = "") {
    private var matchingEcho = prompt.isNotEmpty()
    private var matched = 0
    private var remoteId: String? = null
    private var echoId: String? = null

    fun append(id: String?, text: String, clientId: String? = null, emit: (String, String) -> Unit) {
        if (localId != null && (id == localId || clientId == localId || (id != null && id == echoId))) {
            if (id != null) echoId = id
            matchingEcho = false
            matched = 0
            return
        }
        if (id == null && matchingEcho && prompt.startsWith(text, matched)) {
            matched += text.length
            return
        }
        if (id != null && matched > 0) boundary(emit)
        val delta = prompt.substring(0, matched) + text
        matched = 0
        matchingEcho = false
        val target = id ?: remoteId ?: ("user-" + newId())
        remoteId = target
        emit(target, delta)
    }

    fun boundary(emit: (String, String) -> Unit) {
        if (matched > 0 && matched < prompt.length) emit("user-" + newId(), prompt.substring(0, matched))
        matched = 0
        matchingEcho = false
        remoteId = null
    }
}
