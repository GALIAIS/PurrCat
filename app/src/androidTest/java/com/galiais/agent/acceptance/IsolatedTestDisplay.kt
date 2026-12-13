package com.galiais.agent.acceptance

import android.app.ActivityOptions
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable

/** Keeps the acceptance app visible without putting its activity on the user's screen. */
internal class IsolatedTestDisplay(allowSystemPicker: Boolean = false, densityDpi: Int = 480) : Closeable {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.also { check(it.packageName == "com.galiais.agent.acceptance") }
    private val reader = ImageReader.newInstance(1080, 2376, PixelFormat.RGBA_8888, 3)
    private val worker = HandlerThread("test-display").apply { start() }
    val handler = Handler(worker.looper)
    private var display: VirtualDisplay? = null
    private var host: ChatAcceptanceActivity? = null
    val activity get() = checkNotNull(host)
    val displayId get() = checkNotNull(display).display.displayId.also { check(it > 0) }
    val options get() = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()

    init {
        try {
            reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
            // VIRTUAL_DISPLAY_FLAG_TRUSTED is a system API. Only DocumentsUI needs a public display.
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or (1 shl 10) or
                (if (allowSystemPicker) DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC else 0)
            val automation = inst.uiAutomation
            automation.adoptShellPermissionIdentity("android.permission.ADD_TRUSTED_DISPLAY")
            display = try {
                app.getSystemService(DisplayManager::class.java)
                    .createVirtualDisplay("PurrCat tests", 1080, 2376, densityDpi, reader.surface, flags)
            } finally { automation.dropShellPermissionIdentity() }
            val intent = Intent(app, ChatAcceptanceActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            host = inst.startActivitySync(intent, options) as ChatAcceptanceActivity
            check(activity.window.decorView.display?.displayId == displayId)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun close() {
        try {
            inst.runOnMainSync { host?.finishAndRemoveTask() }
        } finally {
            display?.release()
            reader.close()
            worker.quitSafely()
        }
    }
}
