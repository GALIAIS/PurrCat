package com.galiais.agent.acceptance

import android.app.ActivityOptions
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.ParcelFileDescriptor
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.mobile.MOBILE_PREVIEW_FOCUS
import com.galiais.agent.engine.mobile.focusedPackageOnDisplay
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobileDisplaySession
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MobileDisplayPreviewTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext

    private suspend fun openDisplay(): MobileDisplaySession {
        check(app.packageName == "com.galiais.agent.acceptance")
        inst.requireMainImeIdle()
        return MobileDisplaySession.start(MobileBackendKind.SHIZUKU, app.applicationInfo.sourceDir) { command ->
            val (output, input) = inst.uiAutomation.executeShellCommandRw("/system/bin/setsid -w /system/bin/sh")
            ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { reader ->
                ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use {
                    it.write("$command\necho \$!\n")
                }
                check(reader.readText().trim().toInt() > 0)
            }
        }
    }

    @Test fun isolatedPreviewRefreshesAndReopensWithDistinctSessionIds() = runBlocking {
        val displays = app.getSystemService(DisplayManager::class.java)
        val display = openDisplay()
        display.use {
            assertEquals(display.sessionId, UUID.fromString(display.sessionId).toString())
            check(display.id > 0 && displayImePolicy(display.id) == 2)
            inst.requireMainImeIdle()
            val activity = inst.startActivitySync(
                Intent(app, ChatAcceptanceActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(display.id).toBundle(),
            )
            try {
                check(activity.display?.displayId == display.id)
                inst.runOnMainSync { activity.setContentView(View(activity).apply { setBackgroundColor(Color.RED) }) }
                suspend fun expectColor(first: Boolean, red: Boolean) {
                    withTimeout(6_000) {
                        var matched = false
                        while (!matched) {
                            delay(90)
                            val bytes = display.preview(first) ?: continue
                            assertTrue(bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte())
                            val frame = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                            val color = try { frame.getPixel(frame.width / 2, frame.height / 2) } finally { frame.recycle() }
                            matched = if (red) Color.red(color) > 220 && Color.blue(color) < 30
                                else Color.blue(color) > 220 && Color.red(color) < 30
                        }
                    }
                }
                expectColor(first = true, red = true)
                val focus = inst.uiAutomation.executeShellCommand(
                    "$MOBILE_PREVIEW_FOCUS | sed -n '/^Display: mDisplayId=${display.id}$/,+1p'"
                )
                val owner = ParcelFileDescriptor.AutoCloseInputStream(focus).bufferedReader().use {
                    focusedPackageOnDisplay(it.readText(), display.id, allowAppFallback = false)
                }
                assertEquals(app.packageName, owner)
                inst.runOnMainSync { activity.setContentView(View(activity).apply { setBackgroundColor(Color.BLUE) }) }
                expectColor(first = false, red = false)
                // PNG screenshot and a fresh preview may follow incremental previews on the same socket.
                val shot = display.screenshot()
                try { assertTrue(Color.blue(shot.getPixel(shot.width / 2, shot.height / 2)) > 220) }
                finally { shot.recycle() }
                expectColor(first = true, red = false)
            } finally {
                inst.runOnMainSync { activity.finishAndRemoveTask() }
            }
        }
        withTimeout(5_000) { while (displays.getDisplay(display.id) != null) delay(60) }
        openDisplay().use { assertNotEquals(display.sessionId, it.sessionId) }
        inst.requireMainImeIdle()
    }
}
