package com.galiais.agent.acceptance

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.FilesScreen
import com.galiais.agent.ui.GaliaisTheme
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FilesScreenTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lostTreeIsRecoverableFromTheFilesScreen() {
        assumeTrue(Build.VERSION.SDK_INT >= 31 && InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val fm = app.fileManager
        val origin = fm.activeTab
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        FilesScreen(app, Modifier, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                    }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithContentDescription("更多工具").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithContentDescription("更多工具").assertIsDisplayed()
            for (path in listOf("saf://expired", "saf://expired/primary%3ACode%2Fsrc")) {
                inst.runOnMainSync { fm.navigate(FileScope.ANDROID_STORAGE, path) }
                val message = "外部目录挂载已失效，请重新选择目录"
                compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(message).assertIsDisplayed()
                compose.onNodeWithText("重试").performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithContentDescription("返回上级").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) { fm.activeTab.path == origin.path && fm.activeTab.scope == origin.scope }
                compose.onNodeWithText(message).assertDoesNotExist()
            }
        }
    }
}
