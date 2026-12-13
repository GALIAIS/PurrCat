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
import org.junit.Rule
import org.junit.Test

class ChatTopEdgeTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lightChatKeepsFirstLineClear() = checkEdge(dark = false)
    @Test fun darkChatKeepsFirstLineClear() = checkEdge(dark = true)
    @Test fun streamingChatKeepsFirstLineClear() = checkEdge(dark = true, running = true)

    @Suppress("UNCHECKED_CAST")
    private fun checkEdge(dark: Boolean, running: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
        val original = app.settings.state.value.progressiveGlassChrome
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val history = (1..6).flatMap {
            listOf(
                TimelineItem.UserMessage("request-$it", "第 $it 轮", turnId = "turn-$it"),
                TimelineItem.AgentMessage("answer-$it", "滚动后第一行文字仍然清晰可读。".repeat(52), phase = "final_answer"),
            )
        }
        var fixture: ProtocolFixture? = null
        try {
            IsolatedTestDisplay().use { display ->
                inst.runOnMainSync {
                    fixture = ProtocolFixture(app)
                    app.settings.setProgressiveGlassChrome(false)
                    app.conversations.update(key) { it.copy(
                        summary = it.summary.copy(title = "聊天边缘", cwd = app.settings.state.value.defaultCwd),
                        loaded = true, items = history, running = running,
                    ) }
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = if (dark) 1.3f else 1f), dark = dark) {
                            ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                        }
                    }
                }
                verifyTimeline(app, dark, running)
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

    private fun verifyTimeline(app: GaliaisApplication, dark: Boolean, running: Boolean) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat-timeline").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        val list = compose.onNodeWithTag("chat-timeline")
        val band = with(list.fetchSemanticsNode().layoutInfo.density) { 10.dp.roundToPx() }
        fun scrollRange() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun setBlur(enabled: Boolean) = compose.runOnIdle { app.settings.setProgressiveGlassChrome(enabled) }
        compose.waitUntil(5_000) {
            val range = scrollRange()
            range.value() > 0f && range.value() == range.maxValue()
        }
        val tail = list.capture { rows(0, band) }
        setBlur(true)
        val tailChanges = differences(tail, list.capture { rows(0, band) })
        setBlur(false)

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
        val (top, bottom) = list.capture { rows(0, band) to rows(height - 16 * band, 16 * band) }
        check(inkPixels(top) > band * 5) { "No text at the top of the $mode chat" }
        setBlur(true)
        list.capture {
            val changed = differences(top, rows(0, band))
            val below = differences(bottom, rows(height - 16 * band, 16 * band))
            val crop = Bitmap.createBitmap(this, 0, 0, width, 6 * band)
            val png = ByteArrayOutputStream()
            crop.compress(Bitmap.CompressFormat.PNG, 100, png)
            crop.recycle()
            DeviceEvidence.write("chat-top-$mode.png", png.toByteArray(), "image/png")
            val result = "$mode: top=$changed/${top.size}, topAtTail=$tailChanges, bottom=$below"
            DeviceEvidence.write("chat-top-$mode.txt", result.toByteArray(), "text/plain")
            check(changed == 0 && tailChanges == 0) { result }
            if (!running && Build.VERSION.SDK_INT >= 33) check(below > band * 5) { result }
        }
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

    private fun differences(a: IntArray, b: IntArray) = a.indices.count {
        abs(Color.red(a[it]) - Color.red(b[it])) > 12 ||
            abs(Color.green(a[it]) - Color.green(b[it])) > 12 ||
            abs(Color.blue(a[it]) - Color.blue(b[it])) > 12
    }
}
