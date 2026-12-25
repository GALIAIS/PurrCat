package com.galiais.agent.ui


import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolChoiceGrid
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

private val SENSITIVE_CONFIG_KEY_RE = Regex("(?i)key|token|secret|password")

@Composable
fun ProviderModelEffortsCard(app: GaliaisApplication, agentId: String) {
    val settings by app.settings.state.collectAsState()
    val kind = AgentCatalog.find(agentId)?.engineKind ?: return
    val provider = settings.provider(settings.defaultProviderIdFor(kind)) ?: return
    if (provider.isRoutingGroup) return
    val model = settings.defaultModelFor(kind) ?: provider.models.firstOrNull() ?: return
    val runtime by app.runtime.snapshot.collectAsState()
    var selectedEfforts by remember(provider.id, model) {
        mutableStateOf(provider.reasoningEffortsFor(model, extraCustomEfforts = settings.customReasoningEfforts))
    }
    var selectedTiers by remember(provider.id, model) {
        mutableStateOf(provider.serviceTiersFor(model, extraCustomTiers = settings.customServiceTiers).map { it.id })
    }
    val initialCapability = remember(provider.id, model) { provider.capabilityFor(model) }
    var contextDraft by remember(provider.id, model, initialCapability.contextWindow) {
        mutableStateOf(initialCapability.contextWindow?.toString().orEmpty())
    }
    var maxOutputDraft by remember(provider.id, model, initialCapability.maxOutputTokens) {
        mutableStateOf(initialCapability.maxOutputTokens?.toString().orEmpty())
    }
    var inputTypes by remember(provider.id, model, initialCapability.inputTypes) {
        mutableStateOf(initialCapability.inputTypes)
    }
    var supportsReasoning by remember(provider.id, model, initialCapability.supportsReasoning) {
        mutableStateOf(initialCapability.supportsReasoning)
    }
    fun currentCapability(): ModelCapability = ModelCapability(
        contextWindow = contextDraft.toLongOrNull()?.takeIf { it > 0 },
        maxOutputTokens = maxOutputDraft.toLongOrNull()?.takeIf { it > 0 },
        inputTypes = ModelCapability.normalizeInputTypes(inputTypes),
        supportsReasoning = supportsReasoning,
    )
    var edited by remember(provider.id, model) { mutableStateOf(false) }
    var showCustomEffortDialog by remember { mutableStateOf(false) }
    var showCustomTierDialog by remember { mutableStateOf(false) }

    val navSettled = rememberNavTransitionSettled(key = "$agentId:${provider.id}:$model")
    LaunchedEffect(provider.id, model, runtime.ready, navSettled) {
        if (!runtime.ready || !navSettled) return@LaunchedEffect
        val reported = try { app.conversations.adapter(kind).models(null).selectedModel(model) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (!edited && reported != null) {
            selectedEfforts = reported.reasoningEfforts()
            if (kind.isCodexFamily) {
                selectedTiers = reported.serviceTiers.map { it.id }
            }
        }
    }

    val effortPool = remember(settings.customReasoningEfforts, selectedEfforts) {
        (REASONING_EFFORT_VALUES + settings.customReasoningEfforts + selectedEfforts).distinct()
    }
    val tierPool = remember(settings.customServiceTiers, selectedTiers) {
        (SERVICE_TIER_VALUES + settings.customServiceTiers + selectedTiers).distinct()
    }

    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("服务商模型能力 · ${provider.name}", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(model, style = SolTheme.typography.bodyMedium, color = G.ink, fontFamily = Mono)
                Text(
                    "勾选此模型支持的档位，可多选。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
            ModelOptionGroup("推理强度", GaliaisIcons.Lightbulb, onManageCustom = { showCustomEffortDialog = true }) {
                SolChoiceGrid(
                    effortPool.map { it to effortLabel(it) },
                    isSelected = { it in selectedEfforts }, multiple = true,
                ) { value ->
                    edited = true
                    selectedEfforts = if (value in selectedEfforts) selectedEfforts - value else selectedEfforts + value
                }
            }
            Hairline()
            Text("上下文与输入", style = SolTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GaliaisTextField(
                    value = contextDraft,
                    onValueChange = {
                        contextDraft = it.filter(Char::isDigit).take(10)
                        edited = true
                    },
                    label = { Text("上下文窗口 tokens") },
                    placeholder = { Text("自动") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
                GaliaisTextField(
                    value = maxOutputDraft,
                    onValueChange = {
                        maxOutputDraft = it.filter(Char::isDigit).take(10)
                        edited = true
                    },
                    label = { Text("最大输出 tokens") },
                    placeholder = { Text("自动") },
                    singleLine = true,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ModelCapability.INPUT_TYPES.forEach { kind ->
                    val active = kind in inputTypes
                    SelectableChip(
                        text = kind,
                        selected = active,
                        onClick = {
                            inputTypes = ModelCapability.normalizeInputTypes(if (active) inputTypes - kind else inputTypes + kind)
                            edited = true
                        },
                    )
                }
            }
            AgentOptionChips(
                title = "推理支持",
                options = listOf(null to "自动", "true" to "支持", "false" to "不支持"),
                selected = supportsReasoning?.toString(),
                onSelect = {
                    supportsReasoning = it?.toBooleanStrictOrNull()
                    edited = true
                },
            )
            if (kind.isCodexFamily) {
                ModelOptionGroup("速度档位", GaliaisIcons.Activity, onManageCustom = { showCustomTierDialog = true }) {
                    SolChoiceGrid(
                        tierPool.map { it to serviceTierLabel(it) },
                        isSelected = { it in selectedTiers }, multiple = true,
                    ) { tierId ->
                        edited = true
                        selectedTiers = if (tierId in selectedTiers) selectedTiers - tierId else selectedTiers + tierId
                    }
                }
            }
            SolActionStrip(wrap = true) {
                SecondaryPillButton("保存模型能力", onClick = {
                    val capability = currentCapability()
                    val updated = provider.copy(
                        modelEfforts = provider.modelEfforts + (model to selectedEfforts),
                        modelServiceTiers = if (kind.isCodexFamily) provider.modelServiceTiers + (model to selectedTiers) else provider.modelServiceTiers,
                        modelCapabilities = if (capability.isEmpty) provider.modelCapabilities - model
                            else provider.modelCapabilities + (model to capability),
                    )
                    runCatching { app.settings.saveProvider(updated) }
                        .onSuccess {
                            edited = false
                            app.conversations.notify("已保存 ${provider.name} / $model 的能力档位")
                        }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                })
                SecondaryPillButton("恢复默认", onClick = {
                    val updated = provider.copy(
                        modelEfforts = provider.modelEfforts - model,
                        modelServiceTiers = provider.modelServiceTiers - model,
                        modelCapabilities = provider.modelCapabilities - model,
                    )
                    runCatching { app.settings.saveProvider(updated) }
                        .onSuccess {
                            edited = false
                            app.conversations.notify("已恢复 ${provider.name} / $model 自动识别")
                        }
                        .onFailure { app.conversations.notify("保存失败：${it.message}") }
                })
            }
        }
    }

    if (showCustomEffortDialog) {
        CustomModelOptionDialog(
            title = "自定义推理强度",
            placeholder = "如 deep、turbo、xhigh",
            hint = "添加后自动勾选，其他模型也可选用。",
            customItems = settings.customReasoningEfforts,
            onAdd = { raw ->
                val added = app.settings.addCustomReasoningEffort(raw)
                edited = true
                if (added !in selectedEfforts) selectedEfforts = selectedEfforts + added
                app.conversations.notify("已添加自定义推理强度：$added")
            },
            onDelete = { value ->
                edited = true
                selectedEfforts = selectedEfforts.filterNot { it.equals(value, ignoreCase = true) }
                app.conversations.removeCustomReasoningEffort(value)
                app.conversations.notify("已删除自定义推理强度：$value")
            },
            onDismiss = { showCustomEffortDialog = false },
        )
    }
    if (showCustomTierDialog) {
        CustomModelOptionDialog(
            title = "自定义速度档位",
            placeholder = "如 ultrafast、turbo、batch",
            hint = "请填写服务商支持的速度档位，添加后自动勾选。",
            customItems = settings.customServiceTiers,
            onAdd = { raw ->
                val added = app.settings.addCustomServiceTier(raw)
                edited = true
                if (added !in selectedTiers) selectedTiers = selectedTiers + added
                app.conversations.notify("已添加自定义速度档位：${serviceTierLabel(added)}")
            },
            onDelete = { value ->
                edited = true
                selectedTiers = selectedTiers.filterNot { it.equals(value, ignoreCase = true) }
                app.conversations.removeCustomServiceTier(value)
                app.conversations.notify("已删除自定义速度档位：$value")
            },
            onDismiss = { showCustomTierDialog = false },
        )
    }
}

internal object AgentControlBadgeCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    fun get(agentId: String): Boolean = map[agentId] == true
    fun put(agentId: String, enabled: Boolean) { map[agentId] = enabled }
}

@Composable
fun AgentConfigurationEntry(app: GaliaisApplication, agentId: String) {
    val runtimeState = app.runtime.snapshot.collectAsState()
    val runtimeReady by remember { derivedStateOf { runtimeState.value.ready } }
    val navSettled = rememberNavTransitionSettled(key = "ctrl-entry:$agentId")
    var openConfig by remember { mutableStateOf(false) }
    var openControl by remember { mutableStateOf(false) }
    var controlEnabled by remember(agentId) { mutableStateOf(AgentControlBadgeCache.get(agentId)) }

    LaunchedEffect(agentId, runtimeReady, navSettled, openControl) {
        if (!runtimeReady || !navSettled || openControl) return@LaunchedEffect
        val latest = runCatching {
            app.hostOps.readAgentControl(agentId, lightweight = true).optBoolean("enabled", false)
        }.getOrNull() ?: return@LaunchedEffect
        AgentControlBadgeCache.put(agentId, latest)
        if (controlEnabled != latest) controlEnabled = latest
    }

    val appNavigate = LocalAppNavigate.current
    val encodedAgentId = remember(agentId) { java.net.URLEncoder.encode(agentId, "UTF-8").replace("+", "%20") }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CrispCard(onClick = {
            if (appNavigate != null) appNavigate("agent/$encodedAgentId/control")
            else openControl = true
        }) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "高级设置",
                    style = SolTheme.typography.titleSmall,
                    color = G.ink,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TagPill(
                    text = if (controlEnabled) "已接管" else "出厂默认",
                    fg = if (controlEnabled) G.accent else G.inkMuted,
                    bg = if (controlEnabled) G.accentContainer else G.surfaceSubtle,
                )
            }
            Text(
                "管理提示词、工具权限和请求参数，查看实际请求",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
        CrispCard(onClick = {
            if (appNavigate != null) appNavigate("agent/$encodedAgentId/config")
            else openConfig = true
        }) {
            Text("原生配置文件与源码编辑", style = SolTheme.typography.titleSmall, color = G.ink)
            Text("全局与项目配置 · SYSTEM.md · 可视化／源码编辑 · 校验与恢复", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    }
    if (openControl) {
        val dialogOrder = remember { nextModalLayerOrder() }
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
            InWindowModalHost(layerOrder = dialogOrder) {
                SyncTransparentModalDialogWindow()
                SolFullscreenPageHost(onDismiss = { openControl = false }) { requestClose ->
                    AgentControlCenterDialog(app, agentId, onClose = requestClose)
                }
            }
        }
    }
    if (openConfig) {
        val dialogOrder = remember { nextModalLayerOrder() }
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false)) {
            InWindowModalHost(layerOrder = dialogOrder) {
                SyncTransparentModalDialogWindow()
                SolFullscreenPageHost(onDismiss = { openConfig = false }) { requestClose ->
                    AgentConfigurationEditor(app, agentId, onClose = requestClose)
                }
            }
        }
    }
}

@Composable
internal fun AgentConfigurationEditor(app: GaliaisApplication, agentId: String, onClose: () -> Unit) {
    val runtime by app.runtime.snapshot.collectAsState()
    val coroutineScope = rememberCoroutineScope()
    val baseEngine = remember(agentId) { resolveControlBaseEngine(agentId) }
    var scope by remember { mutableStateOf("global") }
    val reloads by app.conversations.cliUpdates.reloads.collectAsState()
    val reload = reloads[agentId]
    val queued = reload?.phase == com.galiais.agent.engine.ReloadPhase.Waiting
    var cwd by remember { mutableStateOf("/home/agent/workspace") }
    var cwdDraft by remember { mutableStateOf(cwd) }
    var files by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var directories by remember { mutableStateOf("") }
    var file by remember { mutableStateOf("") }
    var fileDraft by remember { mutableStateOf("") }
    var document by remember { mutableStateOf<JSONObject?>(null) }
    var draft by remember { mutableStateOf("") }
    var original by remember { mutableStateOf("") }
    var revision by remember { mutableStateOf("") }
    var fields by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var codexFeatures by remember { mutableStateOf<List<CodexFeatureInfo>>(DEFAULT_CODEX_FEATURE_CATALOG) }
    var visual by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var fieldEditor by remember { mutableStateOf<JSONObject?>(null) }
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var restorePrompt by remember { mutableStateOf(false) }
    var loadedLocation by remember { mutableStateOf("") }
    var showCreateCustomFile by remember { mutableStateOf(false) }
    var showFilePicker by remember { mutableStateOf(false) }
    val dirty = draft != original
    fun change(action: () -> Unit) { if (busy) return; if (dirty) pending = action else action() }
    fun params() = jsonOf("agentId" to agentId, "scope" to scope, "cwd" to cwd, "file" to file,
        "content" to draft, "revision" to revision)
    fun accept(result: JSONObject) {
        document = result
        draft = result.optString("content")
        original = draft
        revision = result.optString("revision")
        fields = result.arr("fields").objects()
        result.optJSONArray("codexFeatures")?.let { codexFeatures = parseCodexFeatureCatalog(it) }
        val fmt = result.optString("format", "text")
        visual = fmt != "text" && result.optString("validationError", "").isEmpty()
        val relative = result.optString("relative", file)
        val entry = jsonOf("file" to relative, "exists" to result.optBoolean("exists"), "format" to fmt)
        files = if (files.any { it.optString("file") == relative }) files.map { if (it.optString("file") == relative) entry else it } else files + entry
        error = result.optString("validationError", "")
        message = ""
    }
    fun run(action: suspend () -> Unit) {
        coroutineScope.launch {
            busy = true; error = ""; message = ""
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "操作失败" }
            finally { busy = false }
        }
    }
    fun openFile(name: String) = change {
        run {
            val result = app.hostOps.agentConfigRequest("read", params().put("file", name))
            file = name; fileDraft = name; accept(result)
        }
    }
    fun applyVisualEdits(edits: List<JSONObject>) {
        if (edits.isEmpty() || busy) return
        run {
            val arr = org.json.JSONArray()
            edits.forEach { arr.put(it) }
            val result = app.hostOps.agentConfigRequest("editField", params().put("edits", arr))
            draft = result.optString("content")
            fields = result.arr("fields").objects()
            error = result.optString("validationError", "")
            message = "已更新草稿，点「保存配置」生效"
        }
    }
    val close = { change(onClose) }
    BackHandler(enabled = dirty || busy) { close() }
    LaunchedEffect(scope, cwd, runtime.ready) {
        if (!runtime.ready) return@LaunchedEffect
        busy = true; error = ""
        try {
            val result = app.hostOps.agentConfigRequest("list", params())
            val listed = result.arr("files").objects()
            files = listed
            directories = result.arr("directories").strings().joinToString("、")
            if (loadedLocation != "$scope:$cwd") {
                document = null; file = ""; fileDraft = ""; draft = ""; original = ""; fields = emptyList()
                loadedLocation = "$scope:$cwd"
                val primary = listed.firstOrNull { it.optBoolean("exists") && it.optString("format") != "text" }
                    ?: listed.firstOrNull { it.optString("format") != "text" }
                    ?: listed.firstOrNull()
                if (primary != null) {
                    val primaryName = primary.optString("file")
                    val docRes = app.hostOps.agentConfigRequest("read", params().put("file", primaryName))
                    file = primaryName; fileDraft = primaryName; accept(docRes)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "读取失败" }
        finally { busy = false }
    }
    Surface(Modifier.fillMaxSize(), color = G.canvas) {
        SubPageScaffold(title = "${AgentCatalog.find(agentId)?.name ?: agentId} 配置", onBack = close, loading = busy) {
            Text("可视化直接修改最新原生配置；也可切至源码保留注释，保存后自动备份旧版。",
                style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (!runtime.ready) {
                PrimaryPillButton("启动运行环境", enabled = runtime.bound && !runtime.busy, onClick = app.runtime::start)
            } else {
                AgentOptionChips("配置范围", listOf("global" to "全局", "project" to "项目"), scope) { next ->
                    if (next != null && next != scope) change { scope = next }
                }
                if (scope == "project") {
                    GaliaisTextField(
                        value = cwdDraft,
                        onValueChange = { cwdDraft = it },
                        label = { Text("项目绝对路径") },
                        singleLine = true,
                        enabled = !busy,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SecondaryPillButton("读取项目配置", enabled = !busy && cwdDraft.isNotBlank(), onClick = { change { cwd = cwdDraft.trim() } })
                }
                val existingCount = remember(files) { files.count { it.optBoolean("exists") } }
                val quickCoreFiles = remember(files, file) {
                    val cores = files.filter { entry ->
                        val p = entry.optString("file")
                        entry.optBoolean("exists") && configFileCategory(p) <= 1
                    }.take(4)
                    val curEntry = files.firstOrNull { it.optString("file") == file }
                    if (curEntry != null && cores.none { it.optString("file") == file }) (listOf(curEntry) + cores).take(4) else cores
                }
                CrispCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("当前配置文件", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                                Text(
                                    file.ifBlank { "未选择文件" } + if (dirty) " *" else "",
                                    style = SolTheme.typography.bodyMedium,
                                    color = G.ink,
                                    fontFamily = Mono,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            SolButton(
                                text = "切换文件（$existingCount）",
                                size = SolSize.Sm,
                                variant = SolButtonVariant.Tonal,
                                enabled = !busy && files.isNotEmpty(),
                                onClick = { showFilePicker = true },
                            )
                            TagPill(
                                text = if (showCreateCustomFile) "收起" else "+ 路径",
                                fg = G.accent,
                                bg = G.accentContainer,
                                onClick = { showCreateCustomFile = !showCreateCustomFile },
                            )
                        }
                        if (quickCoreFiles.size > 1) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                quickCoreFiles.forEach { entry ->
                                    val name = entry.optString("file")
                                    val shortName = name.substringAfterLast('/')
                                    SelectableChip(
                                        text = shortName,
                                        selected = name == file,
                                        enabled = !busy,
                                        onClick = { if (name != file) openFile(name) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (showCreateCustomFile) {
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            GaliaisTextField(
                                value = fileDraft,
                                onValueChange = { fileDraft = it },
                                label = { Text("配置文件相对路径") },
                                singleLine = true,
                                enabled = !busy,
                                shape = D.fieldShape,
                                colors = galiaisTextFieldColors(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("支持目录：$directories", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                            SecondaryPillButton("打开／新建此文件", enabled = !busy && fileDraft.isNotBlank(), onClick = {
                                showCreateCustomFile = false
                                openFile(fileDraft.trim())
                            })
                        }
                    }
                }
            }
            if (error.isNotEmpty()) Text(error, color = G.danger, style = SolTheme.typography.bodySmall)
            if (message.isNotEmpty()) Text(message, color = G.success, style = SolTheme.typography.bodySmall)
            document?.let { doc ->
                val fmt = doc.optString("format", "text")
                if (fmt != "text") {
                    SegmentedPillBar(
                        options = listOf("visual" to "可视化表单", "source" to "源码 (${fmt.uppercase()})"),
                        selected = if (visual) "visual" else "source",
                        onSelect = { mode ->
                            if (mode == "visual") run {
                                val result = app.hostOps.agentConfigRequest("validate", params())
                                fields = result.arr("fields").objects(); visual = true
                            } else visual = false
                        },
                        compact = true,
                    )
                }
                if (visual && fmt != "text") {
                    NativeConfigVisualEditorBody(
                        baseEngine = baseEngine,
                        relativePath = file,
                        fields = fields,
                        codexFeatures = codexFeatures,
                        busy = busy,
                        onApplyEdits = ::applyVisualEdits,
                        onOpenFieldDialog = { fieldEditor = it },
                    )
                } else {
                    GaliaisTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        label = { Text("${fmt.uppercase()} 源码内容") },
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 520.dp),
                        textStyle = LocalTextStyle.current.copy(fontFamily = Mono),
                        enabled = !busy,
                    )
                }
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = "保存配置",
                        solid = true,
                        enabled = !busy && (dirty || !doc.optBoolean("exists")),
                        onClick = {
                            run { accept(app.hostOps.agentConfigRequest("write", params())); message = "已保存并备份旧版。" }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SolActionStrip(spacing = 8.dp) {
                        SolButton(
                            text = "校验",
                            enabled = !busy,
                            onClick = {
                                run { app.hostOps.agentConfigRequest("validate", params()); message = "格式校验通过。" }
                            },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Neutral,
                            size = SolSize.Sm,
                        )
                        SolButton(
                            text = "重新读取",
                            enabled = !busy,
                            onClick = { openFile(file) },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Neutral,
                            size = SolSize.Sm,
                        )
                        SolButton(
                            text = "恢复备份",
                            enabled = !busy && doc.optBoolean("hasBackup"),
                            onClick = { restorePrompt = true },
                            variant = SolButtonVariant.Tonal,
                            tone = SolTone.Warning,
                            size = SolSize.Sm,
                        )
                    }
                    SecondaryPillButton(
                        text = if (queued) "取消排队" else if (reload?.pending == true) "重启中" else "重启 Agent",
                        enabled = queued || !busy && !dirty && runtime.ready && reload?.pending != true,
                        onClick = {
                            if (queued) app.conversations.cliUpdates.cancelReload(agentId)
                            else app.conversations.cliUpdates.reloadEngine(agentId, cwd.takeIf { scope == "project" })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    if (pending != null) {
        GaliaisConfirmDialog(
            title = "放弃未保存的修改？",
            message = "当前草稿尚未写入配置文件。",
            confirmText = "放弃修改",
            danger = true,
            dismissText = "继续编辑",
            onConfirm = { val action = pending; pending = null; action?.invoke() },
            onDismiss = { pending = null },
        )
    }
    if (restorePrompt) {
        GaliaisConfirmDialog(
            title = "恢复上一个版本？",
            message = "将替换当前配置和未保存草稿，当前磁盘版本会备份。",
            confirmText = "恢复",
            onConfirm = {
                restorePrompt = false
                run { accept(app.hostOps.agentConfigRequest("restore", params())); message = "已恢复上一个版本" }
            },
            onDismiss = { restorePrompt = false },
        )
    }
    if (showFilePicker) {
        ConfigFilePickerDialog(
            files = files,
            currentFile = file,
            onDismiss = { showFilePicker = false },
            onSelect = { chosen ->
                showFilePicker = false
                if (chosen != file) openFile(chosen)
            },
        )
    }
    fieldEditor?.let { field ->
        ConfigFieldDialog(field, busy, error, onDismiss = { fieldEditor = null }) { pointer, kind, value, remove ->
            run {
                val result = app.hostOps.agentConfigRequest("editField", params().put("pointer", pointer).put("kind", kind).put("value", value).put("remove", remove))
                draft = result.optString("content"); fields = result.arr("fields").objects(); fieldEditor = null
            }
        }
    }
}

@Composable
private fun ConfigFieldDialog(field: JSONObject, busy: Boolean, error: String, onDismiss: () -> Unit, onApply: (String, String, String, Boolean) -> Unit) {
    var pointer by remember(field) { mutableStateOf(field.optString("pointer").ifBlank { "/" }) }
    val initType = remember(field) {
        when (field.optString("valueType", field.optString("kind"))) {
            "boolean" -> "boolean"
            "number" -> "number"
            "array" -> "array"
            "object", "literal" -> "json"
            else -> "string"
        }
    }
    var valType by remember(field) { mutableStateOf(initType) }
    var textValue by remember(field) {
        val raw = if (initType == "json") field.optString("jsonValue").ifBlank { field.optString("value") } else field.optString("value")
        mutableStateOf(raw)
    }
    var boolValue by remember(field) { mutableStateOf(field.optString("value") == "true") }
    var listItems by remember(field) {
        val raw = field.optString("jsonValue").ifBlank { field.optString("value") }
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull()
        val parsedList: List<String> = if (arr != null) (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) } else emptyList()
        mutableStateOf(parsedList)
    }
    GaliaisAlertDialog(
        title = "编辑配置字段",
        onDismissRequest = { if (!busy) onDismiss() },
        confirmButton = {
            CompactActionButton(text = "应用到草稿", primary = true, enabled = !busy, onClick = {
                val (wireKind, wireVal) = when (valType) {
                    "boolean" -> "boolean" to boolValue.toString()
                    "number" -> "json" to textValue.trim()
                    "array" -> "json" to org.json.JSONArray(listItems).toString()
                    "json" -> "json" to textValue.trim()
                    else -> "string" to textValue
                }
                onApply(pointer, wireKind, wireVal, false)
            })
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactActionButton(text = "删除字段", danger = true, enabled = !busy, onClick = { onApply(pointer, "string", "", true) })
                CompactActionButton(text = "取消", ghost = true, enabled = !busy, onClick = onDismiss)
            }
        },
    ) {
        if (error.isNotEmpty()) Text(error, color = G.danger, style = SolTheme.typography.bodySmall)
        GaliaisTextField(
            value = pointer,
            onValueChange = { pointer = it },
            label = { Text("字段路径，如 /permissions/allow") },
            enabled = !busy,
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        SegmentedPillBar(
            options = listOf("string" to "文本", "boolean" to "开关", "number" to "数字", "array" to "列表", "json" to "对象"),
            selected = valType,
            onSelect = { valType = it },
            compact = true,
        )
        when (valType) {
            "boolean" -> SettingsToggleRow("启用此开关", if (boolValue) "true" else "false", boolValue, onCheckedChange = { boolValue = it })
            "array" -> VisualChipListEditor(
                title = "列表条目",
                items = listItems,
                onChange = { listItems = it },
                placeholder = "输入条目后点添加",
                enabled = !busy,
            )
            else -> GaliaisTextField(
                value = textValue,
                onValueChange = { textValue = if (valType == "number") it.filter { c -> c.isDigit() || c == '.' || c == '-' } else it },
                label = { Text(when (valType) { "number" -> "数值"; "json" -> "JSON 对象"; else -> "文本内容" }) },
                enabled = !busy,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
            )
        }
    }
}

/** 配置文件分类：0=核心配置，1=提示词/规则/MCP，2=自定义技能与扩展，3=系统内置技能(.system)。 */
internal fun configFileCategory(relativePath: String): Int {
    val p = relativePath.replace('\\', '/').lowercase()
    if (p.contains("/.system/") || p.startsWith(".system/")) return 3
    if (
        p.contains("/skills/") || p.contains("/agents/") || p.contains("/commands/") ||
        p.contains("/plugins/") || p.contains("/extensions/") || p.contains("/prompts/") ||
        p.contains("/workflows/") || p.contains("/themes/") || p.contains("/output-styles/")
    ) return 2
    val base = p.substringAfterLast('/')
    if (
        base in setOf("config.toml", "requirements.toml", "settings.json", "settings.local.json", "config.json", "config.yml", "config.yaml", "models.json", "models.yml", "models.yaml", "opencode.json", "opencode.jsonc", "tui.json", "tui.jsonc", "keybindings.json", ".claude.json")
    ) return 0
    return 1
}

private fun configFileCategoryLabel(cat: Int): String = when (cat) {
    0 -> "核心配置"
    1 -> "提示词、规则与 Hooks/MCP"
    2 -> "自定义技能与扩展"
    else -> "系统内置技能 (.system)"
}

@Composable
private fun ConfigFilePickerDialog(
    files: List<JSONObject>,
    currentFile: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var onlyExisting by remember { mutableStateOf(true) }
    val expandedGroups = remember { mutableStateMapOf(0 to true, 1 to true, 2 to false, 3 to false) }

    val existingCount = remember(files) { files.count { it.optBoolean("exists") } }
    val q = query.trim().lowercase()
    val filtered = remember(files, onlyExisting, q) {
        files.filter { entry ->
            if (onlyExisting && !entry.optBoolean("exists")) return@filter false
            if (q.isEmpty()) true else entry.optString("file").lowercase().contains(q)
        }
    }
    val grouped = remember(filtered) {
        filtered.groupBy { configFileCategory(it.optString("file")) }.toSortedMap()
    }

    GaliaisAlertDialog(
        title = "选择配置文件",
        onDismissRequest = onDismiss,
        confirmButton = {
            CompactActionButton(text = "关闭", ghost = true, onClick = onDismiss)
        },
    ) {
        GaliaisTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索路径或文件名…") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        SegmentedPillBar(
            options = listOf("existing" to "仅已存在 ($existingCount)", "all" to "全部路径 (${files.size})"),
            selected = if (onlyExisting) "existing" else "all",
            onSelect = { onlyExisting = it == "existing" },
            compact = true,
        )
        if (grouped.isEmpty()) {
            Text("没有匹配的配置文件", style = SolTheme.typography.bodySmall, color = G.inkMuted, modifier = Modifier.padding(vertical = 12.dp))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                grouped.forEach { (cat, list) ->
                    val isExpanded = q.isNotEmpty() || (expandedGroups[cat] == true)
                    item(key = "grp-$cat") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(D.shape(8.dp))
                                .background(G.surfaceSubtle)
                                .clickable { expandedGroups[cat] = !(expandedGroups[cat] == true) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${if (isExpanded) "▾" else "▸"} ${configFileCategoryLabel(cat)}（${list.size}）",
                                style = SolTheme.typography.labelMedium,
                                color = G.ink,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (isExpanded) {
                        items(items = list, key = { it.optString("file") }) { entry ->
                            val pathStr = entry.optString("file")
                            val exists = entry.optBoolean("exists")
                            val fmt = entry.optString("format", "text").uppercase()
                            val selected = pathStr == currentFile
                            val baseName = pathStr.substringAfterLast('/')
                            val dirPart = pathStr.substringBeforeLast('/', "")
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(D.shape(8.dp))
                                    .background(if (selected) G.accentContainer else G.surface)
                                    .clickable { onSelect(pathStr) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        baseName + if (!exists) " · 未创建" else "",
                                        style = SolTheme.typography.bodySmall,
                                        color = if (selected) G.accent else G.ink,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                        fontFamily = Mono,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (dirPart.isNotEmpty()) {
                                        Text(
                                            dirPart,
                                            style = SolTheme.typography.labelSmall,
                                            color = G.inkMuted,
                                            fontFamily = Mono,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                TagPill(
                                    text = if (selected) "当前" else fmt,
                                    fg = if (selected) G.accent else G.inkMuted,
                                    bg = if (selected) G.surface else G.surfaceSubtle,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
