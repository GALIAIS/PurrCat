package com.galiais.agent.ui

import com.galiais.agent.ui.ds.rememberTabIndicator
import com.galiais.agent.ui.ds.tabSlotLeft
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.galiais.agent.engine.HostPluginSnapshot
import com.galiais.agent.engine.resolveToolboxPluginApps
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import kotlinx.coroutines.flow.collectLatest

internal enum class HomeTab(val route: String, val label: String) {
    HOME("home", "会话"), SSH("ssh", "SSH"), FILES("files", "文件"),
    TOOLBOX("toolbox", "工具箱"), SETTINGS("settings", "设置");

    val icon: ImageVector get() = when (this) {
        HOME -> GaliaisIcons.Comments
        SSH -> GaliaisIcons.Terminal
        FILES -> GaliaisIcons.Folders
        TOOLBOX -> GaliaisIcons.LayoutGrid
        SETTINGS -> GaliaisIcons.Gear
    }
}

internal fun hasToolboxContent(snapshot: HostPluginSnapshot, pinned: List<String>): Boolean =
    pinned.isNotEmpty() || (!snapshot.safeMode && (
        snapshot.plugins.any { plugin -> plugin.enabled && plugin.status == "active" &&
            plugin.uiSlots.any { it.slot == "toolbox.banner" || it.slot == "toolbox.replace" } } ||
            resolveToolboxPluginApps(snapshot).isNotEmpty()
        ))

private val compactHomeTabs = HomeTab.entries.filterNot { it == HomeTab.TOOLBOX }

// 保留正在使用的页面，最后一个插件停用时不打断编辑。离开工具箱后再收起。
internal fun bottomTabs(selected: HomeTab, hasToolbox: Boolean): List<HomeTab> =
    if (hasToolbox || selected == HomeTab.TOOLBOX) HomeTab.entries else compactHomeTabs

/** 从文件页或欢迎卡片跳转到新建会话时携带的工作目录、可选引用文件与默认引擎。 */
data class PendingCreate(val cwd: String, val referenceFile: String? = null, val engine: EngineKind? = null, val compare: Boolean = false)

/** 单窗口终端路由启动参数（避免 Android Dialog 独立窗口导致进终端闪白）。 */
private data class TerminalLaunchRequest(
    val cwd: String,
    val sshHost: SshHostConfig? = null,
    val initialSessionId: String? = null,
    val conversation: ConversationKey? = null,
    val linuxEnvId: String = com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID,
    val onClosed: (() -> Unit)? = null,
)

internal fun GaliaisApplication.selectDirectoryAsProject(cwd: String) {
    settings.addProject(cwd)
    settings.setDefaultCwd(cwd)
    val name = projectDisplayName(cwd, fileManager.mountedSafTrees.value)
    conversations.notify("已将「$name」设为默认项目")
}

