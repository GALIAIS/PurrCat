package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.PixelCopy
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Feed deterministic progress into both production screens on the isolated display. */
class AgentFeedbackDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun narrowBannersAndStackedNoticesKeepTheirActions() {
        val inst = InstrumentationRegistry.getInstrumentation()
        assumeTrue(Build.VERSION.SDK_INT >= 31 && InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val toasts = SolToastController()
        var actions = 0
        val message = "项目目录已移动，请重新选择项目目录后重试"
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.35f), dark = false, reducedMotion = false) {
                        Column(Modifier.width(284.dp)) {
                            SolBanner(message, tone = SolTone.Warning, actionLabel = "选择目录", onAction = { actions++ })
                            SolCallout("正在检查项目", body = "检查时可以继续浏览文件")
                            SolToastStack(toasts)
                        }
                    }
                }
                toasts.show(SolToastItem("saved", "已保存", tone = SolTone.Success, durationMs = 0))
            }
            compose.onNodeWithText(message).assertIsDisplayed()
            compose.onNodeWithText("选择目录").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithText("已保存").assertIsDisplayed()
            inst.runOnMainSync {
                toasts.show(SolToastItem("saved", "已移动到回收站", actionLabel = "撤销", onAction = { actions++ }, durationMs = 0))
            }
            compose.onNodeWithText("已保存").assertDoesNotExist()
            compose.onNodeWithText("撤销").assertIsDisplayed().performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(2_000) { toasts.items.isEmpty() }
            check(actions == 2)
            inst.runOnMainSync { toasts.show(SolToastItem("new", "配置已更新", durationMs = 0)) }
            compose.onNodeWithContentDescription("关闭通知").performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(2_000) { toasts.items.isEmpty() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun agentsHaveOneProgressIndicatorAndDismissibleNotices() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(Build.VERSION.SDK_INT >= 31 && args.getString("liveRuntime") != "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val repo = app.conversations
        val cli = getField(repo.cliUpdates, "statesFlow") as MutableStateFlow<Map<String, CliUpdateState>>
        val hub = getField(repo.hub, "statusesFlow") as MutableStateFlow<Map<String, AgentRuntimeStatus>>
        val snackbar = SnackbarHostState()
        val dark = mutableStateOf(false)
        val detail = mutableStateOf(false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val transfer = CliUpdateState("codex", "", "", "0.177.3", "downloading", true, false, false,
            52L shl 20, 104L shl 20, null, null, false, speedBytesPerSec = 2L shl 20, detail = "1/2 · 并行下载")
        val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        val notice = SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss)
        fun waitForText(text: String) = compose.waitUntil(8_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
        fun oneBar(id: String) {
            compose.onNodeWithTag("install-progress-$id", useUnmergedTree = true).assertExists()
            compose.onAllNodes(progress, useUnmergedTree = true).assertCountEquals(1)
            compose.onNodeWithText("正在处理").assertDoesNotExist()
        }
        IsolatedTestDisplay().use { display ->
            var fixture: ProtocolFixture? = null
            fun capture(name: String) {
                if (args.getString("captureFeedback") != "true") return
                compose.waitForIdle()
                SystemClock.sleep(250)
                val result = CountDownLatch(1)
                val window = display.activity.window
                check(window.decorView.display.displayId == display.displayId)
                val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
                try {
                    var code = -1
                    PixelCopy.request(window, bitmap, { code = it; result.countDown() }, display.handler)
                    check(result.await(5, TimeUnit.SECONDS) && code == PixelCopy.SUCCESS)
                    File(app.filesDir, "feedback-$name.png").outputStream().use {
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, it))
                    }
                } finally { bitmap.recycle() }
            }
            try {
                inst.runOnMainSync {
                    fixture = ProtocolFixture(app)
                    cli.value = mapOf("codex" to transfer,
                        "claude" to transfer.copy(id = "claude", phase = "idle", latestVersion = "2.1.346", detail = null),
                        "antigravity" to transfer.copy(id = "antigravity", phase = "idle", latestVersion = "1.5.29", detail = null))
                    hub.value = BuiltInAgents.ALL.associate { it.id to AgentRuntimeStatus(it.id,
                        installing = it.id == "codex", installed = it.id == "pi", version = if (it.id == "pi") "0.74.2" else null) }
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = if (dark.value) 1.35f else 1f), dark = dark.value) {
                            if (detail.value) UniversalAgentDetailScreen(app, "antigravity", snackbar, {}, {})
                            else AgentsScreen(app, Modifier, snackbar, onOpenAgent = {}, onOpenDesktopConnect = {}, onBack = {})
                        }
                    }
                }
                waitForText("正在下载 0.177.3")
                oneBar("codex")
                compose.onNodeWithText("50%").assertIsDisplayed()
                compose.onNodeWithText("安装 0.177.3").assertDoesNotExist()
                compose.onNodeWithText("取消").assertIsEnabled()
                capture("light")
                cli.value = cli.value + ("codex" to transfer.copy(phase = "extracting", detail = "1/2 · 主程序"))
                waitForText("正在解包 0.177.3")
                oneBar("codex")
                compose.onNodeWithText("50%").assertDoesNotExist()
                cli.value = cli.value + ("codex" to transfer.copy(phase = "failed", error = "下载失败，请检查网络后重试"))
                hub.value = hub.value + ("codex" to AgentRuntimeStatus("codex"))
                dark.value = true
                scope.launch { snackbar.showNotice("下载失败，请检查网络连接后重试。已保留下载进度。") }
                waitForText("下载失败，请检查网络连接后重试。已保留下载进度。")
                compose.onAllNodes(progress, useUnmergedTree = true).assertCountEquals(0)
                capture("dark")
                compose.onNodeWithContentDescription("关闭通知").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(1_500) { snackbar.currentSnackbarData == null }
                cli.value = cli.value + ("codex" to transfer.copy(phase = "completed", updateAvailable = false,
                    installedVersion = "0.177.3", currentVersion = "0.177.3"))
                cli.value = cli.value + ("claude" to transfer.copy(id = "claude", phase = "completed", updateAvailable = false,
                    installedVersion = "2.1.346", currentVersion = "2.1.346", latestVersion = "2.1.346"))
                hub.value = hub.value + ("codex" to AgentRuntimeStatus("codex", installed = true)) +
                    ("claude" to AgentRuntimeStatus("claude", installed = true))
                dark.value = false
                scope.launch { snackbar.showNotice("Claude Code 2.1.346 已生效") }
                waitForText("Claude Code 2.1.346 已生效")
                capture("success")
                compose.onNode(notice).performTouchInput { swipeLeft() }
                compose.waitUntil(1_500) { snackbar.currentSnackbarData == null }
                hub.value = hub.value + ("pi" to AgentRuntimeStatus("pi", installing = true,
                    installation = AgentInstallProgress("sample", AgentInstallPhase.INSTALLING, 2)))
                waitForText("步骤 2/3")
                oneBar("pi")
                hub.value = hub.value + ("pi" to AgentRuntimeStatus("pi")) +
                    ("antigravity" to AgentRuntimeStatus("antigravity", installing = true))
                cli.value = cli.value + ("antigravity" to transfer.copy(id = "antigravity", latestVersion = "1.5.29", totalBytes = null))
                detail.value = true
                waitForText("正在下载 1.5.29")
                oneBar("antigravity")
                compose.onNodeWithText("50%").assertDoesNotExist()
            } finally {
                scope.cancel()
                inst.runOnMainSync { fixture?.close() }
            }
        }
    }
}
