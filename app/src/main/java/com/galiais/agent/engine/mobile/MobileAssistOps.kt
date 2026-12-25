package com.galiais.agent.engine.mobile

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机操控轻量视觉与安全增强处理器：
 * - 9 阶段 UI 树语义裁剪与隐私屏检测（`applyUiTreePruningAndMeta`）
 * - 人工触控抢占保护与自注入回声屏蔽（`guardFreshnessBeforeMutation` / `runInjectedGesture`）
 * - 屏幕引导标注、点击反馈动效与截屏自动隐藏（`execute` / `withOverlayHidden`）
 */
internal object MobileAssistOps {

    suspend fun execute(app: Application, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val op = params.optString("operation", "status").trim().lowercase()
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("pruneUiTree", cfg.pruneUiTree)
                .put("pauseOnUserTouch", cfg.pauseOnUserTouch)
                .put("showActionOverlay", cfg.showActionOverlay)
                .put("inputGuard", MobileInputGuard.statusJson())

            "input_guard" -> JSONObject()
                .put("ok", true)
                .put("inputGuard", MobileInputGuard.statusJson())

            "ack_user_input" -> {
                val rev = MobileInputGuard.markObservation(params.optString("packageName", ""))
                val nackTs = params.optLong("nackTimeMs", 0L)
                if (nackTs > 0L) MobileInputGuard.acknowledgeNack(nackTs)
                JSONObject()
                    .put("ok", true)
                    .put("observationRevision", rev)
                    .put("inputGuard", MobileInputGuard.statusJson())
            }

            "advertise_nack" -> {
                val ts = MobileInputGuard.advertiseNack(params.optString("reason", "manual"))
                JSONObject()
                    .put("ok", true)
                    .put("nackTimeMs", ts)
                    .put("inputGuard", MobileInputGuard.statusJson())
            }

            "ack_nack" -> {
                MobileInputGuard.acknowledgeNack(params.optLong("nackTimeMs", System.currentTimeMillis()))
                JSONObject()
                    .put("ok", true)
                    .put("inputGuard", MobileInputGuard.statusJson())
            }

            "annotate", "guide" -> {
                if (!cfg.showActionOverlay) {
                    return JSONObject()
                        .put("ok", false)
                        .put("reason", "操作引导标注与点击反馈已在手机操控设置中关闭")
                }
                val ttlMs = params.optLong("ttlMs", 12_000L).coerceIn(500L, 120_000L)
                val replace = params.optBoolean("replace", true)
                val banner = params.optString("banner", params.optString("instruction", "")).trim()
                val shapes = MobileActionOverlay.parseShapes(params.optJSONArray("shapes"), ttlMs)
                val shown = MobileActionOverlay.showAnnotations(app, shapes, replace, banner, ttlMs)
                JSONObject()
                    .put("ok", shown)
                    .put("shapeCount", shapes.size)
                    .put("banner", banner)
                    .put("ttlMs", ttlMs)
                    .apply { if (!shown) put("reason", "无障碍浮层或悬浮窗权限未就绪") }
            }

            "clear_annotations", "clear" -> {
                MobileActionOverlay.clearAnnotations()
                JSONObject().put("ok", true).put("cleared", true)
            }

            "cursor" -> {
                if (!cfg.showActionOverlay) {
                    return JSONObject().put("ok", false).put("reason", "操作引导标注与点击反馈已关闭")
                }
                val x = params.optDouble("x", 0.0).toFloat()
                val y = params.optDouble("y", 0.0).toFloat()
                val pulse = params.optBoolean("pulse", true)
                val label = params.optString("label", "")
                val mode = params.optString("mode", "act")
                val holdMs = params.optLong("holdMs", 1_600L)
                val shown = MobileActionOverlay.animateCursor(app, x, y, pulse, label, mode, holdMs)
                JSONObject().put("ok", shown).put("x", x).put("y", y).put("mode", mode)
            }

            "hide_cursor" -> {
                MobileActionOverlay.hideCursor()
                JSONObject().put("ok", true)
            }

            "confirm_inplace", "confirm" -> {
                val x = params.optInt("x", 540)
                val y = params.optInt("y", 960)
                val title = params.optString("title", "操作确认")
                val rationale = params.optString("rationale", params.optString("reason", ""))
                val timeoutMs = params.optLong("timeoutMs", 12_000L).coerceIn(3_000L, 60_000L)
                val autoApprove = params.optBoolean("autoApproveOnTimeout", false)
                val res = MobileActionOverlay.confirmInPlace(app, x, y, title, rationale, timeoutMs, autoApprove)
                res.put("ok", true)
            }

            else -> throw IllegalArgumentException("不支持的屏幕辅助操作：$op")
        }
    }

    /** 执行变更前检查物理输入抢占：检测到用户手动触屏/切窗时立即返回 NACK 中断过期坐标动作。 */
    fun guardFreshnessBeforeMutation(
        cfg: MobileUseConfig,
        act: String,
        params: JSONObject,
    ): JSONObject? {
        if (!cfg.pauseOnUserTouch) return null
        if (act !in setOf("tap", "swipe", "type", "key")) return null
        val hasExpected = params.has("expectedObservationRevision") && !params.isNull("expectedObservationRevision")
        val checkFlag = params.optBoolean("checkUserInterruption", hasExpected)
        if (!checkFlag) return null
        val expected = if (hasExpected) params.optLong("expectedObservationRevision", 0L) else MobileInputGuard.currentObservationRevision()
        val check = MobileInputGuard.checkFreshness(expected)
        if (!check.nacked) return null
        return JSONObject()
            .put("ok", false)
            .put("nacked", true)
            .put("code", "user_input_interruption")
            .put("action", act)
            .put("error", check.reason)
            .put("inputGuard", check.toJson())
    }

    /** 包装真实注入手势：屏蔽自注入回声并可选绘制 AI 点击位置视觉反馈。 */
    suspend fun runInjectedGesture(
        app: Application,
        cfg: MobileUseConfig,
        act: String,
        params: JSONObject,
        block: suspend () -> JSONObject,
    ): JSONObject {
        if (cfg.showActionOverlay && act in setOf("tap", "swipe")) {
            val x = params.optDouble("x", params.optDouble("startX", Double.NaN))
            val y = params.optDouble("y", params.optDouble("startY", Double.NaN))
            if (!x.isNaN() && !y.isNaN()) {
                val label = params.optString("cursorLabel", if (act == "tap") "AI 点击" else "AI 滑动")
                MobileActionOverlay.animateCursor(app, x.toFloat(), y.toFloat(), pulse = act == "tap", label = label, mode = "act")
            }
        }
        return MobileInputGuard.withInjecting(settleEchoMs = 340L) {
            block()
        }
    }

    /** 对 UI 树执行 9 阶段语义裁剪并写入 observationRevision、焦点上下文与隐私屏检测摘要。 */
    fun applyUiTreePruningAndMeta(
        cfg: MobileUseConfig,
        params: JSONObject,
        pkg: String,
        rawNodes: List<UiTreeNode>,
        out: JSONObject,
    ): List<UiTreeNode> {
        val rev = MobileInputGuard.markObservation(pkg)
        out.put("observationRevision", rev)
        out.put("userInputRevision", MobileInputGuard.currentUserInputRevision())
        val shouldPrune = params.optBoolean("prune", cfg.pruneUiTree)
        if (!shouldPrune) {
            if (cfg.pauseOnUserTouch) {
                val privReason = MobileUiTreePruner.detectPrivateScreen(pkg, rawNodes)
                out.put("privateContextDetected", privReason != null)
                if (privReason != null) out.put("privateContextReason", privReason)
            }
            return rawNodes
        }
        val pruned = MobileUiTreePruner.prune(rawNodes, pkg)
        val arr = JSONArray()
        pruned.nodes.forEach { arr.put(it.toJson()) }
        out.put("pruning", pruned.toMetadataJson())
        out.put("privateContextDetected", cfg.pauseOnUserTouch && pruned.privateContextDetected)
        if (cfg.pauseOnUserTouch && !pruned.privateContextReason.isNullOrBlank()) {
            out.put("privateContextReason", pruned.privateContextReason)
        }
        if (out.optJSONObject("uiTreeDiff")?.optString("mode") != "diff") {
            out.put("nodes", arr)
            out.put("nodeCount", pruned.nodes.size)
        }
        return pruned.nodes
    }

    suspend fun <T> withOverlayHidden(block: suspend () -> T): T =
        MobileActionOverlay.withHiddenForCapture(block)
}
