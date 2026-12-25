package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolText
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.Role
import com.galiais.agent.ui.ds.SolChip
import com.galiais.agent.ui.ds.SolBadge
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolField
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolCard
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolSegmentItem
import com.galiais.agent.ui.ds.SolSkeleton
import com.galiais.agent.ui.ds.SolTabs
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.CompiledSduiNode
import com.galiais.agent.engine.HostPluginSduiPayload
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.HostPluginSnapshot
import com.galiais.agent.engine.PluginSurfaceViewMemory
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.arr
import com.galiais.agent.engine.compileSduiNodes
import com.galiais.agent.engine.objects
import com.galiais.agent.engine.sduiCompiledNodeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

internal val SAFE_RPC_METHOD_RE = Regex("^[a-zA-Z0-9._-]{1,64}$")
internal val SAFE_PLUGIN_SEG_RE = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")

/** 全局原生插件全屏路由导航器（支持任意页面内按钮一键跳转 `plugin://<pluginId>/<surfaceId>`）。 */
val LocalPluginNavigator = compositionLocalOf<((pluginId: String, surfaceId: String) -> Unit)?> { null }

/** 当前插件页持久视图状态记忆（跨导航保留滚动偏移、内部标签页索引、折叠项与表单输入）。 */
internal val LocalPluginSurfaceViewMemory = compositionLocalOf<PluginSurfaceViewMemory.Entry?> { null }

/** 标记当前是否处于竖向 `verticalScroll` 弹层容器内，避免嵌套 `KeepAliveTabHost` 保留离屏高图层。 */
internal val LocalInsideVerticalScroll = compositionLocalOf { false }

internal sealed interface SduiFormAction {
    data class Set(val key: String, val value: Any) : SduiFormAction
    object Reset : SduiFormAction
    data class Notify(val message: String) : SduiFormAction
    data class Copy(val text: String) : SduiFormAction
}

internal fun resolveSduiFormAction(action: JSONObject, form: Map<String, Any>): SduiFormAction {
    val type = action.optString("type")
    val text = action.optString("text")
    return when (type) {
        "set" -> {
            val key = action.optString("key")
            val value = action.opt("value")
            if (key.isNotBlank() && value != null) SduiFormAction.Set(key, value)
            else SduiFormAction.Notify("插件 set 动作缺少 key 或 value")
        }
        "reset" -> SduiFormAction.Reset
        "notify" -> SduiFormAction.Notify(interpolateSduiTemplate(action.optString("message").ifBlank { text }, form))
        "copy" -> SduiFormAction.Copy(interpolateSduiTemplate(text, form))
        else -> SduiFormAction.Notify("当前页面不支持插件动作「$type」")
    }
}

internal suspend fun applySduiFormAction(
    action: JSONObject,
    form: MutableMap<String, Any>,
    clipboard: Clipboard,
    notify: (String) -> Unit,
) {
    when (val result = resolveSduiFormAction(action, form)) {
        is SduiFormAction.Set -> form[result.key] = result.value
        SduiFormAction.Reset -> form.clear()
        is SduiFormAction.Notify -> if (result.message.isNotBlank()) notify(result.message)
        is SduiFormAction.Copy -> if (result.text.isNotBlank()) {
            clipboard.setClipEntry(ClipData.newPlainText("sdui", result.text).toClipEntry())
            notify("已复制到剪贴板")
        }
    }
}

internal fun parsePluginNavigateTarget(action: JSONObject, fallbackPluginId: String): Pair<String, String>? {
    val rawRoute = action.optString("route").trim()
    if (rawRoute.startsWith("plugin://", ignoreCase = true)) {
        val parts = rawRoute.substring(9).split("/", limit = 2)
        if (parts.size == 2 && SAFE_PLUGIN_SEG_RE.matches(parts[0]) && SAFE_PLUGIN_SEG_RE.matches(parts[1])) {
            return parts[0] to parts[1]
        }
    }
    val pid = action.optString("pluginId").trim().ifBlank { fallbackPluginId }
    val sid = action.optString("surfaceId").trim()
    return if (SAFE_PLUGIN_SEG_RE.matches(pid) && SAFE_PLUGIN_SEG_RE.matches(sid)) pid to sid else null
}

/** Refreshes keep the form. A change of owner discards the form and cancels its work. */
internal data class PluginSurfaceKey(
    val pluginId: String,
    val surfaceId: String,
    val cwd: String?,
    val slotId: String?,
    val slot: HostPluginUiSlot?,
    val generation: String,
    val mode: String,
    val grants: List<String>,
    val unavailable: String?,
) {
    fun canInvokeRpc(openedGeneration: String, openedCwd: String?): Boolean =
        unavailable == null && generation == openedGeneration && cwd == openedCwd && "rpc" in grants

    suspend fun invokeRpc(app: GaliaisApplication, method: String, params: JSONObject): JSONObject {
        require(SAFE_RPC_METHOD_RE.matches(method)) { "插件 RPC 方法名无效" }
        check("rpc" in grants) { "插件没有 RPC 权限" }
        return request(app) {
            app.hostOps.invokeHostPluginRpc(pluginId, method, params, generation)
        }
    }

    suspend fun <T> request(current: () -> PluginSurfaceKey, block: suspend () -> T): T {
        suspend fun checkCurrent() {
            currentCoroutineContext().ensureActive()
            if (unavailable != null || current() != this) throw CancellationException("插件页面已变化")
        }
        checkCurrent()
        return try {
            block().also { checkCurrent() }
        } catch (error: Exception) {
            checkCurrent()
            throw error
        }
    }

    suspend fun <T> request(app: GaliaisApplication, block: suspend () -> T) = request({
        app.extensions.hostPlugins.value.pluginSurfaceKey(app.runtime.snapshot.value, pluginId, surfaceId, cwd, slotId)
    }, block)
}

