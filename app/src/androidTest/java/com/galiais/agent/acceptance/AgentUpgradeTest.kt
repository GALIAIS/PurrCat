package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class AgentUpgradeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())

    @Suppress("UNCHECKED_CAST")
    private fun conversation(test: ProtocolFixture.(IsolatedTestDisplay) -> Unit) {
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                app.conversations.update(key) { it.copy(
                    summary = it.summary.copy(cwd = "/project/current"),
                    loaded = true, running = true, activeTurnId = "t",
                    items = listOf(TimelineItem.UserMessage("prompt", "执行任务", turnId = "t")),
                ) }
            }
            try {
                rpc.test(display)
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    app.conversations.remove(key)
                    app.settings.removeConversationOptions(key)
                    rpc.close()
                    snapshot.value = previous
                }
            }
        }
    }

    private fun ProtocolFixture.event(method: String, item: JSONObject? = null, id: String? = null,
                                      message: String? = null, turn: String = "t") {
        inst.runOnMainSync {
            emit(EngineKind.CODEX, jsonOf("method" to method, "params" to jsonOf(
                "threadId" to key.id, "turnId" to turn, "item" to item, "itemId" to id, "message" to message,
            )))
        }
        compose.waitForIdle()
    }

    private fun state() = checkNotNull(app.conversations.state(key))

    @Test fun fileLinksKeepTheirOriginalDirectoryAfterCompletionAndSnapshot() = conversation { display ->
        val item = jsonOf("id" to "a", "type" to "agentMessage", "text" to "[打开报告](docs/out.md#L12)")
        val origin = jsonOf("cwd" to "/project/original", "environmentId" to "local",
            "workspaceRoots" to JSONArray().put("/project"))
        event("item/started", JSONObject(item.toString()).put("fileEnvironment", origin))
        event("item/completed", item)
        val cache = ConversationSnapshotCache(app.cacheDir.resolve("upgrade-fixture"))
        val loaded = try {
            assertTrue(cache.save(key, state().copy(running = false, activeTurnId = null)))
            checkNotNull(cache.load(key)).items.filterIsInstance<TimelineItem.AgentMessage>().single()
        } finally {
            cache.delete(key)
        }
        val shown = mutableStateOf(loaded)
        var opened: FileRevealRequest? = null
        val open: (String, String?) -> Unit = { path, line -> opened = resolveChatFileLink(path, line, "/project/current") }
        inst.runOnMainSync {
            display.activity.setContent {
                GaliaisTheme(dark = false) {
                    CompositionLocalProvider(LocalFileLinkHandler provides open) { TimelineItemView(shown.value, {}) }
                }
            }
        }
        fun click() {
            compose.onNodeWithText("打开报告", substring = true, useUnmergedTree = true).performClick()
            compose.waitForIdle()
        }
        click()
        assertEquals("/project/original/docs/out.md", opened?.ref?.path)
        assertEquals(12, opened?.line)
        compose.runOnIdle { shown.value = codexAgentMessage(item.put("fileEnvironment", origin.removeCwd()), false) }
        click()
        assertEquals("/project/docs/out.md", opened?.ref?.path)
        compose.runOnIdle {
            opened = null
            shown.value = codexAgentMessage(item.put("fileEnvironment", origin.put("environmentId", "remote")), false)
        }
        click()
        assertNull(opened)
    }

    private fun JSONObject.removeCwd() = apply { remove("cwd") }

    @Test fun mcpProgressFollowsOneCallAndIgnoresLateEvents() = conversation { display ->
        val item = jsonOf("id" to "m", "type" to "mcpToolCall", "server" to "build",
            "tool" to "test", "arguments" to JSONObject(), "status" to "inProgress")
        event("item/started", item)
        event("item/started", JSONObject(item.toString()).put("id", "other"))
        event("item/mcpToolCall/progress", id = "m", message = "完成 3/8")
        event("item/mcpToolCall/progress", id = "m", message = "其他轮次", turn = "old")
        fun callById(id: String) = state().items.filterIsInstance<TimelineItem.ToolCall>().single { it.id == id }
        assertNull(callById("other").progress)
        val call = callById("m")
        inst.runOnMainSync {
            display.activity.setContent { GaliaisTheme(dark = true) { TimelineItemView(call, {}) } }
        }
        compose.onNodeWithText("完成 3/8", substring = true).assertIsDisplayed()
        event("item/completed", item.put("status", "completed").put("result", jsonOf("content" to JSONArray())))
        event("item/mcpToolCall/progress", id = "m", message = "已过期")
        assertFalse(state().focusText.orEmpty().contains("已过期"))
        assertFalse(state().focusText.orEmpty().contains("完成 3/8"))
        assertNull(callById("m").progress)
        assertEquals(ItemStatus.COMPLETED, callById("m").status)
    }

    @Test fun deliveriesStayDistinctFromUserMessagesAndToolResults() = conversation {
        for ((i, kind) in listOf("delegation", "automation", "toolResult").withIndex()) {
            event("item/completed", jsonOf("id" to "item-$i", "type" to "functionCallOutput",
                "name" to "send", "kind" to kind, "isSteer" to (i == 1), "output" to "消息 $i"))
        }
        val calls = state().items.filterIsInstance<TimelineItem.ToolCall>()
        assertEquals(listOf("消息 0", "消息 1", "消息 2"), calls.map { it.result })
        val badges = calls.map { describeToolCall(it.name, it.input, it.kind).badge }
        assertEquals("委派任务", badges[0])
        assertEquals("自动化追加", badges[1])
        assertFalse(badges[2] in badges.take(2))
        val parts = JSONArray().put(jsonOf("type" to "input_text", "text" to "补充"))
            .put(jsonOf("type" to "input_image", "image_url" to "data:image/png;base64,fixture"))
        event("item/completed", jsonOf("id" to "parts", "type" to "functionCallOutput",
            "name" to "send", "kind" to "delegation", "isSteer" to true, "output" to parts))
        val last = state().items.filterIsInstance<TimelineItem.ToolCall>().single { it.id == "parts" }
        assertEquals("补充\n[图片]", last.result)
        assertEquals("委派追加", describeToolCall(last.name, last.input, last.kind).badge)
        assertEquals(1, state().items.count { it is TimelineItem.UserMessage })
    }
}
