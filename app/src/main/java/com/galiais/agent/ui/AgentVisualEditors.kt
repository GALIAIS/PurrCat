package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolSize
import org.json.JSONArray
import org.json.JSONObject

/** Codex 0.179+ 动态探测特性项模型。 */
internal data class CodexFeatureInfo(
    val name: String,
    val stage: String = "stable",
    val defaultEnabled: Boolean = false,
)

internal fun parseCodexFeatureCatalog(arr: JSONArray?): List<CodexFeatureInfo> {
    if (arr == null || arr.length() == 0) return DEFAULT_CODEX_FEATURE_CATALOG
    return buildList(arr.length()) {
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) continue
            add(CodexFeatureInfo(name, o.optString("stage", "stable"), o.optBoolean("defaultEnabled", false)))
        }
    }.ifEmpty { DEFAULT_CODEX_FEATURE_CATALOG }
}

internal val DEFAULT_CODEX_FEATURE_CATALOG = listOf(
    CodexFeatureInfo("web_search", "stable", true),
    CodexFeatureInfo("browser_use", "stable", true),
    CodexFeatureInfo("computer_use", "stable", true),
    CodexFeatureInfo("code_mode", "under development", false),
    CodexFeatureInfo("code_mode_host", "stable", true),
    CodexFeatureInfo("apps", "stable", true),
    CodexFeatureInfo("enable_request_compression", "stable", true),
    CodexFeatureInfo("concurrent_reasoning_summaries", "stable", true),
    CodexFeatureInfo("async_compaction", "under development", false),
    CodexFeatureInfo("context_management", "under development", false),
    CodexFeatureInfo("credential_masking", "under development", false),
    CodexFeatureInfo("defer_goal_tools", "stable", true),
    CodexFeatureInfo("defer_async_user_messaging", "stable", true),
    CodexFeatureInfo("step_model_switching", "stable", true),
    CodexFeatureInfo("omit_skill_descriptions", "stable", false),
    CodexFeatureInfo("skip_host_skill_discovery", "stable", false),
    CodexFeatureInfo("suppress_model_change_announcements", "stable", false),
    CodexFeatureInfo("analytics_plan_history", "experimental", false),
    CodexFeatureInfo("apply_patch_streaming_events", "under development", false),
    CodexFeatureInfo("artifact", "under development", false),
    CodexFeatureInfo("multi_agent_v2", "experimental", false),
    CodexFeatureInfo("memory_tool", "experimental", false),
    CodexFeatureInfo("fast_mode", "stable", true),
)

/** 可视化列表标签编辑器：零手写数组/换行，支持预设点选、逐项添加与一键删除。 */
@Composable
internal fun VisualChipListEditor(
    title: String,
    items: List<String>,
    onChange: (List<String>) -> Unit,
    subtitle: String = "",
    placeholder: String = "输入内容后点添加",
    presets: List<String> = emptyList(),
    enabled: Boolean = true,
) {
    var input by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title.isNotBlank()) {
            Text(title, style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
        }
        if (subtitle.isNotBlank()) {
            Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
        if (items.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items.forEach { item ->
                    TagPill(
                        text = "$item  ✕",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = if (enabled) ({ onChange(items.filterNot { it == item }) }) else null,
                    )
                }
            }
        }
        if (presets.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.forEach { preset ->
                    val active = preset in items
                    SelectableChip(
                        text = preset,
                        selected = active,
                        enabled = enabled,
                        onClick = {
                            onChange(if (active) items - preset else (items + preset).distinct())
                        },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f)) {
                GaliaisTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(placeholder) },
                    singleLine = true,
                    enabled = enabled,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SolButton(
                text = "添加",
                size = SolSize.Sm,
                variant = SolButtonVariant.Tonal,
                enabled = enabled && input.trim().isNotEmpty(),
                onClick = {
                    val added = input.split('\n', ',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                    if (added.isNotEmpty()) onChange((items + added).distinct())
                    input = ""
                },
            )
        }
    }
}

