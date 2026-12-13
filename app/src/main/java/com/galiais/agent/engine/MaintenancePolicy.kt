package com.galiais.agent.engine

import com.galiais.agent.newId
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal const val HOUR = 3_600_000L
internal const val DAY = 24 * HOUR
internal fun fingerprint(vararg inputs: Any?): String =
    MessageDigest.getInstance("SHA-256").digest(JSONArray(inputs.toList()).toString().toByteArray())
        .joinToString("") { "%02x".format(it) }

enum class CheckKind(val label: String) { FILE("项目文件"), USAGE("用量账本"), PLUGIN("插件"), COMPUTER("电脑") }

data class MaintenancePlan(
    val id: String = newId(), val version: Long = 1, val kind: CheckKind = CheckKind.FILE,
    val target: String, val file: String = "", val identity: String = "", val branch: String = "",
    val intervalHours: Int = 24, val zone: String = ZoneId.systemDefault().id,
    val charging: Boolean = true, val unmetered: Boolean = false, val onCommit: Boolean = false,
    val expires: Long = System.currentTimeMillis() + 30 * DAY,
    val repairs: Int = 0, val route: String = "", val dailyLimitMicros: Long? = null,
    val timeoutMinutes: Int = 15,
) {
    val title get() = when (kind) {
        CheckKind.FILE -> file
        CheckKind.USAGE -> "今日用量"
        else -> target
    }
    fun validate(now: Long) {
        require(intervalHours in listOf(1, 6, 12, 24, 168) && expires > now && version > 0) { "请检查频率和有效期" }
        ZoneId.of(zone)
        require(target.isNotBlank() && target.length <= 1024 && target.none { it.isISOControl() }) { "请选择检查目标" }
        require(repairs in 0..3 && timeoutMinutes in 1..60) { "请检查修复次数和时限" }
        require(dailyLimitMicros == null || dailyLimitMicros >= 0) { "金额无效" }
        if (kind == CheckKind.FILE) {
            require(target.startsWith('/') && file.length in 1..512 && file.none { it.isISOControl() || it == '\\' } &&
                file.split('/').none { it in listOf("", ".", "..", ".git") }) { "请填写项目根目录和文件相对路径" }
        } else require(repairs == 0 && !onCommit) { "此检查仅支持只读巡检" }
        if (kind == CheckKind.USAGE) require(dailyLimitMicros != null) { "请输入告警金额" }
    }
    fun midnight(now: Long): Long {
        val z = ZoneId.of(zone)
        return Instant.ofEpochMilli(now).atZone(z).toLocalDate().atStartOfDay(z).toInstant().toEpochMilli()
    }
    // Calendar intervals preserve the local hour through DST. Sub-day intervals use elapsed time.
    fun next(now: Long): Long = nextAfter(now, now)

    // Coalesce missed windows in constant time, anchored to the scheduled instant.
    fun nextAfter(scheduled: Long, now: Long): Long {
        if (scheduled > now) return scheduled
        require(intervalHours > 0)
        if (intervalHours < 24) {
            val step = intervalHours * HOUR
            return scheduled + ((now - scheduled) / step + 1) * step
        }
        val tz = ZoneId.of(zone)
        val origin = Instant.ofEpochMilli(scheduled).atZone(tz)
        val day = Instant.ofEpochMilli(now).atZone(tz).toLocalDate()
        val period = intervalHours / 24L
        val days = ChronoUnit.DAYS.between(origin.toLocalDate(), day) / period * period
        val candidate = origin.plusDays(days).toInstant().toEpochMilli()
        return if (candidate > now) candidate else origin.plusDays(days + period).toInstant().toEpochMilli()
    }

    fun toJson() = jsonOf("id" to id, "version" to version, "kind" to kind.name, "target" to target,
        "file" to file, "identity" to identity, "branch" to branch, "interval" to intervalHours, "zone" to zone,
        "charging" to charging, "unmetered" to unmetered, "onCommit" to onCommit, "expires" to expires,
        "repairs" to repairs, "route" to route, "limit" to dailyLimitMicros, "timeout" to timeoutMinutes)
    companion object {
        fun parse(o: JSONObject) = MaintenancePlan(o.getString("id"), o.getLong("version"),
            CheckKind.valueOf(o.getString("kind")), o.getString("target"), o.optString("file"), o.optString("identity"),
            o.optString("branch"), o.getInt("interval"), o.getString("zone"), o.getBoolean("charging"),
            o.getBoolean("unmetered"), o.getBoolean("onCommit"), o.getLong("expires"), o.optInt("repairs"),
            o.optString("route"), if (o.isNull("limit")) null else o.getLong("limit"), o.getInt("timeout"))
    }
}

data class RepairAuthorization(
    val goal: String, val version: Long, val file: String, val head: String, val problem: String,
    val input: String, val deadline: Long, val runId: String,
) {
    fun toJson() = jsonOf("goal" to goal, "version" to version, "file" to file, "head" to head, "problem" to problem,
        "input" to input, "deadline" to deadline, "run" to runId)
    companion object {
        fun parse(o: JSONObject) = RepairAuthorization(o.getString("goal"), o.getLong("version"), o.getString("file"),
            o.getString("head"), o.getString("problem"), o.getString("input"), o.getLong("deadline"), o.getString("run"))
    }
}

data class CheckEvidence(val code: String, val message: String, val input: String = "", val head: String = "",
    val skipped: Boolean = false) {
    val passed get() = code == "pass"
    val repairable get() = code in setOf("missing", "empty", "invalid-json", "conflict") && head.isNotEmpty() && input.isNotEmpty()
    val environmentFailure get() = code in setOf("offline", "unavailable", "revoked", "interrupted")
}

