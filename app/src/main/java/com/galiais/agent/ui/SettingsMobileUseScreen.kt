package com.galiais.agent.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ACCESSIBILITY
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_AUTO
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_ROOT
import com.galiais.agent.engine.mobile.MOBILE_BACKEND_SHIZUKU
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_BALANCED
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_STRICT
import com.galiais.agent.engine.mobile.MOBILE_SAFETY_UNRESTRICTED
import com.galiais.agent.engine.mobile.MobileUseConfig
import com.galiais.agent.engine.mobile.GaliaisAccessibilityService
import com.galiais.agent.engine.mobile.GaliaisNotificationListenerService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Mobile-Use 双模式 AI 手机操控配置与现场自检中心（支持 Root/chroot 与 免 Root PRoot/无障碍双引擎）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MobileUseSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by app.settings.state.collectAsState()
    val stopping by app.mobileUse.stopping.collectAsState()
    val status by app.mobileUse.status.collectAsState()
    val rootAvail by app.runtime.rootAvailable.collectAsState()
    val a11yConn by GaliaisAccessibilityService.connected.collectAsState()
    val notifConn by GaliaisNotificationListenerService.connected.collectAsState()
    val shizukuSt by app.mobileUse.shizuku.status.collectAsState()
    var dhizukuStatus by remember { mutableStateOf(com.galiais.agent.engine.mobile.DhizukuBridge.queryStatus(context)) }
    val scope = rememberCoroutineScope()

    val cfg = settings.mobileUse
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var testSummary by remember { mutableStateOf<String?>(null) }
    var pendingClear by remember(cfg) { mutableStateOf<MobileUseConfig?>(null) }
    var whitelistText by remember(cfg.allowedSmsRecipients) { mutableStateOf(cfg.allowedSmsRecipients.joinToString(", ")) }
    var blockedPkgsText by remember(cfg.blockedPackages) { mutableStateOf(cfg.blockedPackages.joinToString(", ")) }
    var sensitivePkgsText by remember(cfg.customSensitivePackages) { mutableStateOf(cfg.customSensitivePackages.joinToString(", ")) }
    val auditTimeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    val runtimePermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        app.mobileUse.refreshStatus()
        val grantedCount = results.values.count { it }
        app.conversations.notify("已授予 $grantedCount / ${results.size} 项系统权限")
    }

    fun missingEnabledRuntimePermissions(): List<String> = buildList {
        if (cfg.allowSmsRead && !status.smsReadGranted) add(Manifest.permission.READ_SMS)
        if (cfg.allowSmsSend && !status.smsSendGranted) add(Manifest.permission.SEND_SMS)
        if (cfg.allowContacts && !status.contactsGranted) {
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.WRITE_CONTACTS)
        }
        if (cfg.allowPhoneCalls) {
            if (!status.callLogGranted) add(Manifest.permission.READ_CALL_LOG)
            if (!status.callPhoneGranted) add(Manifest.permission.CALL_PHONE)
            if (!status.phoneStateGranted) add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !status.answerCallsGranted) add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (cfg.allowCalendarAndMedia) {
            if (!status.calendarGranted) {
                add(Manifest.permission.READ_CALENDAR)
                add(Manifest.permission.WRITE_CALENDAR)
            }
            if (!status.mediaGranted) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.READ_MEDIA_IMAGES)
                    add(Manifest.permission.READ_MEDIA_VIDEO)
                    add(Manifest.permission.READ_MEDIA_AUDIO)
                } else {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
        }
        if (cfg.allowLocation && !status.locationGranted) {
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    LaunchedEffect(cfg, rootAvail, a11yConn, notifConn, shizukuSt, settings.effectiveRuntimeMode) {
        if (rootAvail == null) app.runtime.probeRoot()
        app.mobileUse.refreshStatus()
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                app.mobileUse.refreshStatus()
                dhizukuStatus = com.galiais.agent.engine.mobile.DhizukuBridge.queryStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    fun updateCfg(next: MobileUseConfig, toast: String? = null) {
        runCatching {
            app.settings.setMobileUseConfig(next.validated())
            app.mobileUse.refreshStatus()
            if (!toast.isNullOrBlank()) app.conversations.notify(toast)
        }.onFailure {
            app.conversations.notify("保存失败：${it.message}")
        }
    }

    pendingClear?.let { next ->
        GaliaisConfirmDialog(
            title = "清空外发号码白名单？",
            message = "清空后，短信和直接拨号不再限制收件人。",
            confirmText = "清空并保存",
            danger = true,
            onConfirm = { pendingClear = null; updateCfg(next, "已保存安全名单") },
            onDismiss = { pendingClear = null },
        )
    }

    SubPageScaffold(title = "手机操控", onBack = onBack, snackbar = snackbar, loading = busyLabel != null) {
        // 1. 急停状态卡（熔断时优先置顶）
        if (status.emergencyStopped) {
            CrispCard(
                background = G.dangerTint,
                borderColor = G.danger.copy(alpha = 0.55f),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (stopping) "正在停止" else "已停止手机操控", style = SolTheme.typography.titleSmall, color = G.danger, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (stopping) "等待驱动退出当前操作。" else "已暂停截屏、点击、滑动和输入。",
                        style = SolTheme.typography.bodySmall,
                        color = G.ink,
                    )
                    PrimaryPillButton("恢复操控", enabled = !stopping, onClick = {
                        app.mobileUse.resumeFromEmergencyStop()
                        app.conversations.notify("已恢复手机操控")
                    })
                }
            }
        }

        // 2. 总开关与当前生效双后端卡片
        val ready = status.ready
        val shell = status.hostShell
        val modeLabel = if (settings.effectiveRuntimeMode == RUNTIME_MODE_PROOT) "PRoot" else "Root"
        CrispCard(
            background = if (ready) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (ready) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TagPill(
                        text = when {
                            !cfg.enabled -> "已关闭"
                            stopping -> "正在停止"
                            status.emergencyStopped -> "已停止"
                            ready -> "已就绪 · ${status.activeBackend.label}"
                            !cfg.allowForeground && android.os.Build.VERSION.SDK_INT < 34 -> "当前系统不支持独立副屏"
                            !cfg.allowForeground -> "副屏需要 Root 或 Shizuku"
                            else -> "待授权驱动"
                        },
                        fg = if (ready) G.success else G.warning,
                        bg = if (ready) G.successTint else G.warningTint,
                    )
                    TagPill(text = "Linux · $modeLabel", fg = G.accent, bg = G.accentContainer)
                }
                Text(
                    text = shell.reason?.let { "Android 命令 · $it" }
                        ?: "Android 命令 · ${shell.identity} · ${if (shell.approvalRequired) "执行前确认" else "可执行"}",
                    style = SolTheme.typography.bodySmall,
                    color = if (shell.ready) G.ink else G.inkMuted,
                )
                SettingsToggleRow(
                    title = "启用手机操控",
                    subtitle = "按下方授权读取界面、控制应用与系统功能",
                    checked = cfg.enabled,
                    onCheckedChange = { enabled -> updateCfg(cfg.copy(enabled = enabled)) },
                    icon = GaliaisIcons.Smartphone,
                )
                SettingsToggleRow(
                    title = "控制当前屏幕",
                    subtitle = "开启后作用于主屏并可用系统命令；关闭后使用 Android 14+ 独立副屏（需 Root 或 Shizuku）",
                    checked = cfg.allowForeground,
                    onCheckedChange = { updateCfg(cfg.copy(allowForeground = it)) },
                )
            }
        }

        // 3. 三级后端与扩展权限状态
        SectionLabel("驱动与权限")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val items = listOf(
                    Triple(
                        "Android Root",
                        status.rootAvailable,
                        if (status.rootAvailable) "已授权" else if (rootAvail == null) "正在检查" else "权限未确认",
                    ),
                    Triple(
                        "常驻控制通道",
                        status.controlDaemonConnected || status.hasPrivilegedChannel,
                        when {
                            status.controlDaemonConnected -> "已连接 · ${status.controlDaemonSummary.ifBlank { "Binder 直连" }}"
                            status.hasPrivilegedChannel -> "待命，首次操作自动建立 Binder 连接"
                            else -> "需 Root 或 Shizuku，当前回退无障碍服务"
                        },
                    ),
                    Triple(
                        "Shizuku",
                        status.shizukuAlive && status.shizukuGranted,
                        when {
                            status.shizukuAlive && status.shizukuGranted -> if (status.shizukuUid >= 0) "已授权 · UID ${status.shizukuUid}" else "已授权"
                            status.shizukuAlive -> "服务已启动，等待授权"
                            status.shizukuInstalled -> "已安装，请打开 Shizuku 启动服务"
                            else -> "未安装"
                        },
                    ),
                    Triple(
                        "Dhizuku 设备管理员安装",
                        dhizukuStatus.active && dhizukuStatus.granted,
                        dhizukuStatus.summary,
                    ),
                    Triple(
                        "无障碍服务",
                        status.accessibilityConnected,
                        when {
                            status.accessibilityConnected -> "已连接 · 截屏需要 Android 11 或更高版本"
                            status.accessibilitySettingEnabled -> "正在重连，持续失败请重新开启"
                            else -> "请在系统设置中开启无障碍服务"
                        },
                    ),
                    Triple(
                        "通知读取与回复",
                        status.notificationListenerConnected,
                        when {
                            status.notificationListenerConnected -> "已连接，可读取通知、验证码并回复"
                            status.rootAvailable || (status.shizukuAlive && status.shizukuGranted) -> "未开启，可点击下方授权"
                            else -> "未开启，请前往系统设置授权"
                        },
                    ),
                    Triple(
                        "悬浮急停与系统设置",
                        cfg.showOverlayPill && (status.accessibilityConnected || status.overlayPermissionGranted),
                        buildString {
                            append(
                                when {
                                    !cfg.showOverlayPill -> "悬浮急停已关闭"
                                    status.accessibilityConnected -> "无障碍急停按钮已就绪"
                                    status.overlayPermissionGranted -> "悬浮急停按钮已就绪"
                                    else -> "可从通知栏急停"
                                },
                            )
                            append(" · 系统设置写入：")
                            append(if (status.writeSettingsGranted || status.rootAvailable) "已就绪" else "未授权")
                        },
                    ),
                    Triple(
                        "系统数据权限",
                        (if (cfg.allowSmsRead) status.smsReadGranted else true) &&
                            (if (cfg.allowSmsSend) status.smsSendGranted else true) &&
                            (if (cfg.allowContacts) status.contactsGranted else true) &&
                            (if (cfg.allowPhoneCalls) status.callLogGranted else true) &&
                            (if (cfg.allowCalendarAndMedia) status.calendarGranted && status.mediaGranted else true) &&
                            (if (cfg.allowLocation) status.locationGranted else true),
                        buildString {
                            append("短信 读${if (status.smsReadGranted) "✓" else "✗"}/发${if (status.smsSendGranted) "✓" else "✗"}")
                            append(" · 通讯录${if (status.contactsGranted) "✓" else "✗"}")
                            append(" · 通话 读${if (status.callLogGranted) "✓" else "✗"}/拨${if (status.callPhoneGranted) "✓" else "✗"}")
                            append(" · 日历${if (status.calendarGranted) "✓" else "✗"}")
                            append(" · 媒体${if (status.mediaGranted) "✓" else "✗"}")
                            append(" · 定位${if (status.locationGranted) "✓" else "✗"}")
                        },
                    ),
                )
                Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        items.forEach { (title, ok, detail) ->
                            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StatusGlyph(
                                    visual = if (ok) StatusVisual.SUCCESS else StatusVisual.WARNING,
                                    color = if (ok) G.success else G.warning,
                                    size = 15.5.dp,
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(title, style = SolTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.Medium)
                                    Text(detail, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryPillButton(
                            text = if (status.accessibilityConnected) "管理无障碍服务" else "开启无障碍服务",
                            solid = !status.accessibilityConnected,
                            onClick = {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }.onFailure { app.conversations.notify("无法打开无障碍设置：${it.message}") }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (status.shizukuAlive && !status.shizukuGranted) {
                            PrimaryPillButton(
                                text = "授权 Shizuku",
                                onClick = {
                                    if (!app.mobileUse.requestShizukuPermission()) {
                                        app.conversations.notify("无法发起 Shizuku 授权，请确认 Shizuku 版本 >= v11")
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            SecondaryPillButton(
                                text = "刷新状态",
                                onClick = {
                                    app.runtime.probeRoot(force = true)
                                    app.mobileUse.refreshStatus()
                                    dhizukuStatus = com.galiais.agent.engine.mobile.DhizukuBridge.queryStatus(context)
                                },
                            )
                        }
                    }
                    val missingPerms = missingEnabledRuntimePermissions()
                    val showExtraActions = missingPerms.isNotEmpty() ||
                        !status.notificationListenerConnected ||
                        (!status.writeSettingsGranted && !status.rootAvailable) ||
                        (!status.overlayPermissionGranted && !status.accessibilityConnected) ||
                        (status.shizukuAlive && !status.shizukuGranted)
                    if (showExtraActions) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (missingPerms.isNotEmpty()) {
                                CompactActionButton(
                                    text = "申请缺失权限",
                                    tonal = true,
                                    onClick = { runtimePermLauncher.launch(missingPerms.toTypedArray()) },
                                )
                            }
                            if (!status.notificationListenerConnected) {
                                CompactActionButton(
                                    text = if (status.rootAvailable || (status.shizukuAlive && status.shizukuGranted)) "授权通知监听" else "开启通知使用权",
                                    tonal = true,
                                    onClick = {
                                        if (status.rootAvailable || (status.shizukuAlive && status.shizukuGranted)) {
                                            scope.launch {
                                                runCatching {
                                                    app.mobileUse.execute("notification", JSONObject().put("operation", "auto_grant"))
                                                    app.conversations.notify("已自动开启通知监听服务")
                                                }.onFailure { app.conversations.notify("自动授权失败：${it.message}") }
                                            }
                                        } else {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }.onFailure { app.conversations.notify("无法打开通知使用权设置：${it.message}") }
                                        }
                                    },
                                )
                            }
                            if (!status.writeSettingsGranted && !status.rootAvailable) {
                                CompactActionButton(
                                    text = "系统设置写入",
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                            )
                                        }.onFailure { app.conversations.notify("无法打开系统设置写入页：${it.message}") }
                                    },
                                )
                            }
                            if (!status.overlayPermissionGranted && !status.accessibilityConnected) {
                                CompactActionButton(
                                    text = "授予悬浮窗",
                                    onClick = {
                                        runCatching {
                                            val intent = Intent(
                                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                Uri.parse("package:${context.packageName}"),
                                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(intent)
                                        }.onFailure { app.conversations.notify("无法打开悬浮窗设置：${it.message}") }
                                    },
                                )
                            }
                            if (status.shizukuAlive && !status.shizukuGranted) {
                                CompactActionButton(
                                    text = "刷新状态",
                                    onClick = {
                                        app.runtime.probeRoot(force = true)
                                        app.mobileUse.refreshStatus()
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. 能力权限
        SectionLabel("能力权限")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "各项能力独立生效。Root 或 Shizuku 下支持后台直启与底层调用；免 Root 模式下受系统权限约束。",
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                SettingsToggleRow(
                    title = "自动启动应用与浏览器",
                    subtitle = "通过 Intent 或 am start 直接打开应用与网页",
                    checked = cfg.allowAutoLaunch,
                    onCheckedChange = { updateCfg(cfg.copy(allowAutoLaunch = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "设备与系统设置",
                    subtitle = "控制音量、亮度、闪光灯、网络开关、亮屏与输入法",
                    checked = cfg.allowDeviceControl,
                    onCheckedChange = { updateCfg(cfg.copy(allowDeviceControl = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "应用生命周期管理",
                    subtitle = "安装、卸载、强停、清除数据与缓存、冻结及权限管理",
                    checked = cfg.allowAppManagement,
                    onCheckedChange = { updateCfg(cfg.copy(allowAppManagement = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "读取与回复通知",
                    subtitle = "读取通知栏、提取验证码、点击按钮与回复（本地提醒不受限）",
                    checked = cfg.allowNotifications,
                    onCheckedChange = { updateCfg(cfg.copy(allowNotifications = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "读取短信",
                    subtitle = "只读访问短信会话、搜索记录与提取验证码",
                    checked = cfg.allowSmsRead,
                    onCheckedChange = { updateCfg(cfg.copy(allowSmsRead = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "发送短信",
                    subtitle = "外发短信，独立于读取权限；受白名单、频控与确认保护",
                    checked = cfg.allowSmsSend,
                    onCheckedChange = { updateCfg(cfg.copy(allowSmsSend = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "通讯录管理",
                    subtitle = "查询、新建与删除联系人（写操作需确认）",
                    checked = cfg.allowContacts,
                    onCheckedChange = { updateCfg(cfg.copy(allowContacts = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "通话记录与拨号",
                    subtitle = "读取通话记录与双卡状态，控制拨号、接听与挂断",
                    checked = cfg.allowPhoneCalls,
                    onCheckedChange = { updateCfg(cfg.copy(allowPhoneCalls = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "日历与媒体库",
                    subtitle = "读写日历日程，检索照片、截图、视频、音频与下载",
                    checked = cfg.allowCalendarAndMedia,
                    onCheckedChange = { updateCfg(cfg.copy(allowCalendarAndMedia = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "读取设备定位",
                    subtitle = "按需获取当前经纬度与定位状态",
                    checked = cfg.allowLocation,
                    onCheckedChange = { updateCfg(cfg.copy(allowLocation = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "执行系统命令",
                    subtitle = "仅限当前屏幕。通过 Root 或 Shizuku 执行 shell、dumpsys、settings、logcat 与 content",
                    checked = cfg.allowHostShell,
                    onCheckedChange = { updateCfg(cfg.copy(allowHostShell = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "自动授予已开能力权限",
                    subtitle = "在 Root 或 Shizuku 模式下仅对已开启能力自动授权，不涉及已关闭项",
                    checked = cfg.allowAutoGrantPermissions,
                    onCheckedChange = { updateCfg(cfg.copy(allowAutoGrantPermissions = it)) },
                )
            }
        }

        // 5. 驱动与安全策略
        SectionLabel("驱动与安全策略")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("首选驱动", style = SolTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_BACKEND_AUTO to "自动路由",
                        MOBILE_BACKEND_ROOT to "Root",
                        MOBILE_BACKEND_SHIZUKU to "Shizuku",
                        MOBILE_BACKEND_ACCESSIBILITY to "无障碍",
                    ),
                    selected = cfg.preferredBackend,
                    onSelect = { updateCfg(cfg.copy(preferredBackend = it)) },
                )
                Text(
                    "自动模式下 Root 环境优先 Root，免 Root 环境优先 Shizuku，其次无障碍；独立副屏需 Root 或 Shizuku。",
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                Text("敏感界面策略", style = SolTheme.typography.labelMedium, color = G.ink)
                SegmentedPillBar(
                    options = listOf(
                        MOBILE_SAFETY_BALANCED to "标准保护",
                        MOBILE_SAFETY_STRICT to "严格确认",
                        MOBILE_SAFETY_UNRESTRICTED to "自由执行",
                    ),
                    selected = cfg.safetyMode,
                    onSelect = { updateCfg(cfg.copy(safetyMode = it)) },
                )
                Text(
                    when (cfg.safetyMode) {
                        MOBILE_SAFETY_STRICT -> "所有交互操作均需逐次确认。"
                        MOBILE_SAFETY_UNRESTRICTED -> "常规界面自动放行，受限操作仍按下方规则校验。"
                        else -> "自动拦截支付、银行、安装器与授权界面。"
                    },
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                )
                Hairline()
                SettingsToggleRow(
                    title = "敏感写入与外发二次确认",
                    subtitle = "发短信、拨号、卸载与清除数据、删除文件、写入系统数据与联系人时均弹窗确认；系统命令跟随上方策略",
                    checked = cfg.requireConfirmHighRisk,
                    onCheckedChange = { updateCfg(cfg.copy(requireConfirmHighRisk = it)) },
                )
                Hairline()
                SettingsToggleRow(
                    title = "显示悬浮急停按钮",
                    subtitle = "点按立即停止，拖动可换边。按钮会避开主屏手势",
                    checked = cfg.showOverlayPill,
                    onCheckedChange = { updateCfg(cfg.copy(showOverlayPill = it)) },
                )
                Hairline()
                Text("外发号码白名单", style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = whitelistText,
                    onValueChange = { whitelistText = it },
                    label = { Text("逗号分隔，留空不限，如 +8613800138000, 10086") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("禁止访问应用", style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = blockedPkgsText,
                    onValueChange = { blockedPkgsText = it },
                    label = { Text("应用包名，逗号分隔，所有模式均禁止访问") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("敏感应用确认名单", style = SolTheme.typography.labelMedium, color = G.ink)
                GaliaisTextField(
                    value = sensitivePkgsText,
                    onValueChange = { sensitivePkgsText = it },
                    label = { Text("应用包名，逗号分隔，进入时需弹窗确认") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                CompactActionButton(
                    text = "保存名单",
                    tonal = true,
                    onClick = {
                        fun splitList(s: String) = s.split(',', '，', '\n', ';').map(String::trim).filter(String::isNotEmpty)
                        val next = cfg.copy(
                            allowedSmsRecipients = if (whitelistText.isBlank()) emptyList()
                                else whitelistText.split(',', '，', '\n', ';').map(String::trim),
                            blockedPackages = splitList(blockedPkgsText),
                            customSensitivePackages = splitList(sensitivePkgsText),
                        )
                        if (cfg.allowedSmsRecipients.isNotEmpty() && next.allowedSmsRecipients.isEmpty()) {
                            pendingClear = next
                        } else updateCfg(next, "已保存安全名单")
                    },
                )
                Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                    Text(
                        "内置保护规则：密码管理器、验证器、系统锁屏与生物识别界面始终禁止访问；禁止格式化、刷写分区及重启至刷机模式；短信与拨号受频率限制。",
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                Hairline()
                Text("截屏最大宽度", style = SolTheme.typography.labelMedium, color = G.ink)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(540 to "540px · 省流", 720 to "720px · 均衡", 1080 to "1080px · 高清").forEach { (w, lbl) ->
                        SelectableChip(
                            text = lbl,
                            selected = cfg.screenshotMaxWidth == w,
                            onClick = { updateCfg(cfg.copy(screenshotMaxWidth = w)) },
                        )
                    }
                }
            }
        }

        // 6. 操作记录
        if (status.recentAudit.isNotEmpty()) {
            SectionLabel("操作记录")
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("最近 ${status.recentAudit.size} 条", style = SolTheme.typography.labelMedium, color = G.inkMuted)
                        CompactActionButton(text = "清空", onClick = { app.mobileUse.clearAudit() })
                    }
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.surfaceSubtle) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            status.recentAudit.take(10).forEach { entry ->
                                val tagColor = when (entry.outcome) {
                                    "denied" -> G.danger
                                    "failed" -> G.warning
                                    else -> G.success
                                }
                                val outcomeLabel = when (entry.outcome) {
                                    "denied" -> "拦截"
                                    "failed" -> "失败"
                                    else -> "允许"
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
                                    Text(
                                        auditTimeFmt.format(Date(entry.timestampMs)),
                                        style = SolTheme.typography.labelSmall,
                                        fontFamily = Mono,
                                        color = G.inkSubtle,
                                    )
                                    Text(
                                        "[$outcomeLabel] ${entry.action}${if (entry.operation.isNotEmpty()) ".${entry.operation}" else ""} · ${entry.summary}${if (entry.durationMs > 0) " (${entry.durationMs}ms)" else ""}",
                                        style = SolTheme.typography.labelSmall,
                                        color = tagColor,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 7. 连接检查与急停
        SectionLabel("连接检查与急停")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = if (!cfg.allowForeground && status.displayId == null) "等待副屏应用启动" else "检查截屏与控件",
                        enabled = ready && busyLabel == null && (cfg.allowForeground || status.displayId != null),
                        modifier = Modifier.weight(1f),
                        onClick = {
                            scope.launch {
                                busyLabel = "正在检查截屏与界面树…"
                                try {
                                    val shot = app.mobileUse.execute("screenshot", JSONObject().put("includeImage", false).put("displayId", status.displayId))
                                    val tree = app.mobileUse.execute("ui_tree", JSONObject().put("maxNodes", 80).put("displayId", status.displayId))
                                    testSummary = buildString {
                                        appendLine("驱动：${shot.optString("backend")} · 运行模式：${settings.effectiveRuntimeMode}")
                                        appendLine("画面：${shot.optInt("screenWidth")}×${shot.optInt("screenHeight")} → ${shot.optInt("width")}×${shot.optInt("height")} · ${shot.optInt("bytes") / 1024} KB")
                                        appendLine("路径：${shot.optString("guestPath")}")
                                        append("前景：${tree.optString("packageName").ifBlank { "未知" }} · ${tree.optInt("nodeCount")} 个节点")
                                    }
                                    app.conversations.notify("检查通过")
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    testSummary = "检查失败：${e.message}"
                                    app.conversations.notify("检查失败：${e.message}")
                                } finally {
                                    busyLabel = null
                                }
                            }
                        },
                    )
                    if (!status.emergencyStopped) {
                        SecondaryPillButton(
                            text = "立即停止",
                            danger = true,
                            onClick = {
                                app.mobileUse.triggerEmergencyStop()
                            },
                        )
                    }
                }
                if (!testSummary.isNullOrBlank()) {
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle) {
                        Text(
                            testSummary!!,
                            style = SolTheme.typography.labelSmall,
                            fontFamily = Mono,
                            color = G.inkMuted,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}
