package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class SwarmSummary(
    val active: Int = 0,
    val waiting: Int = 0,
    val stopped: Int = 0,
    val killed: Int = 0,
    val totalWorkers: Int = 0,
    val totalMessages: Int = 0,
    val unread: Int = 0,
    val alertCount: Int = 0,
)

@Immutable
data class SwarmFailureInfo(
    val kind: String,
    val text: String,
    val sinceMs: Long = 0L,
)

@Immutable
data class SwarmMember(
    val name: String,
    val role: String,
    val isRoleWorker: Boolean,
    val conversationId: String,
    val model: String,
    val workspace: String,
    val status: String,
    val killed: Boolean,
    val wakeMode: String,
    val lastReadSeq: Int,
    val unread: Int,
    val posts: Int,
    val lastPostSeq: Int,
    val lastPostTimeMs: Long,
    val steps: Int,
    val activity: String,
    val activityKind: String,
    val failure: SwarmFailureInfo?,
    val channels: List<String>,
)

@Immutable
data class SwarmControlEvent(
    val op: String,
    val channel: String,
    val topic: String,
    val members: List<String>,
)

@Immutable
data class SwarmMessage(
    val seq: Int,
    val agent: String,
    val text: String,
    val time: String,
    val timeMs: Long,
    val channel: String,
    val control: SwarmControlEvent?,
    val mentions: List<String>,
    val all: Boolean,
    val channelMentions: List<String>,
    val citations: List<Int>,
)

@Immutable
data class SwarmChannel(
    val name: String,
    val topic: String,
    val createdBy: String,
    val archived: Boolean,
    val count: Int,
)

@Immutable
data class SwarmEdge(
    val from: String,
    val to: String,
    val count: Int,
    val direct: Int,
    val viaAll: Int,
)

@Immutable
data class SwarmGoal(
    val title: String,
    val line: String,
)

@Immutable
data class SwarmPlanThread(
    val id: String,
    val title: String,
    val goal: String,
    val tasks: List<String>,
)

@Immutable
data class SwarmPlan(
    val goal: SwarmGoal?,
    val tasks: Map<String, String>,
    val threads: List<SwarmPlanThread>,
)

@Immutable
data class SwarmRef(
    val seq: Int = 0,
    val member: String = "",
    val verified: Boolean = true,
)

@Immutable
data class SwarmAttentionItem(
    val id: String,
    val kind: String,
    val severity: String,
    val title: String,
    val why: String,
    val shortTitle: String,
    val shortLine: String,
    val refs: List<SwarmRef>,
)

@Immutable
data class SwarmWorkstream(
    val id: String,
    val title: String,
    val owners: List<String>,
    val state: String,
    val note: String,
    val shortTitle: String,
    val shortLine: String,
    val progressDone: Int,
    val progressTotal: Int,
    val refs: List<SwarmRef>,
)

@Immutable
data class SwarmViewThread(
    val id: String,
    val title: String,
    val goal: String,
    val now: String,
    val workstreams: List<String>,
    val attention: List<String>,
)

@Immutable
data class SwarmNoteItem(
    val id: String,
    val text: String,
    val refs: List<SwarmRef>,
)

@Immutable
data class SwarmScreenshotFrame(
    val path: String,
    val seq: Int,
    val caption: String,
    val agent: String = "",
)

@Immutable
data class SwarmNarratorView(
    val version: Int,
    val asOfSeq: Int,
    val updatedAt: String,
    val headline: String,
    val runningSummary: String,
    val goal: SwarmGoal?,
    val phaseLabel: String,
    val phaseIndex: Int,
    val phaseTotal: Int,
    val attention: List<SwarmAttentionItem>,
    val workstreams: List<SwarmWorkstream>,
    val threads: List<SwarmViewThread>,
    val milestones: List<SwarmNoteItem>,
    val risks: List<SwarmNoteItem>,
    val now: Map<String, String>,
    val feedbackAckText: String,
    val feedbackAckSeq: Int,
)