data class Finding(val code: String, val first: Long, val last: Long, val count: Int, val recurrences: Int, val active: Boolean) {
    fun toJson() = jsonOf("code" to code, "first" to first, "last" to last, "count" to count, "again" to recurrences, "active" to active)
    companion object {
        fun parse(o: JSONObject) = Finding(o.getString("code"), o.getLong("first"), o.getLong("last"),
            o.getInt("count"), o.getInt("again"), o.getBoolean("active"))
    }
}

data class MaintenanceState(
    val plan: MaintenancePlan, val revision: Long = 1, val enabled: Boolean = true,
    val nextAt: Long, val lastPassed: Long = 0, val baseline: String = "", val lastHead: String = "",
    val failures: Int = 0, val findings: List<Finding> = emptyList(), val status: String = "已启用",
    val lastAt: Long = 0, val missedSince: Long = 0, val lastMissedMs: Long = 0, val retryAt: Long = 0,
    val lastRepairInput: String = "", val repairTicket: String = "", val triggered: Boolean = false,
) {
    fun active(now: Long) = enabled && now < plan.expires
    // retryAt throttles both scheduled and event-driven work, even before the next regular window.
    val dueAt: Long get() = when {
        retryAt > 0 -> retryAt
        triggered -> 0L
        else -> nextAt
    }
    fun due(now: Long) = active(now) && now >= dueAt
    fun baselineFor(now: Long) = baseline.takeIf { failures == 0 && now - lastPassed in 0 until 7 * DAY }.orEmpty()
    fun triggerKey(input: String, now: Long) = fingerprint(plan.id, plan.version, plan.identity, plan.file, input, now / 60_000)
    fun deferred(now: Long, reason: String) = copy(revision = revision + 1, status = reason,
        missedSince = missedSince.takeIf { it > 0 } ?: minOf(nextAt, now), retryAt = now + 15 * 60_000L)
    fun finish(now: Long, result: CheckEvidence): MaintenanceState {
        val fail = if (result.passed) 0 else (failures + 1).coerceAtMost(30)
        val fresh = result.passed && !result.skipped
        val prior = findings.firstOrNull { it.code == result.code }
        val closed = findings.map { it.copy(active = false) }
        val issues = when {
            result.environmentFailure -> findings
            result.passed -> closed
            else -> listOf(Finding(result.code, prior?.first ?: now, now, (prior?.count ?: 0) + 1,
                (prior?.recurrences ?: 0) + if (prior?.active == false) 1 else 0, true)) +
                closed.filterNot { it.code == result.code }.take(15)
        }
        val regular = plan.nextAfter(nextAt, now)
        val missed = missedSince.takeIf { it > 0 } ?: minOf(nextAt, now)
        val backoff = minOf(plan.intervalHours * HOUR, 15 * 60_000L * (1L shl (fail - 1).coerceIn(0, 6)))
        return copy(revision = revision + 1, lastAt = now, failures = fail, status = result.message,
            lastPassed = if (fresh) now else lastPassed, baseline = if (fresh) result.input else baseline,
            lastHead = result.head.ifEmpty { lastHead }, findings = issues, triggered = false,
            lastMissedMs = if (result.environmentFailure) lastMissedMs else (now - missed).coerceAtLeast(0),
            missedSince = if (result.environmentFailure) missed else 0,
            retryAt = if (fail > 0) now + backoff else 0, nextAt = regular,
            lastRepairInput = if (fresh) "" else lastRepairInput, enabled = enabled && result.code != "revoked")
    }
    fun toJson() = jsonOf("plan" to plan.toJson(), "revision" to revision, "enabled" to enabled, "next" to nextAt,
        "lastPassed" to lastPassed, "baseline" to baseline, "head" to lastHead, "failures" to failures,
        "findings" to JSONArray(findings.map { it.toJson() }), "status" to status, "last" to lastAt,
        "missed" to missedSince, "delay" to lastMissedMs, "retryAt" to retryAt,
        "lastRepair" to lastRepairInput, "ticket" to repairTicket, "triggered" to triggered)
    companion object {
        fun parse(o: JSONObject) = MaintenanceState(MaintenancePlan.parse(o.getJSONObject("plan")),
            o.getLong("revision"), o.getBoolean("enabled"), o.getLong("next"), o.optLong("lastPassed"),
            o.optString("baseline"), o.optString("head"), o.optInt("failures"),
            o.arr("findings").objects().map(Finding::parse), o.optString("status"), o.optLong("last"),
            o.optLong("missed"), o.optLong("delay"), o.optLong("retryAt"), o.optString("lastRepair"),
            o.optString("ticket"), o.optBoolean("triggered"))
    }
}

internal class RepairProgress(private val grant: RepairAuthorization) {
    private val seenInputs = mutableSetOf(grant.input)
    private val seenIssues = mutableSetOf(grant.problem)
    fun canContinue(report: TicketVerification, now: Long): Boolean {
        val input = report.input?.takeIf { it.isNotBlank() } ?: return false
        val issue = report.code ?: return false
        return now < grant.deadline && report.ruleFile == grant.file && report.failed == 1 &&
            report.tests == 1 && report.skipped == 0 && report.exitCode == 1 && report.verificationId == null &&
            issue in setOf("missing", "empty", "conflict", "invalid-json") && seenInputs.add(input) && seenIssues.add(issue)
    }
}
