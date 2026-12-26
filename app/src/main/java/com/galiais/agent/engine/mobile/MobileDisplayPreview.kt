package com.galiais.agent.engine.mobile

import androidx.compose.runtime.Immutable
import java.io.DataInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout

// Keep window titles and activity history out of the preview channel.
internal const val MOBILE_PREVIEW_FOCUS =
    "dumpsys window displays | grep -oE 'Display: mDisplayId=[0-9]+|mCurrentFocus=[^[:space:]]+ u[0-9]+ [A-Za-z0-9_.]+/'"

internal fun MobileUseConfig.requireNewDisplay(alreadyConnected: Boolean, operationForeground: Boolean) {
    check(enabled && !allowForeground && !operationForeground && allowAutoLaunch) { "请开启独立副屏和自动启动应用" }
    check(!alreadyConnected) { "已有副屏连接，请先检查当前应用" }
}

/** Android can recycle display numbers. An open preview stays bound to a single launch and driver. */
@Immutable
data class MobilePreviewTarget internal constructor(
    val id: Int,
    val sessionId: String,
    val packageName: String,
    val backend: MobileBackendKind,
) {
    internal fun checkAccess(
        config: MobileUseConfig,
        current: MobilePreviewTarget?,
        driver: MobileBackendKind,
        foreground: String?,
        stopped: Boolean,
    ) {
        check(config.enabled && !config.allowForeground && !stopped) { "手机操控已停止或已切回主屏" }
        check(id > 0 && sessionId.isNotBlank() && current == this) { "副屏已关闭或更换" }
        check(driver == backend && (driver == MobileBackendKind.ROOT || driver == MobileBackendKind.SHIZUKU)) {
            "副屏驱动或授权已变化，请重新连接"
        }
        check(!MobileUseLogic.isUnknownPackage(packageName) && foreground == packageName) {
            "副屏前台应用已变化或无法确认，请返回原应用后重试"
        }
        when (MobileUseSecurityPolicy.evaluateSensitiveRead(
            packageName, config.safetyMode, config.customSensitivePackages,
            userBlockedPackages = config.blockedPackages, bypassBuiltinGuards = config.bypassBuiltinGuards,
        )) {
            SensitiveReadDecision.ALLOW -> Unit
            SensitiveReadDecision.REQUIRE_CONFIRMATION -> error("此画面需要逐次确认，请使用「检查截屏与控件」")
            else -> error("安全策略禁止预览此应用")
        }
    }
}

internal suspend fun checkedPreviewFrame(
    verify: suspend () -> Unit,
    capture: () -> ByteArray?,
): ByteArray? {
    verify()
    val bytes = capture()
    try {
        verify()
        return bytes
    } catch (failure: Throwable) {
        bytes?.fill(0)
        throw failure
    }
}

/** A zero length indicates that the last frame is still current, or the first frame is pending. */
internal fun DataInputStream.readDisplayFrame(): ByteArray? {
    val size = readInt()
    if (size == 0) return null
    check(size in 1..8_000_000) { "副屏图像长度无效" }
    return ByteArray(size).also { readFully(it) }
}

/** One frame in flight. A pause or cancellation during IO or decoding invalidates that frame. */
internal suspend fun <T : Any> streamMobilePreview(
    resumed: () -> Boolean,
    capture: suspend (first: Boolean) -> ByteArray?,
    decode: suspend (ByteArray) -> T,
    present: (T?) -> Unit,
) {
    var first = true
    var waiting = 0
    try {
        while (resumed()) {
            val bytes = withTimeout(5_000) { capture(first) }
            if (bytes != null) {
                try {
                    currentCoroutineContext().ensureActive()
                    if (!resumed()) break
                    val image = decode(bytes)
                    currentCoroutineContext().ensureActive()
                    if (!resumed()) break
                    present(image)
                    first = false
                } finally {
                    bytes.fill(0)
                }
            } else if (first) check(++waiting < 8) { "副屏暂时没有画面，请稍后重试" }
            if (resumed()) delay(if (bytes == null) 800L else 450L)
        }
    } finally {
        present(null)
    }
}

internal class MobilePreviewGesture(val target: MobilePreviewTarget, val action: String, val params: org.json.JSONObject)

internal fun MobilePreviewTarget.previewGesture(
    viewWidth: Int, viewHeight: Int, pixelWidth: Int, pixelHeight: Int,
    fromX: Float, fromY: Float, toX: Float, toY: Float, duration: Long, swipe: Boolean,
): MobilePreviewGesture {
    require(id > 0 && sessionId.isNotBlank())
    fun pixel(value: Float, size: Int, pixels: Int): Int {
        require(pixels > 0 && value >= 0 && value < size)
        return (value * pixels / size).toInt().coerceAtMost(pixels - 1)
    }
    val x = pixel(fromX, viewWidth, pixelWidth)
    val y = pixel(fromY, viewHeight, pixelHeight)
    val params = org.json.JSONObject().put("displayId", id).put("displaySessionId", sessionId)
    if (swipe) {
        params.put("x1", x).put("y1", y).put("durationMs", duration.coerceIn(80L, 1500L))
            .put("x2", pixel(toX, viewWidth, pixelWidth)).put("y2", pixel(toY, viewHeight, pixelHeight))
    } else {
        params.put("x", x).put("y", y)
    }
    return MobilePreviewGesture(this, if (swipe) "swipe" else "tap", params)
}
