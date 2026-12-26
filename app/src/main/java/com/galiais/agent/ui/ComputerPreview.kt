package com.galiais.agent.ui

import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.galiais.agent.engine.ComputerUseRepository
import com.galiais.agent.engine.PcHostInfo
import com.galiais.agent.engine.PcMonitorInfo
import com.galiais.agent.engine.PcScreenFrame
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class DesktopPicture(val frame: PcScreenFrame, val image: ImageBitmap, val latencyMs: Long)

private suspend fun PcScreenFrame.decode(started: Long): DesktopPicture = withContext(Dispatchers.Default) {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val w = options.outWidth
    val h = options.outHeight
    check(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 32_000_000L) { "画面无效或尺寸过大" }
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (w / options.inSampleSize > 2560 || h / options.inSampleSize > 2560) options.inSampleSize *= 2
    val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { "电脑画面解码失败" }
    val metadata = copy(bytes = byteArrayOf(), width = w, height = h,
        screenWidth = screenWidth.takeIf { it > 0 } ?: w, screenHeight = screenHeight.takeIf { it > 0 } ?: h)
    DesktopPicture(metadata, bitmap.asImageBitmap(), SystemClock.elapsedRealtime() - started)
}

/** One foreground connection. Only this loop issues captures and consumes one-shot input. */
internal class ComputerPreview(
    private val repo: ComputerUseRepository,
    private val host: PcHostInfo,
    private val monitor: Int,
    private val peek: Boolean,
    private val lifecycle: Lifecycle,
    initialMode: String,
) {
    val id = UUID.randomUUID().toString()
    var picture by mutableStateOf<DesktopPicture?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var capturing by mutableStateOf(false)
        private set
    var sending by mutableStateOf(false)
        private set
    private var mode = initialMode
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var input: (suspend () -> Unit)? = null
    private var closed = false
    private var paused = false
    private fun active() = !closed && lifecycle.currentState == Lifecycle.State.RESUMED &&
        !repo.emergencyStop.value && repo.pings.value[host.id]?.emergencyStopActive != true &&
        repo.hosts.value.any { it == host }

    val canSend get() = picture != null && !sending && host.permissionLevel in listOf("operate", "admin")

    fun refresh() {
        if (!active()) return
        paused = false
        wake.trySend(Unit)
    }

    fun changeMode(value: String) {
        mode = value
        if (value != "manual") refresh()
    }

    fun send(operation: suspend (PcScreenFrame) -> Unit) {
        val shown = picture?.frame ?: return
        if (!canSend || !active()) return
        sending = true
        // Keep the revision that the user actually saw, even when a new capture is in flight.
        input = { operation(shown) }
        wake.trySend(Unit)
    }

    suspend fun run(onMonitors: (List<PcMonitorInfo>) -> Unit) {
        var failures = 0
        try {
            while (active()) {
                currentCoroutineContext().ensureActive()
                val action = input
                if (action != null) {
                    input = null
                    wake.tryReceive()
                    try {
                        action()
                        delay(160L)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        picture = null
                        error = "${e.message ?: "操作未确认"} · 请刷新后重新操作"
                        paused = true
                        wake.tryReceive()
                    } finally {
                        sending = false
                    }
                    if (paused) wake.receive()
                    continue
                }
                val started = SystemClock.elapsedRealtime()
                capturing = true
                try {
                    val live = mode == "stream"
                    val next = repo.captureScreenshot(host, if (live) 960 else 1080,
                        if (live) 60 else 72, monitor, peek).decode(started)
                    currentCoroutineContext().ensureActive()
                    if (!active()) break
                    if (next.frame.monitors.isNotEmpty()) onMonitors(next.frame.monitors)
                    picture = next
                    error = null
                    failures = 0
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    picture = null
                    input = null
                    sending = false
                    failures++
                    paused = failures >= 3
                    error = (e.message ?: "截屏失败").take(240) + if (paused) " · 已暂停，请刷新重试" else ""
                } finally {
                    capturing = false
                }
                if (paused || mode == "manual") {
                    wake.receive()
                } else {
                    val interval = if (mode == "stream") 350L else 2000L
                    val wait = if (failures > 0) 1000L * failures else
                        (interval - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(100L)
                    val requested = withTimeoutOrNull(wait) { wake.receive() }
                    if (requested == null && mode == "manual") wake.receive()
                }
            }
        } finally {
            closed = true
            input = null
            picture = null
            wake.close()
        }
    }
}

@Composable
internal fun rememberComputerPreview(
    repo: ComputerUseRepository,
    host: PcHostInfo?,
    monitor: Int,
    peek: Boolean,
    mode: String,
    onMonitors: (List<PcMonitorInfo>) -> Unit,
): ComputerPreview? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestMode by rememberUpdatedState(mode)
    val latestMonitors by rememberUpdatedState(onMonitors)
    var current by remember(repo, host, monitor, peek, lifecycle) { mutableStateOf<ComputerPreview?>(null) }
    LaunchedEffect(repo, host, monitor, peek, lifecycle) {
        if (host == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val session = ComputerPreview(repo, host, monitor, peek, lifecycle, latestMode)
            current = session
            try {
                session.run { latestMonitors(it) }
            } finally {
                current = null
            }
        }
    }
    return current
}
