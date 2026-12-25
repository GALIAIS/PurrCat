package com.galiais.agent.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class RevertFileSpec(
    val path: String,
    val kind: String = "update",
    val diffs: List<FileDiff> = emptyList(),
)

data class TurnFilesRevertResult(
    val revertedCount: Int,
    val failedCount: Int,
    val totalCount: Int,
    val failedSummaries: List<String> = emptyList(),
) {
    fun formatNotice(prefix: String): String = when {
        totalCount <= 0 -> prefix
        failedCount == 0 && revertedCount > 0 -> "$prefix，已撤回 $revertedCount 个编辑文件"
        revertedCount > 0 && failedCount > 0 -> {
            val detail = failedSummaries.take(2).joinToString("、")
            "$prefix；已撤回 $revertedCount/$totalCount 个文件（$failedCount 个未还原${if (detail.isNotBlank()) "：$detail" else ""}）"
        }
        else -> {
            val detail = failedSummaries.take(2).joinToString("、")
            "$prefix；$failedCount 个文件未能自动还原${if (detail.isNotBlank()) "（$detail）" else ""}"
        }
    }
}

internal suspend fun revertTurnFilesOverRuntime(
    runtime: RuntimeClient,
    sessionId: String,
    cwd: String,
    sinceTs: Long?,
    files: List<RevertFileSpec>,
    timeoutMs: Long = 30_000,
): TurnFilesRevertResult {
    if (files.isEmpty()) return TurnFilesRevertResult(0, 0, 0)
    val filesArr = JSONArray()
    for (spec in files) {
        val diffsArr = JSONArray()
        for (d in spec.diffs) {
            diffsArr.put(JSONObject().put("kind", d.kind).put("diff", d.diff))
        }
        filesArr.put(
            JSONObject()
                .put("path", spec.path)
                .put("kind", spec.kind)
                .put("worktree", spec.diffs.any { it.worktree })
                .put("diffs", diffsArr),
        )
    }
    val params = JSONObject()
        .put("sessionId", sessionId)
        .put("cwd", cwd)
        .put("files", filesArr)
    if (sinceTs != null && sinceTs > 0L) params.put("sinceTs", sinceTs)
    val res = runtime.hubRequest("files/revertBatch", params, timeoutMs = timeoutMs)
    val failedNames = mutableListOf<String>()
    val resultsArr = res.optJSONArray("results")
    if (resultsArr != null) {
        for (i in 0 until resultsArr.length()) {
            val item = resultsArr.optJSONObject(i) ?: continue
            if (!item.optBoolean("reverted", false)) {
                val p = item.optString("path").substringAfterLast('/').ifBlank { item.optString("path") }
                if (p.isNotBlank()) failedNames += p
            }
        }
    }
    return TurnFilesRevertResult(
        revertedCount = res.optInt("revertedCount", 0),
        failedCount = res.optInt("failedCount", failedNames.size),
        totalCount = res.optInt("totalCount", files.size),
        failedSummaries = failedNames,
    )
}

internal suspend fun revertTurnFilesSafe(
    runtime: RuntimeClient,
    sessionId: String,
    cwd: String,
    sinceTs: Long?,
    files: List<RevertFileSpec>,
): TurnFilesRevertResult = runCatching {
    revertTurnFilesOverRuntime(runtime, sessionId, cwd, sinceTs, files)
}.getOrElse { err ->
    android.util.Log.w("GALIAIS", "批量撤回编辑文件失败", err)
    TurnFilesRevertResult(0, files.size, files.size, listOf(err.message?.take(48) ?: "执行失败"))
}

internal fun formatTurnRevertNotice(
    missingImageCount: Int,
    hasRestoredAttachments: Boolean,
    usedNativeRewind: Boolean,
    fileRevertResult: TurnFilesRevertResult?,
): String {
    val base = when {
        missingImageCount > 0 -> "会话已回退，原消息有 $missingImageCount 张图片未缓存，需重新添加"
        hasRestoredAttachments && usedNativeRewind -> "会话、原图与工作区文件已回退到此轮前"
        hasRestoredAttachments -> "会话已回退到此轮前，已恢复原消息文字与图片"
        usedNativeRewind -> "会话与工作区文件已回退到此轮前"
        fileRevertResult != null && fileRevertResult.totalCount > 0 -> "会话已回退到此轮前"
        else -> "会话已回退到此轮前，本地文件未改动"
    }
    return if (fileRevertResult != null && fileRevertResult.totalCount > 0) {
        fileRevertResult.formatNotice(base)
    } else base
}

/**
 * 宿主控制面与配置/自构建/文件撤回/插件浮层偏好的统一仓库边界，
 * 收口 Compose UI 层此前直调 `app.runtime.hubRequest(...)` 与 `getSharedPreferences(...)` 的全部越界调用。
 */