internal fun HostPluginSnapshot.pluginSurfaceKey(
    runtime: RuntimeSnapshot, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceKey {
    val plugin = plugins.firstOrNull { it.id == pluginId }
    val slot = slotId?.let { id -> plugin?.uiSlots?.firstOrNull { it.id == id } }
    val unavailable = when {
        !runtime.ready -> "运行环境未就绪"
        safeMode -> "安全模式已暂停插件"
        generationId.isBlank() -> "正在等待插件加载"
        plugin == null -> "插件已移除"
        !plugin.enabled || plugin.status != "active" -> "插件未运行"
        slotId != null && slot == null -> "插件入口已移除"
        surfaceId.isNotBlank() && plugin.surfaces.none { it.id == surfaceId } -> "插件页面已移除"
        else -> null
    }
    return PluginSurfaceKey(pluginId, surfaceId, cwd, slotId, slot, generationId, runtime.mode,
        plugin?.grantedCapabilities.orEmpty(), unavailable)
}

@Composable
internal fun rememberPluginSurfaceKey(
    app: GaliaisApplication, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceKey {
    val runtime by app.runtime.snapshot.collectAsState()
    val host by app.extensions.hostPlugins.collectAsState()
    return remember(runtime.ready, runtime.mode, host, pluginId, surfaceId, cwd, slotId) {
        host.pluginSurfaceKey(runtime, pluginId, surfaceId, cwd, slotId)
    }
}

internal fun sduiNodeKey(node: JSONObject, index: Int): String = sduiCompiledNodeKey(node, index)

internal fun collectSduiServerFormValues(
    nodes: List<CompiledSduiNode>,
    out: MutableMap<String, String> = LinkedHashMap(),
    depth: Int = 0,
): Map<String, String> {
    if (depth > 24) return out
    for (node in nodes) {
        val raw = node.raw
        when (node.type) {
            "input", "textarea" -> {
                val k = raw.optString("key", "input")
                out[k] = "s:${raw.optString("value")}"
            }
            "toggle", "switch" -> {
                val k = raw.optString("key", raw.optString("label"))
                out[k] = "b:${raw.optBoolean("value", false)}"
            }
            "checkbox" -> {
                val k = raw.optString("key").ifBlank { raw.optString("label", node.type) }
                out[k] = "b:${raw.optBoolean("checked", raw.optBoolean("value"))}"
            }
            "number", "number_field" -> {
                val k = raw.optString("key").ifBlank { raw.optString("label", "number") }
                out[k] = "n:${raw.optDouble("value", 0.0)}"
            }
            "slider" -> {
                val k = raw.optString("key", raw.optString("label", "slider"))
                out[k] = "n:${raw.optDouble("value", Double.NaN)}"
            }
            "select", "segmented", "chips", "radio", "combobox", "multi_select" -> {
                val k = raw.optString("key", raw.optString("label", "select"))
                out[k] = if (raw.has("values")) {
                    "l:${raw.optJSONArray("values")?.toString().orEmpty()}"
                } else {
                    "s:${raw.optString("value")}"
                }
            }
            "checklist" -> {
                val k = raw.optString("key", "checklist")
                val checked = raw.arr("items").objects().mapIndexedNotNull { idx, item ->
                    if (item.optBoolean("checked", false)) item.optString("id").ifBlank { "c$idx" } else null
                }.joinToString(",")
                out[k] = "c:$checked"
            }
        }
        if (node.children.isNotEmpty()) collectSduiServerFormValues(node.children, out, depth + 1)
        if (node.tabs.isNotEmpty()) {
            node.tabs.forEach { tab ->
                if (tab.children.isNotEmpty()) collectSduiServerFormValues(tab.children, out, depth + 1)
            }
        }
    }
    return out
}

internal class PluginSurfaceState(
    val owner: PluginSurfaceKey,
    val viewMemory: PluginSurfaceViewMemory.Entry,
    initialPayload: HostPluginSduiPayload? = null,
    initialStale: Boolean = false,
) {
    val form = mutableStateMapOf<String, Any>().apply { putAll(viewMemory.formValues) }
    var payload by mutableStateOf(initialPayload)
    var loading by mutableStateOf(initialPayload == null && owner.unavailable == null)
    var manualRefreshing by mutableStateOf(false)
    private var busyActionCount by mutableIntStateOf(0)
    val actionBusy: Boolean get() = busyActionCount > 0
    var stalePreview by mutableStateOf(initialStale)
    var error by mutableStateOf(owner.unavailable)
    var reload by mutableIntStateOf(0)
    private val fetchEpochCounter = AtomicLong(0L)
    private var appliedEpoch: Long = 0L
    internal val silentSyncRequests = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    init {
        if (initialPayload != null) {
            reconcileFormStateWithPayload(initialPayload)
        }
    }

    val showHeaderProgress: Boolean get() = manualRefreshing || actionBusy

    fun nextFetchEpoch(): Long = fetchEpochCounter.incrementAndGet()

    fun onActionBusyDelta(busy: Boolean) {
        if (busy) busyActionCount++ else busyActionCount = (busyActionCount - 1).coerceAtLeast(0)
    }

    fun requestForceRefresh() {
        reload++
    }

    fun requestSilentSync() {
        silentSyncRequests.tryEmit(Unit)
    }

    fun reconcileFormStateWithPayload(next: HostPluginSduiPayload) {
        val compiled = next.compiledNodes.takeIf { it.isNotEmpty() || next.nodes.isEmpty() }
            ?: compileSduiNodes(next.nodes)
        val serverFields = collectSduiServerFormValues(compiled)
        val deadKeys = viewMemory.lastServerFormValues.keys.filter { it !in serverFields }
        deadKeys.forEach { k ->
            viewMemory.lastServerFormValues.remove(k)
            form.remove(k)
        }
        serverFields.forEach { (k, newSig) ->
            val prevSig = viewMemory.lastServerFormValues[k]
            if (prevSig != null && prevSig != newSig) {
                form.remove(k)
            }
            viewMemory.lastServerFormValues[k] = newSig
        }
    }

    fun tryApplyPayload(epoch: Long, next: HostPluginSduiPayload?, clearError: Boolean = true): Boolean {
        if (epoch < appliedEpoch) return false
        appliedEpoch = epoch
        stalePreview = false
        loading = false
        if (clearError) error = null
        if (next != null) {
            reconcileFormStateWithPayload(next)
            if (!next.hasSameContentAs(payload)) {
                payload = next
            }
        } else {
            payload = null
        }
        return true
    }

    fun tryApplyError(epoch: Long, message: String, forceShow: Boolean) {
        if (epoch < appliedEpoch) return
        if (payload == null || forceShow) {
            error = message
        }
    }

    fun applyInlineSurface(next: HostPluginSduiPayload) {
        tryApplyPayload(nextFetchEpoch(), next, clearError = true)
    }

    fun syncFormToMemory() {
        viewMemory.formValues.clear()
        viewMemory.formValues.putAll(form)
    }
}

@Composable
internal fun rememberPluginSurface(
    app: GaliaisApplication, pluginId: String, surfaceId: String, cwd: String?, slotId: String? = null,
): PluginSurfaceState {
    val owner = rememberPluginSurfaceKey(app, pluginId, surfaceId, cwd, slotId)
    val effectiveCwd = cwd ?: app.settings.state.value.defaultCwd
    val state = remember(owner, effectiveCwd) {
        val viewMem = app.extensions.surfaceViewMemory.forSurface(
            mode = owner.mode,
            generationId = owner.generation,
            cwd = effectiveCwd,
            pluginId = pluginId,
            surfaceId = surfaceId,
            slotId = slotId.orEmpty(),
        )
        val (cached, isStale) = if (owner.unavailable == null) {
            app.extensions.surfaceCache.peekForOpen(
                mode = owner.mode,
                generationId = owner.generation,
                cwd = effectiveCwd,
                pluginId = pluginId,
                surfaceId = surfaceId,
                slotId = slotId.orEmpty(),
            )
        } else {
            null to false
        }
        PluginSurfaceState(
            owner = owner,
            viewMemory = viewMem,
            initialPayload = cached?.payload,
            initialStale = isStale,
        )
    }
    DisposableEffect(state) {
        onDispose {
            if (state.owner.unavailable == null) state.syncFormToMemory()
        }
    }
    val pageVisible = LocalPageAnimationsActive.current
    val lifecycleOwner = LocalLifecycleOwner.current

    suspend fun fetchSurface(
        silent: Boolean,
        forceRefresh: Boolean = false,
        bypassInflightDedup: Boolean = false,
    ): HostPluginSduiPayload? {
        val params = if (silent) JSONObject().put("silent", true) else JSONObject()
        val prev = state.payload
        val ifRev = if (forceRefresh || state.stalePreview || prev == null) "" else prev.revision
        return owner.request(app) {
            when {
                surfaceId.isNotBlank() -> app.extensions.renderHostPluginSurface(
                    pluginId = pluginId,
                    surfaceId = surfaceId,
                    cwd = effectiveCwd,
                    params = params,
                    ifRevision = ifRev,
                    previous = prev,
                    forceRefresh = forceRefresh,
                    bypassInflightDedup = bypassInflightDedup,
                )
                owner.slot?.hasRender == true -> app.extensions.renderHostPluginSlot(
                    pluginId = pluginId,
                    slotId = owner.slot.id,
                    cwd = effectiveCwd,
                    context = params,
                    ifRevision = ifRev,
                    previous = prev,
                    forceRefresh = forceRefresh,
                )
                else -> null
            }
        }
    }

    // 首帧（含 SWR 命中）与用户手动强刷：
    // - 命中缓存时首帧即刻展示，后台静默校验 revision，绝不闪 loading/进度条；
    // - 仅冷启动无缓存或显式点击刷新按钮时展示加载态。
    LaunchedEffect(owner, state.reload) {
        if (owner.unavailable != null) return@LaunchedEffect
        val manual = state.reload > 0
        val cold = state.payload == null
        val epoch = state.nextFetchEpoch()
        if (cold) state.loading = true
        if (manual) state.manualRefreshing = true
        state.error = null
        try {
            val useSilent = !manual && !cold && !state.stalePreview
            val next = fetchSurface(
                silent = useSilent,
                forceRefresh = manual,
                bypassInflightDedup = manual,
            )
            state.tryApplyPayload(epoch, next, clearError = true)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            state.tryApplyError(epoch, e.message ?: "插件页面加载失败", forceShow = manual)
        } finally {
            state.loading = false
            state.manualRefreshing = false
        }
    }

    // 合并静默刷新队列（RPC 响应 / 服务端 invalidateSurface）：绕过旧轮询去重、零闪烁。
    LaunchedEffect(owner) {
        if (owner.unavailable != null) return@LaunchedEffect
        state.silentSyncRequests.collect {
            if (state.manualRefreshing) return@collect
            val epoch = state.nextFetchEpoch()
            try {
                val next = fetchSurface(
                    silent = true,
                    forceRefresh = false,
                    bypassInflightDedup = true,
                )
                if (next != null) {
                    state.tryApplyPayload(epoch, next, clearError = true)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // 静默同步偶发失败保留现有已渲染内容，不闪红报错
            }
        }
    }

    // 服务端主动推送失效刷新（ctx.ui.invalidateSurface）：离屏暂存并在恢复可见后补刷，零闪烁
    val latestPageVisible by rememberUpdatedState(pageVisible)
    var pendingInvalidation by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner) {
        if (owner.unavailable != null) return@LaunchedEffect
        app.extensions.surfaceInvalidations.collect { ev ->
            if (ev.pluginId == owner.pluginId && (ev.surfaceId.isBlank() || ev.surfaceId == owner.surfaceId || ev.surfaceId == owner.slot?.id)) {
                if (latestPageVisible) state.requestSilentSync() else pendingInvalidation = true
            }
        }
    }
    LaunchedEffect(owner, pageVisible) {
        if (owner.unavailable == null && pageVisible && pendingInvalidation) {
            pendingInvalidation = false
            state.requestSilentSync()
        }
    }

    // 静默增量实时数据轮询：仅当页面处于前台可见且插件声明 refreshIntervalMs >= 1000ms 时触发，
    // 透传 ifRevision 实现无变化零传输，全程不切 loading、不闪顶部进度条、不重置滚动与 Tab 状态。
    val refreshIntervalMs = state.payload?.refreshIntervalMs ?: 0
    LaunchedEffect(owner, refreshIntervalMs, pageVisible) {
        if (owner.unavailable != null || refreshIntervalMs < 1_000 || !pageVisible) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(refreshIntervalMs.toLong())
                if (state.loading || state.manualRefreshing) continue
                val epoch = state.nextFetchEpoch()
                try {
                    val next = fetchSurface(
                        silent = true,
                        forceRefresh = false,
                        bypassInflightDedup = false,
                    )
                    if (next != null) {
                        state.tryApplyPayload(epoch, next, clearError = true)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // 后台静默轮询偶发超时/抖动时保留当前已渲染数据，避免整页闪红报错
                }
            }
        }
    }
    return state
}

@Composable
internal fun pluginActionHandler(
    app: GaliaisApplication,
    owner: PluginSurfaceKey,
    form: MutableMap<String, Any>,
    refresh: () -> Unit,
    onOpenSurface: (String, String) -> Unit,
    onOpenPanel: (String, ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
    onDismiss: () -> Unit = {},
    sessionId: String? = null,
    onSilentSync: (() -> Unit)? = null,
    onInlineSurface: ((HostPluginSduiPayload) -> Unit)? = null,
    onActionBusyChange: ((Boolean) -> Unit)? = null,
    previousPayload: (() -> HostPluginSduiPayload?)? = null,
): (JSONObject) -> Unit {
    val scope = key(owner, sessionId) { rememberCoroutineScope() }
    val clipboard = LocalClipboard.current
    val navigate = LocalPluginNavigator.current
    val pluginId = owner.pluginId
    val latestRefresh by rememberUpdatedState(refresh)
    val latestPostSync by rememberUpdatedState(onSilentSync ?: refresh)
    val latestOpenSurface by rememberUpdatedState(onOpenSurface)
    val latestOpenPanel by rememberUpdatedState(onOpenPanel)
    val latestInjectPrompt by rememberUpdatedState(onInjectPrompt)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val latestInlineSurface by rememberUpdatedState(onInlineSurface)
    val latestBusyChange by rememberUpdatedState(onActionBusyChange)
    val latestPrevPayload by rememberUpdatedState(previousPayload)
    val latestNavigate by rememberUpdatedState(navigate)

    fun inject(text: String) {
        if (text.isBlank()) return
        val injector = latestInjectPrompt
        if (injector == null) app.conversations.notify("请在聊天页使用此操作")
        else {
            injector(text)
            latestDismiss()
        }
    }
    return remember(owner, sessionId, form, clipboard) {
        { action ->
            scope.launch {
                val busyCb = latestBusyChange
                var markedBusy = false
                val busyIndicatorJob = if (busyCb != null && action.optString("type") in setOf("rpc", "command", "panel")) {
                    launch {
                        delay(240L)
                        markedBusy = true
                        busyCb(true)
                    }
                } else null
                try {
                    owner.request(app) {
                        when (action.optString("type")) {
                            "refresh" -> latestRefresh()
                            "rpc" -> {
                                val method = action.optString("method").trim()
                                val params = JSONObject(action.optJSONObject("params")?.toString() ?: "{}")
                                form.forEach { (k, v) -> if (!params.has(k)) params.put(k, v) }
                                val res = owner.invokeRpc(app, method, params)
                                val message = res.optString("notice").ifBlank { res.optString("message") }
                                if (message.isNotBlank()) app.conversations.notify(message)
                                val inlineSurfaceJson = res.optJSONObject("surface")
                                val inlineCb = latestInlineSurface
                                if (inlineSurfaceJson != null && inlineCb != null) {
                                    val compiled = withContext(Dispatchers.Default) {
                                        HostPluginSduiPayload.fromJson(inlineSurfaceJson, latestPrevPayload?.invoke())
                                    }
                                    if (owner.unavailable == null) {
                                        val effectiveCwd = owner.cwd ?: app.settings.state.value.defaultCwd
                                        app.extensions.surfaceCache.put(
                                            mode = owner.mode,
                                            generationId = owner.generation,
                                            cwd = effectiveCwd,
                                            pluginId = owner.pluginId,
                                            surfaceId = owner.surfaceId,
                                            payload = compiled,
                                            slotId = owner.slotId.orEmpty(),
                                        )
                                    }
                                    inlineCb(compiled)
                                } else {
                                    latestPostSync()
                                }
                            }
                            "command" -> {
                                val cmd = action.optString("command").trim()
                                require(cmd.isNotBlank()) { "缺少插件命令" }
                                val res = owner.request(app) {
                                    app.extensions.runHostPluginCommand(pluginId, cmd, action.optString("args"), owner.cwd, sessionId)
                                }
                                when {
                                    res.kind == "prompt" -> inject(res.prompt)
                                    res.kind == "artifact" && res.content.isNotBlank() -> {
                                        val kind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                                        latestOpenPanel(pluginId, ChatArtifact("hostcmd:$pluginId:$cmd", "hostcmd-$pluginId-$cmd",
                                            res.title.ifBlank { "/$cmd" }, kind, kind.extension, res.content))
                                    }
                                    else -> app.conversations.notify(res.message.ifBlank { "/$cmd 已执行" })
                                }
                                latestPostSync()
                            }
                            "panel" -> {
                                val id = action.optString("panelId").trim()
                                require(id.isNotBlank()) { "缺少插件面板" }
                                val panel = owner.request(app) { app.extensions.renderHostPluginPanel(pluginId, id, owner.cwd) }
                                latestOpenPanel(pluginId, panel)
                            }
                            "surface", "navigate" -> {
                                val route = action.optString("type") == "navigate"
                                val target = if (route) parsePluginNavigateTarget(action, pluginId)
                                    else action.optString("surfaceId").trim().takeIf(String::isNotBlank)?.let { pluginId to it }
                                requireNotNull(target) { "插件页面地址无效" }
                                val nav = latestNavigate
                                if (nav != null && (route || action.optBoolean("fullScreen", false))) {
                                    latestDismiss()
                                    nav(target.first, target.second)
                                } else latestOpenSurface(target.first, target.second)
                            }
                            "prompt" -> inject(interpolateSduiTemplate(action.optString("text"), form))
                            "submit" -> {
                                val prefix = interpolateSduiTemplate(action.optString("prefix").ifBlank { "表单内容" }, form)
                                inject(prefix + "\n" + form.entries.joinToString("\n") { (k, v) -> "- $k: $v" })
                            }
                            else -> applySduiFormAction(action, form, clipboard, app.conversations::notify)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    app.conversations.notify(e.message ?: "插件操作失败")
                } finally {
                    busyIndicatorJob?.cancel()
                    if (markedBusy) busyCb?.invoke(false)
                }
            }
        }
    }
}

private sealed interface SlotCardFetchResult {
    data class Visible(val payload: HostPluginSduiPayload) : SlotCardFetchResult
    object Hidden : SlotCardFetchResult
    object Error : SlotCardFetchResult
}

internal fun HostPluginUiSlot.launchAction(fullScreen: Boolean = false): JSONObject? = when {
    !surfaceId.isNullOrBlank() -> JSONObject().put("type", "surface").put("surfaceId", surfaceId).put("fullScreen", fullScreen)
    !panelId.isNullOrBlank() -> JSONObject().put("type", "panel").put("panelId", panelId)
    !command.isNullOrBlank() -> JSONObject().put("type", "command").put("command", command)
    else -> null
}

@Composable
internal fun rememberPluginCards(
    app: GaliaisApplication, slots: List<HostPluginUiSlot>, cwd: String?, refresh: Int,
): List<Triple<String, String, HostPluginSduiPayload>> {
    if (slots.isEmpty()) return emptyList()
    val runtime by app.runtime.snapshot.collectAsState()
    val host by app.extensions.hostPlugins.collectAsState()
    val pageVisible = LocalPageAnimationsActive.current
    val latestPageVisible by rememberUpdatedState(pageVisible)
    val lifecycleOwner = LocalLifecycleOwner.current
    if (!runtime.ready || host.safeMode) return emptyList()
    val effectiveCwd = cwd ?: app.settings.state.value.defaultCwd
    val owners = remember(slots, host, runtime.mode, effectiveCwd) {
        slots.filter { it.hasRender }.map { host.pluginSurfaceKey(runtime, it.pluginId, "", effectiveCwd, it.id) }
            .filter { it.unavailable == null }
    }
    val limit = remember { Semaphore(3) }
    val cards = mutableListOf<Triple<String, String, HostPluginSduiPayload>>()
    for (owner in owners) key(owner) {
        val slot = checkNotNull(owner.slot)
        var payload by remember {
            val cached = app.extensions.surfaceCache.peekForOpen(
                mode = owner.mode,
                generationId = owner.generation,
                cwd = effectiveCwd,
                pluginId = owner.pluginId,
                surfaceId = "",
                slotId = slot.id,
            ).first?.payload?.takeIf { !it.hidden && it.nodes.isNotEmpty() }
            mutableStateOf(cached)
        }
        var pendingInvalidation by remember { mutableStateOf(false) }

        suspend fun fetchCard(forceRefresh: Boolean = false): SlotCardFetchResult = try {
            val res = limit.withPermit {
                owner.request(app) {
                    app.extensions.renderHostPluginSlot(
                        pluginId = owner.pluginId,
                        slotId = slot.id,
                        cwd = effectiveCwd,
                        previous = payload,
                        forceRefresh = forceRefresh,
                    )
                }
            }
            if (!res.hidden && res.nodes.isNotEmpty()) SlotCardFetchResult.Visible(res)
            else SlotCardFetchResult.Hidden
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            SlotCardFetchResult.Error
        }

        fun applyResult(result: SlotCardFetchResult, clearOnErrorIfCold: Boolean = false) {
            when (result) {
                is SlotCardFetchResult.Visible -> if (!result.payload.hasSameContentAs(payload)) payload = result.payload
                SlotCardFetchResult.Hidden -> payload = null
                SlotCardFetchResult.Error -> if (clearOnErrorIfCold && payload == null) payload = null
            }
        }

        LaunchedEffect(refresh) {
            applyResult(fetchCard(forceRefresh = refresh > 0), clearOnErrorIfCold = true)
        }
        LaunchedEffect(owner) {
            app.extensions.surfaceInvalidations.collect { ev ->
                if (ev.pluginId == owner.pluginId && (ev.surfaceId.isBlank() || ev.surfaceId == slot.id)) {
                    if (latestPageVisible) applyResult(fetchCard(forceRefresh = false))
                    else pendingInvalidation = true
                }
            }
        }
        LaunchedEffect(owner, pageVisible) {
            if (pageVisible && pendingInvalidation) {
                pendingInvalidation = false
                applyResult(fetchCard(forceRefresh = false))
            }
        }
        val cardRefreshMs = payload?.refreshIntervalMs ?: 0
        LaunchedEffect(owner, cardRefreshMs, pageVisible) {
            if (cardRefreshMs < 1_000 || !pageVisible) return@LaunchedEffect
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(cardRefreshMs.toLong())
                    applyResult(fetchCard(forceRefresh = false))
                }
            }
        }
        payload?.let { cards += Triple(owner.pluginId, slot.id, it) }
    }
    return cards
}

/** 原生风格骨架占位（仅在首次冷启动无任何内存/磁盘缓存时展示，消除纯文字加载感）。 */
@Composable
internal fun PluginSurfaceSkeleton(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SolSkeleton(Modifier.weight(1f).height(76.dp))
            SolSkeleton(Modifier.weight(1f).height(76.dp))
        }
        SolSkeleton(Modifier.fillMaxWidth().height(116.dp))
        SolSkeleton(Modifier.fillMaxWidth().height(156.dp))
    }
}

