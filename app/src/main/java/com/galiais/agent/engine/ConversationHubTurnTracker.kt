package com.galiais.agent.engine

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

internal class HubTurnTracker {
    private val waiters = ConcurrentHashMap<ConversationKey, CompletableDeferred<HubTurnOutcome>>()
    private val acceptedMessageIds = ConcurrentHashMap<ConversationKey, String>()
    private val activeTurnIds = ConcurrentHashMap<ConversationKey, String>()
    private val openTurnIds = HashMap<ConversationKey, LinkedHashSet<String>>()
    private val turnUserMessageIds = HashMap<Pair<ConversationKey, String>, String>()
    private val turnStartedAtMs = HashMap<Pair<ConversationKey, String>, Long>()
    private val pendingSteerUserIds = HashMap<ConversationKey, String>()
    private val settledTurnIds = LinkedHashSet<Pair<ConversationKey, String>>()

    @Synchronized
    fun registerWaiter(key: ConversationKey, waiter: CompletableDeferred<HubTurnOutcome>): Boolean =
        waiters.putIfAbsent(key, waiter) == null

    @Synchronized
    fun unregisterWaiter(key: ConversationKey, waiter: CompletableDeferred<HubTurnOutcome>) {
        waiters.remove(key, waiter)
    }

    @Synchronized
    fun markAccepted(key: ConversationKey, clientMessageId: String?, turnId: String?): Boolean {
        if (turnId != null && (key to turnId) in settledTurnIds) return false
        if (clientMessageId != null) acceptedMessageIds[key] = clientMessageId
        // 若同 turnId 的终态通知先于 sessions/prompt 响应到达，绝不将其复活进 activeTurnIds。
        if (turnId != null) {
            activeTurnIds[key] = turnId
            openTurnIds.getOrPut(key) { LinkedHashSet() }.add(turnId)
            if (!clientMessageId.isNullOrBlank()) {
                turnUserMessageIds[key to turnId] = clientMessageId
                if (pendingSteerUserIds[key] == clientMessageId) pendingSteerUserIds.remove(key)
            }
            turnStartedAtMs.putIfAbsent(key to turnId, System.currentTimeMillis())
        }
        return true
    }

    /** 原生轮内引导生效时，将当前运行中的 turnId 切换归属至新引导用户消息。 */
    @Synchronized
    fun bindTurnUserMessage(key: ConversationKey, turnId: String?, userMessageId: String?) {
        if (userMessageId.isNullOrBlank()) return
        val resolvedTurnId = turnId?.takeIf { it.isNotBlank() } ?: activeTurnIds[key]
        if (resolvedTurnId != null) {
            turnUserMessageIds[key to resolvedTurnId] = userMessageId
            turnStartedAtMs[key to resolvedTurnId] = System.currentTimeMillis()
        }
        acceptedMessageIds[key] = userMessageId
        if (pendingSteerUserIds[key] == userMessageId) pendingSteerUserIds.remove(key)
    }

    @Synchronized
    fun markPendingSteer(key: ConversationKey, clientMessageId: String) {
        pendingSteerUserIds[key] = clientMessageId
    }

    @Synchronized
    fun clearPendingSteer(key: ConversationKey, clientMessageId: String? = null) {
        if (clientMessageId == null || pendingSteerUserIds[key] == clientMessageId) {
            pendingSteerUserIds.remove(key)
        }
    }

    @Synchronized
    fun pendingSteerUserId(key: ConversationKey): String? = pendingSteerUserIds[key]

    @Synchronized
    fun activeTurnId(key: ConversationKey): String? = activeTurnIds[key]

    @Synchronized
    fun userMessageIdFor(key: ConversationKey, turnId: String?): String? =
        turnId?.takeIf { it.isNotBlank() }?.let { turnUserMessageIds[key to it] }

    @Synchronized
    fun startedAtFor(key: ConversationKey, turnId: String?): Long? =
        turnId?.takeIf { it.isNotBlank() }?.let { turnStartedAtMs[key to it] }

