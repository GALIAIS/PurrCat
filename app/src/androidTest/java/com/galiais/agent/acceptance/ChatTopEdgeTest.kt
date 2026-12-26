package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SnackbarHostState
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class ChatTopEdgeTest {
    @Suppress("UNCHECKED_CAST")
    @Test fun overlappingOrMovedTurnsNeverClaimWorkspaceChanges() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val repo = app.conversations
        val a = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
        val b = ConversationKey(EngineKind.CLAUDE, UUID.randomUUID().toString())
        lateinit var rpc: ProtocolFixture
        fun start(key: ConversationKey, dir: String) = repo.update(key) { it.copy(
            summary = it.summary.copy(cwd = dir), loaded = true, running = true,
            items = listOf(TimelineItem.UserMessage("u", "修改"),
                TimelineItem.CommandRun("cmd", "echo ok", dir, "", 0, ItemStatus.COMPLETED)),
        ) }
        fun capture(index: Int) {
            compose.waitUntil(4_000) { rpc.sent("git/turnFiles").size > index }
            val request = rpc.sent("git/turnFiles")[index]
            check(request.getJSONObject("params").getBoolean("capture"))
            rpc.complete(request, jsonOf("token" to "sample"))
        }
        try {
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                start(a, "/workspace/sample/")
            }
            capture(0)
            inst.runOnMainSync {
                start(b, "/workspace/sample/src")
                repo.update(b) { it.copy(running = false) }
                repo.update(a) { it.copy(running = false) }
                start(a, "/workspace/sample")
            }
            capture(1)
            inst.runOnMainSync {
                repo.update(a) { it.copy(summary = it.summary.copy(cwd = "/workspace/other"), running = false) }
                start(b, "/workspace/other")
            }
            capture(2)
            inst.runOnMainSync { repo.update(b) { it.copy(running = false) } }
            compose.waitUntil(4_000) { rpc.sent("git/turnFiles").size == 4 }
            val delayed = rpc.sent("git/turnFiles").last()
            inst.runOnMainSync {
                start(a, "/workspace/other")
                repo.update(a) { it.copy(running = false) }
            }
            rpc.complete(delayed, jsonOf("diff" to "diff --git a/a.kt b/a.kt\n@@ -1 +1 @@\n-a\n+b\n"))
            compose.waitForIdle()
            check(rpc.sent("git/turnFiles").size == 4)
            for (key in listOf(a, b)) check(checkNotNull(repo.state(key)).items.none { it is TimelineItem.FileEdit })
        } finally {
            inst.runOnMainSync { repo.remove(a); repo.remove(b); rpc.close(); snapshot.value = previous }
        }
    }

    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lightChatKeepsFirstLineClear() = checkEdge(dark = false)
    @Test fun darkChatKeepsFirstLineClear() = checkEdge(dark = true)
    @Test fun streamingChatKeepsFirstLineClear() = checkEdge(dark = true, running = true)

    @Test fun codexEditedFilesShowAfterStreaming() = checkEdge(dark = false, edits = EngineKind.CODEX)
    @Test fun claudeEditedFilesShowAfterStreaming() = checkEdge(dark = true, edits = EngineKind.CLAUDE)

    @Test fun codexLiveEditRowsFromProtocol() = checkEdge(false, true, EngineKind.CODEX)
    @Test fun claudeLiveEditRowsFromProtocol() = checkEdge(true, true, EngineKind.CLAUDE)

    @Test fun codexFinalItemRestoresEditSummary() = checkEdge(false, true, EngineKind.CODEX, shell = false)
    @Test fun claudeResultRestoresEditSummary() = checkEdge(true, true, EngineKind.CLAUDE, shell = false)
    @Test fun codexPythonLiveStatsAndNetSummary() = checkEdge(false, true, EngineKind.CODEX, shell = true, liveScript = true)
    @Test fun claudePythonLiveStatsAndNetSummary() = checkEdge(true, true, EngineKind.CLAUDE, shell = true, liveScript = true)
    @Test fun codexFinalOnlyCommandShowsNetSummary() = checkEdge(false, true, EngineKind.CODEX, shell = true, finalOnly = true)
    @Test fun codexShellEditShowsProjectSummary() = checkEdge(false, true, EngineKind.CODEX, shell = true)
    @Test fun claudeShellEditShowsProjectSummary() = checkEdge(true, true, EngineKind.CLAUDE, shell = true)

    @Suppress("UNCHECKED_CAST")
    private fun checkEdge(dark: Boolean, running: Boolean = false, edits: EngineKind? = null, shell: Boolean? = null,
                          liveScript: Boolean = false, finalOnly: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val key = ConversationKey(edits ?: EngineKind.CODEX, UUID.randomUUID().toString())
        val original = app.settings.state.value.progressiveGlassChrome
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val history = if (edits != null && running) listOf(TimelineItem.UserMessage("request", "更新文件", turnId = "t"))
        else if (edits != null) listOf(
            TimelineItem.UserMessage("request", "更新文件"),
            TimelineItem.FileEdit("edit", listOf(FileDiff("sample.txt", "update", "@@ -1 +1 @@\n-old\n+new\n")), ItemStatus.COMPLETED),
            TimelineItem.FileEdit("denied", listOf(FileDiff("other.txt", "add", "+other")), ItemStatus.DECLINED),
            TimelineItem.AgentMessage("answer", "已完成", phase = "final_answer"),
        ) else (1..6).flatMap {
            listOf(
                TimelineItem.UserMessage("request-$it", "第 $it 轮", turnId = "turn-$it"),
                TimelineItem.AgentMessage("answer-$it", "滚动后第一行文字仍然清晰可读。".repeat(52), phase = "final_answer"),
            )
        }
        var fixture: ProtocolFixture? = null
        try {
            IsolatedTestDisplay().use { display ->
                val started = android.os.SystemClock.elapsedRealtime()
                inst.runOnMainSync {
                    fixture = ProtocolFixture(app, ready = shell == true)
                    if (shell == true) snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                    app.settings.setProgressiveGlassChrome(false)
                    app.conversations.update(key) { it.copy(
                        summary = it.summary.copy(title = "聊天边缘", cwd = app.settings.state.value.defaultCwd),
                        loaded = true, items = history, running = running, activeTurnId = "t".takeIf { edits != null && running },
                    ) }
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = if (dark) 1.3f else 1f), dark = dark) {
                            ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                        }
                    }
                }
                if (edits == null) verifyTimeline(app, dark, running)
                else if (shell != null) verifyTurnSummary(app, key, checkNotNull(fixture), shell, liveScript, finalOnly)
                else if (running) verifyLiveEdits(app, key, checkNotNull(fixture))
                else {
                    val label = "已编辑 1 个文件"
                    compose.waitUntil(12_000) {
                        compose.onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes(false).isNotEmpty()
                    }
                    assertFullSummary(label)
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    val pss = android.os.Debug.getPss()
                    DeviceEvidence.write("chat-${edits.id}.txt", "elapsedMs=$elapsed pssKiB=$pss".toByteArray(), "text/plain")
                }
            }
        } finally {
            inst.runOnMainSync {
                app.settings.setProgressiveGlassChrome(original)
                app.conversations.remove(key)
                fixture?.close()
                snapshot.value = previous
            }
        }
    }

    private fun assertFullSummary(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val title = layouts.single()
        val metrics = "$label ${title.size} lines=${title.lineCount} overflow=${title.didOverflowWidth}/${title.didOverflowHeight}"
        check(!title.hasVisualOverflow && (0 until title.lineCount).none { title.isLineEllipsized(it) }) { metrics }
        check(title.lineCount == 1 && title.getLineEnd(0) == label.length) { metrics }
    }

    private fun verifyTurnSummary(app: GaliaisApplication, key: ConversationKey, fixture: ProtocolFixture, shell: Boolean,
                                  liveScript: Boolean, finalOnly: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        fun emit(method: String, fields: JSONObject) = inst.runOnMainSync {
            fixture.emit(key.engine, jsonOf("method" to method, "params" to fields))
        }
        fun claude(message: JSONObject) = emit("claude/message", jsonOf("sessionId" to key.id, "message" to message))
        fun commandRequest(index: Int): JSONObject {
            compose.waitUntil(4_000) { fixture.sent("git/turnFiles").size > index }
            return fixture.sent("git/turnFiles")[index]
        }
        val cmd = "cd Project && python3 fix.py"
        val command = jsonOf("id" to "sh", "type" to "commandExecution",
            "command" to cmd, "status" to "completed", "exitCode" to 0)
        val file = "Project/sample.kt"
        val diff = "@@ -1 +1 @@\n-before\n+after\n"
        if (shell) {
            val start = commandRequest(0)
            check(start.getJSONObject("params").getBoolean("capture"))
            fixture.complete(start, jsonOf("token" to "turn", "projects" to JSONArray(listOf("Project", "Other"))))
            if (key.engine == EngineKind.CODEX) {
                if (!finalOnly) emit("item/completed", jsonOf("threadId" to key.id, "item" to command))
            } else {
                claude(jsonOf("type" to "assistant", "message" to jsonOf("id" to "m", "content" to JSONArray().put(
                    jsonOf("type" to "tool_use", "id" to "sh", "name" to "Bash", "input" to jsonOf("command" to cmd))))))
                claude(jsonOf("type" to "user", "message" to jsonOf("content" to JSONArray().put(
                    jsonOf("type" to "tool_result", "tool_use_id" to "sh", "content" to "ok")))))
            }
        }
        if (liveScript) {
            val step = commandRequest(1)
            val params = step.getJSONObject("params")
            check(params.optBoolean("incremental") && params.getJSONArray("projects").strings() == listOf("Project"))
            fixture.complete(step, jsonOf("diff" to "diff --git a/$file b/$file\n@@ -1 +1,2 @@\n-before\n+after\n+extra\n"))
            val row = compose.onNodeWithTag("activity-toggle-shell-step-sh")
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("activity-toggle-shell-step-sh").fetchSemanticsNodes(false).isNotEmpty()
            }
            row.assertIsDisplayed().assert(hasText("sample.kt") and hasText("+2") and hasText("-1"))
            check(app.conversations.state(key)?.running == true)
            row.performClick()
            compose.onNodeWithTag("activity-details-shell-step-sh", useUnmergedTree = true).assertIsDisplayed()
            row.performClick()
        }
        if (key.engine == EngineKind.CODEX) {
            val items = JSONArray()
            if (finalOnly) items.put(command)
            if (!shell) items.put(jsonOf("type" to "fileChange", "status" to "completed", "id" to "end",
                "changes" to JSONArray().put(jsonOf("path" to file, "diff" to diff))))
            emit("turn/completed", jsonOf("threadId" to key.id, "turn" to jsonOf("id" to "t", "status" to "completed", "items" to items)))
        } else {
            if (!shell) claude(jsonOf("type" to "user", "tool_use_result" to jsonOf("filePath" to file, "structuredPatch" to
                JSONArray().put(jsonOf("oldStart" to 1, "oldLines" to 1, "newStart" to 1, "newLines" to 1,
                    "lines" to JSONArray(listOf("-before", "+after"))))),
                "message" to jsonOf("content" to JSONArray().put(jsonOf("type" to "tool_result", "tool_use_id" to "end", "content" to "ok")))))
            claude(jsonOf("type" to "result", "subtype" to "success", "is_error" to false, "result" to "完成"))
        }
        if (shell) {
            val end = commandRequest(if (liveScript) 2 else 1)
            val args = end.getJSONObject("params")
            check(!args.optBoolean("incremental"))
            check(args.getJSONObject("before").getString("token") == "turn")
            check(args.getJSONArray("projects").strings() == listOf("Project"))
            fixture.complete(end, jsonOf("diff" to "diff --git a/$file b/$file\n$diff"))
        }
        val label = "已编辑 1 个文件"
        compose.waitUntil(8_000) {
            compose.onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes(false).isNotEmpty()
        }
        assertFullSummary(label)
        if (liveScript) {
            compose.waitUntil(8_000) {
                app.conversations.state(key)?.items?.filterIsInstance<TimelineItem.FileEdit>()?.any { it.changes.any { f -> f.worktree } } == true
            }
            val block = com.galiais.agent.ui.groupIntoTurnBlocks(checkNotNull(app.conversations.state(key)).items, emptyMap(), false).single()
            val summary = block.editedFiles.single()
            check(summary.added == 1 && summary.removed == 1 && summary.path == file)
            return
        }
        val edits = checkNotNull(app.conversations.state(key)).items.filterIsInstance<TimelineItem.FileEdit>()
        check(edits.single().changes.single().path == file)
        check(edits.single().changes.single().diff.contains("-before\n+after"))
        val bitmap = compose.onNodeWithTag("chat-timeline").captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("summary-${key.engine.id}-$shell.png", bytes, "image/png")
    }

    private fun verifyLiveEdits(app: GaliaisApplication, key: ConversationKey, fixture: ProtocolFixture) {
        val inst = InstrumentationRegistry.getInstrumentation()
        fun emit(method: String, params: JSONObject) = inst.runOnMainSync {
            fixture.emit(key.engine, jsonOf("method" to method, "params" to params))
        }
        fun claude(type: String, block: JSONObject, details: JSONObject? = null) {
            emit("claude/message", jsonOf("sessionId" to key.id, "message" to jsonOf(
                "type" to type, "tool_use_result" to details, "uuid" to UUID.randomUUID().toString(),
                "message" to jsonOf("id" to UUID.randomUUID().toString(), "content" to JSONArray().put(block)))))
        }
        fun waitForRow(name: String) = compose.waitUntil(8_000) {
            compose.onAllNodesWithText(name, useUnmergedTree = true).fetchSemanticsNodes(false).isNotEmpty()
        }
        val first = "ConversationRepository.kt"
        val second = "ClaudeEngine.kt"
        val diff = "@@ -1 +1,2 @@\n-old\n+new\n+extra\n"
        if (key.engine == EngineKind.CODEX) {
            val patch = "diff --git a/$first b/$first\n$diff" +
                "diff --git a/$second b/$second\nnew file mode 100644\n@@ -0,0 +1 @@\n+created\n"
            emit("turn/diff/updated", jsonOf("threadId" to key.id, "turnId" to "t", "diff" to patch))
            waitForRow(first)
            val changes = JSONArray().put(jsonOf("path" to first, "kind" to jsonOf("type" to "update"), "diff" to diff))
                .put(jsonOf("path" to second, "kind" to jsonOf("type" to "add"), "diff" to "created\n"))
            emit("item/fileChange/patchUpdated", jsonOf("threadId" to key.id, "itemId" to "native", "changes" to changes))
            emit("item/completed", jsonOf("threadId" to key.id, "item" to jsonOf(
                "type" to "fileChange", "id" to "native", "status" to "completed")))
        } else {
            val use = jsonOf("type" to "tool_use", "id" to "native", "name" to "Edit", "input" to
                jsonOf("file_path" to first, "old_string" to "old", "new_string" to "new"))
            claude("assistant", use)
            claude("user", jsonOf("type" to "tool_result", "tool_use_id" to "native", "content" to "Updated"),
                jsonOf("filePath" to first, "structuredPatch" to JSONArray().put(jsonOf("oldStart" to 1, "oldLines" to 1,
                    "newStart" to 1, "newLines" to 2, "lines" to JSONArray(listOf("-old", "+new", "+extra"))))))
            claude("assistant", use)
            claude("assistant", jsonOf("type" to "tool_use", "id" to "create", "name" to "mcp__galiais__galiais_file_create",
                "input" to jsonOf("path" to second, "content" to "created\n")))
            claude("user", jsonOf("type" to "tool_result", "tool_use_id" to "create", "content" to
                jsonOf("created" to true, "path" to second).toString()))
        }
        waitForRow(second)
        compose.waitUntil(8_000) {
            app.conversations.state(key)?.items?.any { it is TimelineItem.FileEdit && it.id == "native" && it.status == ItemStatus.COMPLETED } == true
        }
        val row = compose.onNodeWithTag("activity-toggle-native")
        row.assertIsDisplayed().assert(hasText(first) and hasText("+2") and hasText("-1"))
        compose.onNode(hasText(second) and hasClickAction() and hasText("+1")).assertIsDisplayed()
        compose.onAllNodesWithText(first, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithText(second, useUnmergedTree = true).assertCountEquals(1)
        val bitmap = compose.onNodeWithTag("chat-timeline").captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("inline-${key.engine.id}.png", bytes, "image/png")
        row.performClick()
        compose.onNodeWithTag("activity-details-native", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText(second, useUnmergedTree = true).assertCountEquals(1)
        row.performClick()
        compose.onNodeWithTag("activity-details-native", useUnmergedTree = true).assertDoesNotExist()
        inst.runOnMainSync {
            app.conversations.update(key) { it.copy(running = false, activeTurnId = null,
                items = it.items + TimelineItem.AgentMessage("done", "完成", phase = "final_answer")) }
        }
        waitForRow("已编辑 2 个文件")
    }

    private fun verifyTimeline(app: GaliaisApplication, dark: Boolean, running: Boolean) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat-timeline").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        val list = compose.onNodeWithTag("chat-timeline")
        val band = with(list.fetchSemanticsNode().layoutInfo.density) { 10.dp.roundToPx() }
        val composer = compose.onNodeWithTag("chat-composer")
        // Exclude the animated running dots from both sides of the pixel comparison.
        fun Bitmap.lowerEdge(up: Int = 0) = rows(height - 2 * band - up, 2 * band).also {
            val halfGap = 3 * band
            for (y in 0 until 2 * band) {
                val center = y * width + width / 2
                it.fill(it.first(), center - halfGap, center + halfGap)
            }
        }
        fun scrollRange() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun setShadow(enabled: Boolean) = compose.runOnIdle { app.settings.setProgressiveGlassChrome(enabled) }
        compose.waitUntil(5_000) {
            val range = scrollRange()
            range.value() > 0f && range.value() == range.maxValue()
        }
        val (tail, tailBottom) = list.capture { rows(0, band) to lowerEdge() }
        setShadow(true)
        val tailChanges = differences(tail, list.capture { rows(0, band) })
        val tailBottomChanges = differences(tailBottom, list.capture { lowerEdge() }, tolerance = 0)
        setShadow(false)

        // A user drag releases follow-latest even when a reply is still streaming.
        list.performTouchInput { swipeDown() }
        list.performScrollToIndex(0)
        // Place text at the edge, so a blank gap cannot pass the comparison.
        val offset = list.capture {
            (12 * band until 22 * band).maxBy { y -> inkPixels(rows(y, 1)) }
        }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, offset.toFloat()) }
        compose.waitForIdle()
        val range = scrollRange()
        check(range.value() > 0f && range.value() < range.maxValue())
        val mode = if (running) "streaming" else if (dark) "dark" else "light"
        val (top, bottom) = list.capture { rows(0, band) to lowerEdge() }
        check(inkPixels(top) > band * 5) { "No text at the top of the $mode chat" }
        val card = composer.capture { rows(height - band, band) }
        setShadow(true)
        val shadowChanges = differences(card, composer.capture { rows(height - band, band) }, tolerance = 0)
        list.capture {
            val changed = differences(top, rows(0, band))
            val below = differences(bottom, lowerEdge(), tolerance = 0)
            saveCrop("chat-top-$mode.png", 0, 6 * band)
            saveCrop("chat-bottom-$mode.png", height - 6 * band, 6 * band)
            val result = "$mode: top=$changed/${top.size}, topAtTail=$tailChanges, bottom=$below, " +
                "bottomAtTail=$tailBottomChanges, shadow=$shadowChanges"
            DeviceEvidence.write("chat-top-$mode.txt", result.toByteArray(), "text/plain")
            check(changed == 0 && tailChanges == 0) { result }
            check(below == 0 && tailBottomChanges == 0) { result }
            if (!running && Build.VERSION.SDK_INT >= 33) check(shadowChanges > band * 5) { result }
        }

        // A fixed gradient can survive both settings. Move the same text into its former bounds.
        setShadow(false)
        val (distance, reference) = list.capture {
            (3..9).map { it * band to lowerEdge(it * band) }.maxBy { inkPixels(it.second) }
        }
        check(inkPixels(reference) > band * 5) { "No text near the lower edge of the $mode chat" }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -distance.toFloat()) }
        compose.waitForIdle()
        val moved = differences(reference, list.capture { lowerEdge() })
        check(moved == 0) { "$mode: $moved pixels changed as text reached the lower edge" }
    }

    private fun Bitmap.saveCrop(name: String, y: Int, cropHeight: Int) {
        val crop = Bitmap.createBitmap(this, 0, y, width, cropHeight)
        val png = ByteArrayOutputStream()
        crop.compress(Bitmap.CompressFormat.PNG, 100, png)
        crop.recycle()
        DeviceEvidence.write(name, png.toByteArray(), "image/png")
    }

    private fun <T> SemanticsNodeInteraction.capture(read: Bitmap.() -> T): T {
        val bitmap = captureToImage().asAndroidBitmap()
        return try { bitmap.read() } finally { bitmap.recycle() }
    }

    private fun inkPixels(pixels: IntArray) =
        pixels.count { abs(Color.green(it) - Color.green(pixels.first())) > 80 }

    private fun Bitmap.rows(y: Int, count: Int) = IntArray(width * count).also {
        getPixels(it, 0, width, 0, y, width, count)
    }

    private fun differences(a: IntArray, b: IntArray, tolerance: Int = 12) = a.indices.count {
        abs(Color.red(a[it]) - Color.red(b[it])) > tolerance ||
            abs(Color.green(a[it]) - Color.green(b[it])) > tolerance ||
            abs(Color.blue(a[it]) - Color.blue(b[it])) > tolerance
    }
}