/**
 * 虚拟化原生插件 SDUI 视口：
 * - 顶层采用 `LazyColumn` 按视口按需组合，长页面/多图表不再一次性全量加载；
 * - 顶层 `tabs` 节点自动提升其活动页签子节点进入 `LazyColumn`，每个卡片与图表独立虚拟化并保留页签记忆；
 * - 跨导航自动恢复滚动偏移与内部状态，配合 `@Immutable CompiledSduiNode` 实现无变化子树零重组。
 */
@Composable
@UiComposable
internal fun PluginSurfaceViewport(
    state: PluginSurfaceState,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
    bottomPadding: Dp = 20.dp,
    onBackFallback: (() -> Unit)? = null,
    emptySlotContent: (@Composable () -> Unit)? = null,
) {
    val payload = state.payload
    val error = state.error
    val loading = state.loading
    val viewMemory = state.viewMemory
    val compiledNodes = remember(payload) {
        payload?.compiledNodes?.takeIf { it.isNotEmpty() || payload.nodes.isEmpty() }
            ?: payload?.nodes?.let { compileSduiNodes(it) }.orEmpty()
    }
    val listState = key(viewMemory) {
        val ls = rememberLazyListState(
            initialFirstVisibleItemIndex = viewMemory.scrollIndex,
            initialFirstVisibleItemScrollOffset = viewMemory.scrollOffset,
        )
        DisposableEffect(ls, viewMemory) {
            onDispose {
                viewMemory.scrollIndex = ls.firstVisibleItemIndex
                viewMemory.scrollOffset = ls.firstVisibleItemScrollOffset
            }
        }
        ls
    }
    val topTabSelection = remember(viewMemory) { mutableStateMapOf<String, Int>() }
    val topLevelTabSpecs = remember(compiledNodes) {
        compiledNodes.mapNotNull { node ->
            if (node.type == "tabs" && node.tabs.isNotEmpty()) {
                val tabsIdentity = node.raw.optString("id").trim().ifBlank { node.key }
                val hasActive = node.raw.has("activeIndex")
                val active = if (hasActive) node.raw.optInt("activeIndex", 0).coerceIn(0, node.tabs.lastIndex) else -1
                val initial = node.raw.optInt("initialIndex", 0).coerceIn(0, node.tabs.lastIndex)
                Triple(tabsIdentity, hasActive to active, initial to node.tabs.lastIndex)
            } else null
        }
    }
    LaunchedEffect(topLevelTabSpecs, viewMemory) {
        topLevelTabSpecs.forEach { (tabsIdentity, activePair, initialPair) ->
            val (hasActive, controlledIdx) = activePair
            val (serverInitial, lastIdx) = initialPair
            if (hasActive) {
                topTabSelection[tabsIdentity] = controlledIdx
                viewMemory.tabIndices[tabsIdentity] = controlledIdx
                viewMemory.lastServerTabIndices[tabsIdentity] = controlledIdx
            } else {
                val prev = viewMemory.lastServerTabIndices[tabsIdentity]
                if (prev != null && prev != serverInitial) {
                    topTabSelection[tabsIdentity] = serverInitial
                    viewMemory.tabIndices[tabsIdentity] = serverInitial
                    viewMemory.lastServerTabIndices[tabsIdentity] = serverInitial
                } else {
                    viewMemory.lastServerTabIndices.putIfAbsent(tabsIdentity, serverInitial)
                    topTabSelection[tabsIdentity]?.let { cur ->
                        val clamped = cur.coerceIn(0, lastIdx)
                        if (clamped != cur) topTabSelection[tabsIdentity] = clamped
                    }
                }
            }
        }
    }

    CompositionLocalProvider(LocalPluginSurfaceViewMemory provides viewMemory) {
        when {
            loading && payload == null -> {
                Box(
                    modifier = modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    PluginSurfaceSkeleton()
                }
            }
            error != null && payload == null -> {
                Box(
                    modifier = modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(12.dp), color = G.dangerTint) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (state.owner.unavailable == null) {
                                    CompactActionButton("重试", primary = true, onClick = { state.requestForceRefresh() })
                                }
                                if (onBackFallback != null) {
                                    SecondaryPillButton("返回上一页", onClick = onBackFallback)
                                }
                            }
                        }
                    }
                }
            }
            payload != null && compiledNodes.isNotEmpty() -> {
                LazyColumn(
                    state = listState,
                    modifier = modifier
                        .fillMaxSize()
                        .solLazyListEdgeFade(listState),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = bottomPadding),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (error != null) {
                        item(key = "err:surface", contentType = "error") {
                            Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                                Text(error, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(10.dp))
                            }
                        }
                    }
                    compiledNodes.forEach { node ->
                        if (node.type == "tabs" && node.tabs.isNotEmpty()) {
                            val tabsIdentity = node.raw.optString("id").trim().ifBlank { node.key }
                            val hasActive = node.raw.has("activeIndex")
                            val serverInitial = node.raw.optInt("initialIndex", 0).coerceIn(0, node.tabs.lastIndex)
                            val prevServerInitial = viewMemory.lastServerTabIndices[tabsIdentity]
                            val activeIdx = when {
                                hasActive -> node.raw.optInt("activeIndex", 0).coerceIn(0, node.tabs.lastIndex)
                                prevServerInitial != null && prevServerInitial != serverInitial -> serverInitial
                                else -> (topTabSelection[tabsIdentity]
                                    ?: viewMemory.tabIndices[tabsIdentity]
                                    ?: serverInitial).coerceIn(0, node.tabs.lastIndex)
                            }
                            item(key = "tabs-bar:${node.key}", contentType = "tabs-bar") {
                                val entries = remember(node.signature) {
                                    node.tabs.mapIndexed { idx, tab -> SolSegmentItem(idx, tab.label) }
                                }
                                SolTabs(
                                    items = entries,
                                    selected = activeIdx,
                                    onSelect = { idx ->
                                        topTabSelection[tabsIdentity] = idx
                                        viewMemory.tabIndices[tabsIdentity] = idx
                                        node.tabs.getOrNull(idx)?.action?.let(onAction)
                                    },
                                )
                            }
                            val activeTab = node.tabs[activeIdx]
                            items(
                                items = activeTab.children,
                                key = { child -> "tab-child:${node.key}:t$activeIdx:${child.key}" },
                                contentType = { child -> child.type },
                            ) { child ->
                                PluginCompiledSduiNode(
                                    compiled = child,
                                    formState = state.form,
                                    onAction = onAction,
                                )
                            }
                        } else {
                            item(key = "node:${node.key}", contentType = node.type) {
                                PluginCompiledSduiNode(
                                    compiled = node,
                                    formState = state.form,
                                    onAction = onAction,
                                )
                            }
                        }
                    }
                }
            }
            emptySlotContent != null -> {
                Box(
                    modifier = modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    emptySlotContent()
                }
            }
            !loading -> {
                Box(
                    modifier = modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text("该插件暂未输出可展示节点。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
            }
        }
    }
}