@Immutable
data class SwarmNarratorStatus(
    val name: String,
    val conversationId: String,
    val state: String,
    val stale: Boolean,
    val lag: Int,
    val lastReadSeq: Int,
    val failure: SwarmFailureInfo?,
)

@Immutable
data class SwarmSystemAlert(
    val id: String,
    val kind: String,
    val member: String,
    val conversationId: String,
    val text: String,
    val detail: String,
    val sinceMs: Long,
)

@Immutable
data class SwarmSnapshot(
    val swarmId: String,
    val coordinatorId: String,
    val selfMember: String,
    val title: String,
    val head: Int,
    val etag: String,
    val summary: SwarmSummary,
    val channels: List<SwarmChannel>,
    val members: List<SwarmMember>,
    val messages: List<SwarmMessage>,
    val messagesOffset: Int,
    val totalChannelMessages: Int,
    val edges: List<SwarmEdge>,
    val plan: SwarmPlan?,
    val view: SwarmNarratorView?,
    val narrator: SwarmNarratorStatus?,
    val systemAttention: List<SwarmSystemAlert>,
    val screenshots: List<SwarmScreenshotFrame>,
) {
    fun sameWindowAs(other: SwarmSnapshot?): Boolean =
        etag.isNotBlank() && etag == other?.etag && swarmId == other.swarmId &&
            messagesOffset == other.messagesOffset && messages.size == other.messages.size
}

@Immutable
data class SwarmListItem(
    val swarmId: String,
    val coordinatorId: String,
    val title: String,
    val memberCount: Int,
    val liveWorkerCount: Int,
    val updatedAtMs: Long,
)

private fun JSONArray?.stringList(): List<String> {
    if (this == null) return emptyList()
    val out = ArrayList<String>(length())
    for (i in 0 until length()) {
        val v = optString(i).trim()
        if (v.isNotEmpty()) out.add(v)
    }
    return out
}

private fun JSONArray?.intList(): List<Int> {
    if (this == null) return emptyList()
    val out = ArrayList<Int>(length())
    for (i in 0 until length()) {
        val v = optInt(i, -1)
        if (v > 0) out.add(v)
    }
    return out
}

private fun parseSwarmFailure(obj: JSONObject?): SwarmFailureInfo? {
    if (obj == null) return null
    val text = obj.optString("text").trim()
    val kind = obj.optString("kind").trim().ifBlank { "error" }
    if (text.isEmpty()) return null
    return SwarmFailureInfo(kind = kind, text = text, sinceMs = obj.optLong("sinceMs", 0L))
}

private fun parseSwarmRefs(arr: JSONArray?): List<SwarmRef> {
    if (arr == null) return emptyList()
    val out = ArrayList<SwarmRef>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val seq = o.optInt("seq", 0)
        val mem = o.optString("member").trim()
        if (seq > 0 || mem.isNotEmpty()) {
            out.add(SwarmRef(seq = seq.coerceAtLeast(0), member = mem, verified = o.optBoolean("verified", true)))
        }
    }
    return out
}

private fun parseSwarmGoal(obj: JSONObject?): SwarmGoal? {
    if (obj == null) return null
    val title = obj.optString("title").trim()
    val line = obj.optString("line").trim()
    return if (title.isNotEmpty() || line.isNotEmpty()) SwarmGoal(title = title, line = line) else null
}

