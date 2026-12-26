package com.galiais.agent.engine

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Only the issuer of a successful spawn owns its receivers. Wait/send/list may refer to siblings. */
internal fun JSONObject.codexSpawnedThreadIds(sender: String): List<String> {
    val ids = when (str("type")) {
        "collabAgentToolCall" -> {
            if (str("tool") != "spawnAgent" || str("status") != "completed" || str("senderThreadId") != sender) return emptyList()
            val receivers = optJSONArray("receiverThreadIds") ?: return emptyList()
            (0 until receivers.length()).mapNotNull { receivers.opt(it) as? String }
        }
        "subAgentActivity" -> {
            if (str("kind") != "started") return emptyList()
            listOfNotNull(opt("agentThreadId") as? String)
        }
        else -> return emptyList()
    }
    return ids.map(String::trim).filter { it.isNotEmpty() && it != sender }.distinct()
}

/** Per app-server connection. Interactive thread/list omits workers, but notifications can outlive that list. */
internal class CodexThreadProtocol(private val repo: ConversationRepository, private val engine: EngineKind) {
    private val parents = ConcurrentHashMap<String, String>()

    fun parent(thread: JSONObject): ConversationKey? {
        val id = thread.getString("id")
        val parent = thread.codexParentThreadId()?.also { parents[id] = it } ?: parents[id]
        return parent?.let { ConversationKey(engine, it) }
    }

    fun clear() = parents.clear()

    fun accepts(key: ConversationKey, event: EngineEvent, awaitingTurn: Boolean): Boolean {
        when (event.method) {
            "thread/deleted" -> { parents.remove(key.id); return true }
            "thread/started", "thread/closed", "thread/archived", "thread/unarchived",
            "serverRequest/resolved" -> return true
        }
        // A thread ID on a status, turn or delta is not an announcement of a new conversation.
        // Let thread/started, list, explicit load and user creation establish its identity.
        if (!awaitingTurn && repo.state(key) == null) return false
        when (event.method) {
            "item/started", "item/completed" -> event.params.obj("item")?.let { observe(key, it) }
            "turn/completed" -> event.params.obj("turn")?.arr("items")?.objects()?.forEach { observe(key, it) }
        }
        return true
    }

    private fun observe(sender: ConversationKey, item: JSONObject) {
        for (id in item.codexSpawnedThreadIds(sender.id)) {
            val child = ConversationKey(engine, id)
            val summary = repo.state(child)?.summary
            if (summary?.parent != null) continue
            if (parents.putIfAbsent(id, sender.id)?.let { it != sender.id } == true) continue
            // Repair a sparse thread/started that arrived first. Never create a row for just a tool reference.
            if (summary != null) repo.update(child) { state ->
                state.copy(summary = state.summary.copy(parent = sender, parentKind = ConversationParentKind.SUBAGENT))
            }
        }
    }
}