/**
 * Galiais 声明式原生 Jetpack Compose SDUI 渲染器：
 * 直接将插件通过 `ctx.ui.registerSurface / registerSlot` 返回的安全 JSON AST 渲染为原生 Compose 界面，
 * 零 WebView 开销、完全跟随宿主配色与圆角规范，并支持 RPC/命令/面板/页面/剪贴板双向交互。
 */
@Composable
@UiComposable
fun PluginSduiSheet(
    app: GaliaisApplication,
    pluginId: String,
    surfaceId: String,
    cwd: String?,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit = { _, _ -> },
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit = { _, _ -> },
    onInjectPrompt: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val state = rememberPluginSurface(app, pluginId, surfaceId, cwd)
    val payload = state.payload
    val error = state.error
    val loading = state.loading
    val navigate = LocalPluginNavigator.current
    val dispatch = pluginActionHandler(
        app = app,
        owner = state.owner,
        form = state.form,
        refresh = { state.requestForceRefresh() },
        onOpenSurface = onOpenSurface,
        onOpenPanel = onOpenPanel,
        onInjectPrompt = onInjectPrompt,
        onDismiss = onDismiss,
        onSilentSync = { state.requestSilentSync() },
        onInlineSurface = { state.applyInlineSurface(it) },
        onActionBusyChange = { state.onActionBusyDelta(it) },
        previousPayload = { state.payload },
    )
    val compiledNodes = remember(payload) {
        payload?.compiledNodes?.takeIf { it.isNotEmpty() || payload.nodes.isEmpty() }
            ?: payload?.nodes?.let { compileSduiNodes(it) }.orEmpty()
    }
    GaliaisSheet(onDismissRequest = onDismiss) {
        CompositionLocalProvider(
            LocalPluginSurfaceViewMemory provides state.viewMemory,
            LocalInsideVerticalScroll provides true,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            payload?.title?.ifBlank { surfaceId } ?: surfaceId,
                            style = SolTheme.typography.titleLarge,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        payload?.subtitle?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (navigate != null) {
                        IconButton(
                            onClick = {
                                onDismiss()
                                navigate(pluginId, surfaceId)
                            },
                            modifier = Modifier.size(38.dp),
                        ) {
                            SolIcon(GaliaisIcons.Maximize, contentDescription = "全屏打开", tint = G.inkMuted, modifier = Modifier.size(17.dp))
                        }
                    }
                    IconButton(
                        onClick = { state.requestForceRefresh() },
                        enabled = !state.manualRefreshing && state.owner.unavailable == null,
                        modifier = Modifier.size(38.dp),
                    ) {
                        SolIcon(
                            GaliaisIcons.Refresh,
                            contentDescription = "刷新",
                            tint = if (state.manualRefreshing) G.inkSubtle else G.inkMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                HeaderProgressSlot(state.showHeaderProgress)
                when {
                    loading && payload == null -> PluginSurfaceSkeleton()
                    error != null && payload == null -> Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                    else -> {
                        if (error != null) Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                        compiledNodes.forEach { compiled ->
                            key(compiled.key) {
                                PluginCompiledSduiNode(compiled = compiled, formState = state.form, onAction = dispatch)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 直接渲染已预加载好的首页/工具箱插件 SDUI 卡片（不占位、支持全量交互动作；embedded=true 时不套外层 CrispCard）。 */
@Composable
@UiComposable
fun PluginSduiBannerCard(
    app: GaliaisApplication,
    pluginId: String,
    slotId: String,
    payload: HostPluginSduiPayload,
    cwd: String?,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onRefresh: () -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
    embedded: Boolean = false,
) {
    if (payload.hidden || payload.nodes.isEmpty()) return
    val owner = rememberPluginSurfaceKey(app, pluginId, "", cwd, slotId)
    if (owner.unavailable != null) return
    val form = remember(owner) { mutableStateMapOf<String, Any>() }
    val dispatch = pluginActionHandler(app, owner, form, onRefresh, onOpenSurface, onOpenPanel, onInjectPrompt)
    val compiledNodes = remember(payload) {
        payload.compiledNodes.takeIf { it.isNotEmpty() || payload.nodes.isEmpty() }
            ?: compileSduiNodes(payload.nodes)
    }

    val innerContent: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (payload.title.isNotBlank()) {
                Text(
                    payload.title,
                    style = SolTheme.typography.titleSmall,
                    color = G.ink,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            compiledNodes.forEach { compiled ->
                key(compiled.key) {
                    PluginCompiledSduiNode(compiled = compiled, formState = form, onAction = dispatch)
                }
            }
        }
    }
    if (embedded) innerContent() else CrispCard(padding = PaddingValues(13.dp)) { innerContent() }
}

/** 通用工具栏/顶栏/快捷条插件槽位：无插件注册时零渲染、零占位。 */
@Composable
fun PluginSlotActionBar(
    app: GaliaisApplication,
    slotName: String,
    cwd: String?,
    sessionId: String? = null,
    scrollable: Boolean = false,
    darkStyle: Boolean = false,
    modifier: Modifier = Modifier,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val slots = remember(hostPlugins, slotName) { app.extensions.activePluginUiSlots(slotName) }
    if (!runtime.ready || slots.isEmpty()) return
    val rowMod = if (scrollable) modifier.horizontalScroll(rememberScrollState()) else modifier
    Row(
        modifier = rowMod,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        slots.take(6).forEach { slot ->
            val owner = hostPlugins.pluginSurfaceKey(runtime, slot.pluginId, "", cwd, slot.id)
            if (owner.unavailable != null) return@forEach
            key(slot.pluginId, slot.id) {
                val dispatch = pluginActionHandler(
                    app, owner, remember(owner) { mutableStateMapOf() }, {}, onOpenSurface, onOpenPanel,
                    onInjectPrompt = onInjectPrompt, sessionId = sessionId,
                )
                val pillText = slot.badge.takeIf { it.isNotBlank() } ?: slot.label
                TagPill(
                    text = pillText,
                    fg = if (darkStyle) DarkOverlayTokens.accent else G.accent,
                    bg = if (darkStyle) DarkOverlayTokens.chrome else G.accentContainer,
                    border = if (darkStyle) DarkOverlayTokens.trackInactive else null,
                    onClick = {
                        slot.launchAction()?.let(dispatch) ?: app.conversations.notify("插件入口未绑定操作")
                    },
                )
            }
        }
    }
}

/** 通用卡片/横幅/区块插件槽位：预加载后仅对非隐藏且非空卡片渲染，无插件时完全不占位。 */
@Composable
fun PluginSlotBannerColumn(
    app: GaliaisApplication,
    slotName: String,
    cwd: String?,
    modifier: Modifier = Modifier,
    onOpenSurface: (pluginId: String, surfaceId: String) -> Unit,
    onOpenPanel: (pluginId: String, artifact: ChatArtifact) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val slots = remember(hostPlugins, slotName) { app.extensions.activePluginUiSlots(slotName) }
    var refreshSeq by remember(slotName) { mutableIntStateOf(0) }
    val visibleCards = rememberPluginCards(app, slots, cwd, refreshSeq)

    if (visibleCards.isEmpty()) return
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(10.dp))) {
        visibleCards.forEach { (pid, sid, payload) ->
            key(pid, sid) {
                PluginSduiBannerCard(
                    app = app,
                    pluginId = pid,
                    slotId = sid,
                    payload = payload,
                    cwd = cwd,
                    onOpenSurface = onOpenSurface,
                    onOpenPanel = onOpenPanel,
                    onRefresh = { refreshSeq += 1 },
                    onInjectPrompt = onInjectPrompt,
                )
            }
        }
    }
}

/** 通用浮层宿主：统一承接任意页面触发的插件原生 SDUI 弹层与产物面板，减少样板代码。 */
@Composable
fun PluginSlotOverlayHost(
    app: GaliaisApplication,
    cwd: String?,
    openingSurface: Pair<String, String>?,
    openingPanel: Pair<String, ChatArtifact>?,
    onOpenSurface: (Pair<String, String>?) -> Unit,
    onOpenPanel: (Pair<String, ChatArtifact>?) -> Unit,
    onInjectPrompt: ((String) -> Unit)? = null,
) {
    openingSurface?.let { (pid, sid) ->
        PluginSduiSheet(
            app = app,
            pluginId = pid,
            surfaceId = sid,
            cwd = cwd,
            onOpenPanel = { panelPid, art ->
                onOpenSurface(null)
                onOpenPanel(panelPid to art)
            },
            onOpenSurface = { nextPid, nextSid -> onOpenSurface(nextPid to nextSid) },
            onInjectPrompt = onInjectPrompt,
            onDismiss = { onOpenSurface(null) },
        )
    }
    openingPanel?.let { (pid, art) ->
        val owner = rememberPluginSurfaceKey(app, pid, "", cwd)
        val openedBy = remember(openingPanel) { owner }
        if (owner.unavailable != null || owner != openedBy) {
            LaunchedEffect(owner) { onOpenPanel(null) }
            return@let
        }
        ArtifactStudioSheet(
            app = app,
            artifacts = listOf(art),
            initialArtifactId = art.id,
            cwd = cwd,
            pluginId = pid,
            onDismiss = { onOpenPanel(null) },
        )
    }
}

/** 整页接管容器及独立插件槽位页：虚拟化渲染插件原生 SDUI 或快捷面板入口。 */
@Composable
@UiComposable
fun PluginFullTabScreen(
    app: GaliaisApplication,
    slot: HostPluginUiSlot,
    cwd: String?,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = true,
) {
    val state = rememberPluginSurface(app, slot.pluginId, slot.surfaceId.orEmpty(), cwd, slot.id)
    val payload = state.payload
    var openingSurface by remember(state.owner) { mutableStateOf<Pair<String, String>?>(null) }
    var openingPanel by remember(state.owner) { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    val dispatch = pluginActionHandler(
        app = app,
        owner = state.owner,
        form = state.form,
        refresh = { state.requestForceRefresh() },
        onOpenSurface = { pid, sid -> openingSurface = pid to sid },
        onOpenPanel = { pid, panel -> openingPanel = pid to panel },
        onSilentSync = { state.requestSilentSync() },
        onInlineSurface = { state.applyInlineSurface(it) },
        onActionBusyChange = { state.onActionBusyDelta(it) },
        previousPayload = { state.payload },
    )

    val bottomChrome = LocalBottomChromeInset.current
    Column(modifier.fillMaxSize()) {
        if (showTopBar) {
            Row(
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        payload?.title?.ifBlank { slot.label } ?: slot.label,
                        style = SolTheme.typography.titleLarge,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = payload?.subtitle?.ifBlank { slot.description } ?: slot.description
                    if (sub.isNotBlank()) {
                        Text(sub, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(
                    onClick = { state.requestForceRefresh() },
                    enabled = !state.manualRefreshing && state.owner.unavailable == null,
                    modifier = Modifier.size(38.dp),
                ) {
                    SolIcon(
                        GaliaisIcons.Refresh,
                        contentDescription = "刷新插件页",
                        tint = if (state.manualRefreshing) G.inkSubtle else G.inkMuted,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
        HeaderProgressSlot(state.showHeaderProgress)
        PluginSurfaceViewport(
            state = state,
            onAction = dispatch,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            bottomPadding = bottomChrome + 20.dp,
            emptySlotContent = if (!slot.panelId.isNullOrBlank()) {
                {
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(slot.label, style = SolTheme.typography.titleSmall, color = G.ink)
                            if (slot.description.isNotBlank()) Text(slot.description, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            PrimaryPillButton("打开完整面板", onClick = {
                                dispatch(JSONObject().put("type", "panel").put("panelId", slot.panelId))
                            })
                        }
                    }
                }
            } else null,
        )
    }

    PluginSlotOverlayHost(
        app = app,
        cwd = cwd,
        openingSurface = openingSurface,
        openingPanel = openingPanel,
        onOpenSurface = { openingSurface = it },
        onOpenPanel = { openingPanel = it },
    )
}

@Composable
private fun sduiToneColors(tone: String): Pair<Color, Color> = when (tone.lowercase()) {
    "accent" -> G.accent to G.accentContainer
    "success" -> G.success to G.successTint
    "warning" -> G.warning to G.warningTint
    "danger" -> G.danger to G.dangerTint
    "muted" -> G.inkMuted to G.surfaceSubtle
    else -> G.ink to G.surfaceSubtle
}

private val LocalSduiDepth = compositionLocalOf { 0 }

@Composable
@UiComposable
internal fun PluginCompiledSduiNode(
    compiled: CompiledSduiNode,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
) {
    val depth = LocalSduiDepth.current
    if (depth >= 24) {
        SolBadge("内容嵌套过深", modifier = modifier, tone = SolTone.Warning)
        return
    }
    CompositionLocalProvider(LocalSduiDepth provides depth + 1) {
        RenderSduiNode(compiled.raw, formState, onAction, modifier, compiled = compiled)
    }
}

@Composable
@UiComposable
internal fun PluginSduiNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
) {
    val depth = LocalSduiDepth.current
    if (depth >= 24) {
        SolBadge("内容嵌套过深", modifier = modifier, tone = SolTone.Warning)
        return
    }
    CompositionLocalProvider(LocalSduiDepth provides depth + 1) {
        RenderSduiNode(node, formState, onAction, modifier, compiled = null)
    }
}

@Composable
@UiComposable
private fun RenderSduiNode(
    node: JSONObject,
    formState: MutableMap<String, Any>,
    onAction: (JSONObject) -> Unit,
    modifier: Modifier,
    compiled: CompiledSduiNode? = null,
) {
    val enabled = node.optBoolean("enabled", true) && !node.optBoolean("disabled")
    val type = compiled?.type ?: node.optString("type").trim().lowercase()
    @Composable
    @UiComposable
    fun renderChild(child: CompiledSduiNode, childMod: Modifier = Modifier) {
        PluginCompiledSduiNode(child, formState, onAction, childMod)
    }
    val compiledChildren = compiled?.children
    when (type) {
        "container" -> SolSurface(
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalSpacing = SolSpacing.Sm,
        ) {
            if (compiledChildren != null) {
                compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
            } else {
                node.arr("children").objects().forEachIndexed { idx, child ->
                    key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                }
            }
        }
        "field", "form_item" -> SolField(
            label = node.optString("label", node.optString("title")), required = node.optBoolean("required"),
            helperText = node.optString("helperText"), errorText = node.optString("errorText"), modifier = modifier,
        ) {
            if (compiledChildren != null) {
                compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
            } else {
                node.arr("children").objects().forEachIndexed { idx, child ->
                    key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                }
            }
        }
        "column", "section" -> Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            node.optString("title").takeIf { it.isNotBlank() }?.let { SectionLabel(it) }
            if (compiledChildren != null) {
                compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
            } else {
                node.arr("children").objects().forEachIndexed { idx, child ->
                    key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                }
            }
        }
        "row", "actions" -> {
            if (compiledChildren != null) {
                val equalWeight = compiledChildren.isNotEmpty() && compiledChildren.all { it.type == "metric" }
                val autoWeight = compiledChildren.size in 2..3 && compiledChildren.all { it.type in setOf("metric", "card", "column", "section", "text", "progress") }
                val hasButtonsOrBadges = type == "actions" || compiledChildren.any { it.type in setOf("button", "action", "badge", "tag") }
                if (hasButtonsOrBadges || (!autoWeight && !equalWeight)) {
                    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
                    }
                } else {
                    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        compiledChildren.forEach { child ->
                            key(child.key) {
                                renderChild(child, if (equalWeight || autoWeight) Modifier.weight(1f) else Modifier)
                            }
                        }
                    }
                }
            } else {
                val kids = node.arr("children").objects()
                val equalWeight = kids.isNotEmpty() && kids.all { it.optString("type") == "metric" }
                val autoWeight = kids.size in 2..3 && kids.all { it.optString("type") in setOf("metric", "card", "column", "section", "text", "progress") }
                val hasButtonsOrBadges = type == "actions" || kids.any { it.optString("type") in setOf("button", "action", "badge", "tag") }
                if (hasButtonsOrBadges || (!autoWeight && !equalWeight)) {
                    FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        kids.forEachIndexed { idx, child ->
                            key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                        }
                    }
                } else {
                    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        kids.forEachIndexed { idx, child ->
                            key(sduiNodeKey(child, idx)) {
                                PluginSduiNode(child, formState, onAction, modifier = if (equalWeight || autoWeight) Modifier.weight(1f) else Modifier)
                            }
                        }
                    }
                }
            }
        }
        "flow" -> FlowRow(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (compiledChildren != null) {
                compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
            } else {
                node.arr("children").objects().forEachIndexed { idx, child ->
                    key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                }
            }
        }
        "card" -> SolCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                node.optString("title").takeIf { it.isNotBlank() }?.let {
                    Text(it, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                }
                if (compiledChildren != null) {
                    compiledChildren.forEach { child -> key(child.key) { renderChild(child) } }
                } else {
                    node.arr("children").objects().forEachIndexed { idx, child ->
                        key(sduiNodeKey(child, idx)) { PluginSduiNode(child, formState, onAction) }
                    }
                }
            }
        }
        "divider" -> Hairline()
        "spacer" -> Spacer(Modifier.height(node.optInt("height", 8).coerceIn(2, 32).dp))
        "text" -> {
            val (fg, _) = sduiToneColors(node.optString("tone"))
            val role = when (node.optString("style")) {
                "title" -> SolTextRole.Heading
                "subtitle" -> SolTextRole.Subtitle
                "caption" -> SolTextRole.Caption
                "mono" -> SolTextRole.Code
                else -> SolTextRole.Body
            }
            SolText(interpolateSduiTemplate(node.optString("text"), formState), role, modifier, color = fg)
        }
        "badge", "tag" -> {
            val tone = parseSduiTone(node.optString("tone", "muted"))
            val text = interpolateSduiTemplate(node.optString("text"), formState)
            val action = node.optJSONObject("action")
            if (action == null) SolBadge(text, modifier, tone, tabularNumbers = true)
            else SolChip(text, { onAction(action) }, modifier = modifier, enabled = enabled, tone = tone)
        }
        "metric" -> {
            val (fg, _) = sduiToneColors(node.optString("tone", "accent"))
            val metricVal = interpolateSduiTemplate(node.optString("value", "0"), formState)
            val metricLabel = interpolateSduiTemplate(node.optString("label"), formState)
            val metricDelta = interpolateSduiTemplate(node.optString("delta"), formState)
            Surface(modifier = modifier, shape = D.shape(12.dp), color = G.surfaceSubtle, border = BorderStroke(D.borderWidth, G.border)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(metricVal, style = SolTheme.typography.titleLarge, color = fg, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(metricLabel, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    metricDelta.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        "progress" -> {
            val (fg, _) = sduiToneColors(node.optString("tone", "accent"))
            val frac = node.optDouble("value").takeIf(Double::isFinite)?.coerceIn(0.0, 1.0)?.toFloat()
            Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(node.optString("label"), style = SolTheme.typography.labelSmall, color = G.ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(frac?.let { "${(it * 100).toInt()}%" } ?: "未知", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                }
                SolLinearProgress(
                    progress = frac,
                    modifier = Modifier.fillMaxWidth(),
                    color = fg,
                    trackColor = G.surfaceSubtle,
                    height = 6.dp,
                    shape = D.chipShape,
                )
            }
        }
        "kv" -> {
            val kvItems = node.optJSONArray("items")
            if (kvItems != null && kvItems.length() > 0) {
                Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (idx in 0 until kvItems.length().coerceAtMost(32)) {
                        val item = kvItems.optJSONObject(idx) ?: continue
                        val k = interpolateSduiTemplate(item.optString("key").ifBlank { item.optString("label") }, formState)
                        val v = interpolateSduiTemplate(item.optString("value"), formState)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(k, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.45f))
                            Text(v, style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                        }
                    }
                }
            } else {
                Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(interpolateSduiTemplate(node.optString("key"), formState), style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.45f))
                    Text(interpolateSduiTemplate(node.optString("value"), formState), style = SolTextRole.Code.style(), color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.End, modifier = Modifier.weight(0.55f))
                }
            }
        }
        "code" -> Surface(
            modifier = modifier.fillMaxWidth(),
            shape = D.codeShape,
            color = G.codeBg,
            border = BorderStroke(D.borderWidth, G.codeBorder),
        ) {
            SelectionContainer {
                CodeContent(AnnotatedString(node.optString("text"), SpanStyle(color = G.codeInk)), baseSize = 11.5f, contentPadding = 10.dp)
            }
        }
        "list" -> {
            val entries = node.arr("items").objects()
            var expandedAll by remember(node.optString("id"), entries.size) { mutableStateOf(false) }
            val visible = if (expandedAll || entries.size <= 30) entries else entries.take(30)
            Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                visible.forEachIndexed { index, item ->
                    key("$index:${item.optString("id")}") {
                        val act = item.optJSONObject("action")
                        Row(
                            modifier = Modifier.fillMaxWidth().clip(D.shape(8.dp))
                                .then(if (act != null) Modifier.clickable(role = Role.Button) { onAction(act) } else Modifier)
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(interpolateSduiTemplate(item.optString("title"), formState), style = SolTheme.typography.bodyMedium, color = G.ink)
                                item.optString("subtitle").takeIf { it.isNotBlank() }?.let {
                                    Text(interpolateSduiTemplate(it, formState), style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                            item.optString("badge").takeIf { it.isNotBlank() }?.let {
                                TagPill(interpolateSduiTemplate(it, formState), fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                        }
                    }
                }
                if (!expandedAll && entries.size > 30) {
                    CompactActionButton(text = "展开其余 ${entries.size - 30} 项", tonal = true, onClick = { expandedAll = true })
                }
            }
        }
        "button", "action" -> {
            val style = node.optString("style")
            val action = node.optJSONObject("action")
            SolButton(
                text = interpolateSduiTemplate(node.optString("label", node.optString("text", "执行")), formState),
                onClick = { action?.let(onAction) }, modifier = modifier,
                variant = when (style) {
                    "primary", "solid" -> SolButtonVariant.Solid
                    "ghost" -> SolButtonVariant.Ghost
                    "tonal" -> SolButtonVariant.Tonal
                    else -> SolButtonVariant.Outline
                },
                tone = when (style) {
                    "danger" -> SolTone.Danger
                    "primary", "solid" -> SolTone.Accent
                    else -> parseSduiTone(node.optString("tone", "neutral"))
                },
                enabled = enabled && action != null, loading = node.optBoolean("loading"),
            )
        }
        "toggle", "switch" -> {
            val key = node.optString("key", node.optString("label"))
            val checked = (formState[key] as? Boolean) ?: node.optBoolean("value", false)
            SettingsToggleRow(
                title = node.optString("label", key),
                subtitle = node.optString("subtitle"),
                checked = checked,
                enabled = enabled,
                onCheckedChange = { want ->
                    formState[key] = want
                    node.optJSONObject("action")?.let(onAction)
                },
            )
        }
        "input", "textarea" -> {
            val key = node.optString("key", "input")
            val label = node.optString("label", key)
            val error = node.optString("errorText")
            SolField(label, modifier, required = node.optBoolean("required"), errorText = error, helperText = node.optString("helperText")) {
                SolTextInput(
                    value = (formState[key] as? String) ?: node.optString("value"),
                    onValueChange = { formState[key] = it },
                    placeholder = node.optString("placeholder"), accessibilityLabel = label,
                    singleLine = type != "textarea" && !node.optBoolean("multiline"),
                    enabled = enabled, isError = error.isNotBlank(), clearable = node.optBoolean("clearable"),
                )
            }
        }
        else -> {
            if (!SduiExtendedNode(node = node, formState = formState, onAction = onAction, modifier = modifier, compiled = compiled)) {
                SolBadge("不支持的组件 · ${type.take(32).ifBlank { "未指定类型" }}", modifier = modifier, tone = SolTone.Warning)
            }
        }
    }
}
