package com.galiais.agent.engine

import org.json.JSONObject

/** A virtual desktop is actionable only when the returned bounds match the monitor layout. */
internal val PcScreenFrame.canPoint: Boolean
    get() {
        if (!physicalBounds) return monitor == 0 && monitors.size <= 1
        if (screenWidth !in 1..131072 || screenHeight !in 1..131072 ||
            originX !in -131072..131072 || originY !in -131072..131072) return false
        if (monitors.isEmpty()) return monitor == 0
        val screens = if (monitor < 0) monitors else monitors.filter { it.index == monitor }
        if (screens.isEmpty() || screens.any { it.width <= 0 || it.height <= 0 }) return false
        return originX == screens.minOf { it.x } && originY == screens.minOf { it.y } &&
            originX + screenWidth.toLong() == screens.maxOf { it.x.toLong() + it.width } &&
            originY + screenHeight.toLong() == screens.maxOf { it.y.toLong() + it.height }
    }

private fun PcScreenFrame.position(point: Pair<Float, Float>): Pair<Int, Int> {
    fun axis(fraction: Float, origin: Int, length: Int): Int {
        require(fraction in 0f..1f)
        return origin + (fraction * length).toInt().coerceAtMost(length - 1)
    }
    if (!physicalBounds) return axis(point.first, 0, 1000) to axis(point.second, 0, 1000)
    return axis(point.first, originX, screenWidth) to axis(point.second, originY, screenHeight)
}

internal fun PcScreenFrame.peekMonitor(point: Pair<Float, Float>): Int? {
    if (peekTiles.isEmpty() || !physicalBounds) return null
    val (x, y) = position(point)
    return peekTiles.firstOrNull {
        it.monitorIndex >= 0 && x in it.x until it.x + it.width && y in it.y until it.y + it.height
    }?.monitorIndex
}

internal fun PcScreenFrame.withObservation(params: JSONObject): JSONObject {
    params.put("hostId", hostId).put("expectedHostUpdatedAt", hostUpdatedAt)
    observationRevision?.let { params.put("expectedObservationRevision", it) }
    return params
}

internal fun PcScreenFrame.mouseParams(
    action: String,
    end: Pair<Float, Float>,
    start: Pair<Float, Float>? = null,
): JSONObject {
    check(canPoint) { "无法确认屏幕位置，请选择单块显示器" }
    require((action == "drag") == (start != null))
    fun checkedPosition(point: Pair<Float, Float>): Pair<Int, Int> {
        val (x, y) = position(point)
        check(monitor >= 0 || monitors.any { x in it.x until it.x + it.width && y in it.y until it.y + it.height }) {
            "此处不在任何显示器内"
        }
        return x to y
    }
    val (x, y) = checkedPosition(start ?: end)
    val params = jsonOf("action" to action, "x" to x, "y" to y, "normalized" to !physicalBounds)
    if (monitor >= 0) params.put("monitor", monitor)
    if (start != null) {
        val (toX, toY) = checkedPosition(end)
        params.put("toX", toX).put("toY", toY)
    }
    return withObservation(params)
}

internal fun checkDesktopResult(result: JSONObject, hostId: String) {
    check(result.optString("hostId", hostId) == hostId) { "返回的电脑与目标不一致" }
    check(!result.optBoolean("nacked") && result.optBoolean("ok", true)) {
        result.optString("error").ifBlank { result.optString("reason") }.ifBlank { result.optJSONObject("inputGuard")?.optString("reason").orEmpty() }
            .ifBlank { "电脑端拒绝了本次请求" }.take(240)
    }
}
