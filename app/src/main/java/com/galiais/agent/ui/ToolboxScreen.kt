package com.galiais.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.CachedPluginSurface
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.HostPluginInfo
import com.galiais.agent.engine.ToolboxPluginApp
import com.galiais.agent.engine.resolveToolboxPluginApps
import com.galiais.agent.engine.surfaceIdentityKey
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun iconForPluginApp(appItem: ToolboxPluginApp): ImageVector {
    val hay = "${appItem.plugin.id} ${appItem.displayName} ${appItem.description}".lowercase()
    return when {
        "colab" in hay || "cloud" in hay || "gpu" in hay -> GaliaisIcons.Cloud
        "monitor" in hay || "train" in hay || "训练" in hay || "监控" in hay -> GaliaisIcons.Activity
        "profil" in hay || "画像" in hay || "stat" in hay || "metric" in hay || "chart" in hay -> GaliaisIcons.BarChart
        "bot" in hay -> GaliaisIcons.Bot
        "terminal" in hay || "shell" in hay -> GaliaisIcons.Terminal
        "file" in hay || "workspace" in hay -> GaliaisIcons.Folder
        "net" in hay || "web" in hay || "http" in hay -> GaliaisIcons.Globe
        else -> GaliaisIcons.PuzzlePiece
    }
}

/**
 * 底部「工具箱」主工作台（位于文件与设置之间）：
 * - 专注承载扩展插件应用（含 `toolbox.app`、`toolbox.banner` 及兼容的旧 `nav.tab`），绝不重复堆砌设置页已有入口；
 * - 进入即在后台静默预热活跃插件主页面并展示实时缓存摘要，点击直达全屏原生插件空间页 0ms 无感切换。
 */
