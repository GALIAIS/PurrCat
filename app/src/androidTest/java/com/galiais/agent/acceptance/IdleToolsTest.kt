package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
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
}