    /** A delayed history page cannot take ownership away from a newer live submission. */
    @Synchronized
    fun restoreRunning(key: ConversationKey, running: Boolean, turnId: String?, userMessageId: String? = null): Boolean {
        if (!running || turnId.isNullOrBlank()) return running
        if ((key to turnId) in settledTurnIds) return false
        val current = activeTurnIds[key]
        if (current != null) {
            if (current == turnId && !userMessageId.isNullOrBlank()) {
                turnUserMessageIds.putIfAbsent(key to turnId, userMessageId)
            }
            return current == turnId
        }
        if (waiters.containsKey(key)) return false
        activeTurnIds[key] = turnId
        openTurnIds.getOrPut(key) { LinkedHashSet() }.add(turnId)
        if (!userMessageId.isNullOrBlank()) turnUserMessageIds[key to turnId] = userMessageId
        turnStartedAtMs.putIfAbsent(key to turnId, System.currentTimeMillis())
        return true
    }

    @Synchronized
    fun hasActiveTurn(key: ConversationKey): Boolean = activeTurnIds.containsKey(key)

    @Synchronized
    fun hasOngoingTurnOrSteer(key: ConversationKey): Boolean =
        activeTurnIds.containsKey(key) || pendingSteerUserIds.containsKey(key)

    @Synchronized
    fun clearAccepted(key: ConversationKey) {
        acceptedMessageIds.remove(key)
        activeTurnIds.remove(key)
        openTurnIds.remove(key)
        pendingSteerUserIds.remove(key)
    }

    @Synchronized
    fun wasAccepted(key: ConversationKey, clientMessageId: String): Boolean =
        acceptedMessageIds[key] == clientMessageId

    @Synchronized
    fun completeTurn(key: ConversationKey, turnId: String?, outcome: HubTurnOutcome) {
        if (turnId != null && (key to turnId) in settledTurnIds) return
        if (activeTurnIds.containsKey(key) && !claimTerminal(key, turnId)) return
        if (hasOngoingTurnOrSteer(key)) return
        // 先移除等待者再唤醒，避免恢复的调用者注册下一轮时被旧轮次清理误删。
        finishClaimed(key, outcome)
    }

    fun finishClaimed(key: ConversationKey, outcome: HubTurnOutcome) {
        if (hasOngoingTurnOrSteer(key)) return
        waiters.remove(key)?.complete(outcome)
    }

    @Synchronized
    fun failTurn(key: ConversationKey, turnId: String?, error: Throwable) {
        if (turnId != null && (key to turnId) in settledTurnIds) return
        if (activeTurnIds.containsKey(key) && !claimTerminal(key, turnId)) return
        if (hasOngoingTurnOrSteer(key)) return
        failClaimed(key, error)
    }

    fun failClaimed(key: ConversationKey, error: Throwable) {
        if (hasOngoingTurnOrSteer(key)) return
        waiters.remove(key)?.completeExceptionally(error)
    }

    @Synchronized
    fun failAll(error: Throwable) {
        val pending = waiters.values.toList()
        waiters.clear()
        acceptedMessageIds.clear()
        activeTurnIds.clear()
        openTurnIds.clear()
        turnUserMessageIds.clear()
        turnStartedAtMs.clear()
        pendingSteerUserIds.clear()
        settledTurnIds.clear()
        pending.forEach { it.completeExceptionally(error) }
    }

    @Synchronized
    fun claimTerminal(key: ConversationKey, turnId: String?, allowOrphanRunning: Boolean = false): Boolean {
        if (turnId == null) return false
        val open = openTurnIds[key]
        val wasOpen = activeTurnIds[key] == turnId || (open != null && turnId in open)
        if (!wasOpen && !(allowOrphanRunning && activeTurnIds[key] == null && (key to turnId) !in settledTurnIds)) return false
        open?.remove(turnId)
        if (open != null && open.isEmpty()) openTurnIds.remove(key)
        activeTurnIds.remove(key, turnId)
        turnUserMessageIds.remove(key to turnId)
        turnStartedAtMs.remove(key to turnId)
        if (!settledTurnIds.add(key to turnId)) return false
        if (settledTurnIds.size > 1024) settledTurnIds.remove(settledTurnIds.first())
        // 受理凭据保留到下一次提交：完成通知可能先于 sessions/prompt 响应到达。
        return true
    }
}
