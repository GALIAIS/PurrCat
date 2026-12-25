package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.HostPluginInfo
import com.galiais.agent.engine.resolveToolboxPluginApps
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 专属全屏原生插件空间页（`plugin://<pluginId>/<surfaceId>`）：无感首帧缓存、多页面切换、跨插件快切与原生管理菜单。 */
@Composable
@UiComposable
fun PluginFullPageRouteScreen(
    app: GaliaisApplication,
    pluginId: String,
    surfaceId: String,
    cwd: String?,
    onBack: () -> Unit,
    onSwitchPlugin: ((pluginId: String, surfaceId: String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val hostPlugins by app.extensions.hostPlugins.collectAsStateWithLifecycle()
    val pinnedIds by app.hostOps.pinnedToolboxPlugins.collectAsStateWithLifecycle()
    val recentIds by app.hostOps.recentToolboxPlugins.collectAsStateWithLifecycle()
    val currentPlugin = remember(hostPlugins, pluginId) { hostPlugins.plugins.firstOrNull { it.id == pluginId } }
    val otherSwitchableApps = remember(hostPlugins, pinnedIds, recentIds, pluginId) {
        resolveToolboxPluginApps(hostPlugins, pinnedIds, recentIds)
            .filter { it.plugin.id != pluginId && !it.primarySurfaceId.isNullOrBlank() }
    }
    val pinned = pluginId in pinnedIds

    LaunchedEffect(pluginId, currentPlugin != null) {
        if (currentPlugin != null) {
            app.hostOps.recordRecentToolboxPlugin(pluginId)
        }
    }

    val state = rememberPluginSurface(app, pluginId, surfaceId, cwd)
    val payload = state.payload
    var openingSurface by remember(state.owner) { mutableStateOf<Pair<String, String>?>(null) }
    var openingPanel by remember(state.owner) { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    var moreOpen by remember(pluginId) { mutableStateOf(false) }
    var editingSettings by remember(pluginId) { mutableStateOf<Pair<HostPluginInfo, String>?>(null) }
    var openingWorkbench by remember(pluginId) { mutableStateOf<HostPluginInfo?>(null) }
    var showLogs by remember(pluginId) { mutableStateOf(false) }
    var reloading by remember(pluginId) { mutableStateOf(false) }

    LaunchedEffect(currentPlugin) {
        if (currentPlugin == null) {
            moreOpen = false
            editingSettings = null
            showLogs = false
        }
    }

    val navigate = LocalPluginNavigator.current
    val switchTo: (String, String) -> Unit = { nextPid, nextSid ->
        if (nextPid == pluginId && nextSid == surfaceId) {
            // already here
        } else if (onSwitchPlugin != null) {
            onSwitchPlugin(nextPid, nextSid)
        } else if (navigate != null) {
            navigate(nextPid, nextSid)
        } else {
            openingSurface = nextPid to nextSid
        }
    }

    val dispatch = pluginActionHandler(
        app = app,
        owner = state.owner,
        form = state.form,
        refresh = { state.requestForceRefresh() },
        onOpenSurface = { pid, sid ->
            if (pid == pluginId && currentPlugin?.surfaces?.any { it.id == sid } == true) {
                switchTo(pid, sid)
            } else {
                openingSurface = pid to sid
            }
        },
        onOpenPanel = { pid, panel -> openingPanel = pid to panel },
        onSilentSync = { state.requestSilentSync() },
        onInlineSurface = { state.applyInlineSurface(it) },
        onActionBusyChange = { state.onActionBusyDelta(it) },
        previousPayload = { state.payload },
    )

    val titleText = payload?.title?.ifBlank { null }
        ?: currentPlugin?.surfaces?.firstOrNull { it.id == surfaceId }?.title?.ifBlank { null }
        ?: currentPlugin?.name?.ifBlank { null }
        ?: surfaceId
    val subtitleText = payload?.subtitle?.ifBlank { null }
        ?: currentPlugin?.surfaces?.firstOrNull { it.id == surfaceId }?.description?.ifBlank { null }
        ?: currentPlugin?.description?.ifBlank { null }
    val liveSync = state.owner.unavailable == null && (payload?.refreshIntervalMs ?: 0) >= 1_000

    Column(
        Modifier
            .fillMaxSize()
            .galiaisCanvasBackground()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 4.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            IconButton(onClick = onBack) {
                SolIcon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (liveSync) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(G.success))
                    }
                    Text(
                        titleText,
                        style = SolTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                subtitleText?.let {
                    Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            if (currentPlugin != null || otherSwitchableApps.isNotEmpty()) {
                Box {
                    IconButton(onClick = { moreOpen = true }, modifier = Modifier.size(38.dp)) {
                        SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "插件菜单", tint = G.inkMuted, modifier = Modifier.size(19.dp))
                    }
                    GaliaisDropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (currentPlugin != null) {
                                GaliaisMenuRow(
                                    title = if (pinned) "取消置顶" else "置顶到工具箱",
                                    icon = GaliaisIcons.Thumbtack,
                                    onClick = {
                                        moreOpen = false
                                        val nowPinned = app.hostOps.togglePinnedToolboxPlugin(pluginId)
                                        app.conversations.notify(if (nowPinned) "已置顶到工具箱" else "已取消置顶")
                                    },
                                )
                                if (currentPlugin.settingsFields.isNotEmpty() && runtime.ready && hostPlugins.generationId.isNotBlank()) {
                                    GaliaisMenuRow(
                                        title = "插件配置",
                                        icon = GaliaisIcons.Sliders,
                                        onClick = {
                                            moreOpen = false
                                            editingSettings = currentPlugin to hostPlugins.generationId
                                        },
                                    )
                                }
                                if (!currentPlugin.isCore && runtime.ready) {
                                    GaliaisMenuRow(
                                        title = "开发工作台",
                                        icon = GaliaisIcons.Code,
                                        onClick = {
                                            moreOpen = false
                                            openingWorkbench = currentPlugin
                                        },
                                    )
                                }
                                if (!hostPlugins.safeMode && !currentPlugin.isCore && runtime.ready && !reloading) {
                                    GaliaisMenuRow(
                                        title = "热重载插件",
                                        icon = GaliaisIcons.Refresh,
                                        onClick = {
                                            moreOpen = false
                                            reloading = true
                                            scope.launch {
                                                try {
                                                    app.extensions.reloadSingleHostPlugin(pluginId)
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (e: Exception) {
                                                    app.conversations.notify("重载失败 · ${e.message}")
                                                } finally {
                                                    reloading = false
                                                }
                                            }
                                        },
                                    )
                                }
                                GaliaisMenuRow(
                                    title = "诊断日志",
                                    icon = GaliaisIcons.FileLines,
                                    onClick = {
                                        moreOpen = false
                                        showLogs = true
                                    },
                                )
                            }
                            if (otherSwitchableApps.isNotEmpty()) {
                                if (currentPlugin != null) Hairline()
                                Text(
                                    "切换插件",
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkSubtle,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                                otherSwitchableApps.take(5).forEach { item ->
                                    val sid = item.primarySurfaceId ?: return@forEach
                                    GaliaisMenuRow(
                                        title = item.displayName,
                                        icon = if (item.pinned) GaliaisIcons.Thumbtack else GaliaisIcons.PuzzlePiece,
                                        onClick = {
                                            moreOpen = false
                                            switchTo(item.plugin.id, sid)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        val siblingSurfaces = if (state.owner.unavailable == null) currentPlugin?.surfaces.orEmpty() else emptyList()
        if (siblingSurfaces.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                siblingSurfaces.forEach { surf ->
                    SelectableChip(
                        text = surf.title.ifBlank { surf.id },
                        selected = surf.id == surfaceId,
                        onClick = { switchTo(pluginId, surf.id) },
                    )
                }
            }
        }
        HeaderProgressSlot(state.showHeaderProgress || reloading)
        PluginSurfaceViewport(
            state = state,
            onAction = dispatch,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            bottomPadding = 24.dp,
            onBackFallback = onBack,
        )
    }

    editingSettings?.let { (plugin, generation) ->
        var saving by remember(plugin, generation) { mutableStateOf(false) }
        var formError by remember(plugin, generation) { mutableStateOf<String?>(null) }
        GaliaisSheetScaffold(
            title = "${plugin.name} · 插件配置",
            subtitle = if (saving) "正在保存配置" else "保存后立即同步到插件",
            onDismiss = { if (!saving) editingSettings = null },
        ) {
            JsonSchemaForm(
                formKey = "${plugin.id}:$generation",
                fields = plugin.settingsFields,
                initialValues = plugin.settingsValues,
                submitLabel = if (saving) "保存中" else "保存配置",
                cancelLabel = "取消",
                onSubmit = { obj ->
                    if (!saving) {
                        saving = true
                        formError = null
                        scope.launch {
                            try {
                                app.extensions.updateHostPluginSettings(plugin.id, obj, generation)
                                editingSettings = null
                                state.requestSilentSync()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                formError = e.message ?: "保存配置失败"
                            } finally {
                                saving = false
                            }
                        }
                    }
                },
                onCancel = { if (!saving) editingSettings = null },
            )
            formError?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
        }
    }

    openingWorkbench?.let { plugin ->
        PluginWorkbenchSheet(app, plugin, cwd) { openingWorkbench = null }
    }

    if (showLogs && currentPlugin != null) {
        val plugin = currentPlugin
        val logDump = remember(plugin) {
            buildString {
                appendLine("ID: ${plugin.id} · 执行层: ${plugin.executionTier}")
                plugin.recentLogs.forEach { log ->
                    val ts = if (log.ts > 0L) UiTimeFormat.formatTimeSec(log.ts) else "--:--:--"
                    appendLine("[$ts ${log.level.uppercase()}] ${log.message}")
                }
            }.trim()
        }
        GaliaisAlertDialog(
            title = "${plugin.name} · 诊断日志",
            onDismissRequest = { showLogs = false },
            confirmText = "复制日志",
            onConfirm = {
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText("plugin-logs", logDump).toClipEntry())
                    app.conversations.notify("已复制插件诊断日志")
                }
            },
            dismissText = "关闭",
        ) {
            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (plugin.recentLogs.isEmpty()) {
                        Text("暂无运行日志", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
                    } else {
                        plugin.recentLogs.forEach { log ->
                            val ts = if (log.ts > 0L) UiTimeFormat.formatTimeSec(log.ts) else "--:--:--"
                            val c = when (log.level) {
                                "error" -> G.danger
                                "warn" -> G.warning
                                else -> G.ink
                            }
                            Text("[$ts ${log.level.uppercase()}] ${log.message}", style = SolTextRole.CodeCaption.style(), color = c)
                        }
                    }
                }
            }
        }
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

/**
 * 方案 B：整页可接管容器（`home.replace` / `ssh.replace` / `files.replace` / `toolbox.replace` / `settings.replace` / `chat.replace`）。
 * 无插件接管时直接透传 `originalContent()` 零开销；有插件接管时自带顶部安全条，随时 1 键切换原版/插件版，永不锁死界面。
 */
@Composable
@androidx.compose.ui.UiComposable
fun PluginPageTakeoverHost(
    app: GaliaisApplication,
    replaceSlotName: String,
    cwd: String?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    originalContent: @Composable () -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val activeSlots = remember(hostPlugins, replaceSlotName) {
        app.extensions.activePluginUiSlots(replaceSlotName)
    }
    if (!runtime.ready || activeSlots.isEmpty()) {
        originalContent()
        return
    }
    var selectedSlotKey by remember(replaceSlotName) {
        mutableStateOf(app.hostOps.readOverlayString("takeover_pick:$replaceSlotName"))
    }
    val activeSlot = remember(activeSlots, selectedSlotKey) {
        activeSlots.firstOrNull { "${it.pluginId}:${it.id}" == selectedSlotKey } ?: activeSlots.first()
    }
    var bypassTakeover by remember(replaceSlotName) {
        mutableStateOf(app.hostOps.readOverlayBoolean("takeover_bypass:$replaceSlotName", false))
    }
    val bottomChrome = maxOf(LocalBottomChromeInset.current, LocalFloatingNavBottomInset.current)

    if (bypassTakeover) {
        Box(Modifier.fillMaxSize()) {
            originalContent()
            Surface(
                onClick = {
                    bypassTakeover = false
                    app.hostOps.writeOverlayBoolean("takeover_bypass:$replaceSlotName", false)
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 14.dp, bottom = bottomChrome + 10.dp),
                shape = CircleShape,
                color = G.accentContainer,
                border = BorderStroke(D.borderWidth, G.accent.copy(alpha = 0.5f)),
                shadowElevation = 0.dp,
            ) {
                Text(
                    "切回插件页",
                    style = SolTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.accent,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
        return
    }

    Column(
        modifier
            .fillMaxSize()
            .let { if (onBack != null) it.galiaisCanvasBackground().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)) else it },
    ) {
        GaliaisTopBar(
            title = activeSlot.label.ifBlank { activeSlot.pluginId },
            subtitle = if (activeSlots.size > 1) "由插件接管本页 · ${activeSlots.indexOf(activeSlot) + 1}/${activeSlots.size}" else "由插件接管本页",
            onBack = onBack,
            applyStatusBarPadding = onBack != null,
            actions = {
                if (activeSlots.size > 1) {
                    CompactActionButton(text = "切换插件", tonal = true, onClick = {
                        val nextIdx = (activeSlots.indexOf(activeSlot) + 1) % activeSlots.size
                        val nextKey = "${activeSlots[nextIdx].pluginId}:${activeSlots[nextIdx].id}"
                        selectedSlotKey = nextKey
                        app.hostOps.writeOverlayString("takeover_pick:$replaceSlotName", nextKey)
                    })
                }
                CompactActionButton(text = "切回原版", onClick = {
                    bypassTakeover = true
                    app.hostOps.writeOverlayBoolean("takeover_bypass:$replaceSlotName", true)
                })
            },
        )
        PluginFullTabScreen(
            app = app,
            slot = activeSlot,
            cwd = cwd,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            showTopBar = false,
        )
    }
}
