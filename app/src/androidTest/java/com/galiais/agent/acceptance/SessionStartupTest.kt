package com.galiais.agent.acceptance

import android.os.SystemClock.elapsedRealtime
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.ConversationListScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SnackbarHostState
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class SessionStartupTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun codexWorkerTailAfterListRefreshKeepsOnlyTheRoot() = measure("workers")
    @Test fun localHistorySurvivesOptionalProbe() = measure(InstrumentationRegistry.getArguments().getString("scenario") ?: "failure")
    @Test fun rejectedEditRestoresDocumentForExplicitRetryAfterSwitch() = measure("edit")
    @Test fun supersededInitialRefreshWaitsForReplacement() = measure("superseded")
    @Test fun hubRecoveryKeepsApprovalAndNeverResendsUnknownSubmission() = measure("recovery")

    private class CodexWorkers(val repo: ConversationRepository) {
        val root = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
        val workers = List(3) { ConversationKey(root.engine, UUID.randomUUID().toString()) }
        val keys = workers + root
        fun emit(method: String, params: JSONObject, requestId: String? = null) {
            repo.codex.onEvent(EngineEvent(root.engine, jsonOf("method" to method, "params" to params).put("id", requestId)))
        }
        fun start(key: ConversationKey, parent: Boolean = false) {
            val thread = jsonOf("id" to key.id, "modelProvider" to "openai", "updatedAt" to System.currentTimeMillis())
            if (parent) thread.put("parentThreadId", root.id)
            emit("thread/started", jsonOf("thread" to thread))
        }
        fun status(key: ConversationKey, type: String) = emit("thread/status/changed",
            jsonOf("threadId" to key.id, "status" to jsonOf("type" to type)))
        fun announce(key: ConversationKey, activity: Boolean = false) {
            val item = if (activity) jsonOf("type" to "subAgentActivity", "kind" to "started",
                "agentThreadId" to key.id, "agentPath" to "/root/worker")
            else jsonOf("type" to "collabAgentToolCall", "tool" to "spawnAgent", "senderThreadId" to root.id,
                "status" to "completed", "receiverThreadIds" to JSONArray(listOf(key.id)))
            emit("item/completed", jsonOf("threadId" to root.id, "turnId" to "parent-turn", "item" to item.put("id", "spawn-${key.id}")))
        }
        fun inbox(): List<ConversationKey> {
            val pending = repo.requests.value.mapNotNull { it.conversation }.toSet()
            return com.galiais.agent.ui.filterConversations(repo.summaries.value.filter { it.key in keys },
                com.galiais.agent.ui.FILTER_ALL, "", pending).map { it.key }
        }
    }

    private fun verifyCodexWorkers(block: CodexWorkers.() -> Unit) {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val fixture = CodexWorkers((inst.targetContext.applicationContext as GaliaisApplication).conversations)
        inst.runOnMainSync {
            with(fixture) {
                try {
                    start(root)
                    block()
                } finally {
                    keys.forEach { repo.remove(it) }
                }
            }
        }
    }

    @Test fun codexSparseWorkerEventsNeverCreateStandaloneSessions() = verifyCodexWorkers {
        start(workers[1], parent = true)
        check(inbox() == listOf(root))
        // Normal thread/list omits workers. The app server can still send tail notifications.
        repo.remove(workers[1])
        workers.forEachIndexed { index, child ->
            if (index == 0) announce(child)
            status(child, "active")
            emit("turn/started", jsonOf("threadId" to child.id, "turn" to jsonOf("id" to "run-$index")))
            emit("item/agentMessage/delta", jsonOf("threadId" to child.id, "itemId" to "msg", "delta" to "worker"))
            repo.flushStreamingDeltas(child)
            status(child, "notLoaded")
            if (index == 2) announce(child, activity = true)
        }
        val leaked = repo.summaries.value.filter { it.key in workers }
        check(leaked.isEmpty()) { "Unexpected Codex sessions: ${leaked.map { it.title to it.cwd }}" }
        check(workers.none { repo.state(it) != null })
        check(inbox() == listOf(root))
        status(root, "active")
        check(repo.state(root)?.running == true)
        check(repo.state(root)?.items?.size == 2)
    }

    @Test fun codexSpawnOwnershipOutlivesRefreshAndApproval() = verifyCodexWorkers {
        val (first, second, third) = workers
        announce(first)
        start(first)
        start(second)
        announce(second, activity = true)
        start(third, parent = true)
        start(third)
        workers.forEach { key ->
            val summary = checkNotNull(repo.state(key)).summary
            check(summary.parent == root && summary.parentKind == ConversationParentKind.SUBAGENT)
        }
        check(inbox() == listOf(root))
        val request = "approve-${first.id}"
        emit("item/commandExecution/requestApproval", jsonOf("threadId" to first.id, "command" to "pwd"), request)
        check(inbox().toSet() == setOf(root, first))
        emit("serverRequest/resolved", jsonOf("threadId" to first.id, "requestId" to request))
        check(inbox() == listOf(root))
        repo.remove(first)
        status(first, "idle")
        check(repo.state(first) == null)
        start(first)
        check(inbox() == listOf(root))
    }

    @Suppress("UNCHECKED_CAST")
    private fun measure(scenario: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance" && args.getString("liveRuntime") != "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val count = if (scenario == "many") 1000 else 1
        val prefix = UUID.randomUUID().toString()
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val title = "启动验收记录"
        val now = System.currentTimeMillis()
        fun thread(index: Int) = jsonOf("id" to "$prefix-$index", "name" to if (index == 0) title else "记录 $index",
            "updatedAt" to now - index * 1000L, "modelProvider" to "openai", "cwd" to app.settings.state.value.defaultCwd,
            "status" to jsonOf("type" to "notLoaded"))
        val destination = mutableStateOf<ConversationKey?>(null)
        lateinit var rpc: ProtocolFixture
        var processed = 0
        var pending: JSONObject? = null
        var due = 0L
        fun pump() {
            val calls = rpc.sent()
            while (processed < calls.size) {
                val request = calls[processed++]
                if (!request.has("id")) continue
                val method = request.optString("method")
                val result = when (method) {
                    "cli/status" -> {
                        pending = request
                        due = elapsedRealtime() + if (scenario == "slow") 2000L else 0L
                        continue
                    }
                    "thread/list" -> {
                        if (scenario == "superseded") {
                            val repo = app.conversations
                            if (rpc.sent(method).size == 1) {
                                inst.runOnMainSync { repo.refresh() }
                                continue
                            }
                            check(repo.loading.value && !repo.initialSyncDone.value) {
                                "Replacement pending, loading=${repo.loading.value}, initialSyncDone=${repo.initialSyncDone.value}"
                            }
                            check(rpc.sent("cli/status").isEmpty())
                        }
                        val first = request.getJSONObject("params").optInt("cursor", 0)
                        val end = minOf(count, first + 100)
                        jsonOf("data" to JSONArray((first until end).map(::thread)), "nextCursor" to end.toString().takeIf { end < count })
                    }
                    "sessions/list" -> jsonOf("sessions" to JSONArray())
                    "env/effective" -> jsonOf("env" to JSONObject())
                    "model/list" -> JSONObject("""{"data":[{"id":"fixture","model":"fixture","isDefault":true}]}""")
                    "thread/revert", "thread/read", "thread/resume" -> jsonOf("thread" to thread(0))
                    "thread/turns/list" -> JSONObject("""{"data":[{"id":"turn","status":"completed"}]}""")
                    "thread/items/list" -> JSONObject("""{"data":[
                        {"type":"userMessage","id":"q","content":[{"type":"text","text":"示例问题"}]},
                        {"type":"agentMessage","id":"a","text":"启动验收回答","phase":"final_answer"}]}""")
                    else -> JSONObject()
                }
                if (method == "turn/start" && scenario == "edit") {
                    rpc.complete(request, jsonOf("turn" to jsonOf("id" to "retry")), "rejected".takeIf { rpc.sent(method).size == 1 })
                    continue
                }
                rpc.complete(request, result, "offline".takeIf {
                    scenario == "recovery" && method == "hub/configure" && rpc.sent(method).size > 1
                })
            }
            pending?.takeIf { elapsedRealtime() >= due }?.let {
                rpc.complete(it, JSONObject("""{"updates":[{"id":"codex","currentVersion":"1"}]}"""),
                    "probe offline".takeIf { scenario == "failure" || scenario == "recovery" })
                pending = null
            }
        }
        IsolatedTestDisplay().use { display ->
            val start = elapsedRealtime()
            try {
                inst.runOnMainSync {
                    rpc = ProtocolFixture(app, ready = true)
                    val info = jsonOf("agentHub" to JSONObject(), "codex" to JSONObject())
                    if (scenario == "recovery") info.put("gateway", jsonOf("port" to 4242, "token" to prefix))
                    snapshot.value = snapshot.value.copy(engineInfo = info)
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT, dark = false) {
                            val key = destination.value
                            if (key == null) ConversationListScreen(app, Modifier, open = { destination.value = it })
                            else ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                        }
                    }
                }
                val row = hasText(title) and hasClickAction()
                compose.waitUntil(12_000) {
                    pump()
                    compose.onAllNodes(row).fetchSemanticsNodes(false).isNotEmpty()
                }
                val listed = elapsedRealtime()
                if (scenario == "workers") {
                    val repo = app.conversations
                    val root = ConversationKey(EngineKind.CODEX, "$prefix-0")
                    val workers = (1..3).map { ConversationKey(root.engine, "$prefix-$it") }
                    fun send(method: String, params: JSONObject) = rpc.emit(root.engine, jsonOf("method" to method, "params" to params))
                    fun status(key: ConversationKey, type: String) = send("thread/status/changed",
                        jsonOf("threadId" to key.id, "status" to jsonOf("type" to type)))
                    inst.runOnMainSync {
                        workers.forEach { key ->
                            send("thread/started", jsonOf("thread" to jsonOf("id" to key.id, "parentThreadId" to root.id,
                                "modelProvider" to "openai", "status" to jsonOf("type" to "active"))))
                        }
                    }
                    compose.waitUntil(5_000) { workers.all { repo.state(it)?.summary?.parent == root } }
                    inst.runOnMainSync { repo.refresh() }
                    compose.waitUntil(8_000) { pump(); rpc.sent("thread/list").size >= 2 && !repo.loading.value }
                    check(workers.none { repo.state(it) != null })
                    inst.runOnMainSync {
                        for (key in workers) {
                            status(key, "idle")
                            send("turn/completed", jsonOf("threadId" to key.id,
                                "turn" to jsonOf("id" to "done", "status" to "completed")))
                            send("thread/closed", jsonOf("threadId" to key.id))
                            status(key, "notLoaded")
                        }
                        status(root, "active")
                    }
                    compose.waitUntil(5_000) { repo.state(root)?.running == true }
                    inst.runOnMainSync { status(root, "idle") }
                    compose.waitUntil(5_000) { repo.state(root)?.running == false }
                    check(repo.summaries.value.filter { it.key.id.startsWith(prefix) }.map { it.key } == listOf(root))
                    check(workers.none { repo.state(it) != null })
                    compose.onNode(row).assertIsDisplayed()
                    compose.onNodeWithText("未指定目录").assertDoesNotExist()
                }
                compose.onNode(row).assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(12_000) {
                    pump()
                    compose.onAllNodesWithText("启动验收回答", substring = true).fetchSemanticsNodes(false).isNotEmpty()
                }
                val opened = elapsedRealtime()
                check(destination.value?.id == "$prefix-0")
                check(app.conversations.conversations.value.keys.count { it.id.startsWith(prefix) } == count)
                compose.waitUntil(8_000) { pump(); pending == null && rpc.sent("cli/status").isNotEmpty() }
                if (scenario == "recovery") {
                    val key = checkNotNull(destination.value)
                    val repo = app.conversations
                    val unknown = TimelineItem.UserMessage("unconfirmed", "尚未收到回执", submissionUnknown = true)
                    inst.runOnMainSync {
                        repo.update(key) { it.copy(items = it.items + unknown) }
                        rpc.emit(EngineKind.CODEX, jsonOf("id" to "approval", "method" to "item/commandExecution/requestApproval",
                            "params" to jsonOf("threadId" to key.id, "command" to "pwd", "cwd" to app.filesDir.path)))
                    }
                    compose.waitUntil(5_000) { pump(); repo.requests.value.any { it.conversation == key } }
                    fun restart(engine: EngineKind) = inst.runOnMainSync {
                        for (method in listOf("galiais/daemonRestarting", "galiais/daemonRecovered"))
                            rpc.emit(engine, jsonOf("method" to method, "params" to jsonOf("info" to JSONObject())))
                    }
                    restart(EngineKind.HUB)
                    compose.waitUntil(8_000) { pump(); rpc.sent("sessions/list").size >= 2 && rpc.sent("cli/status").size >= 2 }
                    check(repo.requests.value.single().conversation == key)
                    check(rpc.reply("approval") == null)
                    check(repo.state(key)?.items?.contains(unknown) == true)
                    restart(EngineKind.CODEX)
                    compose.waitUntil(8_000) {
                        pump()
                        rpc.sent("thread/items/list").size >= 2 && repo.state(key)?.loaded == true
                    }
                    check(repo.state(key)?.items?.any { it.id == unknown.id } == true)
                }
                if (scenario == "edit") {
                    val key = checkNotNull(destination.value)
                    val repo = app.conversations
                    val doc = PendingClaudeDocument("notes.txt", "text/plain", "document-$prefix", false)
                    lateinit var edit: kotlinx.coroutines.Job
                    inst.runOnMainSync {
                        destination.value = null
                        repo.update(key) { it.copy(model = "fixture") }
                        val user = repo.state(key)!!.items.filterIsInstance<TimelineItem.UserMessage>().single()
                        edit = repo.editAndResend(key, user.id, "修改后的问题", editedDocuments = listOf(doc))
                    }
                    compose.waitUntil(12_000) { pump(); edit.isCompleted }
                    check(rpc.sent("thread/revert").size == 1 && rpc.sent("turn/start").size == 1) { rpc.sent().map { it.optString("method") } }
                    val recovered = repo.composerDrafts.snapshot(key.route).attachments.documents
                    check(recovered == listOf(doc)) { "Expected one recovered document, got ${recovered.size}" }
                    inst.runOnMainSync { destination.value = key }
                    compose.waitUntil(8_000) {
                        pump()
                        compose.onAllNodes(hasSetTextAction() and hasText("修改后的问题")).fetchSemanticsNodes(false).isNotEmpty()
                    }
                    check(rpc.sent("turn/start").size == 1)
                    compose.onNodeWithContentDescription("发送").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
                    compose.waitUntil(8_000) { pump(); rpc.sent("turn/start").size == 2 && repo.state(key)?.items?.filterIsInstance<TimelineItem.UserMessage>()?.lastOrNull()?.turnId == "retry" }
                    val retry = rpc.sent("turn/start").last().getJSONObject("params")
                    check(retry.getString("threadId") == key.id && retry.toString().contains(doc.data))
                    check(repo.composerDrafts.snapshot(key.route).attachments.documents.isEmpty())
                }
                if (scenario == "superseded") {
                    check(app.conversations.initialSyncDone.value && !app.conversations.loading.value)
                    check(rpc.sent("thread/list").size == 2 && rpc.sent("cli/status").size == 1)
                }
                val before = processed
                val idle = args.getString("idle") == "true"
                if (idle) {
                    val until = elapsedRealtime() + 60_000
                    while (elapsedRealtime() < until) { Thread.sleep(200); pump() }
                }
                val methods = rpc.sent().map { it.optString("method") }
                check(methods.indexOf("remote/list") in 0 until methods.indexOf("thread/list"))
                if (scenario == "edit") check(methods.count { it == "turn/start" } == 2)
                else check(methods.none { it == "turn/start" })
                if (scenario != "recovery") {
                    check(methods.indexOf("cli/status") > methods.indexOf("thread/list"))
                    check(methods.count { it == "plugins/list" } <= 1 && methods.count { it == "extensions/sync" } <= 1) { methods }
                }
                DeviceEvidence.write("startup.json", jsonOf("scenario" to scenario,
                    "processMs" to listed - android.os.Process.getStartElapsedRealtime(),
                    "listMs" to listed - start, "historyMs" to opened - listed,
                    "idle" to idle, "idleRequests" to processed - before, "pssKiB" to android.os.Debug.getPss(),
                    "methods" to JSONArray(methods)).toString().toByteArray(), "application/json")
            } finally {
                inst.runOnMainSync {
                    snapshot.value = RuntimeSnapshot("stopped", "Fixture stopped")
                    rpc.close()
                    app.conversations.conversations.value.keys.filter { it.id.startsWith(prefix) }.forEach(app.conversations::remove)
                }
                inst.waitForIdleSync()
                inst.runOnMainSync { snapshot.value = previous }
            }
        }
    }
}
