package com.galiais.agent.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main-scope buffer. Structural events flush queued text before changing the timeline. */
internal class ConversationStreamBuffer(
    private val scope: CoroutineScope,
    private val blocked: (ConversationKey) -> Boolean,
    private val publish: (ConversationKey, (ConversationState) -> ConversationState) -> Unit,
) {
    private enum class StreamDeltaKind { USER_TEXT, AGENT_TEXT, REASONING_TEXT, REASONING_PART, PLAN_TEXT, COMMAND_OUTPUT }
    private data class StreamDeltaBucket(
        val itemId: String,
        val kind: StreamDeltaKind,
        val summaryIndex: Int = 0,
        val buffer: StringBuilder = StringBuilder(),
        val beforeItemId: String? = null,
        val create: () -> TimelineItem?,
    )
    private val pendingDeltas = linkedMapOf<ConversationKey, LinkedHashMap<String, StreamDeltaBucket>>()
    private var deltaFlushJob: Job? = null
    private val lastFlushAtMs = hashMapOf<ConversationKey, Long>()

    // Flush the first chunk after an idle interval immediately, then coalesce up to 50 ms.
    fun clear(key: ConversationKey) {
        pendingDeltas.remove(key)
        lastFlushAtMs.remove(key)
    }

    fun drain() {
        deltaFlushJob?.cancel()
        flushAllStreamingDeltas()
    }

    fun appendStreamingDelta(
        key: ConversationKey,
        itemId: String,
        delta: String,
        kind: String,
        summaryIndex: Int = 0,
        beforeItemId: String? = null,
        create: () -> TimelineItem?,
    ) {
        if (delta.isEmpty() || blocked(key)) return
        val mappedKind = when (kind) {
            "user" -> StreamDeltaKind.USER_TEXT
            "agent" -> StreamDeltaKind.AGENT_TEXT
            "reasoning" -> StreamDeltaKind.REASONING_TEXT
            "reasoning_part" -> StreamDeltaKind.REASONING_PART
            "plan" -> StreamDeltaKind.PLAN_TEXT
            "command_output" -> StreamDeltaKind.COMMAND_OUTPUT
            else -> return
        }
        val byItem = pendingDeltas.getOrPut(key) { linkedMapOf() }
        val bucketKey = if (mappedKind == StreamDeltaKind.REASONING_PART) "$itemId#$summaryIndex" else "$itemId:${mappedKind.ordinal}"
        val isNewBucket = !byItem.containsKey(bucketKey)
        val bucket = byItem.getOrPut(bucketKey) { StreamDeltaBucket(itemId, mappedKind, summaryIndex, StringBuilder(), beforeItemId, create) }
        bucket.buffer.append(delta)
        val now = System.currentTimeMillis()
        val lastFlush = lastFlushAtMs[key] ?: 0L
        // 首字直通（静默超过 80ms 且刚开启新缓冲）或单次缓冲超过 2KB 时立即提交，其余按 50ms（~20fps）合批，避免流式高频重组拖慢滑入与滚动
        if (bucket.buffer.length >= 2048 || (isNewBucket && (now - lastFlush) >= 80L)) {
            flushStreamingDeltas(key)
            return
        }
        if (deltaFlushJob?.isActive != true) {
            deltaFlushJob = scope.launch {
                delay(50L)
                flushAllStreamingDeltas()
            }
        }
    }

    fun flushAllStreamingDeltas() {
        if (pendingDeltas.isEmpty()) return
        val keys = pendingDeltas.keys.toList()
        for (k in keys) flushStreamingDeltas(k)
    }

    fun flushStreamingDeltas(key: ConversationKey) {
        if (blocked(key)) {
            pendingDeltas.remove(key)
            return
        }
        val buckets = pendingDeltas.remove(key) ?: return
        if (buckets.isEmpty()) return
        lastFlushAtMs[key] = System.currentTimeMillis()
        publish(key) { state -> merge(state, buckets.values) }
    }

    private fun merge(existing: ConversationState, buckets: Collection<StreamDeltaBucket>): ConversationState {
        val items = existing.items.toMutableList()
        var changed = false
        for (b in buckets) {
            val chunk = b.buffer.toString()
            if (chunk.isEmpty()) continue
            // 活跃流式条目几乎总是位于列表尾部，逆序查找将长会话 O(N) 扫描降为 O(1)
            val idx = items.indexOfLast { it.id == b.itemId }
            val base = if (idx >= 0) items[idx] else (b.create() ?: continue)
            val next = when (b.kind) {
                StreamDeltaKind.AGENT_TEXT, StreamDeltaKind.USER_TEXT, StreamDeltaKind.REASONING_TEXT -> base.appendStreamingText(chunk)
                StreamDeltaKind.REASONING_PART -> base.appendStreamingText(chunk, b.summaryIndex)
                StreamDeltaKind.PLAN_TEXT -> if (base is TimelineItem.Plan) {
                    val nextText = base.text + chunk
                    base.copy(text = nextText, title = extractPlanTitle(nextText, base.filePath))
                } else base
                StreamDeltaKind.COMMAND_OUTPUT -> if (base is TimelineItem.CommandRun) base.copy(output = (base.output + chunk).takeLast(200_000)) else base
            }
            val settled = if (existing.running) next else next.finishStreaming(System.currentTimeMillis())
            if (idx >= 0) {
                items[idx] = settled
            } else {
                val boundaryIdx = b.beforeItemId?.let { target -> items.indexOfLast { it.id == target } } ?: -1
                if (boundaryIdx >= 0) items.add(boundaryIdx, settled) else items.add(settled)
            }
            changed = true
        }
        return if (changed) existing.copy(items = items) else existing
    }
}
