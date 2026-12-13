package com.galiais.agent.acceptance

import android.graphics.Color as Pixel
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.*
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class RoleRouteAndDeletionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private val app get() = (inst.targetContext.applicationContext as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
    }

    private fun tap(label: String) = compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)

    private fun waitFor(label: String) = compose.waitUntil(5_000) {
        compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
    }

    private fun show(content: @Composable () -> Unit, verify: () -> Unit) {
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    Box(Modifier.fillMaxSize().background(Color.White).testTag("screen")) { content() }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("screen").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            verify()
        }
    }

    @Test fun applyingTheOrchestratorModelPreservesExplicitEffort() {
        val role = RoleRouteConfig.ROLE_ORCHESTRATOR
        val before = app.settings.state.value.roleRoutes
        val previous = before.getValue(role)
        val route = RoleRouteConfig("antigravity", model = "gemini-4-neon")
        try {
            inst.runOnMainSync { app.settings.setRoleRoute(role, route) }
            show({
                GaliaisTheme(dark = true, reducedMotion = true) {
                    SuperAgentSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
                }
            }) {
                fun tap(label: String) = compose.onAllNodesWithText(label)[0].performScrollTo()
                    .performSemanticsAction(SemanticsActions.OnClick)
                fun saved() = AppSettings(app).state.value.roleRoutes.getValue(role)
                check(saved() == route)
                tap("极高")
                val chosen = route.copy(effort = "xhigh")
                check(saved() == chosen)
                tap("应用")
                check(saved() == chosen) { "Apply replaced $chosen with ${saved()}" }
                compose.onAllNodesWithText("极高")[0].assertIsSelected()
                compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(" custom-model ")
                tap("应用")
                check(saved() == chosen.copy(model = "custom-model"))
                check(AppSettings(app).state.value.roleRoutes - role == before - role)
                tap("自动")
                tap("应用")
                check(saved() == route.copy(model = "custom-model"))
            }
        } finally {
            inst.runOnMainSync { app.settings.setRoleRoute(role, previous) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun explicitOfficialCatalogKeepsCompatibleEffortWhenDefaultIsThirdParty() {
        val settings = app.settings
        val before = settings.state.value
        val role = RoleRouteConfig.ROLE_ORCHESTRATOR
        val route = RoleRouteConfig("antigravity", "", "gemini-4-neon", "xhigh")
        val catalog = getField(app.conversations.hub, "globalModels") as MutableMap<String, List<ModelOption>>
        val oldCatalog = catalog[route.engineId]
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val provider = CustomProvider("test-${System.nanoTime()}", "临时服务商", ProviderProtocol.OPENAI_RESPONSES,
            "https://example.invalid/v1", ProviderAuthMode.NONE, listOf("proxy-only"))
        try {
            inst.runOnMainSync {
                settings.saveProvider(provider)
                settings.setAgentProvider(route.engineId, provider.id)
                settings.setRoleRoute(role, route)
                catalog[route.engineId] = listOf(
                    ModelOption("gemini-4-neon", "Gemini 4 Neon", efforts = listOf("high", "xhigh")),
                    ModelOption("compatible", "兼容模型", efforts = listOf("xhigh")),
                    ModelOption("limited", "受限模型", efforts = listOf("low")),
                )
                snapshot.value = RuntimeSnapshot("ready", "Device acceptance")
            }
            show({
                GaliaisTheme(dark = false, reducedMotion = true) {
                    SuperAgentSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
                }
            }) {
                fun saved() = AppSettings(app).state.value.roleRoutes.getValue(role)
                waitFor("Gemini 4 Neon")
                compose.onNodeWithText("Gemini 4 Neon").performScrollTo().assertIsSelected()
                compose.onNodeWithText("proxy-only").assertDoesNotExist()
                compose.onAllNodesWithText("应用")[0].performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                check(saved() == route)
                tap("兼容模型")
                check(saved() == route.copy(model = "compatible"))
                tap("受限模型")
                check(saved() == route.copy(model = "limited", effort = null))
                compose.onAllNodesWithText("自动")[0].assertIsSelected()
            }
        } finally {
            inst.runOnMainSync {
                snapshot.value = previous
                if (oldCatalog == null) catalog.remove(route.engineId) else catalog[route.engineId] = oldCatalog
                settings.setRoleRoute(role, before.roleRoutes.getValue(role))
                settings.setAgentProvider(route.engineId, before.agentProviders[route.engineId])
                settings.setAgentModel(route.engineId, before.agentModels[route.engineId])
                settings.setAntigravityEffort(before.antigravityEffort)
                settings.deleteProvider(provider.id)
            }
        }
    }
}