/** 解析 Hub `agy/swarm` RPC 返回的集群完整快照；若当前会话未启用集群则返回 null。 */
fun parseSwarmSnapshot(root: JSONObject?): SwarmSnapshot? {
    if (root == null || !root.optBoolean("hasSwarm", false)) return null
    val swarmId = root.optString("swarmId").trim()
    if (swarmId.isEmpty()) return null

    val sumObj = root.optJSONObject("summary")
    val summary = SwarmSummary(
        active = sumObj?.optInt("active", 0)?.coerceAtLeast(0) ?: 0,
        waiting = sumObj?.optInt("waiting", 0)?.coerceAtLeast(0) ?: 0,
        stopped = sumObj?.optInt("stopped", 0)?.coerceAtLeast(0) ?: 0,
        killed = sumObj?.optInt("killed", 0)?.coerceAtLeast(0) ?: 0,
        totalWorkers = sumObj?.optInt("totalWorkers", 0)?.coerceAtLeast(0) ?: 0,
        totalMessages = sumObj?.optInt("totalMessages", 0)?.coerceAtLeast(0) ?: 0,
        unread = sumObj?.optInt("unread", 0)?.coerceAtLeast(0) ?: 0,
        alertCount = sumObj?.optInt("alertCount", 0)?.coerceAtLeast(0) ?: 0,
    )

    val channels = buildList {
        val arr = root.optJSONArray("channels") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty()) continue
            add(
                SwarmChannel(
                    name = name,
                    topic = o.optString("topic").trim(),
                    createdBy = o.optString("createdBy").trim(),
                    archived = o.optBoolean("archived", false),
                    count = o.optInt("count", 0).coerceAtLeast(0),
                ),
            )
        }
    }

    val members = buildList {
        val arr = root.optJSONArray("members") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty()) continue
            add(
                SwarmMember(
                    name = name,
                    role = o.optString("role").trim().ifBlank { "worker" },
                    isRoleWorker = o.optBoolean("isRoleWorker", false),
                    conversationId = o.optString("conversationId").trim(),
                    model = o.optString("model").trim(),
                    workspace = o.optString("workspace").trim().ifBlank { "inherit" },
                    status = o.optString("status").trim().ifBlank { "waiting" },
                    killed = o.optBoolean("killed", false),
                    wakeMode = o.optString("wakeMode").trim(),
                    lastReadSeq = o.optInt("lastReadSeq", 0).coerceAtLeast(0),
                    unread = o.optInt("unread", 0).coerceAtLeast(0),
                    posts = o.optInt("posts", 0).coerceAtLeast(0),
                    lastPostSeq = o.optInt("lastPostSeq", 0).coerceAtLeast(0),
                    lastPostTimeMs = o.optLong("lastPostTimeMs", 0L),
                    steps = o.optInt("steps", 0).coerceAtLeast(0),
                    activity = o.optString("activity").trim(),
                    activityKind = o.optString("activityKind").trim(),
                    failure = parseSwarmFailure(o.optJSONObject("failure")),
                    channels = o.optJSONArray("channels").stringList(),
                ),
            )
        }
    }

    val messages = buildList {
        val arr = root.optJSONArray("messages") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ctrlObj = o.optJSONObject("control")
            val ctrl = ctrlObj?.let { c ->
                val op = c.optString("op").trim()
                if (op.isEmpty()) null else SwarmControlEvent(
                    op = op,
                    channel = c.optString("channel").trim(),
                    topic = c.optString("topic").trim(),
                    members = c.optJSONArray("members").stringList(),
                )
            }
            add(
                SwarmMessage(
                    seq = o.optInt("seq", 0).coerceAtLeast(0),
                    agent = o.optString("agent").trim(),
                    text = o.optString("text"),
                    time = o.optString("time").trim(),
                    timeMs = o.optLong("timeMs", 0L),
                    channel = o.optString("channel").trim().ifBlank { "main" },
                    control = ctrl,
                    mentions = o.optJSONArray("mentions").stringList(),
                    all = o.optBoolean("all", false),
                    channelMentions = o.optJSONArray("channelMentions").stringList(),
                    citations = o.optJSONArray("citations").intList(),
                ),
            )
        }
    }

    val edges = buildList {
        val arr = root.optJSONArray("edges") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val from = o.optString("from").trim()
            val to = o.optString("to").trim()
            if (from.isEmpty() || to.isEmpty()) continue
            add(
                SwarmEdge(
                    from = from,
                    to = to,
                    count = o.optInt("count", 0).coerceAtLeast(0),
                    direct = o.optInt("direct", 0).coerceAtLeast(0),
                    viaAll = o.optInt("viaAll", 0).coerceAtLeast(0),
                ),
            )
        }
    }

    val planObj = root.optJSONObject("plan")
    val plan = planObj?.let { p ->
        val tasksMap = linkedMapOf<String, String>()
        val tObj = p.optJSONObject("tasks")
        if (tObj != null) {
            val keys = tObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = tObj.optString(k).trim()
                if (k.isNotBlank() && v.isNotEmpty()) tasksMap[k] = v
            }
        }
        val threads = buildList {
            val arr = p.optJSONArray("threads") ?: return@buildList
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    SwarmPlanThread(
                        id = o.optString("id").trim().ifBlank { "t-$i" },
                        title = o.optString("title").trim(),
                        goal = o.optString("goal").trim(),
                        tasks = o.optJSONArray("tasks").stringList(),
                    ),
                )
            }
        }
        SwarmPlan(goal = parseSwarmGoal(p.optJSONObject("goal")), tasks = tasksMap, threads = threads)
    }

    val viewObj = root.optJSONObject("view")
    val view = viewObj?.let { v ->
        val phaseObj = v.optJSONObject("phase")
        val ackObj = v.optJSONObject("feedbackAck")
        val nowMap = linkedMapOf<String, String>()
        val nObj = v.optJSONObject("now")
        if (nObj != null) {
            val keys = nObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val value = nObj.optString(k).trim()
                if (k.isNotBlank() && value.isNotEmpty()) nowMap[k] = value
            }
        }
        SwarmNarratorView(
            version = v.optInt("version", 1).coerceAtLeast(1),
            asOfSeq = v.optInt("asOfSeq", 0).coerceAtLeast(0),
            updatedAt = v.optString("updatedAt").trim(),
            headline = v.optString("headline").trim(),
            runningSummary = v.optString("runningSummary").trim(),
            goal = parseSwarmGoal(v.optJSONObject("goal")),
            phaseLabel = phaseObj?.optString("label")?.trim().orEmpty(),
            phaseIndex = phaseObj?.optInt("index", 0)?.coerceAtLeast(0) ?: 0,
            phaseTotal = phaseObj?.optInt("total", 0)?.coerceAtLeast(0) ?: 0,
            attention = buildList {
                val arr = v.optJSONArray("attention") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sh = o.optJSONObject("short")
                    add(
                        SwarmAttentionItem(
                            id = o.optString("id").trim().ifBlank { "att-$i" },
                            kind = o.optString("kind").trim().ifBlank { "fyi" },
                            severity = o.optString("severity").trim().ifBlank { "med" },
                            title = o.optString("title").trim(),
                            why = o.optString("why").trim(),
                            shortTitle = sh?.optString("title")?.trim().orEmpty(),
                            shortLine = sh?.optString("line")?.trim().orEmpty(),
                            refs = parseSwarmRefs(o.optJSONArray("refs")),
                        ),
                    )
                }
            },
            workstreams = buildList {
                val arr = v.optJSONArray("workstreams") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val sh = o.optJSONObject("short")
                    val pr = o.optJSONObject("progress")
                    add(
                        SwarmWorkstream(
                            id = o.optString("id").trim().ifBlank { "ws-$i" },
                            title = o.optString("title").trim(),
                            owners = o.optJSONArray("owners").stringList(),
                            state = o.optString("state").trim().ifBlank { "queued" },
                            note = o.optString("note").trim(),
                            shortTitle = sh?.optString("title")?.trim().orEmpty(),
                            shortLine = sh?.optString("line")?.trim().orEmpty(),
                            progressDone = pr?.optInt("done", 0)?.coerceAtLeast(0) ?: 0,
                            progressTotal = pr?.optInt("total", 0)?.coerceAtLeast(0) ?: 0,
                            refs = parseSwarmRefs(o.optJSONArray("refs")),
                        ),
                    )
                }
            },
            threads = buildList {
                val arr = v.optJSONArray("threads") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        SwarmViewThread(
                            id = o.optString("id").trim().ifBlank { "t-$i" },
                            title = o.optString("title").trim(),
                            goal = o.optString("goal").trim(),
                            now = o.optString("now").trim(),
                            workstreams = o.optJSONArray("workstreams").stringList(),
                            attention = o.optJSONArray("attention").stringList(),
                        ),
                    )
                }
            },
            milestones = buildList {
                val arr = v.optJSONArray("milestones") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("text").trim()
                    if (text.isNotEmpty()) add(SwarmNoteItem(o.optString("id").ifBlank { "m-$i" }, text, parseSwarmRefs(o.optJSONArray("refs"))))
                }
            },
            risks = buildList {
                val arr = v.optJSONArray("risks") ?: return@buildList
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("text").trim()
                    if (text.isNotEmpty()) add(SwarmNoteItem(o.optString("id").ifBlank { "r-$i" }, text, parseSwarmRefs(o.optJSONArray("refs"))))
                }
            },
            now = nowMap,
            feedbackAckText = ackObj?.optString("text")?.trim().orEmpty(),
            feedbackAckSeq = ackObj?.optInt("throughSeq", 0)?.coerceAtLeast(0) ?: 0,
        )
    }

    val narObj = root.optJSONObject("narrator")
    val narrator = narObj?.let { n ->
        SwarmNarratorStatus(
            name = n.optString("name").trim().ifBlank { "narrator" },
            conversationId = n.optString("conversationId").trim(),
            state = n.optString("state").trim().ifBlank { "absent" },
            stale = n.optBoolean("stale", false),
            lag = n.optInt("lag", 0).coerceAtLeast(0),
            lastReadSeq = n.optInt("lastReadSeq", 0).coerceAtLeast(0),
            failure = parseSwarmFailure(n.optJSONObject("failure")),
        )
    }

    val alerts = buildList {
        val arr = root.optJSONArray("systemAttention") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val text = o.optString("text").trim()
            if (text.isEmpty()) continue
            add(
                SwarmSystemAlert(
                    id = o.optString("id").trim().ifBlank { "sys-$i" },
                    kind = o.optString("kind").trim().ifBlank { "error" },
                    member = o.optString("member").trim(),
                    conversationId = o.optString("conversationId").trim(),
                    text = text,
                    detail = o.optString("detail").trim(),
                    sinceMs = o.optLong("sinceMs", 0L),
                ),
            )
        }
    }

    val screenshots = buildList {
        val arr = root.optJSONArray("screenshots") ?: return@buildList
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = o.optString("path").trim()
            if (p.isEmpty()) continue
            add(
                SwarmScreenshotFrame(
                    path = p,
                    seq = o.optInt("seq", 0).coerceAtLeast(0),
                    caption = o.optString("caption").trim(),
                    agent = o.optString("agent").trim(),
                ),
            )
        }
    }

    return SwarmSnapshot(
        swarmId = swarmId,
        coordinatorId = root.optString("coordinatorId").trim().ifBlank { swarmId },
        selfMember = root.optString("selfMember").trim().ifBlank { "coordinator" },
        title = root.optString("title").trim().ifBlank { "多代理集群" },
        head = root.optInt("head", 0).coerceAtLeast(0),
        etag = root.optString("etag").trim(),
        summary = summary,
        channels = channels,
        members = members,
        messages = messages,
        messagesOffset = root.optInt("messagesOffset", 0).coerceAtLeast(0),
        totalChannelMessages = root.optInt("totalChannelMessages", messages.size).coerceAtLeast(messages.size),
        edges = edges,
        plan = plan,
        view = view,
        narrator = narrator,
        systemAttention = alerts,
        screenshots = screenshots,
    )
}

/** 解析 Hub `agy/swarmList` 返回的本地集群摘要列表。 */
fun parseSwarmListItems(arr: JSONArray?): List<SwarmListItem> {
    if (arr == null) return emptyList()
    val out = ArrayList<SwarmListItem>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val swarmId = o.optString("swarmId").trim()
        if (swarmId.isEmpty()) continue
        out.add(
            SwarmListItem(
                swarmId = swarmId,
                coordinatorId = o.optString("coordinatorId").trim().ifBlank { swarmId },
                title = o.optString("title").trim().ifBlank { "多代理集群" },
                memberCount = o.optInt("memberCount", 0).coerceAtLeast(0),
                liveWorkerCount = o.optInt("liveWorkerCount", 0).coerceAtLeast(0),
                updatedAtMs = o.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
            ),
        )
    }
    return out
}