@Composable
fun ToolboxScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    onNavigate: (String) -> Unit,
    onOpenPluginPage: (pluginId: String, surfaceId: String) -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val settings by app.settings.state.collectAsStateWithLifecycle()
    val hostPlugins by app.extensions.hostPlugins.collectAsStateWithLifecycle()
    val surfaceSnapshots by app.extensions.surfaceCache.snapshots.collectAsStateWithLifecycle()
    val pinnedIds by app.hostOps.pinnedToolboxPlugins.collectAsStateWithLifecycle()
    val recentIds by app.hostOps.recentToolboxPlugins.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val active = LocalPageAnimationsActive.current
    val focusManager = LocalFocusManager.current

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var showInactive by rememberSaveable { mutableStateOf(false) }
    var headerMenuOpen by remember { mutableStateOf(false) }
    var openingPanel by remember { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    var openingWorkbench by remember { mutableStateOf<HostPluginInfo?>(null) }
    var showPluginMarket by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var bannerRefreshSeq by remember { mutableIntStateOf(0) }
    var launchingPluginId by remember { mutableStateOf<String?>(null) }
    val togglingPluginIds = remember { mutableStateMapOf<String, Boolean>() }
    val reloadingPluginIds = remember { mutableStateMapOf<String, Boolean>() }

    val pluginApps = remember(hostPlugins, pinnedIds, recentIds) {
        resolveToolboxPluginApps(hostPlugins, pinnedIds, recentIds)
    }
    val inactivePlugins = remember(hostPlugins) {
        hostPlugins.extensionPlugins.filter { !it.enabled || it.status != "active" }
    }

    val q = query.trim().lowercase()
    val filteredPluginApps = remember(pluginApps, q) {
        if (q.isEmpty()) pluginApps
        else pluginApps.filter { item ->
            item.displayName.lowercase().contains(q) ||
                item.plugin.id.lowercase().contains(q) ||
                item.description.lowercase().contains(q) ||
                item.badge.lowercase().contains(q) ||
                item.plugin.surfaces.any { it.title.lowercase().contains(q) || it.id.lowercase().contains(q) } ||
                item.plugin.commands.any { it.name.lowercase().contains(q) }
        }
    }
    val pinnedApps = remember(filteredPluginApps) { filteredPluginApps.filter { it.pinned } }
    val unpinnedApps = remember(filteredPluginApps) { filteredPluginApps.filterNot { it.pinned } }

    // 提升 toolbox.banner 卡片拉取到 LazyColumn 外部：无可见卡片时不发射占位 item，彻底消除 20dp 空缝
    val toolboxBannerSlots = remember(hostPlugins, q, runtime.ready) {
        if (q.isEmpty() && runtime.ready && !hostPlugins.safeMode) {
            app.extensions.activePluginUiSlots("toolbox.banner")
        } else {
            emptyList()
        }
    }
    val visibleToolboxBanners = rememberPluginCards(app, toolboxBannerSlots, settings.defaultCwd, bannerRefreshSeq)

    BackHandler(
        enabled = active && (searching || query.isNotEmpty()) &&
            openingPanel == null && openingWorkbench == null && !showPluginMarket,
    ) {
        focusManager.clearFocus()
        query = ""
        searching = false
    }

    // 进入工具箱时后台静默预热活跃插件主页面，保证点开插件页 0ms 无感秒开
    val prewarmTargets = remember(pluginApps) {
        pluginApps.take(6).map { it.plugin.id to it.primarySurfaceId }
    }
    LaunchedEffect(active, runtime.ready, runtime.mode, hostPlugins.generationId, hostPlugins.safeMode, settings.defaultCwd, prewarmTargets) {
        if (!active || !runtime.ready) return@LaunchedEffect
        if (hostPlugins.generationId.isBlank()) {
            try {
                app.extensions.refreshHostPlugins()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
            }
        }
        if (!hostPlugins.safeMode && pluginApps.isNotEmpty()) {
            app.extensions.prewarmPluginSurfaces(pluginApps, settings.defaultCwd)
        }
    }

    fun launchPluginApp(item: ToolboxPluginApp) {
        focusManager.clearFocus()
        app.hostOps.recordRecentToolboxPlugin(item.plugin.id)
        when {
            !item.primarySurfaceId.isNullOrBlank() -> onOpenPluginPage(item.plugin.id, item.primarySurfaceId)
            !item.primaryPanelId.isNullOrBlank() -> {
                if (launchingPluginId != null) return
                launchingPluginId = item.plugin.id
                scope.launch {
                    try {
                        val art = app.extensions.renderHostPluginPanel(item.plugin.id, item.primaryPanelId, settings.defaultCwd)
                        openingPanel = item.plugin.id to art
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("打开面板失败：${e.message}")
                    } finally {
                        if (launchingPluginId == item.plugin.id) launchingPluginId = null
                    }
                }
            }
            !item.primaryCommand.isNullOrBlank() -> {
                if (launchingPluginId != null) return
                launchingPluginId = item.plugin.id
                scope.launch {
                    try {
                        val res = app.extensions.runHostPluginCommand(item.plugin.id, item.primaryCommand, cwd = settings.defaultCwd)
                        if (res.kind == "artifact" && res.content.isNotBlank()) {
                            val kind = ArtifactKind.fromMimeOrLang(res.artifactKind, res.artifactKind)
                            openingPanel = item.plugin.id to ChatArtifact(
                                id = "hostcmd:${item.plugin.id}:${item.primaryCommand}",
                                identifier = "cmd-${item.plugin.id}-${item.primaryCommand}",
                                title = res.title.ifBlank { "/${item.primaryCommand}" },
                                kind = kind,
                                language = kind.extension,
                                content = res.content,
                            )
                        } else {
                            app.conversations.notify(res.message.ifBlank { res.prompt.ifBlank { "/${item.primaryCommand} 已执行" } })
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        app.conversations.notify("执行失败：${e.message}")
                    } finally {
                        if (launchingPluginId == item.plugin.id) launchingPluginId = null
                    }
                }
            }
            else -> onNavigate("settings/extensions")
        }
    }

    fun reloadPluginItem(item: ToolboxPluginApp) {
        val pid = item.plugin.id
        if (reloadingPluginIds[pid] == true) return
        reloadingPluginIds[pid] = true
        scope.launch {
            try {
                app.extensions.reloadSingleHostPlugin(pid)
                val refreshed = app.extensions.activeToolboxPluginApps(pinnedIds, recentIds)
                    .firstOrNull { it.plugin.id == pid }
                if (refreshed != null && !refreshed.primarySurfaceId.isNullOrBlank()) {
                    app.extensions.prewarmPluginSurfaces(listOf(refreshed), settings.defaultCwd, freshTtlMs = 0L)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                app.conversations.notify("重载失败 · ${e.message}")
            } finally {
                reloadingPluginIds.remove(pid)
            }
        }
    }

    fun LazyListScope.renderPluginAppItems(prefix: String, list: List<ToolboxPluginApp>) {
        items(list.size, key = { idx -> "$prefix:${list[idx].plugin.id}" }, contentType = { "plugin-app" }) { idx ->
            val item = list[idx]
            val cached = item.primarySurfaceId?.let { sid ->
                surfaceSnapshots[surfaceIdentityKey(item.plugin.id, sid)]
            }
            ToolboxPluginAppCard(
                item = item,
                cached = cached,
                currentGenerationId = hostPlugins.generationId,
                currentMode = runtime.mode,
                reloading = reloadingPluginIds[item.plugin.id] == true,
                onOpen = { launchPluginApp(item) },
                onOpenSurface = { sid ->
                    app.hostOps.recordRecentToolboxPlugin(item.plugin.id)
                    onOpenPluginPage(item.plugin.id, sid)
                },
                onTogglePin = {
                    val nowPinned = app.hostOps.togglePinnedToolboxPlugin(item.plugin.id)
                    app.conversations.notify(if (nowPinned) "已置顶「${item.displayName}」" else "已取消置顶")
                },
                onOpenWorkbench = { openingWorkbench = item.plugin },
                onReload = { reloadPluginItem(item) },
            )
        }
    }

    val listState = rememberLazyListState()
    val bottomInset = LocalFloatingNavBottomInset.current

    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = SolLayoutSpec.DetailMaxWidth).fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(start = SolLayoutSpec.PageGutter, end = 6.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "工具箱",
                        style = SolTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = G.ink,
                        maxLines = 1,
                    )
                    val summary = when {
                        !runtime.ready -> "运行环境未启动"
                        hostPlugins.safeMode -> "安全模式 · 已暂停扩展插件"
                        pluginApps.isNotEmpty() -> "${pluginApps.size} 个插件运行中"
                        else -> "已安装的插件将汇集于此"
                    }
                    Text(summary, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (runtime.ready && !hostPlugins.safeMode && (pluginApps.size > 3 || searching)) {
                    IconButton(
                        onClick = {
                            searching = !searching
                            if (!searching) query = ""
                        },
                        modifier = Modifier.size(38.dp),
                    ) {
                        SolIcon(
                            if (searching) GaliaisIcons.Close else GaliaisIcons.Search,
                            contentDescription = if (searching) "关闭搜索" else "搜索插件",
                            tint = if (searching) G.accent else G.inkMuted,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(
                    enabled = !refreshing && runtime.ready,
                    modifier = Modifier.size(38.dp),
                    onClick = {
                        scope.launch {
                            refreshing = true
                            try {
                                app.extensions.refreshHostPlugins()
                                bannerRefreshSeq++
                                val freshApps = app.extensions.activeToolboxPluginApps(pinnedIds, recentIds)
                                app.extensions.prewarmPluginSurfaces(freshApps, settings.defaultCwd, freshTtlMs = 0L)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (e: Exception) {
                                app.conversations.notify("刷新失败：${e.message}")
                            } finally {
                                refreshing = false
                            }
                        }
                    },
                ) {
                    SolIcon(
                        GaliaisIcons.Refresh,
                        contentDescription = "刷新插件",
                        tint = if (refreshing || !runtime.ready) G.inkSubtle else G.inkMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Box {
                    IconButton(onClick = { headerMenuOpen = true }, modifier = Modifier.size(38.dp)) {
                        SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "工具箱更多操作", tint = G.inkMuted, modifier = Modifier.size(19.dp))
                    }
                    GaliaisDropdownMenu(expanded = headerMenuOpen, onDismissRequest = { headerMenuOpen = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (runtime.ready) {
                                GaliaisMenuRow(
                                    title = "插件市场",
                                    icon = GaliaisIcons.Server,
                                    onClick = { headerMenuOpen = false; showPluginMarket = true },
                                )
                            }
                            GaliaisMenuRow(
                                title = "管理插件与扩展",
                                icon = GaliaisIcons.PuzzlePiece,
                                onClick = { headerMenuOpen = false; onNavigate("settings/extensions") },
                            )
                        }
                    }
                }
            }
            HeaderProgressSlot(refreshing || launchingPluginId != null)
            if (searching && runtime.ready && !hostPlugins.safeMode) {
                SearchBar(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "搜索插件或页面",
                    modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter, vertical = 4.dp),
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .solLazyListEdgeFade(listState),
                contentPadding = PaddingValues(
                    start = SolLayoutSpec.PageGutter,
                    end = SolLayoutSpec.PageGutter,
                    top = 8.dp,
                    bottom = 24.dp + bottomInset,
                ),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
            ) {
                when {
                    !runtime.ready -> item(key = "plugins-offline", contentType = "notice") {
                        CrispCard(background = G.surfaceSubtle, padding = PaddingValues(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SolIcon(GaliaisIcons.PuzzlePiece, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(20.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("运行环境未启动", style = SolTheme.typography.titleSmall, color = G.ink)
                                    Text("启动后自动加载并预热全部已启用插件", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                                if (!runtime.busy && runtime.bound) {
                                    CompactActionButton("启动", primary = true, onClick = app.runtime::start)
                                }
                            }
                        }
                    }
                    hostPlugins.safeMode -> item(key = "plugins-safemode", contentType = "notice") {
                        CrispCard(background = G.warningTint, padding = PaddingValues(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SolIcon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = G.warning, modifier = Modifier.size(20.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("插件安全模式已启用", style = SolTheme.typography.titleSmall, color = G.ink)
                                    Text("扩展插件已暂停加载，退出安全模式即可恢复", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                                CompactActionButton("退出", onClick = {
                                    scope.launch {
                                        try {
                                            app.extensions.setHostPluginSafeMode(false)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            app.conversations.notify("切换失败：${e.message}")
                                        }
                                    }
                                })
                            }
                        }
                    }
                    filteredPluginApps.isEmpty() -> item(key = "plugins-empty", contentType = "empty") {
                        EmptyStateView(
                            icon = GaliaisIcons.PuzzlePiece,
                            title = if (q.isEmpty()) "暂无活跃插件" else "未找到匹配插件",
                            description = if (q.isEmpty()) {
                                "安装的扩展插件会汇集在这里，点开即进入专属全屏原生页面。"
                            } else {
                                "没有匹配「$query」的插件或页面。"
                            },
                            actionLabel = if (q.isEmpty()) "打开插件市场" else null,
                            onAction = if (q.isEmpty()) ({ showPluginMarket = true }) else null,
                            actionIcon = if (q.isEmpty()) GaliaisIcons.Server else null,
                        )
                    }
                    else -> {
                        if (pinnedApps.isNotEmpty()) {
                            item(key = "sec-pinned", contentType = "section") {
                                SectionLabel("已置顶")
                            }
                            renderPluginAppItems("pin", pinnedApps)
                        }
                        if (unpinnedApps.isNotEmpty()) {
                            if (pinnedApps.isNotEmpty()) {
                                item(key = "sec-all", contentType = "section") {
                                    SectionLabel("全部插件")
                                }
                            }
                            renderPluginAppItems("app", unpinnedApps)
                        }
                    }
                }

                // 插件内嵌工具箱实时小组件（`toolbox.banner` 槽位，无可见卡片时零 item 零占位）
                if (visibleToolboxBanners.isNotEmpty()) {
                    items(
                        visibleToolboxBanners.size,
                        key = { idx -> "toolbox-banner:${visibleToolboxBanners[idx].first}:${visibleToolboxBanners[idx].second}" },
                        contentType = { "plugin-banner" },
                    ) { idx ->
                        val (pid, sid, payload) = visibleToolboxBanners[idx]
                        PluginSduiBannerCard(
                            app = app,
                            pluginId = pid,
                            slotId = sid,
                            payload = payload,
                            cwd = settings.defaultCwd,
                            onOpenSurface = { targetPid, targetSid -> onOpenPluginPage(targetPid, targetSid) },
                            onOpenPanel = { targetPid, art -> openingPanel = targetPid to art },
                            onRefresh = { bannerRefreshSeq++ },
                        )
                    }
                }

                // 未启用/异常插件按需折叠展示，便于就地开关而无需跳走
                if (q.isEmpty() && runtime.ready && !hostPlugins.safeMode && inactivePlugins.isNotEmpty()) {
                    item(key = "toolbox-inactive-plugins", contentType = "inactive") {
                        CrispCard(padding = PaddingValues(0.dp)) {
                            Column(Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showInactive = !showInactive }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        "未启用或异常插件 (${inactivePlugins.size})",
                                        style = SolTheme.typography.titleSmall,
                                        color = G.inkMuted,
                                        modifier = Modifier.weight(1f),
                                    )
                                    AnimatedChevron(expanded = showInactive, tint = G.inkSubtle)
                                }
                                AnimatedExpandable(expanded = showInactive) {
                                    Column(Modifier.fillMaxWidth()) {
                                        Hairline()
                                        inactivePlugins.forEachIndexed { idx, plugin ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            ) {
                                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    Text(plugin.name, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                    Text(
                                                        plugin.error?.takeIf { it.isNotBlank() } ?: "已停用 · v${plugin.version}",
                                                        style = SolTheme.typography.labelSmall,
                                                        color = if (!plugin.error.isNullOrBlank()) G.danger else G.inkSubtle,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                val toggling = togglingPluginIds[plugin.id] == true
                                                GaliaisSwitch(
                                                    checked = plugin.enabled,
                                                    enabled = runtime.ready && !toggling,
                                                    onCheckedChange = { want ->
                                                        if (togglingPluginIds[plugin.id] == true) return@GaliaisSwitch
                                                        togglingPluginIds[plugin.id] = true
                                                        scope.launch {
                                                            try {
                                                                app.extensions.toggleHostPlugin(plugin.id, want)
                                                            } catch (cancel: CancellationException) {
                                                                throw cancel
                                                            } catch (e: Exception) {
                                                                app.conversations.notify("切换失败：${e.message}")
                                                            } finally {
                                                                togglingPluginIds.remove(plugin.id)
                                                            }
                                                        }
                                                    },
                                                )
                                            }
                                            if (idx < inactivePlugins.lastIndex) Hairline()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showPluginMarket) {
        PluginMarketSheet(app) { showPluginMarket = false }
    }
    openingWorkbench?.let { plugin ->
        PluginWorkbenchSheet(app, plugin, settings.defaultCwd) { openingWorkbench = null }
    }
    PluginSlotOverlayHost(
        app = app,
        cwd = settings.defaultCwd,
        openingSurface = null,
        openingPanel = openingPanel,
        onOpenSurface = {},
        onOpenPanel = { openingPanel = it },
    )
}

@Composable
private fun ToolboxPluginAppCard(
    item: ToolboxPluginApp,
    cached: CachedPluginSurface?,
    currentGenerationId: String,
    currentMode: String,
    reloading: Boolean,
    onOpen: () -> Unit,
    onOpenSurface: (String) -> Unit,
    onTogglePin: () -> Unit,
    onOpenWorkbench: () -> Unit,
    onReload: () -> Unit,
) {
    var menuOpen by remember(item.plugin.id) { mutableStateOf(false) }
    val isFreshExact = cached != null && !cached.fromDisk &&
        cached.generationId == currentGenerationId && cached.mode == currentMode
    val liveSubtitle = cached?.payload?.subtitle?.takeIf { it.isNotBlank() }
    val displayTitle = cached?.payload?.title?.takeIf { it.isNotBlank() && it.length <= 28 } ?: item.displayName
    val liveActive = isFreshExact && cached.payload.refreshIntervalMs >= 1_000
    val showBadge = item.badge.isNotBlank() && !item.badge.equals(displayTitle, ignoreCase = true)
    val extraSurfaces = remember(item.plugin.surfaces, item.primarySurfaceId) {
        item.plugin.surfaces.filter { it.id != item.primarySurfaceId }
    }

    CrispCard(
        onClick = onOpen,
        padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(D.shape(12.dp))
                        .background(G.accentContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    SolIcon(
                        iconForPluginApp(item),
                        contentDescription = null,
                        tint = G.accent,
                        modifier = Modifier.size(20.dp),
                    )
                    if (liveActive) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(G.success),
                        )
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            displayTitle,
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (item.pinned) {
                            SolIcon(GaliaisIcons.Thumbtack, contentDescription = "已置顶", tint = G.accent, modifier = Modifier.size(12.dp))
                        }
                        if (showBadge) {
                            TagPill(item.badge, fg = G.accent, bg = G.accentContainer)
                        }
                    }
                    Text(
                        liveSubtitle ?: item.description.ifBlank { "v${item.plugin.version}" },
                        style = if (liveSubtitle != null) SolTextRole.CodeCaption.style() else SolTheme.typography.bodySmall,
                        color = if (liveSubtitle != null) G.inkMuted else G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(34.dp)) {
                        SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "插件快捷操作", tint = G.inkMuted, modifier = Modifier.size(18.dp))
                    }
                    GaliaisDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        Column(Modifier.padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            GaliaisMenuRow(
                                title = if (item.pinned) "取消置顶" else "置顶",
                                icon = GaliaisIcons.Thumbtack,
                                onClick = { menuOpen = false; onTogglePin() },
                            )
                            if (!item.plugin.isCore) {
                                GaliaisMenuRow(
                                    title = "开发工作台",
                                    icon = GaliaisIcons.Code,
                                    onClick = { menuOpen = false; onOpenWorkbench() },
                                )
                                if (!reloading) {
                                    GaliaisMenuRow(
                                        title = "热重载插件",
                                        icon = GaliaisIcons.Refresh,
                                        onClick = { menuOpen = false; onReload() },
                                    )
                                }
                            }
                        }
                    }
                }
                SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(16.dp))
            }
            if (extraSurfaces.isNotEmpty() || isFreshExact) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isFreshExact) {
                        TagPill(
                            text = if (liveActive) "实时就绪" else "已预热",
                            fg = G.success,
                            bg = G.successTint,
                        )
                    }
                    extraSurfaces.take(3).forEach { surf ->
                        TagPill(
                            text = surf.title.ifBlank { surf.id },
                            fg = G.inkMuted,
                            bg = G.surfaceSubtle,
                            onClick = { onOpenSurface(surf.id) },
                        )
                    }
                }
            }
        }
    }
}
