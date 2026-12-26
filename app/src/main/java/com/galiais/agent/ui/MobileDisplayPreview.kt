package com.galiais.agent.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.galiais.agent.engine.mobile.MobilePreviewTarget
import com.galiais.agent.engine.mobile.MobilePreviewGesture
import com.galiais.agent.engine.mobile.previewGesture
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.MobileUseEngine
import com.galiais.agent.engine.mobile.MobileUseStatus
import com.galiais.agent.engine.mobile.streamMobilePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun MobileDisplayControls(
    engine: MobileUseEngine, cfg: MobileUseConfig, status: MobileUseStatus, stopping: Boolean, busy: Boolean,
) {
    val scope = rememberCoroutineScope()
    val target = status.displayConnection
    val approval by engine.pendingApproval.collectAsState()
    var pending by remember { mutableStateOf<String?>(null) }
    var error by remember(target, cfg) { mutableStateOf<String?>(null) }
    val ready = status.ready && !stopping && !busy && pending == null && approval == null
    var launching by remember(ready, target) { mutableStateOf(false) }
    var closing by remember(ready, target) { mutableStateOf(false) }
    var watching by remember(ready, target, cfg, status.activeBackend) { mutableStateOf(false) }

    fun runAction(label: String, action: suspend () -> Unit) {
        if (pending != null) return
        pending = label
        error = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message ?: "副屏连接失败"
            } finally {
                pending = null
            }
        }
    }

    CrispCard {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(target?.let { "副屏 #${it.id} · ${it.packageName}" } ?: "独立副屏",
                style = SolTheme.typography.titleSmall, color = G.ink)
            val summary = when {
                pending != null -> pending.orEmpty()
                stopping || status.emergencyStopped -> "手机操控已停止"
                !cfg.enabled -> "手机操控已关闭"
                !status.ready -> "需要 Android 14 及以上版本，并授予 Root 或 Shizuku 权限"
                target != null -> "${target.backend.label} · 连接 ID ${target.sessionId}"
                !cfg.allowAutoLaunch -> "请先在「能力与策略」中开启自动启动应用"
                else -> "连接后可查看副屏应用，预览画面仅保留在内存中。"
            }
            SelectionContainer { Text(summary, style = SolTheme.typography.bodySmall, color = G.inkMuted) }
            if (target != null) {
                val blocked = runCatching {
                    target.checkAccess(cfg, target, status.activeBackend, target.packageName, stopping)
                }.exceptionOrNull()?.message
                if (blocked != null && ready) Text(blocked, style = SolTheme.typography.bodySmall, color = G.warning)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton("实时预览", { watching = true }, Modifier.weight(1f), enabled = ready && blocked == null)
                    SecondaryPillButton("关闭副屏", { closing = true }, Modifier.weight(1f),
                        enabled = ready && status.activeActionLabel == null)
                }
            } else if (status.ready && cfg.allowAutoLaunch) {
                PrimaryPillButton("连接应用", { launching = true }, Modifier.fillMaxWidth(),
                    enabled = ready && status.displayId == null && status.activeActionLabel == null)
            }
            error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
        }
    }
    if (launching) {
        var name by remember { mutableStateOf("") }
        GaliaisAlertDialog(
            title = "在独立副屏启动应用", onDismissRequest = { launching = false },
            confirmText = "连接", confirmEnabled = name.isNotBlank(),
            onConfirm = {
                launching = false
                val pkg = name.trim()
                runAction("正在连接…") { engine.connectDisplay(pkg) }
            },
        ) {
            GaliaisTextField(name, { name = it }, label = { Text("应用包名，例如 com.android.settings") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }
    if (target == null) return
    if (closing) GaliaisConfirmDialog(
        title = "关闭副屏 #${target.id}？", message = "将在此副屏上结束 ${target.packageName} 的会话，正在执行的操作可能中断。",
        confirmText = "关闭副屏", danger = true, onDismiss = { closing = false },
        onConfirm = {
            closing = false
            runAction("正在关闭…") {
                engine.execute("app", JSONObject().put("operation", "close_display")
                    .put("displayId", target.id).put("displaySessionId", target.sessionId))
            }
        },
    )
    if (watching) MobileDisplayPreview(engine, target) { message ->
        watching = false
        error = message
    }
}

@Composable
private fun MobileDisplayPreview(
    engine: MobileUseEngine, target: MobilePreviewTarget, stop: (String?) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var image by remember(target) { mutableStateOf<ImageBitmap?>(null) }
    val scope = rememberCoroutineScope()
    var sending by remember(target) { mutableStateOf(false) }
    var stopped by remember(target) { mutableStateOf(false) }
    fun dismiss(message: String? = null) {
        stopped = true
        image = null
        stop(message)
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) dismiss()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(target, lifecycle) {
        try {
            streamMobilePreview(
                resumed = { !stopped && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) },
                capture = { first -> engine.previewDisplay(target, first) },
                decode = { bytes ->
                    withContext(Dispatchers.Default) {
                        checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "无法解码副屏图像" }.asImageBitmap()
                    }
                },
                present = { image = it },
            )
            dismiss()
        } catch (timeout: TimeoutCancellationException) {
            dismiss("副屏响应超时，预览已停止")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            dismiss(failure.message ?: "副屏预览已停止")
        }
    }

    Dialog(onDismissRequest = { dismiss() }, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        InWindowModalHost {
            Surface(Modifier.fillMaxWidth().fillMaxHeight(0.86f), shape = D.shape(16.dp), color = G.surface) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("副屏 #${target.id} · ${target.packageName}", style = SolTheme.typography.labelMedium, color = G.ink)
                    val frame = image
                    if (frame == null) Text("正在获取画面…", Modifier.weight(1f), color = G.inkMuted)
                    else Box(Modifier.weight(1f)) {
                        MobilePreviewImage(target, frame, sending) { gesture ->
                            if (!sending && !stopped && lifecycle.currentState == Lifecycle.State.RESUMED) {
                                sending = true
                                scope.launch {
                                    try {
                                        check(engine.performPreviewGesture(gesture).optBoolean("ok")) { "副屏未确认操作" }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (failure: Exception) {
                                        dismiss(failure.message ?: "副屏触控失败")
                                    } finally {
                                        sending = false
                                    }
                                }
                            }
                        }
                    }
                    PrimaryPillButton("停止预览", { dismiss() }, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
internal fun MobilePreviewImage(
    target: MobilePreviewTarget, frame: ImageBitmap, busy: Boolean,
    onGesture: (MobilePreviewGesture) -> Unit,
) {
    var enabled by remember(target) { mutableStateOf(false) }
    val submit by androidx.compose.runtime.rememberUpdatedState(onGesture)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            // Attach input only to the image. Letterboxing around it never becomes a touch target.
            Image(frame, "副屏实时画面", Modifier.aspectRatio(frame.width.toFloat() / frame.height)
                .pointerInput(target, frame.width, frame.height, enabled, busy) {
                    if (!enabled || busy) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (down.position.x < 0 || down.position.y < 0 || down.position.x >= size.width || down.position.y >= size.height) return@awaitEachGesture
                        down.consume()
                        var moved = false
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            val end = change.position
                            if (change.id != down.id || change.isConsumed ||
                                end.x < 0 || end.y < 0 || end.x >= size.width || end.y >= size.height) break
                            change.consume()
                            if ((end - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                            if (!change.pressed) {
                                val duration = change.uptimeMillis - down.uptimeMillis
                                if (!moved && duration >= viewConfiguration.longPressTimeoutMillis) break
                                if (moved && (end - down.position).getDistance() <= viewConfiguration.touchSlop) break
                                submit(target.previewGesture(size.width, size.height, frame.width, frame.height,
                                    down.position.x, down.position.y, end.x, end.y, duration, moved))
                                break
                            }
                        }
                    }
                })
        }
        SelectableChip(if (enabled) "关闭触控" else "开启触控", selected = enabled, enabled = !busy,
            onClick = { enabled = !enabled })
    }
}