/** 可视化键值对编辑器：替代所有手写 KEY=VALUE / Header: Value 文本框。 */
@Composable
internal fun VisualKeyValueEditor(
    title: String,
    entries: Map<String, String>,
    onChange: (Map<String, String>) -> Unit,
    subtitle: String = "",
    keyLabel: String = "键名",
    valueLabel: String = "值",
    keyPlaceholder: String = "KEY",
    valuePlaceholder: String = "VALUE",
    presets: List<Pair<String, String>> = emptyList(),
    enabled: Boolean = true,
) {
    var keyDraft by remember { mutableStateOf("") }
    var valDraft by remember { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title.isNotBlank()) {
            Text(title, style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
        }
        if (subtitle.isNotBlank()) {
            Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
        if (entries.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                entries.entries.sortedBy { it.key }.forEach { (k, v) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(8.dp))
                            .background(G.surfaceSubtle)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(k, style = SolTheme.typography.labelMedium, color = G.ink, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(v.ifBlank { "(空)" }, style = SolTheme.typography.bodySmall, color = G.inkMuted, fontFamily = Mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        TagPill(
                            text = "删除",
                            fg = G.danger,
                            bg = G.dangerTint,
                            onClick = if (enabled) ({ onChange(entries - k) }) else null,
                        )
                    }
                }
            }
        }
        if (presets.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.forEach { (pk, pv) ->
                    val active = entries.containsKey(pk)
                    SelectableChip(
                        text = "+ $pk",
                        selected = active,
                        enabled = enabled,
                        onClick = {
                            onChange(if (active) entries - pk else entries + (pk to pv))
                        },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GaliaisTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                label = { Text(keyLabel) },
                placeholder = { Text(keyPlaceholder) },
                singleLine = true,
                enabled = enabled,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.weight(1f),
            )
            GaliaisTextField(
                value = valDraft,
                onValueChange = { valDraft = it },
                label = { Text(valueLabel) },
                placeholder = { Text(valuePlaceholder) },
                singleLine = true,
                enabled = enabled,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                modifier = Modifier.weight(1f),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            SolButton(
                text = "添加条目",
                size = SolSize.Sm,
                variant = SolButtonVariant.Tonal,
                enabled = enabled && keyDraft.trim().isNotEmpty(),
                onClick = {
                    val cleanKey = keyDraft.trim()
                    if (cleanKey.isNotEmpty()) {
                        onChange(entries + (cleanKey to valDraft.trim()))
                        keyDraft = ""
                        valDraft = ""
                    }
                },
            )
        }
    }
}

/** 任意 JSON 对象可视化类型化编辑器（默认纯表单，可按需展开源码 JSON）。 */
@Composable
internal fun VisualTypedObjectEditor(
    title: String,
    jsonText: String,
    onChangeJson: (String) -> Unit,
    subtitle: String = "",
    presets: List<Triple<String, String, Any>> = emptyList(), // (key, label, defaultValue)
    expandDotPaths: Boolean = true,
    enabled: Boolean = true,
) {
    val parsed = remember(jsonText) {
        val t = jsonText.trim()
        if (t.isEmpty()) JSONObject() else runCatching { JSONObject(t) }.getOrNull()
    }
    var showRaw by remember { mutableStateOf(false) }
    var newKey by remember { mutableStateOf("") }
    var newType by remember { mutableStateOf("string") }
    var newValue by remember { mutableStateOf("") }
    var newBool by remember { mutableStateOf(true) }
    var addError by remember { mutableStateOf("") }

    fun commitObj(obj: JSONObject) {
        onChangeJson(if (obj.length() == 0) "" else obj.toString(2))
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                if (subtitle.isNotBlank()) Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            TagPill(
                text = if (showRaw) "切回表单" else "源码 JSON",
                fg = G.inkMuted,
                bg = G.surfaceSubtle,
                onClick = { showRaw = !showRaw },
            )
        }
        if (showRaw || parsed == null) {
            if (parsed == null) {
                Text("当前 JSON 格式有误，请修正或清空后切回可视化表单。", style = SolTheme.typography.bodySmall, color = G.danger)
            }
            ControlField(
                label = "JSON 对象源码",
                value = jsonText,
                onValueChange = onChangeJson,
                placeholder = "{}",
                minLines = 3,
                mono = true,
            )
            return
        }
        val keys = remember(parsed.toString()) { parsed.keys().asSequence().sorted().toList() }
        if (keys.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                keys.forEach { k ->
                    val v = parsed.opt(k)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(D.shape(8.dp))
                            .background(G.surfaceSubtle)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(k, style = SolTheme.typography.labelMedium, color = G.ink, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (v !is Boolean) {
                                Text(
                                    when (v) {
                                        null, JSONObject.NULL -> "null"
                                        is String -> v
                                        else -> v.toString()
                                    },
                                    style = SolTheme.typography.bodySmall,
                                    color = G.inkMuted,
                                    fontFamily = Mono,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (v is Boolean) {
                            GaliaisSwitch(
                                checked = v,
                                enabled = enabled,
                                onCheckedChange = { nextBool ->
                                    val copy = JSONObject(parsed.toString())
                                    copy.put(k, nextBool)
                                    commitObj(copy)
                                },
                            )
                        }
                        TagPill(
                            text = "删除",
                            fg = G.danger,
                            bg = G.dangerTint,
                            onClick = if (enabled) ({
                                val copy = JSONObject(parsed.toString())
                                copy.remove(k)
                                commitObj(copy)
                            }) else null,
                        )
                    }
                }
            }
        }
        if (presets.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                presets.forEach { (pk, label, defVal) ->
                    val exists = if (expandDotPaths) hasByDotPath(parsed, pk) else parsed.has(pk)
                    SelectableChip(
                        text = if (exists) "✓ $label" else "+ $label",
                        selected = exists,
                        enabled = enabled,
                        onClick = {
                            val copy = JSONObject(parsed.toString())
                            val normalizedVal: Any = when (defVal) {
                                is List<*> -> JSONArray(defVal)
                                else -> defVal
                            }
                            if (exists) {
                                if (expandDotPaths) removeByDotPath(copy, pk) else copy.remove(pk)
                            } else {
                                if (expandDotPaths) putByDotPath(copy, pk, normalizedVal) else copy.put(pk, normalizedVal)
                            }
                            commitObj(copy)
                        },
                    )
                }
            }
        }
        GaliaisTextField(
            value = newKey,
            onValueChange = { newKey = it; addError = "" },
            label = { Text("字段名（支持点分嵌套或原名）") },
            placeholder = { Text("如 store 或 reasoning.summary") },
            singleLine = true,
            enabled = enabled,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        SegmentedPillBar(
            options = listOf("string" to "文本", "boolean" to "开关", "number" to "数字", "array" to "列表", "json" to "对象"),
            selected = newType,
            onSelect = { newType = it; addError = "" },
            compact = true,
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (newType == "boolean") {
                Text(if (newBool) "值：true（开启）" else "值：false（关闭）", style = SolTheme.typography.bodySmall, color = G.ink, modifier = Modifier.weight(1f))
                GaliaisSwitch(checked = newBool, onCheckedChange = { newBool = it }, enabled = enabled)
            } else {
                Box(Modifier.weight(1f)) {
                    GaliaisTextField(
                        value = newValue,
                        onValueChange = { newValue = it; addError = "" },
                        placeholder = {
                            Text(
                                when (newType) {
                                    "number" -> "如 1000 或 0.8"
                                    "array" -> "用逗号分隔，如 a, b"
                                    "json" -> "{\"key\": \"value\"}"
                                    else -> "输入文本值"
                                }
                            )
                        },
                        singleLine = newType != "json",
                        enabled = enabled,
                        shape = D.fieldShape,
                        colors = galiaisTextFieldColors(),
                        textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            SolButton(
                text = "写入",
                size = SolSize.Sm,
                variant = SolButtonVariant.Tonal,
                enabled = enabled && newKey.trim().isNotEmpty(),
                onClick = {
                    val cleanKey = newKey.trim()
                    val typedVal: Any? = when (newType) {
                        "boolean" -> newBool
                        "number" -> newValue.trim().toLongOrNull() ?: newValue.trim().toDoubleOrNull()
                        "array" -> JSONArray(newValue.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() })
                        "json" -> runCatching {
                            val t = newValue.trim()
                            if (t.startsWith("[")) JSONArray(t) else JSONObject(t)
                        }.getOrNull()
                        else -> newValue
                    }
                    if (typedVal == null) {
                        addError = "请输入有效的${if (newType == "number") "数字" else " JSON"}"
                    } else {
                        val copy = JSONObject(parsed.toString())
                        if (expandDotPaths) putByDotPath(copy, cleanKey, typedVal) else copy.put(cleanKey, typedVal)
                        commitObj(copy)
                        newKey = ""
                        newValue = ""
                        addError = ""
                    }
                },
            )
        }
        if (addError.isNotEmpty()) Text(addError, style = SolTheme.typography.bodySmall, color = G.danger)
    }
}

private fun putByDotPath(root: JSONObject, dotPath: String, value: Any) {
    val parts = dotPath.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return
    var cur = root
    for (i in 0 until parts.lastIndex) {
        val seg = parts[i]
        val existing = cur.optJSONObject(seg)
        cur = existing ?: JSONObject().also { cur.put(seg, it) }
    }
    cur.put(parts.last(), value)
}

private fun hasByDotPath(root: JSONObject, dotPath: String): Boolean {
    val parts = dotPath.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return false
    var cur: JSONObject = root
    for (i in 0 until parts.lastIndex) {
        cur = cur.optJSONObject(parts[i]) ?: return false
    }
    return cur.has(parts.last())
}

private fun removeByDotPath(root: JSONObject, dotPath: String) {
    val parts = dotPath.split('.').map { it.trim() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return
    val trail = mutableListOf<Pair<JSONObject, String>>()
    var cur: JSONObject = root
    for (i in 0 until parts.lastIndex) {
        val seg = parts[i]
        val next = cur.optJSONObject(seg) ?: return
        trail.add(cur to seg)
        cur = next
    }
    cur.remove(parts.last())
    for (i in trail.lastIndex downTo 0) {
        val (parent, key) = trail[i]
        if (parent.optJSONObject(key)?.length() == 0) parent.remove(key) else break
    }
}

/** Codex 0.179+ 全量 Feature Flag 可视化搜索与三态开关编辑器。 */
@Composable
internal fun VisualCodexFeaturesEditor(
    catalog: List<CodexFeatureInfo>,
    featuresJson: String,
    onChangeJson: (String) -> Unit,
    enabled: Boolean = true,
) {
    val activeMap = remember(featuresJson) {
        val obj = runCatching { if (featuresJson.isBlank()) JSONObject() else JSONObject(featuresJson) }.getOrNull() ?: JSONObject()
        buildMap<String, Boolean> {
            obj.keys().forEach { k ->
                val v = obj.opt(k)
                if (v is Boolean) put(k, v)
            }
        }
    }
    var query by remember { mutableStateOf("") }
    var customFlag by remember { mutableStateOf("") }
    var expandedAll by remember { mutableStateOf(false) }

    fun updateFlag(name: String, value: Boolean?) {
        val obj = runCatching { if (featuresJson.isBlank()) JSONObject() else JSONObject(featuresJson) }.getOrNull() ?: JSONObject()
        if (value == null) obj.remove(name) else obj.put(name, value)
        onChangeJson(if (obj.length() == 0) "" else obj.toString(2))
    }

    val mergedList = remember(catalog, activeMap) {
        val byName = LinkedHashMap<String, CodexFeatureInfo>()
        activeMap.keys.sorted().forEach { k ->
            byName[k] = catalog.firstOrNull { it.name == k } ?: CodexFeatureInfo(k, "custom", false)
        }
        catalog.forEach { info -> byName.putIfAbsent(info.name, info) }
        byName.values.toList()
    }
    val filtered = remember(mergedList, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) mergedList else mergedList.filter { it.name.lowercase().contains(q) || it.stage.lowercase().contains(q) }
    }
    val visible = if (expandedAll || query.isNotBlank()) filtered else filtered.take(12)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Codex Feature Flags（共 ${mergedList.size} 项）", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text("实时同步当前版本全部实验/稳定特性，点选三态直接接管", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            if (activeMap.isNotEmpty()) {
                TagPill("已覆写 ${activeMap.size}", fg = G.accent, bg = G.accentContainer)
            }
        }
        GaliaisTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索特性，如 code_mode / browser / memory / fast") },
            singleLine = true,
            shape = D.fieldShape,
            colors = galiaisTextFieldColors(),
            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
            modifier = Modifier.fillMaxWidth(),
        )
        visible.forEach { feat ->
            val current = activeMap[feat.name]
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(D.shape(8.dp))
                    .background(if (current != null) G.accentContainer.copy(alpha = 0.35f) else G.surfaceSubtle)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(feat.name, style = SolTheme.typography.labelMedium, color = G.ink, fontFamily = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${feat.stage} · 默认 ${if (feat.defaultEnabled) "开" else "关"}",
                        style = SolTheme.typography.labelSmall,
                        color = G.inkSubtle,
                    )
                }
                listOf(null to "默认", true to "开", false to "关").forEach { (opt, lbl) ->
                    val sel = current == opt
                    Box(
                        modifier = Modifier
                            .clip(D.shape(6.dp))
                            .background(if (sel) G.accent else G.surface)
                            .border(0.6.dp, if (sel) G.accent else G.border, D.shape(6.dp))
                            .clickable(enabled = enabled, role = Role.RadioButton) { updateFlag(feat.name, opt) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(lbl, style = SolTheme.typography.labelSmall, color = if (sel) G.onAccent else G.inkMuted, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
        if (filtered.size > 12 && query.isBlank()) {
            SecondaryPillButton(
                text = if (expandedAll) "收起列表" else "展开全部 ${filtered.size} 个特性开关",
                onClick = { expandedAll = !expandedAll },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                GaliaisTextField(
                    value = customFlag,
                    onValueChange = { customFlag = it },
                    placeholder = { Text("自定义新版本 Feature 名") },
                    singleLine = true,
                    enabled = enabled,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SolButton(
                text = "启用",
                size = SolSize.Sm,
                variant = SolButtonVariant.Tonal,
                enabled = enabled && customFlag.trim().isNotEmpty(),
                onClick = {
                    updateFlag(customFlag.trim(), true)
                    customFlag = ""
                },
            )
        }
    }
}

/** Claude Code 2.1.x 沙箱配置全可视化表单（替代原始 sandboxConfigJson）。 */
@Composable
internal fun VisualClaudeSandboxEditor(
    sandboxJson: String,
    onChangeJson: (String) -> Unit,
    enabled: Boolean = true,
) {
    val obj = remember(sandboxJson) {
        runCatching { if (sandboxJson.isBlank()) JSONObject() else JSONObject(sandboxJson) }.getOrNull() ?: JSONObject()
    }
    fun mutate(block: (JSONObject) -> Unit) {
        val copy = JSONObject(obj.toString())
        block(copy)
        onChangeJson(if (copy.length() == 0) "" else copy.toString(2))
    }
    val autoAllowBash = if (obj.has("autoAllowBashIfSandboxed")) obj.optBoolean("autoAllowBashIfSandboxed") else null
    val allowUnsandboxed = if (obj.has("allowUnsandboxedCommands")) obj.optBoolean("allowUnsandboxedCommands") else null
    val excludedCmds = remember(obj.toString()) {
        val arr = obj.optJSONArray("excludedCommands") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }
    val netObj = obj.optJSONObject("network") ?: JSONObject()
    val allowLocalBind = if (netObj.has("allowLocalBinding")) netObj.optBoolean("allowLocalBinding") else null
    val allowedDomains = remember(obj.toString()) {
        val arr = netObj.optJSONArray("allowedDomains") ?: JSONArray()
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TriStateControlRow("沙箱内自动放行 Bash", "autoAllowBashIfSandboxed", autoAllowBash) { v ->
            mutate { if (v == null) it.remove("autoAllowBashIfSandboxed") else it.put("autoAllowBashIfSandboxed", v) }
        }
        TriStateControlRow("允许逃逸沙箱执行命令", "allowUnsandboxedCommands", allowUnsandboxed) { v ->
            mutate { if (v == null) it.remove("allowUnsandboxedCommands") else it.put("allowUnsandboxedCommands", v) }
        }
        TriStateControlRow("允许监听本机端口", "network.allowLocalBinding", allowLocalBind) { v ->
            mutate {
                val n = it.optJSONObject("network") ?: JSONObject()
                if (v == null) n.remove("allowLocalBinding") else n.put("allowLocalBinding", v)
                if (n.length() == 0) it.remove("network") else it.put("network", n)
            }
        }
        VisualChipListEditor(
            title = "沙箱豁免命令（excludedCommands）",
            items = excludedCmds,
            placeholder = "如 git / docker",
            enabled = enabled,
            onChange = { next ->
                mutate { if (next.isEmpty()) it.remove("excludedCommands") else it.put("excludedCommands", JSONArray(next)) }
            },
        )
        VisualChipListEditor(
            title = "沙箱允许出站域名（network.allowedDomains）",
            items = allowedDomains,
            placeholder = "如 api.example.com",
            enabled = enabled,
            onChange = { next ->
                mutate {
                    val n = it.optJSONObject("network") ?: JSONObject()
                    if (next.isEmpty()) n.remove("allowedDomains") else n.put("allowedDomains", JSONArray(next))
                    if (n.length() == 0) it.remove("network") else it.put("network", n)
                }
            },
        )
    }
}
