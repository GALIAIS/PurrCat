package com.galiais.agent.engine

/**
 * 会话删除在途态与短期墓碑守卫：
 * - 在乐观秒删与后端 IPC 落盘期间保留 `prevState` 快照，供引擎层（如 Claude `session/delete`）读取原始 `cwd` 与 `desktop`；
 * - 在删除进行中及完成后短期墓碑窗口（默认 15s）内，拦截在途流式残片、关闭事件回执、后台快照预热及并发 `refresh()` 将已删会话闪回列表；
 * - 显式新建、恢复归档或复用同 Key 会话时立即清除墓碑。
 */
internal class ConversationDeleteTombstoneTracker(
    private val ttlMs: Long = 15_000L,
) {
    private val inFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<ConversationKey>()
    private val snapshots = java.util.concurrent.ConcurrentHashMap<ConversationKey, ConversationState>()
    private val tombstoneUntilMs = java.util.concurrent.ConcurrentHashMap<ConversationKey, Long>()

    fun beginDelete(
        key: ConversationKey,
        prevState: ConversationState?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (prevState != null) snapshots[key] = prevState
        inFlight.add(key)
        markTombstone(key, nowMs)
    }

    fun markTombstone(key: ConversationKey, nowMs: Long = System.currentTimeMillis()) {
        pruneExpired(nowMs)
        tombstoneUntilMs[key] = nowMs + ttlMs
    }

    fun finishDelete(key: ConversationKey) {
        inFlight.remove(key)
        snapshots.remove(key)
    }

    fun rollbackDelete(key: ConversationKey) {
        inFlight.remove(key)
        snapshots.remove(key)
        tombstoneUntilMs.remove(key)
    }

    fun clear(key: ConversationKey) {
        inFlight.remove(key)
        snapshots.remove(key)
        tombstoneUntilMs.remove(key)
    }

    fun isInFlight(key: ConversationKey): Boolean = key in inFlight

    fun snapshot(key: ConversationKey): ConversationState? = snapshots[key]

    fun isBlocked(key: ConversationKey, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (key in inFlight) return true
        val until = tombstoneUntilMs[key] ?: return false
        if (nowMs <= until) return true
        tombstoneUntilMs.remove(key, until)
        return false
    }

    private fun pruneExpired(nowMs: Long) {
        if (tombstoneUntilMs.size < 64) return
        val it = tombstoneUntilMs.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs > e.value && e.key !in inFlight) it.remove()
        }
    }
}