class HostOperationsRepository(
    context: Context,
    private val runtime: RuntimeClient,
) {
    private val appContext = context.applicationContext
    private val overlayPrefs = context.getSharedPreferences("purrcat_plugin_overlay_prefs", Context.MODE_PRIVATE)
    private val pinnedPluginsFlow = MutableStateFlow(parseStringListPref(overlayPrefs.getString("toolbox_pinned_plugins", "")))
    private val recentPluginsFlow = MutableStateFlow(parseStringListPref(overlayPrefs.getString("toolbox_recent_plugins", "")))

    val pinnedToolboxPlugins: StateFlow<List<String>> = pinnedPluginsFlow.asStateFlow()
    val recentToolboxPlugins: StateFlow<List<String>> = recentPluginsFlow.asStateFlow()

    fun pluginSurfaceCacheFile(): File = File(appContext.cacheDir, "plugin_sdui_snapshots_v1.json")

    fun togglePinnedToolboxPlugin(pluginId: String): Boolean {
        val clean = pluginId.trim()
        if (clean.isEmpty()) return false
        val cur = pinnedPluginsFlow.value.toMutableList()
        val pinnedNow = if (clean in cur) {
            cur.remove(clean)
            false
        } else {
            cur.add(0, clean)
            true
        }
        val next = cur.distinct().take(24)
        pinnedPluginsFlow.value = next
        overlayPrefs.edit().putString("toolbox_pinned_plugins", next.joinToString("\n")).apply()
        return pinnedNow
    }

    fun recordRecentToolboxPlugin(pluginId: String) {
        val clean = pluginId.trim()
        if (clean.isEmpty()) return
        val next = (listOf(clean) + recentPluginsFlow.value.filterNot { it == clean }).take(24)
        recentPluginsFlow.value = next
        overlayPrefs.edit().putString("toolbox_recent_plugins", next.joinToString("\n")).apply()
    }

    private fun parseStringListPref(raw: String?): List<String> =
        raw.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    fun readOverlayBoolean(key: String, defaultValue: Boolean): Boolean = overlayPrefs.getBoolean(key, defaultValue)
    fun readOverlayString(key: String, defaultValue: String = ""): String = overlayPrefs.getString(key, defaultValue).orEmpty()
    fun writeOverlayBoolean(key: String, value: Boolean) {
        overlayPrefs.edit().putBoolean(key, value).apply()
    }
    fun writeOverlayString(key: String, value: String) {
        overlayPrefs.edit().putString(key, value).apply()
    }
    suspend fun readAgentControl(agentId: String, lightweight: Boolean = false, timeoutMs: Long = 10_000): JSONObject =
        runtime.hubRequest(
            "agentControl/read",
            jsonOf("agentId" to agentId).apply { if (lightweight) put("lightweight", true) },
            timeoutMs = timeoutMs,
        )

    suspend fun writeAgentControl(agentId: String, profile: JSONObject, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentControl/write", jsonOf("agentId" to agentId, "profile" to profile), timeoutMs = timeoutMs)

    suspend fun resetAgentControl(agentId: String, inherit: Boolean, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentControl/reset", jsonOf("agentId" to agentId, "inherit" to inherit), timeoutMs = timeoutMs)

    suspend fun readAgentControlCapture(agentId: String, clear: Boolean = false, timeoutMs: Long = 10_000): JSONObject =
        runtime.hubRequest(
            if (clear) "agentControl/clearCapture" else "agentControl/capture",
            jsonOf("agentId" to agentId),
            timeoutMs = timeoutMs,
        )

    suspend fun agentConfigRequest(action: String, params: JSONObject, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentConfig/$action", params, timeoutMs = timeoutMs)

    suspend fun probeAgentStatus(agentId: String, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agents/status", jsonOf("agentId" to agentId), timeoutMs = timeoutMs)

    suspend fun revertFileCheckpoint(sessionId: String, filePath: String, cwd: String, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest(
            "files/revertCheckpoint",
            jsonOf("sessionId" to sessionId, "filePath" to filePath, "cwd" to cwd),
            timeoutMs = timeoutMs,
        )

    suspend fun revertTurnFiles(
        sessionId: String,
        cwd: String,
        sinceTs: Long?,
        files: List<RevertFileSpec>,
        timeoutMs: Long = 30_000,
    ): TurnFilesRevertResult = revertTurnFilesOverRuntime(runtime, sessionId, cwd, sinceTs, files, timeoutMs)

    suspend fun selfBuildRequest(action: String, params: JSONObject, timeoutMs: Long = 30_000): JSONObject =
        runtime.hubRequest("selfBuild/$action", params, timeoutMs = timeoutMs)

    suspend fun pluginMarketRequest(method: String, args: JSONObject, timeoutMs: Long = 120_000): JSONObject =
        withContext(Dispatchers.Default) {
            runtime.hubRequest("plugins/market/$method", args, timeoutMs)
        }

    suspend fun pluginWorkbenchRequest(method: String, payload: JSONObject, timeoutMs: Long = 25_000): JSONObject =
        withContext(Dispatchers.Default) {
            runtime.hubRequest("plugins/$method", payload, timeoutMs)
        }

    suspend fun invokeHostPluginRpc(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedGenerationId: String,
        timeoutMs: Long = 15_000,
    ): JSONObject = runtime.hubRequest(
        "plugins/invokeRpc",
        JSONObject()
            .put("pluginId", pluginId)
            .put("method", method)
            .put("params", params)
            .put("expectedGenerationId", expectedGenerationId),
        timeoutMs = timeoutMs,
    )
}
