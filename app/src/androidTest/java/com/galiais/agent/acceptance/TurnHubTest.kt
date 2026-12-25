package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.io.File
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

/** Run with tools/turn-hub-fixture.mjs. Only the Git and undo requests leave the protocol fixture. */
class TurnHubTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst = InstrumentationRegistry.getInstrumentation()

    @Test fun mixedWritesSurviveReopenAndUndo() {
        val args = InstrumentationRegistry.getArguments()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance" && args.getString("liveRuntime") != "true")
        val port = checkNotNull(args.getString("fixturePort")).toInt()
        val nonce = UUID.fromString(args.getString("fixtureNonce"))
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            val output = socket.getOutputStream().bufferedWriter()
            val input = socket.getInputStream().bufferedReader()
            fun send(value: JSONObject) { output.write(value.toString()); output.newLine(); output.flush() }
            send(jsonOf("nonce" to nonce.toString()))
            for (engine in listOf(EngineKind.CODEX, EngineKind.CLAUDE)) {
                val cwd = JSONObject(input.readLine()).getString("cwd")
                verify(ConversationKey(engine, UUID.randomUUID().toString()), cwd) {
                    send(it)
                    JSONObject(input.readLine())
                }
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verify(key: ConversationKey, cwd: String, forward: (JSONObject) -> JSONObject) {
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val repo = app.conversations
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val cache = ConversationSnapshotCache(File(app.cacheDir, "turn-hub"))
        val user = TimelineItem.UserMessage("request", "更新文件", turnId = "t")
        val path = "Project/sample.kt"
        lateinit var rpc: ProtocolFixture
        fun relay(method: String, index: Int = 0) {
            compose.waitUntil(4_000) { rpc.sent(method).size > index }
            val req = rpc.sent(method)[index]
            rpc.complete(req, forward(req))
        }
        fun emit(method: String, params: JSONObject) = inst.runOnMainSync {
            rpc.emit(key.engine, jsonOf("method" to method, "params" to params))
        }
        fun claude(message: JSONObject) = emit("claude/message", jsonOf("sessionId" to key.id, "message" to message))
        fun files(state: ConversationState): List<FileChangeSummary> {
            val result = groupIntoTurnBlocks(state.items, emptyMap(), false).single().editedFiles
            val sample = result.single { it.path == path }
            check(sample.added == 2 && sample.removed == 1 && sample.diffs.single().diff.contains("-prior\n+final\n+extra")) { result }
            check(result.size == 2 && result.single { it.path == "Project/second.txt" }.added == 1)
            return result
        }
        IsolatedTestDisplay().use { display ->
            fun show() = display.activity.setContent {
                GaliaisTheme(ThemeConfig.DEFAULT, dark = false) {
                    ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                }
            }
            fun summary() {
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithText("已编辑 2 个文件", useUnmergedTree = true).fetchSemanticsNodes(false).isNotEmpty()
                }
                compose.onNodeWithText("已编辑 2 个文件", useUnmergedTree = true).assertIsDisplayed()
            }
            try {
                inst.runOnMainSync {
                    rpc = ProtocolFixture(app, ready = true)
                    snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                    repo.update(key) { it.copy(summary = it.summary.copy(cwd = cwd), loaded = true,
                        items = listOf(user), running = true, activeTurnId = "t") }
                    show()
                }
                relay("git/turnFiles")
                val command = "cd Project && python fix.py"
                if (key.engine == EngineKind.CODEX) {
                    val edit = jsonOf("type" to "fileChange", "id" to "native", "status" to "completed",
                        "changes" to JSONArray().put(jsonOf("path" to path, "diff" to "@@ -1 +1 @@\n-prior\n+native\n")))
                    emit("item/completed", jsonOf("threadId" to key.id, "item" to edit))
                    emit("item/completed", jsonOf("threadId" to key.id, "item" to jsonOf("type" to "commandExecution",
                        "id" to "sh", "command" to command, "status" to "completed", "exitCode" to 0)))
                    emit("turn/completed", jsonOf("threadId" to key.id, "turn" to
                        jsonOf("id" to "t", "status" to "completed", "durationMs" to 754, "items" to JSONArray().put(edit))))
                } else {
                    val result = jsonOf("type" to "user", "tool_use_result" to jsonOf("filePath" to path,
                        "originalFile" to "prior\n", "content" to "native\n"), "message" to jsonOf("content" to
                        JSONArray().put(jsonOf("type" to "tool_result", "tool_use_id" to "native", "content" to "ok"))))
                    repeat(2) { claude(result) }
                    claude(jsonOf("type" to "assistant", "message" to jsonOf("id" to "m", "content" to JSONArray().put(
                        jsonOf("type" to "tool_use", "id" to "sh", "name" to "Bash", "input" to jsonOf("command" to command))))))
                    claude(jsonOf("type" to "user", "message" to jsonOf("content" to JSONArray().put(
                        jsonOf("type" to "tool_result", "tool_use_id" to "sh", "content" to "ok")))))
                    claude(jsonOf("type" to "result", "subtype" to "success", "duration_ms" to 754, "is_error" to false, "result" to "完成"))
                }
                relay("git/turnFiles", 1)
                summary()
                val state = checkNotNull(repo.state(key))
                check(!state.running && state.activeTurnId == null && state.turnStartedAt == null) {
                    "${key.engine} ended with activeTurnId=${state.activeTurnId}"
                }
                check(state.turnDurations[user.id] == 754L)
                check(state.items.filterIsInstance<TimelineItem.UserMessage>().single().durationMs == 754L)
                val edited = files(state)
                check(cache.save(key, state))
                inst.runOnMainSync { display.activity.setContent {}; repo.remove(key) }
                compose.waitForIdle()
                val preview = state.copy(items = emptyList(), loaded = false).withPreview(checkNotNull(cache.load(key)))
                val page = state.items.filter { it.id == "native" || it is TimelineItem.UserMessage || it is TimelineItem.AgentMessage }
                check(page.count { it.id == "native" } == 1)
                val reopened = preview.copy(loaded = true, items = preview.mergeHistoryItems(preview, page))
                inst.runOnMainSync { repo.update(key, restoringHistory = true) { reopened }; show() }
                summary()
                check(files(checkNotNull(repo.state(key))) == edited)
                runBlocking {
                    val undo = async(Dispatchers.IO) {
                        revertTurnFilesSafe(app.runtime, key.id, cwd, null, edited.map { it.toRevertFileSpec() })
                    }
                    relay("files/revertBatch")
                    check(undo.await().revertedCount == 2)
                }
            } finally {
                inst.runOnMainSync { repo.remove(key); rpc.close(); snapshot.value = previous }
                cache.delete(key)
            }
        }
    }
}
