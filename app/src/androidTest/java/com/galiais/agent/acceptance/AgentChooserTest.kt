package com.galiais.agent.acceptance

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.BuiltInAgents
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.ui.AgentsScreen
import com.galiais.agent.ui.ConversationListScreen
import com.galiais.agent.ui.GaliaisTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Visit each install confirmation from a fresh home screen without consenting to a download. */
class AgentChooserTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun freshInstallOffersAllAgents() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(Build.VERSION.SDK_INT >= 31 && args.getString("liveRuntime") == "true" &&
            args.getString("testChooser") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val repo = app.conversations
        val runtime = app.runtime
        fun checkEmpty() {
            check(BuiltInAgents.ALL.none { repo.hub.isInstalled(it.id) })
            check(repo.hub.statuses.value.values.none { it.installing })
            check(repo.cliUpdates.states.value.values.all { it.missing && !it.installing && it.cachedBytes == 0L })
        }
        fun waitText(text: String, visible: Boolean = true) = compose.waitUntil(10_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() == visible
        }
        IsolatedTestDisplay().use { display ->
            try {
                runBlocking {
                    withTimeout(150_000) {
                        runtime.snapshot.first { it.bound }
                        withContext(Dispatchers.Main) {
                            runtime.switchMode(RUNTIME_MODE_PROOT)
                            if (runtime.snapshot.value.idle) runtime.start()
                        }
                        runtime.snapshot.first { it.ready }
                        repo.initialSyncDone.first { it }
                        repo.cliUpdates.refresh()
                    }
                }
                checkEmpty()
                val managing = mutableStateOf(false)
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(dark = false) {
                            if (managing.value) {
                                AgentsScreen(app, Modifier, onOpenAgent = { error("Unexpected detail page") },
                                    onBack = { managing.value = false })
                            } else {
                                ConversationListScreen(app, Modifier, open = { error("Unexpected conversation") },
                                    onOpenAgents = { managing.value = true })
                            }
                        }
                    }
                }
                waitText("选择安装")
                compose.onNodeWithText("选择安装").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
                waitText("Agent 管理")
                for (agent in BuiltInAgents.ALL) {
                    val version = if (agent.id == "pi") "Pi" else requireNotNull(repo.cliUpdates.states.value.getValue(agent.id).latestVersion)
                    val label = "安装 $version"
                    val title = "安装 ${agent.name}？"
                    waitText(label)
                    compose.onNodeWithText(label).performScrollTo().assertIsDisplayed().assertIsEnabled()
                        .performSemanticsAction(SemanticsActions.OnClick)
                    waitText(title)
                    compose.onNodeWithText("安装").assertIsEnabled()
                    compose.onNodeWithText("取消").performSemanticsAction(SemanticsActions.OnClick)
                    waitText(title, false)
                    checkEmpty()
                }
            } finally {
                inst.runOnMainSync { if (runtime.snapshot.value.bound) runtime.stop() }
            }
        }
    }
}