@Composable
fun GaliaisApp(app: GaliaisApplication) {
    val settings by app.settings.state.collectAsState()
    if (settings.runtimeMode == null) {
        ModeSelectionScreen(app)
        return
    }
    val navigation = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val tabStateHolder = rememberSaveableStateHolder()
    LaunchedEffect(app.conversations, snackbar) {
        app.conversations.messages.collectLatest { snackbar.showNotice(it) }
    }
    fun safeNavigate(route: String) {
        navigation.navigate(route) { launchSingleTop = true }
    }
    fun safePopBack() {
        if (navigation.previousBackStackEntry != null) navigation.popBackStack()
    }
    fun openRelated(route: String) {
        if (navigation.previousBackStackEntry?.destination?.route?.substringBefore('?') == route) {
            safePopBack()
        } else {
            safeNavigate(route)
        }
    }
    val codexPage: @Composable () -> Unit = {
        CodexSettingsScreen(
            app, snackbar,
            onBack = ::safePopBack,
            onOpenProviders = { safeNavigate("settings/providers") },
            onOpenExtensions = { openRelated("settings/extensions") },
            onOpenComputerUse = { openRelated("settings/computeruse") },
        )
    }
    val claudePage: @Composable () -> Unit = {
        ClaudeSettingsScreen(
            app, snackbar,
            onBack = ::safePopBack,
            onOpenProviders = { safeNavigate("settings/providers") },
            onOpenExtensions = { openRelated("settings/extensions") },
        )
    }
    val activeCodePalette = D.code
    val activeRenderMath = settings.renderMathFormulas
    val latestCodePalette by rememberUpdatedState(activeCodePalette)
    val latestRenderMath by rememberUpdatedState(activeRenderMath)
    DisposableEffect(app.conversations) {
        app.conversations.timelinePrewarmHook = { key, items, turnDurations, running ->
            val firstVisible = ChatTimelinePrepCache.computeFirstVisibleIndex(items)
            val slice = if (firstVisible == 0) items else items.subList(firstVisible, items.size)
            ChatTimelinePrepCache.prepare(
                key = key,
                slice = slice,
                turnDurations = turnDurations,
                running = running,
                renderMath = latestRenderMath,
                codePalette = latestCodePalette,
            )
        }
        onDispose {
            app.conversations.timelinePrewarmHook = null
        }
    }
    val openConversation: (ConversationKey) -> Unit = { key ->
        traceChatEntry("ChatEntry.openClick") {
            // 触发跳转的同时立即开始拉取历史并后台预热轮次分组与尾屏 AST/语法高亮，与 260ms 转场并行完成。
            if (app.runtime.snapshot.value.ready) app.conversations.open(key)
            ChatTimelinePrepCache.prewarmFromState(
                key = key,
                state = app.conversations.state(key),
                renderMath = activeRenderMath,
                codePalette = activeCodePalette,
            )
            val route = "chat/${key.route}"
            val currentEntry = navigation.currentBackStackEntry
            val currentKey = currentEntry?.takeIf { it.destination.route == "chat/{engine}/{id}" }?.arguments?.let { args ->
                val engine = args.getString("engine")
                val id = args.getString("id")
                if (engine != null && id != null) ConversationKey(EngineKind.of(engine), ConversationKey.decodeRouteId(id)) else null
            }
            if (currentKey != key && !navigation.popBackStack(route, inclusive = false)) {
                val currentParent = currentKey?.let { app.conversations.state(it)?.summary?.parent }
                val targetParent = app.conversations.state(key)?.summary?.parent
                navigation.navigate(route) {
                    launchSingleTop = true
                    // 子→父（父页不在栈中）或兄弟切换替换当前页，父→子则保留父页。
                    if (currentParent != null && (key == currentParent || targetParent == currentParent)) {
                        popUpTo(currentEntry.destination.id) { inclusive = true }
                    }
                }
            }
        }
    }
    var tab by rememberSaveable { mutableStateOf(HomeTab.HOME) }
    val pendingSharedUris by app.fileManager.pendingSharedUris.collectAsState()
    LaunchedEffect(pendingSharedUris) {
        if (pendingSharedUris.isNotEmpty()) {
            tab = HomeTab.FILES
            if (navigation.currentBackStackEntry?.destination?.route != "home") {
                navigation.popBackStack("home", inclusive = false)
            }
        }
    }
    val pendingOpenConv by app.conversations.pendingOpenConversation.collectAsState()
    LaunchedEffect(pendingOpenConv) {
        val target = pendingOpenConv ?: return@LaunchedEffect
        app.conversations.consumePendingOpenConversation(target)
        tab = HomeTab.HOME
        openConversation(target)
    }
    val pendingProviderImport by app.conversations.pendingProviderImport.collectAsState()
    LaunchedEffect(pendingProviderImport) {
        if (pendingProviderImport != null && navigation.currentBackStackEntry?.destination?.route != "settings/providers") {
            safeNavigate("settings/providers")
        }
    }
    var pendingCreate by remember { mutableStateOf<PendingCreate?>(null) }
    var pendingAddProject by remember { mutableStateOf(false) }
    var pendingBrowseDir by remember { mutableStateOf<String?>(null) }
    var pendingFileReveal by remember { mutableStateOf<FileRevealRequest?>(null) }
    var terminalRequest by remember { mutableStateOf<TerminalLaunchRequest?>(null) }
    val openTerminal: (cwd: String, sshHost: SshHostConfig?, initialSessionId: String?, onClosed: (() -> Unit)?) -> Unit = { cwd, sshHost, sessionId, onClosed ->
        terminalRequest = TerminalLaunchRequest(cwd, sshHost, sessionId, onClosed = onClosed)
        safeNavigate("terminal")
    }
    val openEnvTerminal: (String) -> Unit = open@{ envId ->
        val env = app.settings.state.value.linuxEnv(envId) ?: return@open app.conversations.notify("环境已删除或不存在")
        val envCwd = "/home/${env.tuning.defaultUser}/workspace"
        terminalRequest = TerminalLaunchRequest(cwd = envCwd, linuxEnvId = envId)
        safeNavigate("terminal")
    }

    val navBackStackEntry by navigation.currentBackStackEntryAsState()
    val currentLogicalRoute = remember(navBackStackEntry?.destination?.route, tab) {
        val raw = navBackStackEntry?.destination?.route ?: "home"
        when {
            raw == "home" -> tab.route
            raw.startsWith("chat/") -> "chat"
            raw == "terminal" -> "terminal"
            raw.startsWith("plugin/") -> "plugin"
            raw.startsWith("settings/") -> "settings"
            else -> raw
        }
    }
    fun currentPluginRouteTarget(): Pair<String, String>? {
        val entry = navigation.currentBackStackEntry ?: return null
        if (entry.destination.route != "plugin/{pluginId}/{surfaceId}") return null
        val rawPid = entry.arguments?.getString("pluginId") ?: return null
        val rawSid = entry.arguments?.getString("surfaceId") ?: return null
        return ConversationKey.decodeRouteId(rawPid) to ConversationKey.decodeRouteId(rawSid)
    }
    val openPluginFullPage: (String, String) -> Unit = openPlugin@{ pid, sid ->
        val cleanPid = pid.trim()
        val cleanSid = sid.trim()
        if (cleanPid.isBlank() || cleanSid.isBlank()) return@openPlugin
        if (currentPluginRouteTarget() == (cleanPid to cleanSid)) return@openPlugin
        val ep = java.net.URLEncoder.encode(cleanPid, "UTF-8").replace("+", "%20")
        val es = java.net.URLEncoder.encode(cleanSid, "UTF-8").replace("+", "%20")
        navigation.navigate("plugin/$ep/$es")
    }
    val switchPluginFullPage: (String, String) -> Unit = switchPlugin@{ pid, sid ->
        val cleanPid = pid.trim()
        val cleanSid = sid.trim()
        if (cleanPid.isBlank() || cleanSid.isBlank()) return@switchPlugin
        if (currentPluginRouteTarget() == (cleanPid to cleanSid)) return@switchPlugin
        val ep = java.net.URLEncoder.encode(cleanPid, "UTF-8").replace("+", "%20")
        val es = java.net.URLEncoder.encode(cleanSid, "UTF-8").replace("+", "%20")
        val currentEntry = navigation.currentBackStackEntry
        navigation.navigate("plugin/$ep/$es") {
            if (currentEntry?.destination?.route == "plugin/{pluginId}/{surfaceId}") {
                popUpTo(currentEntry.destination.id) { inclusive = true }
            }
        }
    }

    val bottomChromeInset = when (currentLogicalRoute) {
        "home", "ssh", "files", "toolbox", "settings" -> 78.dp
        "chat" -> 96.dp
        else -> 0.dp
    }
    LaunchedEffect(currentLogicalRoute, tab) {
        SmartRefreshRateController.boostInteractive()
    }

    val externalTrees by app.fileManager.mountedSafTrees.collectAsState()
    val useDirectory: (String) -> Unit = { cwd ->
        app.selectDirectoryAsProject(cwd)
        tab = HomeTab.HOME
    }
    val chatBrowserBridge = remember { ChatBrowserBridge() }
    CompositionLocalProvider(
        LocalExternalTrees provides externalTrees,
        LocalRenderPrefs provides settings,
        LocalPluginNavigator provides openPluginFullPage,
        LocalAppNavigate provides ::safeNavigate,
        LocalBottomChromeInset provides bottomChromeInset,
        LocalChatBrowserBridge provides chatBrowserBridge,
    ) {
    InWindowPopoverHost(Modifier.fillMaxSize().background(G.canvas)) {
        SolNavHost(
            navController = navigation,
            startDestination = "home",
            modifier = Modifier.fillMaxSize().background(G.canvas),
        ) {
            composable("home") {
                // 主标签共用整屏背景与单一 KeepAliveTabHost，切换底栏风格不重建任何标签状态。
                val plugins by app.extensions.hostPlugins.collectAsStateWithLifecycle()
                val pinned by app.hostOps.pinnedToolboxPlugins.collectAsStateWithLifecycle()
                val hasToolbox = remember(plugins, pinned) { hasToolboxContent(plugins, pinned) }
                val visibleTabs = bottomTabs(tab, hasToolbox)
                val tabCanvas = Modifier.fillMaxSize().galiaisCanvasBackground()
                val isFloatingNav = D.navBarStyle !in setOf("tonal_bar", "editorial_bar")
                val density = LocalDensity.current
                var bottomBarHeightDp by remember { mutableStateOf(82.dp) }
                Box(modifier = tabCanvas) {
                    CompositionLocalProvider(
                        LocalFloatingNavBottomInset provides if (isFloatingNav) bottomBarHeightDp else 0.dp,
                    ) {
                        val modifier = if (isFloatingNav) {
                            Modifier.fillMaxSize().statusBarsPadding()
                        } else {
                            Modifier.fillMaxSize().statusBarsPadding().padding(bottom = bottomBarHeightDp)
                        }
                        KeepAliveTabHost(
                            activeTab = tab.ordinal,
                            tabCount = HomeTab.entries.size,
                            onBackToHome = { tab = HomeTab.HOME },
                            modifier = Modifier.fillMaxSize(),
                        ) { page ->
                            val currentTab = HomeTab.entries[page]
                            tabStateHolder.SaveableStateProvider(currentTab.route) {
                                when (currentTab) {
                                    HomeTab.HOME -> PluginPageTakeoverHost(app = app, replaceSlotName = "home.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        ConversationListScreen(
                                            app = app,
                                            modifier = modifier,
                                            open = openConversation,
                                            onOpenBots = { safeNavigate("settings/bots") },
                                            pendingCreate = pendingCreate,
                                            onConsumePendingCreate = { pendingCreate = null },
                                            pendingAddProject = pendingAddProject,
                                            onConsumePendingAddProject = { pendingAddProject = false },
                                            onOpenDesktops = { safeNavigate("settings/remote") },
                                            onOpenAgents = { safeNavigate("settings/agents") },
                                            onOpenDirectory = { dir -> pendingBrowseDir = dir; tab = HomeTab.FILES },
                                            onOpenSuperAgentSettings = { safeNavigate("settings/superagent") },
                                        )
                                    }
                                    HomeTab.SSH -> PluginPageTakeoverHost(app = app, replaceSlotName = "ssh.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        SshScreen(
                                            app = app,
                                            modifier = modifier,
                                            onOpenEnvironmentHub = { safeNavigate("settings/env") },
                                            onOpenTerminal = { dir, host -> openTerminal(dir, host, null, null) },
                                            onOpenTerminalSession = { sid -> openTerminal(settings.defaultCwd, null, sid, null) },
                                            onNavigateAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                                            onOpenConversation = openConversation,
                                            onOpenComputerUse = { safeNavigate("settings/computeruse") },
                                        )
                                    }
                                    HomeTab.FILES -> PluginPageTakeoverHost(app = app, replaceSlotName = "files.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        FilesScreen(
                                            app = app,
                                            modifier = modifier,
                                            requestedPath = pendingBrowseDir,
                                            requestedFile = pendingFileReveal,
                                            onConsumeRequestedFile = { pendingFileReveal = null },
                                            onConsumeRequestedPath = { pendingBrowseDir = null },
                                            onOpenSsh = { tab = HomeTab.SSH },
                                            onOpenTerminal = { dir, onClosed -> openTerminal(dir, null, null, onClosed) },
                                            onUseDirectory = useDirectory,
                                            onReferenceFile = { cwd, file ->
                                                app.settings.addProject(cwd)
                                                app.settings.setDefaultCwd(cwd)
                                                pendingCreate = PendingCreate(cwd, file)
                                                tab = HomeTab.HOME
                                            },
                                        )
                                    }
                                    HomeTab.TOOLBOX -> PluginPageTakeoverHost(app = app, replaceSlotName = "toolbox.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        ToolboxScreen(
                                            app = app,
                                            modifier = modifier,
                                            onNavigate = ::safeNavigate,
                                            onOpenPluginPage = openPluginFullPage,
                                        )
                                    }
                                    HomeTab.SETTINGS -> PluginPageTakeoverHost(app = app, replaceSlotName = "settings.replace", cwd = settings.defaultCwd, modifier = modifier) {
                                        SettingsScreen(
                                            app = app,
                                            modifier = modifier,
                                            onNavigate = ::safeNavigate,
                                            onOpenToolbox = { tab = HomeTab.TOOLBOX },
                                            toolboxInBar = hasToolbox,
                                            onOpenSsh = { tab = HomeTab.SSH },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = bottomBarHeightDp + 6.dp),
                    ) {
                        GaliaisSnackbarHost(snackbar)
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .onSizeChanged { size ->
                                val measured = with(density) { size.height.toDp() }
                                if (measured > 0.dp && measured != bottomBarHeightDp) bottomBarHeightDp = measured
                            },
                    ) {
                        key(visibleTabs) {
                            GaliaisBottomBar(
                                allTabs = visibleTabs,
                                selectedIndex = visibleTabs.indexOf(tab),
                                onSelect = { tab = visibleTabs[it] },
                                onQuickCreate = {
                                    pendingAddProject = true
                                    tab = HomeTab.HOME
                                },
                            )
                        }
                    }
                }
            }
            composable("agent/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
                val id = ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!)
                when (id) {
                    "codex" -> codexPage()
                    "claude" -> claudePage()
                    else -> UniversalAgentDetailScreen(
                        app = app,
                        agentId = id,
                        snackbar = snackbar,
                        onBack = ::safePopBack,
                        onOpenProviders = { safeNavigate("settings/providers") },
                        onOpenExtensions = { openRelated("settings/extensions") },
                    )
                }
            }
            composable("agent/{id}/control", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
                val id = ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!)
                AgentControlCenterDialog(app, id, onClose = ::safePopBack)
            }
            composable("agent/{id}/config", arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
                val id = ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!)
                AgentConfigurationEditor(app, id, onClose = ::safePopBack)
            }
            composable("settings/agents") {
                AgentsScreen(
                    app = app,
                    modifier = Modifier.fillMaxSize(),
                    snackbar = snackbar,
                    onOpenAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                    onOpenDesktopConnect = { openRelated("settings/remote") },
                    onBack = ::safePopBack,
                )
            }
            composable("settings/clones") {
                AgentCloneStudioScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                    // A pending clone belongs to this entry, even when Linux management opened it.
                    onOpenLinuxEnvs = { safeNavigate("settings/linux-envs") },
                )
            }
            composable("settings/linux-envs") {
                LinuxEnvManagerScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenDetail = { id -> safeNavigate("settings/linux-envs/$id") },
                    onOpenEnvTerminal = openEnvTerminal,
                    onOpenAgentClones = { openRelated("settings/clones") },
                )
            }
            composable("settings/linux-envs/{envId}", arguments = listOf(navArgument("envId") { type = NavType.StringType })) { entry ->
                val envId = entry.arguments?.getString("envId") ?: com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID
                LinuxEnvDetailScreen(
                    app = app,
                    envId = envId,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenEnvTerminal = openEnvTerminal,
                )
            }
            composable("settings/remote") {
                DesktopConnectScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onNavigateAgent = { id -> safeNavigate("agent/${java.net.URLEncoder.encode(id, "UTF-8").replace("+", "%20")}") },
                    onOpenConversation = openConversation,
                    onOpenComputerUse = { openRelated("settings/computeruse") },
                )
            }
            settingsDestination("settings/general") { GeneralSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            settingsDestination("settings/island") { DynamicIslandSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/env") { EnvironmentHubScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/theme") { ThemeSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/providers") { ProvidersSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/usage") {
                UsageScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                )
            }
            composable("settings/extensions") { ExtensionsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/bots") {
                BotCenterScreen(app, snackbar, onBack = ::safePopBack, room = { safeNavigate("settings/bots/$it") })
            }
            composable("settings/bots/{room}?task={task}", arguments = listOf(
                navArgument("task") { type = NavType.StringType; nullable = true; defaultValue = null },
            )) { entry ->
                BotRoomScreen(app, snackbar, entry.arguments?.getString("room").orEmpty(), ::safePopBack, openConversation,
                    target = entry.arguments?.getString("task"), openRoom = { safeNavigate("settings/bots/$it") })
            }
            composable("settings/superagent") {
                SuperAgentSettingsScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenConversation = openConversation,
                )
            }
            composable("settings/codex") { codexPage() }
            composable("settings/claude") { claudePage() }
            settingsDestination("settings/workspace") { WorkspaceSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            settingsDestination("settings/mobileuse") { MobileUseSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/computeruse") { ComputerUseScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/toolchains") { ToolchainStudioScreen(app, snackbar, onBack = ::safePopBack) }
            settingsDestination("settings/runtime") {
                RuntimeSettingsScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenLinuxEnvs = { openRelated("settings/linux-envs") },
                )
            }
            settingsDestination("settings/selfbuild") { SelfBuildSettingsScreen(app, snackbar, onBack = ::safePopBack) }
            settingsDestination("settings/mobile-server") { MobileServerConsoleScreen(app, snackbar, onBack = ::safePopBack) }
            composable("settings/debug") {
                DebugToolboxScreen(
                    app = app,
                    snackbar = snackbar,
                    onBack = ::safePopBack,
                    onOpenTerminal = { cwd, ssh -> openTerminal(cwd, ssh, null, null) },
                    onNavigate = ::safeNavigate,
                )
            }
            composable("settings/about") {
                AboutSettingsScreen(
                    snackbar = snackbar,
                    onNavigate = ::safeNavigate,
                    onBack = ::safePopBack,
                )
            }
            composable("settings/about/agreement") { UserAgreementScreen(snackbar = snackbar, onBack = ::safePopBack) }
            composable("settings/about/licenses") { OpenSourceLicensesScreen(snackbar = snackbar, onBack = ::safePopBack) }

            composable("terminal") {
                val req = terminalRequest
                Box(Modifier.fillMaxSize()) {
                    TerminalSheet(
                        app = app,
                        cwd = req?.cwd ?: settings.defaultCwd,
                        sshHost = req?.sshHost,
                        initialSessionId = req?.initialSessionId,
                        conversation = req?.conversation,
                        initialLinuxEnvId = req?.linuxEnvId ?: com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID,
                        allowNavigationBack = req?.onClosed == null,
                        onDismiss = {
                            req?.onClosed?.invoke()
                            safePopBack()
                        },
                    )
                    Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 48.dp)) {
                        GaliaisSnackbarHost(snackbar)
                    }
                }
            }

            composable(
                route = "plugin/{pluginId}/{surfaceId}",
                arguments = listOf(
                    navArgument("pluginId") { type = NavType.StringType },
                    navArgument("surfaceId") { type = NavType.StringType },
                ),
            ) { entry ->
                val pid = ConversationKey.decodeRouteId(entry.arguments!!.getString("pluginId")!!)
                val sid = ConversationKey.decodeRouteId(entry.arguments!!.getString("surfaceId")!!)
                PluginFullPageRouteScreen(
                    app = app,
                    pluginId = pid,
                    surfaceId = sid,
                    cwd = settings.defaultCwd,
                    onBack = ::safePopBack,
                    onSwitchPlugin = switchPluginFullPage,
                )
            }

            composable(
                route = "chat/{engine}/{id}",
                arguments = listOf(navArgument("engine") { type = NavType.StringType }, navArgument("id") { type = NavType.StringType }),
            ) { entry ->
                val key = ConversationKey(
                    EngineKind.of(entry.arguments!!.getString("engine")!!),
                    ConversationKey.decodeRouteId(entry.arguments!!.getString("id")!!),
                )
                val navTransitionSettled by remember(transition) {
                    derivedStateOf { !transition.isRunning && transition.currentState == transition.targetState }
                }
                PluginPageTakeoverHost(
                    app = app,
                    replaceSlotName = "chat.replace",
                    cwd = app.conversations.state(key)?.summary?.cwd ?: settings.defaultCwd,
                    modifier = Modifier.fillMaxSize(),
                    onBack = ::safePopBack,
                ) {
                    ChatScreen(
                        app = app,
                        key = key,
                        snackbar = snackbar,
                        onBack = ::safePopBack,
                        onOpenConversation = openConversation,
                        navTransitionSettled = navTransitionSettled,
                        onReplaceConversation = { nextKey ->
                            if (navigation.currentBackStackEntry == entry) {
                                navigation.navigate("chat/${nextKey.route}") {
                                    popUpTo(entry.destination.id) { inclusive = true }
                                }
                            }
                        },
                        onRevealFile = { target ->
                            pendingBrowseDir = null
                            pendingFileReveal = target
                            tab = HomeTab.FILES
                            navigation.popBackStack("home", inclusive = false)
                        },
                        onOpenDirectory = { dir ->
                            pendingFileReveal = null
                            pendingBrowseDir = dir
                            tab = HomeTab.FILES
                            navigation.popBackStack("home", inclusive = false)
                        },
                        onOpenEnvTerminal = openEnvTerminal,
                        onOpenNativeTui = { tuiCwd, onClosed ->
                            terminalRequest = TerminalLaunchRequest(
                                cwd = tuiCwd,
                                conversation = key,
                                onClosed = onClosed,
                            )
                            safeNavigate("terminal")
                        },
                        onOpenSuperAgentSettings = { safeNavigate("settings/superagent") },
                    )
                }
            }
        }
        val globalBrowserVisible by app.inAppBrowserVisible.collectAsState()
        if (globalBrowserVisible) {
            val chatCallbacks = if (currentLogicalRoute == "chat") chatBrowserBridge.active else null
            LivePreviewSheet(
                app = app,
                onInsertToComposer = chatCallbacks?.onInsertToComposer,
                onSendToChat = chatCallbacks?.onSendToChat,
                onDismiss = { app.inAppBrowserIfInitialized()?.setVisible(false) },
            )
        }
        val pendingSelfBuild by app.mobileUse.pendingSelfBuildInstall.collectAsState()
        pendingSelfBuild?.takeIf {
            it.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.WAITING_FOR_IDLE ||
                it.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.SETTLING
        }?.let { pending ->
            val settling = pending.phase == com.galiais.agent.engine.mobile.DeferredInstallPhase.SETTLING
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth(),
                shape = D.shape(14.dp),
                color = G.surfaceElevated,
                border = BorderStroke(0.85.dp, G.accent.copy(alpha = 0.45f)),
                shadowElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolIcon(
                        GaliaisIcons.Download,
                        contentDescription = null,
                        tint = G.accent,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        when {
                            settling && pending.requireConfirmation -> "任务已结束，即将弹出安装确认…"
                            settling -> "任务已结束，即将自动安装并重启…"
                            pending.requireConfirmation -> "新版本 APK 已就绪，任务结束后确认安装"
                            else -> "新版本 APK 已就绪，任务结束后自动安装"
                        },
                        style = SolTheme.typography.labelMedium,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (settling) {
                        CompactActionButton(text = "立即安装", tonal = true, onClick = { app.mobileUse.triggerPendingSelfBuildInstallNow(pending.id) })
                    }
                    CompactActionButton(text = "取消", onClick = { app.mobileUse.cancelPendingSelfBuildInstall("已取消待执行的自动安装", pending.id) })
                }
            }
        }
        val mobileApproval by app.mobileUse.pendingApproval.collectAsState()
        mobileApproval?.let { request ->
            val isSelfBuildInstall = request.action == com.galiais.agent.engine.mobile.SELF_BUILD_INSTALL_APPROVAL_ACTION
            val isPanel = request.action == com.galiais.agent.engine.mobile.PANEL_INSTALL_APPROVAL_ACTION
            val isSelfBuildRollback = request.action == "回滚应用"
            val isHighRiskMobile = request.details.startsWith("发送短信") ||
                request.details.startsWith("直接拨打") ||
                request.details.startsWith("删除") ||
                request.details.startsWith("高危") ||
                request.action.contains("系统命令") ||
                request.action.contains("短信 send") ||
                request.action.contains("电话 call") ||
                request.action.contains("delete")
            GaliaisAlertDialog(
                title = when {
                    isPanel -> "安装 PurrCat 会话"
                    isSelfBuildInstall -> "安装自编译 APK"
                    isSelfBuildRollback -> "回滚应用版本"
                    isHighRiskMobile -> "确认敏感操作"
                    else -> "确认手机操作"
                },
                confirmText = when {
                    isPanel -> "确认安装"
                    isSelfBuildInstall -> "安装并重启"
                    isSelfBuildRollback -> "确认回滚"
                    else -> "允许本次"
                },
                dismissText = if (isSelfBuildInstall || isPanel) "暂不安装" else "拒绝",
                dismissOnClickOutside = false,
                onConfirm = { app.mobileUse.resolveApproval(request.id, true) },
                onDismissRequest = { app.mobileUse.resolveApproval(request.id, false) },
            ) {
                Text("${request.action} · ${request.packageName}", color = G.ink, fontWeight = FontWeight.Medium)
                Text(request.details, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                Text(
                    when {
                        isPanel -> "更新完成后可重新打开会话界面。"
                        isSelfBuildInstall -> "主程序空闲后才能安装。暂不安装将保留 APK。"
                        isSelfBuildRollback -> "确认后将恢复上一稳定版本并重启应用。"
                        request.returnToApp -> "确认后请在 30 秒内返回目标应用，仅本次有效。"
                        else -> "仅本次操作有效。"
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkSubtle,
                )
            }
        }
        val pcApproval by app.computerUse.pendingApproval.collectAsState()
        pcApproval?.let { req ->
            var dwellReady by remember(req.id) { mutableStateOf(req.requiresDwellMs <= 0) }
            LaunchedEffect(req.id, req.requiresDwellMs) {
                if (req.requiresDwellMs > 0) {
                    dwellReady = false
                    kotlinx.coroutines.delay(req.requiresDwellMs.toLong())
                    dwellReady = true
                }
            }
            val isCritical = req.riskLevel.equals("critical", ignoreCase = true)
            GaliaisAlertDialog(
                onDismissRequest = { app.computerUse.resolveApproval(req.id, false) },
                dismissOnClickOutside = false,
                title = if (isCritical) "确认极高危电脑操作" else "确认高危电脑操作",
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TagPill(
                                text = if (isCritical) "极高危" else "高危",
                                fg = if (isCritical) G.danger else G.warning,
                                bg = if (isCritical) G.dangerTint else G.warningTint,
                            )
                            if (req.ruleTitle.isNotBlank()) {
                                TagPill(req.ruleTitle, fg = G.inkMuted, bg = G.surfaceSubtle)
                            }
                        }
                        Text(
                            "${req.hostName} · ${req.action}${if (req.subAction.isNotBlank()) ".${req.subAction}" else ""}",
                            color = G.ink,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(req.reason, style = SolTheme.typography.bodySmall, color = G.danger)
                        if (req.summary.isNotBlank()) {
                            Text(req.summary, fontFamily = Mono, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        Text(
                            "仅本次生效，等待你手动确认；规则可在「电脑操控 → 安全审计」调整。",
                            style = SolTheme.typography.labelSmall,
                            color = G.inkSubtle,
                        )
                    }
                },
                dismissButton = {
                    CompactActionButton("拒绝", onClick = { app.computerUse.resolveApproval(req.id, false) })
                },
                confirmButton = {
                    CompactActionButton(
                        text = if (dwellReady) "允许本次" else "请确认…",
                        primary = true,
                        danger = isCritical,
                        enabled = dwellReady,
                        onClick = { app.computerUse.resolveApproval(req.id, true) },
                    )
                },
            )
        }
        // 全局 SSH 交互式主机指纹确认（TOFU/MITM）与 2FA/OTP/密码质询弹窗
        SshPromptDialogHost(app.envSsh.nativeSsh)
        if (settings.debugHudEnabled) {
            DebugHudOverlay(
                app = app,
                onOpenDebugToolbox = { safeNavigate("settings/debug") },
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }
    }
    }
}

