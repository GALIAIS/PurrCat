package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.*
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/** Exercise a long real chat timeline without taking over the device's main display. */
class ToolImagePreviewTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun expandAndPreviewOnDevice() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(ctx.packageName == "com.galiais.agent.acceptance")
        val app = ctx.applicationContext as GaliaisApplication
        val cwd = "/home/agent/workspace/preview-${System.nanoTime()}"
        val dir = File(app.fileManager.physicalPathFor(FileScope.LINUX_WORKSPACE, cwd))
        val key = ConversationKey(EngineKind.CODEX, "photo")
        val display = IsolatedTestDisplay()
        var fixture: ProtocolFixture? = null
        val durations = ConcurrentLinkedQueue<Long>()
        try {
            val act = display.activity
            check(dir.mkdirs() || dir.isDirectory)
            val file = File(dir, "example #100%+.png")
            fun makeImage(color: Int = 0xff2399aa.toInt()) {
                val bitmap = Bitmap.createBitmap(1080, 2376, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(color)
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, it)) }
                bitmap.recycle()
            }
            makeImage()
            val body = List(249) { TimelineItem.CommandRun("row-$it", "pwd", cwd, cwd, 0, ItemStatus.COMPLETED) }
            inst.runOnMainSync {
                fixture = ProtocolFixture(app)
                app.settings.trust(cwd)
                app.conversations.update(key) { it.copy(
                    summary = it.summary.copy(title = "图片预览", cwd = cwd), loaded = true,
                    items = listOf(TimelineItem.UserMessage("request", "查看图片", durationMs = 10200L)) + body +
                        TimelineItem.ToolCall("pic", "view_image", """{"path":"$cwd/example #100%+.png"}""", null, ItemStatus.COMPLETED) +
                        TimelineItem.AgentMessage("last", "查看完毕", phase = "final_answer"),
                ) }
                act.setContent { GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) } }
            }
            fun waitFor(tag: String, present: Boolean = true) = compose.waitUntil(12_000) {
                compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() == present
            }
            fun clickTag(tag: String) = compose.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
            fun scroll(tag: String) = compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag(tag))
            waitFor("trace-toggle-request")
            clickTag("trace-toggle-request")
            compose.waitForIdle()
            scroll("activity-toggle-pic")
            waitFor("message-image-bitmap", false)
            inst.runOnMainSync {
                act.window.addOnFrameMetricsAvailableListener(Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                    durations.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
                }, display.handler)
            }
            val rows = SemanticsMatcher("trace rows") {
                it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("trace-item-")
            }
            val composed = compose.onAllNodes(rows).fetchSemanticsNodes().size
            check(composed in 1..39) { "Unexpected composition count $composed" }
            val start = SystemClock.elapsedRealtime()
            clickTag("activity-toggle-pic")
            waitFor("message-image-bitmap")
            val latency = SystemClock.elapsedRealtime() - start
            compose.onNodeWithTag("tool-input-pic").assertDoesNotExist()
            fun open() = compose.onNodeWithContentDescription("查看图片：example #100%+.png").performSemanticsAction(SemanticsActions.OnClick)
            fun close() {
                compose.onNodeWithContentDescription("关闭图片预览").performSemanticsAction(SemanticsActions.OnClick)
                waitFor("image-preview", false)
            }
            open()
            waitFor("image-preview-bitmap")
            compose.onNodeWithTag("image-preview-bitmap").performTouchInput { doubleClick(center) }
            compose.onNodeWithContentDescription("重置缩放").performSemanticsAction(SemanticsActions.OnClick)
            compose.onNodeWithContentDescription("重置缩放").assertDoesNotExist()
            close()
            check(file.delete())
            open()
            waitFor("image-preview-error")
            compose.onNodeWithTag("image-preview-error", useUnmergedTree = true)
                .assertTextContains("找不到原图", substring = true)
            makeImage()
            clickTag("image-preview-retry")
            waitFor("image-preview-bitmap")
            close()
            SystemClock.sleep(300)
            val firstFrames = durations.sorted()
            durations.clear()
            val latencies = mutableListOf<Long>()
            fun toggleAnimated() {
                // Avoid compressing the entire transition into a single instrumentation frame.
                compose.mainClock.autoAdvance = false
                try {
                    clickTag("activity-toggle-pic")
                    val start = SystemClock.uptimeMillis()
                    repeat(17) { frame ->
                        compose.mainClock.advanceTimeByFrame()
                        SystemClock.sleep((start + (frame + 1) * 17 - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                    }
                } finally { compose.mainClock.autoAdvance = true }
            }
            repeat(6) {
                toggleAnimated()
                waitFor("message-image-bitmap", false)
                toggleAnimated()
                waitFor("message-image-bitmap")
            }
            val sampled = durations.sorted()
            repeat(4) {
                clickTag("activity-toggle-pic")
                waitFor("message-image-bitmap", false)
                val before = SystemClock.elapsedRealtime()
                clickTag("activity-toggle-pic")
                waitFor("message-image-bitmap")
                latencies.add(SystemClock.elapsedRealtime() - before)
            }
            clickTag("activity-toggle-pic")
            waitFor("message-image-bitmap", false)
            check(file.exists())
            fun readThumbnail() = file.inputStream().use { requireNotNull(decodeLocalThumbnail(it.fd)) }
            val cached = readThumbnail()
            check(cached === readThumbnail())
            val modified = file.lastModified()
            makeImage(0xffcc4400.toInt())
            check(file.setLastModified(modified))
            val updated = readThumbnail()
            check(updated !== cached && updated.getPixel(0, 0) == 0xffcc4400.toInt())
            check(File(ctx.cacheDir, "file-viewer").listFiles().orEmpty().none { it.name.endsWith("_example #100%+.png") })
            SystemClock.sleep(300)
            val frames = sampled
            val report = JSONObject().put("activities", 250).put("composed", composed).put("expandToBitmapMs", latency)
                .put("firstFrames", firstFrames.size).put("reopenMedianMs", latencies.sorted()[latencies.size / 2])
                .put("reopenMaxMs", latencies.max()).put("frames", frames.size).put("medianMs", frames.getOrNull(frames.size / 2)?.div(1e6))
                .put("p95Ms", frames.getOrNull(frames.size * 95 / 100)?.div(1e6))
                .put("over50ms", frames.count { it > 50_000_000 })
            File(ctx.filesDir, "preview-test.json").writeText(report.toString())
        } finally {
            display.close()
            inst.runOnMainSync { fixture?.close() }
            dir.deleteRecursively()
        }
    }
}
