package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asImageBitmap
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobilePreviewGesture
import com.galiais.agent.engine.mobile.MobilePreviewTarget
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class IdleToolsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private val owner = object : LifecycleOwner {
        override val lifecycle by lazy { LifecycleRegistry(this) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun screen(content: @Composable () -> Unit, verify: ProtocolFixture.() -> Unit) {
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner) { content() }
                    }
                }
            }
            try {
                rpc.verify()
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    owner.lifecycle.currentState = Lifecycle.State.DESTROYED
                    rpc.close()
                    snapshot.value = previous
                }
            }
        }
    }

    private fun ProtocolFixture.respond(method: String, index: Int = 0, result: JSONObject = JSONObject()) {
        compose.waitUntil(6_000) { sent(method).size > index }
        complete(sent(method)[index], result)
        compose.waitForIdle()
    }

    @Test fun idleBoardStopsUntilRefreshAndActiveBoardPausesInBackground() {
        val key = ConversationKey(EngineKind.of("antigravity"), UUID.randomUUID().toString())
        screen({
            SwarmBoardSheet(app, key, onInspectMember = {}, onInsertDraft = {}, onDismiss = {})
        }) {
            respond("agy/swarm")
            respond("agy/swarmList")
            compose.mainClock.advanceTimeBy(3_100)
            Thread.sleep(3_100)
            assertEquals(1, sent("agy/swarm").size)
            compose.onNodeWithText("刷新").performClick()
            val active = jsonOf("hasSwarm" to true, "swarmId" to "fixture", "summary" to jsonOf("active" to 1))
            respond("agy/swarm", 1, active)
            respond("agy/swarm", 2, active)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.mainClock.advanceTimeBy(3_100)
            Thread.sleep(3_100)
            assertEquals(3, sent("agy/swarm").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            respond("agy/swarm", 3, jsonOf("hasSwarm" to true, "swarmId" to "fixture"))
            compose.mainClock.advanceTimeBy(3_100)
            Thread.sleep(3_100)
            assertEquals(4, sent("agy/swarm").size)
            assertEquals(1, sent("agy/swarmList").size)
        }
    }

    @Test fun runningSessionFindsANewSwarmAndReconnectsWithoutPollingOffline() {
        val key = ConversationKey(EngineKind.of("antigravity"), UUID.randomUUID().toString())
        screen({
            SwarmBoardSheet(app, key, sessionRunning = true, onInspectMember = {}, onInsertDraft = {}, onDismiss = {})
        }) {
            respond("agy/swarm")
            respond("agy/swarmList")
            respond("agy/swarm", 1)
            val active = jsonOf("hasSwarm" to true, "swarmId" to "new", "summary" to jsonOf("waiting" to 1))
            respond("agy/swarm", 2, active)
            assertEquals(1, sent("agy/swarmList").size)
            @Suppress("UNCHECKED_CAST")
            val runtime = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
            val online = runtime.value
            compose.runOnIdle { runtime.value = online.copy(engineInfo = null) }
            compose.onNodeWithText("刷新").assertIsNotEnabled()
            compose.mainClock.advanceTimeBy(3_100)
            Thread.sleep(3_100)
            assertEquals(3, sent("agy/swarm").size)
            compose.runOnIdle { runtime.value = online }
            respond("agy/swarm", 3, active)
            compose.onNodeWithText("刷新").assertIsEnabled()
        }
    }

    @Test fun swarmHeaderWaitsForResumeAndRetainsSnapshotOnReadFailure() {
        val key = ConversationKey(EngineKind.of("antigravity"), UUID.randomUUID().toString())
        val session = ChatSessionUiState()
        screen({
            SwarmSessionProbe(app, key, true, false, false, session)
        }) {
            val active = jsonOf("hasSwarm" to true, "swarmId" to "fixture", "summary" to jsonOf("waiting" to 1))
            respond("agy/swarm", result = active)
            compose.waitUntil(4_000) { session.swarmSnapshot != null }
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.mainClock.advanceTimeBy(13_000)
            assertEquals(1, sent("agy/swarm").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            compose.waitUntil(4_000) { sent("agy/swarm").size == 2 }
            complete(sent("agy/swarm")[1], error = "temporary")
            compose.waitForIdle()
            assertEquals(1, session.swarmSnapshot?.summary?.waiting)
        }
    }

    @Test fun logSourceSwitchReadsOnceAndOnlyVisibleMetricsPoll() {
        screen({
            DebugToolboxScreen(app, remember { SnackbarHostState() }, {}, { _, _ -> }, {})
        }) {
            compose.onNodeWithText("机内 Linux ·", substring = true).performClick()
            respond("debug/metrics")
            compose.onNodeWithText("实时日志").performClick()
            respond("debug/logs")
            compose.onNodeWithText("协议网关").performClick()
            // Keep the request in flight through recomposition. A fast response can mask duplicate reads.
            compose.waitUntil(4_000) { sent("debug/logs").size >= 2 }
            compose.waitForIdle()
            Thread.sleep(400)
            respond("debug/logs", 1)
            compose.mainClock.advanceTimeBy(2_500)
            Thread.sleep(2_500)
            assertEquals(listOf("agent-hub", "gateway"), sent("debug/logs").map {
                it.getJSONObject("params").getString("source")
            })
            assertEquals(1, sent("debug/metrics").size)
            compose.onNodeWithText("性能能耗").performClick()
            respond("debug/metrics", 1)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.mainClock.advanceTimeBy(2_500)
            Thread.sleep(2_500)
            assertEquals(2, sent("debug/metrics").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            respond("debug/metrics", 2)
        }
    }

    @Test fun floatingToolsHaveNoEmptyRefreshAction() {
        screen({
            val target = remember { app.debugToolbox.buildTargets().first() }
            DebugDeviceOsPanel(app, target, remember { DebugToolboxUiStateCache() }, rememberLazyListState(), {})
        }) {
            compose.onNodeWithText("悬浮工具").assertIsDisplayed()
            compose.onNodeWithText("刷新").assertDoesNotExist()
        }
    }

    @Test fun hiddenPanelsDoNotReadVmUntilShown() {
        val vm = mutableStateOf(false)
        val processes = mutableStateOf(false)
        screen({
            val targets = remember { app.debugToolbox.buildTargets() }
            val target = targets.first { it.id == if (vm.value) "linux-vm" else "android-host" }
            val cache = remember { DebugToolboxUiStateCache() }
            if (processes.value) {
                DebugProcPortPanel(app, target, cache, rememberLazyListState(), {}, {})
            } else {
                DebugDeviceOsPanel(app, target, cache, rememberLazyListState(), {})
            }
        }) {
            compose.runOnIdle {
                owner.lifecycle.currentState = Lifecycle.State.CREATED
                vm.value = true
            }
            compose.waitForIdle()
            Thread.sleep(400)
            assertEquals(0, sent("debug/system").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            respond("debug/system")
            compose.runOnIdle {
                owner.lifecycle.currentState = Lifecycle.State.CREATED
                processes.value = true
            }
            compose.waitForIdle()
            Thread.sleep(400)
            assertEquals(0, sent("debug/processes").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            respond("debug/processes")
        }
    }

    @Test fun vmDropsServiceTabWhenSwitchingFromAndroid() {
        val vm = mutableStateOf(false)
        screen({
            val targets = remember { app.debugToolbox.buildTargets() }
            val cache = remember {
                DebugToolboxUiStateCache().apply {
                    targets.forEach {
                        procsByTarget[it.id] = emptyList()
                        servicesByTarget[it.id] = emptyList()
                    }
                }
            }
            val target = targets.first { it.id == if (vm.value) "linux-vm" else "android-host" }
            DebugProcPortPanel(app, target, cache, rememberLazyListState(), {}, {})
        }) {
            compose.onNodeWithText("系统服务").performClick()
            compose.waitForIdle()
            compose.runOnIdle { vm.value = true }
            compose.onNodeWithText("系统服务").assertDoesNotExist()
            compose.onNodeWithText("监听端口").assertIsDisplayed()
            compose.onNodeWithText("进程列表 · 0").assertIsDisplayed()
        }
    }

    @Test fun hostListDefersAuditAndBuildUntilSelected() {
        screen({ ComputerUseScreen(app, remember { SnackbarHostState() }, {}) }) {
            val method = "computerUse/hosts"
            fun actions() = sent(method).map { it.getJSONObject("params").getString("action") }
            fun answer(action: String) {
                compose.waitUntil(6_000) { action in actions() }
                respond(method, actions().indexOf(action), jsonOf("guardPolicy" to JSONObject()))
            }
            answer("list")
            if ("get_guard_policy" in actions()) answer("get_guard_policy")
            answer("discover_usb")
            assertEquals(listOf("list", "discover_usb"), actions())
            compose.onNodeWithText("构建部署").performClick()
            answer("build_status")
            compose.onNodeWithText("安全审计").performClick()
            answer("get_guard_policy")
            answer("audit")
            assertEquals(listOf("list", "discover_usb", "build_status", "get_guard_policy", "audit"), actions())
        }
    }
    @Test fun mobilePreviewInputIsOptInAndMapsOnlyVisibleImage() {
        val frame = android.graphics.Bitmap.createBitmap(720, 1280, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        val target = MobilePreviewTarget(17, "fixture-mobile", "com.example.fixture", MobileBackendKind.SHIZUKU)
        val gestures = mutableListOf<MobilePreviewGesture>()
        screen({ MobilePreviewImage(target, frame, busy = false) { gestures.add(it) } }) {
            val image = compose.onNodeWithContentDescription("副屏实时画面")
            image.performTouchInput { click(center) }
            compose.runOnIdle { check(gestures.isEmpty()) }
            compose.onNodeWithText("开启触控").performClick()
            image.performTouchInput { click(center) }
            image.performTouchInput { swipeUp() }
            compose.runOnIdle {
                assertEquals(listOf("tap", "swipe"), gestures.map { it.action })
                val params = gestures.first().params
                assertEquals("fixture-mobile", params.getString("displaySessionId"))
                assertEquals(17, params.getInt("displayId"))
                check(params.getInt("x") in 358..362 && params.getInt("y") in 638..642)
                val swipe = gestures.last().params
                check(swipe.getInt("y1") > swipe.getInt("y2"))
            }
            compose.onNodeWithText("关闭触控").performClick()
            image.performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(2, gestures.size) }
        }
    }

    @Test fun remotePreviewRejectsLateFramesAndPausesOutsideForeground() {
        screen({ ComputerUseScreen(app, remember { SnackbarHostState() }, {}) }) {
            val pc = "computerUse/hosts"
            val hosts = org.json.JSONArray().put(jsonOf("id" to "a", "name" to "工作站甲", "permissionLevel" to "observe"))
                .put(jsonOf("id" to "b", "name" to "工作站乙", "updatedAt" to 123))
            respond(pc, result = jsonOf("hosts" to hosts, "defaultHostId" to "a", "guardPolicy" to JSONObject()))
            respond(pc, 1)
            fun calls(action: String) = sent("computerUse/execute").filter {
                it.getJSONObject("params").getString("action") == action
            }
            fun shot(index: Int, expected: String): JSONObject {
                compose.waitUntil(6_000) { calls("screenshot").size > index }
                val call = calls("screenshot")[index]
                assertEquals(expected, call.getJSONObject("params").getJSONObject("params").getString("hostId"))
                return call
            }
            fun frame(id: String, width: Int = 1920): JSONObject {
                val data = java.io.ByteArrayOutputStream()
                val bmp = android.graphics.Bitmap.createBitmap(16, 9, android.graphics.Bitmap.Config.ARGB_8888)
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, data)
                bmp.recycle()
                return jsonOf("hostId" to id, "width" to 16, "height" to 9, "originX" to -1920, "originY" to 0,
                    "screenWidth" to width, "screenHeight" to 1080, "observationRevision" to 71,
                    "imageBase64" to android.util.Base64.encodeToString(data.toByteArray(), android.util.Base64.NO_WRAP))
            }
            val picture = "远程电脑桌面画面"
            fun awaitPicture() {
                try {
                    compose.waitUntil(6_000) { compose.onAllNodesWithContentDescription(picture).fetchSemanticsNodes().isNotEmpty() }
                } catch (failure: ComposeTimeoutException) {
                    val labels = compose.onAllNodes(hasText("", substring = true)).fetchSemanticsNodes()
                        .mapNotNull { it.config[androidx.compose.ui.semantics.SemanticsProperties.Text] }
                    throw AssertionError("等待画面超时，当前状态 ${labels.take(24)}", failure)
                }
            }
            compose.onNodeWithText("遥控").performClick()
            val pending = shot(0, "a")
            compose.onNodeWithText("工作站乙").performClick()
            val second = shot(1, "b")
            complete(second, frame("b"))
            awaitPicture()
            complete(pending, frame("a", 2048))
            compose.onNodeWithText("1920×1080").assertExists()
            compose.onNodeWithContentDescription(picture).performTouchInput { click(center) }
            compose.waitUntil(6_000) { calls("mouse").isNotEmpty() }
            val mouse = calls("mouse").single()
            val params = mouse.getJSONObject("params").getJSONObject("params")
            assertEquals("b", params.getString("hostId"))
            assertEquals(71L, params.getLong("expectedObservationRevision"))
            assertEquals(123L, params.getLong("expectedHostUpdatedAt"))
            check(params.getInt("x") in -970..-950)
            complete(mouse, jsonOf("ok" to false, "nacked" to true, "error" to "旧观测"))
            compose.waitUntil(6_000) { compose.onAllNodesWithText("旧观测", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(picture).assertDoesNotExist()
            compose.onNodeWithText("刷新画面").performClick()
            complete(shot(2, "b"), frame("b"))
            awaitPicture()
            compose.onNodeWithText("实时").performClick()
            complete(shot(3, "b"), frame("b").put("imageBase64", "eA=="))
            compose.waitUntil(6_000) { compose.onAllNodesWithContentDescription(picture).fetchSemanticsNodes().isEmpty() }
            complete(shot(4, "b"), frame("b"))
            awaitPicture()
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.onNodeWithContentDescription(picture).assertDoesNotExist()
            val count = calls("screenshot").size
            Thread.sleep(750)
            assertEquals(count, calls("screenshot").size)
            inst.runOnMainSync { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            complete(shot(count, "b"), frame("b"))
            awaitPicture()
            compose.onNodeWithText("手动").performClick()
            compose.waitForIdle()
            val paused = calls("screenshot").size
            Thread.sleep(750)
            assertEquals(paused, calls("screenshot").size)
            compose.onNodeWithText("工作站甲").performClick()
            compose.onNodeWithContentDescription(picture).assertDoesNotExist()
            complete(shot(paused, "a"), frame("a"))
            awaitPicture()
            compose.onNodeWithContentDescription(picture).performTouchInput { click(center) }
            compose.waitForIdle()
            assertEquals(1, calls("mouse").size)
            compose.onNodeWithText("实时").performClick()
            val interrupted = shot(paused + 1, "a")
            try {
                compose.runOnIdle { app.computerUse.acceptEmergencyStop(true) }
                compose.onNodeWithContentDescription(picture).assertDoesNotExist()
                complete(interrupted, frame("a"))
                Thread.sleep(750)
                compose.onNodeWithContentDescription(picture).assertDoesNotExist()
                assertEquals(paused + 2, calls("screenshot").size)
            } finally {
                compose.runOnIdle {
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                    app.computerUse.acceptEmergencyStop(false)
                }
            }
        }
    }
}