/** 五种底栏样式共享可见标签和滑动指示器，预览默认展示全部入口。 */
@Composable
internal fun GaliaisBottomBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onQuickCreate: (() -> Unit)? = null,
    previewOnly: Boolean = false,
    allTabs: List<HomeTab> = HomeTab.entries,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val navPadMod = if (previewOnly) Modifier else Modifier.navigationBarsPadding()
    val safeIndex = selectedIndex.coerceIn(0, allTabs.lastIndex)
    val animatedIndexState = rememberTabIndicator(safeIndex, allTabs.size, reducedMotion)
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)

    when (d.navBarStyle) {
        "tonal_bar" -> {
            val container = g.surfaceFilled
            val topShape = RoundedCornerShape(topStart = d.radius(20.dp).coerceAtMost(24.dp), topEnd = d.radius(20.dp).coerceAtMost(24.dp))
            Surface(color = container, shape = topShape) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(navPadMod)
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                        .drawBehind {
                            val (start, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, 0f, animatedIndexState.value)
                            val slotX = tabSlotLeft(start, slotW, size.width, layoutDirection)
                            val pillW = 60.dp.toPx().coerceAtMost((slotW - 8.dp.toPx()).coerceAtLeast(36.dp.toPx()))
                            val pillH = 30.dp.toPx()
                            val x = slotX + (slotW - pillW) / 2f
                            val y = 2.dp.toPx()
                            drawRoundRect(
                                color = g.accentContainer,
                                topLeft = Offset(x, y),
                                size = Size(pillW, pillH),
                                cornerRadius = CornerRadius(pillH / 2f, pillH / 2f),
                            )
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    allTabs.forEachIndexed { index, item ->
                        val active = safeIndex == index
                        val interaction = remember { MutableInteractionSource() }
                        val iconTint by animateColorAsState(if (active) g.onAccentContainer else g.inkMuted, tween(colorDur), label = "m3Icon")
                        val labelColor by animateColorAsState(if (active) g.ink else g.inkMuted, tween(colorDur), label = "m3Lbl")
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .semantics { selected = active }
                                .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                    if (!active) haptics.segmentTick()
                                    onSelect(index)
                                }
                                .padding(vertical = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
                                SolIcon(item.icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(19.dp))
                            }
                            Text(
                                item.label,
                                style = SolTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = labelColor,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        "hardware_slots" -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(navPadMod)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(6.dp),
                    color = g.surface,
                    border = BorderStroke(1.dp, g.borderStrong),
                    shadowElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .drawBehind {
                                val divW = 1.dp.toPx()
                                val (start, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, divW, animatedIndexState.value)
                                val slotX = tabSlotLeft(start, slotW, size.width, layoutDirection)
                                drawRect(
                                    color = g.surfaceSubtle,
                                    topLeft = Offset(slotX, 0f),
                                    size = Size(slotW, size.height),
                                )
                                val indW = 20.dp.toPx()
                                val indH = 3.dp.toPx()
                                drawRoundRect(
                                    color = g.accent,
                                    topLeft = Offset(slotX + (slotW - indW) / 2f, 6.dp.toPx()),
                                    size = Size(indW, indH),
                                    cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx()),
                                )
                            },
                    ) {
                        allTabs.forEachIndexed { index, item ->
                            val active = safeIndex == index
                            val interaction = remember { MutableInteractionSource() }
                            val fg by animateColorAsState(if (active) g.ink else g.inkMuted, tween(colorDur), label = "hwFg")
                            if (index > 0) {
                                Box(Modifier.width(1.dp).fillMaxHeight().background(g.border))
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 52.dp)
                                    .semantics { selected = active }
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                        if (!active) haptics.segmentTick()
                                        onSelect(index)
                                    }
                                    .padding(top = 9.dp, bottom = 4.dp, start = 2.dp, end = 2.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                            ) {
                                SolIcon(item.icon, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp))
                                Text(
                                    item.label,
                                    style = SolTextRole.CodeCaption.style(),
                                    fontWeight = FontWeight.SemiBold,
                                    color = fg,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        "split_fab" -> {
            val scrim = if (previewOnly) Modifier else Modifier.background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, g.canvas.copy(alpha = 0.72f), g.canvas.copy(alpha = 0.96f)),
                ),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(scrim)
                    .then(navPadMod)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FloatingDockTrack(
                    selectedIndex = safeIndex,
                    animatedIndexState = animatedIndexState,
                    onSelect = onSelect,
                    tabItems = allTabs,
                    modifier = Modifier.weight(1f),
                    compact = true,
                )
                val fabShape = if (d.buttonStyle == "chamfer_tactile" || d.cardStyle == "hardware_tactile") RoundedCornerShape(12.dp) else CircleShape
                Surface(
                    onClick = { onQuickCreate?.invoke() ?: onSelect(0) },
                    modifier = Modifier.size(48.dp).semantics { contentDescription = "创建项目" },
                    shape = fabShape,
                    color = g.accent,
                    contentColor = g.onAccent,
                    shadowElevation = 0.dp,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        SolIcon(GaliaisIcons.Add, contentDescription = null, modifier = Modifier.size(21.dp))
                    }
                }
            }
        }
        "editorial_bar" -> {
            Surface(color = g.surface) {
                Column(Modifier.fillMaxWidth().then(navPadMod)) {
                    Hairline()
                    val edRadius = d.segmentedInnerRadius
                    val edBorder = g.accent.copy(alpha = if (g.dark) 0.34f else 0.24f)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .drawBehind {
                                val (start, slotW) = computeSlidingIndicatorBoundsPx(size.width, allTabs.size, 0f, animatedIndexState.value)
                                val slotX = tabSlotLeft(start, slotW, size.width, layoutDirection)
                                val inset = 3.dp.toPx()
                                val pillW = (slotW - inset * 2f).coerceAtLeast(0f)
                                if (pillW > 0f && size.height > 0f) {
                                    val rPx = edRadius.toPx().coerceAtMost(minOf(pillW, size.height) / 2f)
                                    val cr = CornerRadius(rPx, rPx)
                                    val tl = Offset(slotX + inset, 0f)
                                    val sz = Size(pillW, size.height)
                                    drawRoundRect(color = g.accentContainer, topLeft = tl, size = sz, cornerRadius = cr)
                                    drawRoundRect(color = edBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.75.dp.toPx()))
                                }
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        allTabs.forEachIndexed { index, item ->
                            val active = safeIndex == index
                            val fg by animateColorAsState(if (active) g.onAccentContainer else g.inkSubtle, tween(colorDur), label = "edFg")
                            val interaction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .semantics { selected = active }
                                    .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                                        if (!active) haptics.segmentTick()
                                        onSelect(index)
                                    }
                                    .padding(horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                                    SolIcon(item.icon, contentDescription = null, tint = fg, modifier = Modifier.size(17.dp))
                                    Text(
                                        item.label,
                                        style = SolTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = fg,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        else -> {
            // floating_glass（默认）：底部渐变遮罩防滚动文字穿帮透底
            val scrim = if (previewOnly) Modifier else Modifier.background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    colors = listOf(Color.Transparent, g.canvas.copy(alpha = 0.72f), g.canvas.copy(alpha = 0.96f)),
                ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(scrim)
                    .then(navPadMod)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                FloatingDockTrack(
                    selectedIndex = safeIndex,
                    animatedIndexState = animatedIndexState,
                    onSelect = onSelect,
                    tabItems = allTabs,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun FloatingDockTrack(
    selectedIndex: Int,
    animatedIndexState: androidx.compose.runtime.State<Float>,
    onSelect: (Int) -> Unit,
    tabItems: List<HomeTab>,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val haptics = rememberGaliaisHaptics()
    val colorDur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val dockShape = d.floatingNavShape
    val innerRadius = if (compact) d.floatingNavInnerRadius.coerceAtMost(14.dp) else d.floatingNavInnerRadius
    val innerShape = if (compact) RoundedCornerShape(innerRadius) else d.floatingNavInnerShape
    val pillBorder = g.accent.copy(alpha = if (g.dark) 0.30f else 0.18f)
    Surface(
        modifier = modifier,
        shape = dockShape,
        color = g.surfaceElevated.copy(alpha = if (g.dark) 0.96f else 0.98f),
        border = BorderStroke(D.borderWidth, g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.60f)),
        shadowElevation = 0.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(if (compact) 3.dp else 4.dp)
                .drawBehind {
                    val (start, slotW) = computeSlidingIndicatorBoundsPx(size.width, tabItems.size, 0f, animatedIndexState.value)
                    val slotX = tabSlotLeft(start, slotW, size.width, layoutDirection)
                    if (slotW > 0f && size.height > 0f) {
                        val rPx = innerRadius.toPx().coerceAtMost(minOf(slotW, size.height) / 2f)
                        val cr = CornerRadius(rPx, rPx)
                        val tl = Offset(slotX, 0f)
                        val sz = Size(slotW, size.height)
                        drawRoundRect(color = g.accentContainer, topLeft = tl, size = sz, cornerRadius = cr)
                        drawRoundRect(color = pillBorder, topLeft = tl, size = sz, cornerRadius = cr, style = Stroke(width = 0.65.dp.toPx()))
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabItems.forEachIndexed { index, item ->
                val active = selectedIndex == index
                val fg by animateColorAsState(if (active) g.onAccentContainer else g.inkMuted, tween(colorDur), label = "dockFg")
                val interaction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(innerShape)
                        .semantics { selected = active }
                        .clickable(interactionSource = interaction, indication = null, role = Role.Tab) {
                            if (!active) haptics.segmentTick()
                            onSelect(index)
                        }
                        .padding(horizontal = if (compact) 1.dp else 2.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
                ) {
                    SolIcon(
                        item.icon,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(if (d.yarnCat) 21.dp else 18.dp),
                    )
                    Text(
                        item.label,
                        style = SolTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = fg,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
