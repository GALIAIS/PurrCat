package com.galiais.agent.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.SolFloatingNotice
import com.galiais.agent.ui.ds.SolTone
import androidx.compose.ui.platform.LocalAccessibilityManager
import com.galiais.agent.ui.ds.SolMotionTokens
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume

/** 轻提示的显示时长。 */
enum class SnackbarDuration {
    Brief,
    Short,
    Long,
    Indefinite,
}

enum class SnackbarResult {
    Dismissed,
    ActionPerformed,
}

@Stable
interface SnackbarVisuals {
    val message: String
    val actionLabel: String?
    val withDismissAction: Boolean
    val duration: SnackbarDuration
    val tone: SolTone get() = SolTone.Info
}

@Stable
interface SnackbarData {
    val visuals: SnackbarVisuals
    fun performAction()
    fun dismiss()
}

@Stable
class SnackbarHostState {
    private val mutex = Mutex()

    var currentSnackbarData: SnackbarData? by mutableStateOf(null)
        private set

    internal suspend fun showNotice(text: String) {
        val message = text.trim()
        if (message.isEmpty()) return
        val tone = noticeTone(message)
        val prominent = tone == SolTone.Danger || tone == SolTone.Warning || message.length > 28 || '\n' in message
        showSnackbar(SnackbarVisualsImpl(
            message = message,
            actionLabel = null,
            withDismissAction = prominent,
            duration = if (prominent) SnackbarDuration.Short else SnackbarDuration.Brief,
            tone = tone,
        ))
    }

    suspend fun showSnackbar(
        message: String,
        actionLabel: String? = null,
        withDismissAction: Boolean = false,
        duration: SnackbarDuration = if (actionLabel == null) SnackbarDuration.Short else SnackbarDuration.Indefinite,
    ): SnackbarResult = showSnackbar(
        SnackbarVisualsImpl(
            message = message,
            actionLabel = actionLabel,
            withDismissAction = withDismissAction,
            duration = duration,
        ),
    )

    suspend fun showSnackbar(visuals: SnackbarVisuals): SnackbarResult = mutex.withLock {
        try {
            suspendCancellableCoroutine { continuation ->
                currentSnackbarData = SnackbarDataImpl(visuals, continuation)
            }
        } finally {
            currentSnackbarData = null
        }
    }

    private data class SnackbarVisualsImpl(
        override val message: String,
        override val actionLabel: String?,
        override val withDismissAction: Boolean,
        override val duration: SnackbarDuration,
        override val tone: SolTone = noticeTone(message),
    ) : SnackbarVisuals

    private class SnackbarDataImpl(
        override val visuals: SnackbarVisuals,
        private val continuation: CancellableContinuation<SnackbarResult>,
    ) : SnackbarData {
        override fun performAction() {
            if (continuation.isActive) continuation.resume(SnackbarResult.ActionPerformed)
        }

        override fun dismiss() {
            if (continuation.isActive) continuation.resume(SnackbarResult.Dismissed)
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SnackbarDataImpl) return false
            return visuals == other.visuals && continuation == other.continuation
        }

        override fun hashCode(): Int = 31 * visuals.hashCode() + continuation.hashCode()
    }
}

@Composable
fun SnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    snackbar: @Composable (SnackbarData) -> Unit,
) {
    val currentData = hostState.currentSnackbarData
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(currentData) {
        if (currentData != null) {
            val baseMs = when (currentData.visuals.duration) {
                SnackbarDuration.Indefinite -> Long.MAX_VALUE
                SnackbarDuration.Long -> 10_000L
                SnackbarDuration.Brief -> 2_600L
                SnackbarDuration.Short -> 4_000L
            }
            val durationMs = if (baseMs == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                accessibilityManager?.calculateRecommendedTimeoutMillis(
                    originalTimeoutMillis = baseMs,
                    containsIcons = true,
                    containsText = true,
                    containsControls = currentData.visuals.withDismissAction || currentData.visuals.actionLabel != null,
                ) ?: baseMs
            }
            if (durationMs != Long.MAX_VALUE) {
                delay(durationMs)
                currentData.dismiss()
            }
        }
    }

    val reducedMotion = LocalReducedMotion.current
    val enterMs = SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion)
    val exitMs = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)
    Box(modifier = modifier, contentAlignment = Alignment.BottomCenter) {
        AnimatedContent(
            targetState = currentData,
            contentAlignment = Alignment.BottomCenter,
            contentKey = { it?.visuals },
            transitionSpec = {
                if (reducedMotion) {
                    (fadeIn(tween(0)) togetherWith fadeOut(tween(0))).using(null)
                } else {
                    val enter = fadeIn(tween(enterMs)) + slideInVertically(tween(enterMs, easing = SolMotionTokens.EaseOut)) { it / 3 }
                    val exit = fadeOut(tween(exitMs)) + slideOutVertically(tween(exitMs, easing = SolMotionTokens.EaseExit)) { it / 4 }
                    (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> tween(enterMs, easing = SolMotionTokens.EaseOut) })
                }
            },
            label = "solSnackbarHost",
        ) { data ->
            if (data != null) {
                snackbar(data)
            }
        }
    }
}

private val failureWords = listOf("失败", "出错", "错误", "异常", "无法", "无效", "已拒绝", "不可用")
private val warningWords = listOf("请先", "需要", "不足", "未连接", "超时", "中断", "已暂停", "已断开", "请检查")
private val successWords = listOf("成功", "已生效", "已完成", "已安装", "安装完成", "已保存", "已复制", "已更新", "已连接")

/** Legacy notifications have text only. Keep unrecognised messages informational. */
internal fun noticeTone(message: String): SolTone {
    val headline = message.take(160).substringBefore('\n')
    return when {
        failureWords.any(headline::contains) -> SolTone.Danger
        warningWords.any(headline::contains) -> SolTone.Warning
        headline.contains("取消") || headline.contains("未完成") -> SolTone.Info
        successWords.any(headline::contains) -> SolTone.Success
        else -> SolTone.Info
    }
}

@Composable
fun GaliaisSnackbarHost(hostState: SnackbarHostState) {
    SnackbarHost(hostState) { data ->
        val visuals = data.visuals
        SolFloatingNotice(
            title = visuals.message,
            tone = visuals.tone,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            onDismiss = data::dismiss,
            showClose = visuals.withDismissAction || visuals.duration == SnackbarDuration.Indefinite,
            actionLabel = visuals.actionLabel,
            onAction = data::performAction,
        )
    }
}
