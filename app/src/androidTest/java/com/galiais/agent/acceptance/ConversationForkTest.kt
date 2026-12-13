package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class ConversationForkTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = (inst.targetContext.applicationContext as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
    }
    private val title = "临时会话"
    private lateinit var source: ConversationKey
    private lateinit var copy: ConversationKey
    private val opened = CopyOnWriteArrayList<ConversationKey>()
    private val history = listOf(
        TimelineItem.UserMessage("local-a", "同一个问题", turnId = "turn-a"),
        TimelineItem.AgentMessage("answer-a", "第一轮回答", phase = "final_answer"),
        TimelineItem.UserMessage("local-b", "同一个问题", turnId = "turn-b"),
        TimelineItem.AgentMessage("answer-b", "第二轮回答", phase = "final_answer"),
    )

    private fun show(content: @Composable () -> Unit, verify: () -> Unit) {
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        InWindowPopoverHost(Modifier.fillMaxSize().testTag("fork-screen")) { content() }
                    }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("fork-screen").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            verify()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun withConversation(loaded: Boolean, engine: EngineKind = EngineKind.CODEX, verify: ProtocolFixture.() -> Unit) {
        source = ConversationKey(engine, java.util.UUID.randomUUID().toString())
        copy = ConversationKey(engine, java.util.UUID.randomUUID().toString())
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        lateinit var rpc: ProtocolFixture
        inst.runOnMainSync {
            rpc = ProtocolFixture(app, ready = true)
            app.conversations.update(source) { it.copy(
                summary = it.summary.copy(title = title, cwd = app.settings.state.value.defaultCwd),
                loaded = loaded, effort = "high", items = if (loaded) history else emptyList(),
            ) }
        }
        try {
            rpc.verify()
        } finally {
            inst.runOnMainSync {
                app.conversations.remove(source)
                app.conversations.remove(copy)
                app.settings.removeConversationOptions(copy)
                if (engine == EngineKind.CLAUDE) app.settings.setClaudeSessionProvider(copy.id, null)
                rpc.close()
                snapshot.value = previous
            }
            if (engine == EngineKind.CLAUDE) {
                app.conversations.messageImages.deleteConversationImages(source, listOf("local-a"))
                app.conversations.messageImages.deleteConversationImages(copy, listOf("copy-a"))
            }
        }
    }

    private fun thread(key: ConversationKey) = JSONObject().put("id", key.id).put("name", title)
        .put("cwd", app.settings.state.value.defaultCwd).put("modelProvider", "openai")
        .put("status", JSONObject().put("type", "notLoaded"))

    private fun ProtocolFixture.finishCopy(turn: String?) {
        compose.waitUntil(5_000) { sent("thread/read").isNotEmpty() || sent("thread/fork").isNotEmpty() }
        sent("thread/read").singleOrNull()?.let { complete(it, JSONObject().put("thread", thread(source))) }
        compose.waitUntil(5_000) { sent("thread/resume").isNotEmpty() || sent("thread/fork").isNotEmpty() }
        check(sent("thread/resume").isEmpty()) { "Copying a saved conversation resumed its source" }
        val request = sent("thread/fork").single()
        val params = request.getJSONObject("params")
        check(params.getString("threadId") == source.id)
        check(!params.optBoolean("attachToSource"))
        if (turn == null) check(!params.has("lastTurnId")) else {
            check(params.getString("lastTurnId") == turn)
            check(sent("thread/turns/list").isEmpty())
        }
        complete(request, JSONObject().put("thread", thread(copy).put("forkedFromId", source.id)))
        compose.waitUntil(5_000) { opened.isNotEmpty() || sent("thread/name/set").isNotEmpty() }
        sent("thread/name/set").singleOrNull()?.let {
            check(it.getJSONObject("params").getString("name") == title)
            complete(it)
        }
        compose.waitUntil(5_000) { opened.isNotEmpty() }
        compose.waitForIdle()
        check(opened.single() == copy)
        val state = checkNotNull(app.conversations.state(copy))
        check(state.summary.parent == null && state.summary.parentKind == null && state.summary.title == title)
        check(state.effort == "high")
        check(app.conversations.state(source)?.summary?.title == title)
        compose.onNodeWithText("分支").assertDoesNotExist()
    }

    @Test fun listCopiesUnopenedConversationWithoutResumingIt() = withConversation(false) {
        val destination = mutableStateOf<ConversationKey?>(null)
        show({
            val key = destination.value
            if (key == null) ConversationListScreen(app, Modifier, open = { opened.add(it); destination.value = it })
            else ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
        }) {
            compose.onNodeWithContentDescription("「$title」的会话操作").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNode(hasText("分支", substring = true) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
            finishCopy(null)
            fun requestForCopy(method: String): JSONObject {
                fun requests() = sent(method).filter { it.getJSONObject("params").optString("threadId") == copy.id }
                compose.waitUntil(5_000) { requests().isNotEmpty() }
                return requests().single()
            }
            val metadata = thread(copy).put("forkedFromId", source.id)
            complete(requestForCopy("thread/read"), JSONObject().put("thread", metadata))
            complete(requestForCopy("thread/turns/list"), JSONObject("""{"data":[{"id":"turn-a","status":"completed"}]}"""))
            complete(requestForCopy("thread/items/list"), JSONObject("""{"data":[
                {"type":"userMessage","id":"user-a","content":[{"type":"text","text":"提问"}]},
                {"type":"agentMessage","id":"reply-a","text":"复制后的回答","phase":"final_answer"}
            ]}"""))
            compose.waitUntil(5_000) { compose.onAllNodesWithText("复制后的回答", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("返回原会话", substring = true).assertDoesNotExist()
            compose.onNodeWithText("返回父会话", substring = true).assertDoesNotExist()
            val restored = checkNotNull(app.conversations.state(copy))
            check(restored.loaded && restored.summary.parent == null && restored.summary.parentKind == null)
            check(restored.summary.title == title && restored.items.size == 2)
            check(app.conversations.state(source)?.loaded == false)
        }
    }

    @Test fun replyActionUsesSelectedTurnEvenWhenPromptsRepeat() = withConversation(true) {
        show({ ChatScreen(app, source, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = { opened.add(it) }) }) {
            val actions = compose.onAllNodesWithContentDescription("从此轮新建会话")
            compose.waitUntil(5_000) { actions.fetchSemanticsNodes().size == 2 }
            actions[0].performSemanticsAction(SemanticsActions.OnClick)
            actions[0].performSemanticsAction(SemanticsActions.OnClick)
            finishCopy("turn-a")
            check(app.conversations.state(source)?.items == history)
        }
    }

    @Test fun completedTurnStillCopiesWhileNextTurnIsInProgress() = withConversation(true) {
        inst.runOnMainSync { app.conversations.update(source) { it.copy(running = true, activeTurnId = "turn-b") } }
        show({ ChatScreen(app, source, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = { opened.add(it) }) }) {
            val action = compose.onNodeWithContentDescription("从此轮新建会话")
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("从此轮新建会话").fetchSemanticsNodes().size == 1 }
            action.performSemanticsAction(SemanticsActions.OnClick)
            finishCopy("turn-a")
            check(app.conversations.state(source)?.activeTurnId == "turn-b")
        }
    }

    @Test fun claudeUsesCompleteTurnAndIndependentProviderSettings() = verifyTurn(EngineKind.CLAUDE)
    @Test fun hubUsesCompleteTurnAndIndependentProviderSettings() = verifyTurn(EngineKind.of("antigravity"))

    private fun verifyTurn(engine: EngineKind) = withConversation(true, engine) {
        val claude = engine == EngineKind.CLAUDE
        val method = if (claude) "session/fork" else "sessions/fork"
        val doc = PendingClaudeDocument("笔记.txt", "text/plain", "保留原文", false)
        val local = history.first() as TimelineItem.UserMessage
        val items = if (claude) {
            val docs = app.conversations.messageImages.saveDocuments(source, local.id, listOf(doc))
            listOf(local.copy(documents = docs)) + history.drop(1)
        } else history
        inst.runOnMainSync { app.conversations.update(source) { it.copy(providerId = "local-test", items = items) } }
        show({ ChatScreen(app, source, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = { opened.add(it) }) }) {
            val actions = compose.onAllNodesWithContentDescription("从此轮新建会话")
            compose.waitUntil(5_000) { actions.fetchSemanticsNodes().size == 2 }
            actions[0].performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) { sent(method).isNotEmpty() }
            val request = sent(method).single()
            val params = request.getJSONObject("params")
            check(params.getString("sessionId") == source.id && params.getString("upToMessageId") == "local-a")
            check(params.getBoolean("throughTurn"))
            if (claude) {
                check(params.getString("title") == title && params.getBoolean("includeAttachmentMap"))
                complete(request, JSONObject().put("sessionId", copy.id)
                    .put("attachmentMap", JSONObject().put(local.id, "copy-a")))
            } else {
                complete(request, JSONObject().put("session", JSONObject().put("id", copy.id).put("title", title)
                    .put("providerId", "local-test").put("preview", "第一轮回答")))
            }
            compose.waitUntil(5_000) { opened.isNotEmpty() }
            check(opened.single() == copy)
            val state = checkNotNull(app.conversations.state(copy))
            check(state.summary.title == title && state.summary.parent == null && state.summary.parentKind == null)
            check(state.providerId == "local-test" && state.effort == "high")
            check(app.conversations.state(source)?.items == items)
            if (claude) {
                check(AppSettings(app).claudeSessionProvider(copy.id) == "local-test")
                val store = app.conversations.messageImages
                check(store.restoreDocuments(source, local) == listOf(doc))
                store.deleteConversationImages(source, listOf(local.id))
                check(store.restoreDocuments(copy, local.copy(id = "copy-a")) == listOf(doc))
            }
        }
    }

    @Test fun invalidCopyDoesNotOpenOrModifySourceAndCanRetry() = withConversation(false) {
        show({ ConversationListScreen(app, Modifier, open = { opened.add(it) }) }) {
            fun request(count: Int): JSONObject {
                compose.onNodeWithContentDescription("「$title」的会话操作").performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithText("分支为新会话").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) { sent("thread/read").size == count }
                complete(sent("thread/read").last(), JSONObject().put("thread", thread(source)))
                compose.waitUntil(5_000) { sent("thread/fork").size == count }
                return sent("thread/fork").last()
            }
            complete(request(1), JSONObject().put("thread", thread(source).put("name", "wrong")))
            compose.waitForIdle()
            check(opened.isEmpty() && sent("thread/name/set").isEmpty())
            check(app.conversations.state(source)?.summary?.title == title)
            complete(request(2), JSONObject().put("thread", thread(copy)))
            compose.waitUntil(5_000) { opened.isNotEmpty() }
            check(opened.single() == copy)
        }
    }

    @Test fun scrollingPastBothEndsKeepsScrollingWithoutSystemEdgeEffects() {
        val state = LazyListState()
        var systemEffect = true
        show({
            systemEffect = LocalOverscrollFactory.current != null
            LazyColumn(Modifier.fillMaxSize().background(Color.White).testTag("edges"), state) {
                items(50) { BasicText("第 $it 行", Modifier.height(80.dp)) }
            }
        }) {
            val list = compose.onNodeWithTag("edges")
            fun dragPastEnd(top: Boolean) {
                list.performTouchInput {
                    down(center)
                    moveTo(center.copy(y = center.y * if (top) 1.6f else 0.4f), delayMillis = 200)
                }
                try {
                    val pixels = list.captureToImage().toPixelMap()
                    val x = pixels.width * 3 / 4
                    for (offset in 2 until pixels.height / 10) {
                        val pixel = pixels[x, if (top) offset else pixels.height - 1 - offset]
                        check(pixel.red > 0.95f && pixel.green > 0.95f && pixel.blue > 0.95f)
                    }
                } finally {
                    list.performTouchInput { up() }
                }
            }
            dragPastEnd(true)
            compose.waitForIdle()
            check(!state.canScrollBackward)
            list.performTouchInput { swipeUp() }
            compose.waitForIdle()
            check(state.canScrollBackward)
            list.performScrollToIndex(49)
            dragPastEnd(false)
            compose.waitForIdle()
            check(!state.canScrollForward)
            check(!systemEffect) { "Android overscroll is still enabled at the edges" }
        }
    }
}
