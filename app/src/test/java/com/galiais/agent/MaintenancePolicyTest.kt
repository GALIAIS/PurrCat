package com.galiais.agent

import com.galiais.agent.engine.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class MaintenancePolicyTest {
    private val start = ZonedDateTime.parse("2026-03-01T08:30:00-05:00[America/New_York]")
    private val now = start.toInstant().toEpochMilli()
    private val plan = MaintenancePlan(target = "/repo", file = "config.json", zone = start.zone.id, expires = now + 32 * DAY)
    private val state = MaintenanceState(plan, nextAt = now)
    private val pass = CheckEvidence("pass", "ok", "v1", "head")
    private val fail = CheckEvidence("invalid-json", "bad", "v2", "head")

    @Test fun monthAcrossDstPreservesLocalTimeAndForcesPeriodicChecks() {
        var current = state
        var full = 0
        repeat(30) { day ->
            val at = start.plusDays(day.toLong()).toInstant().toEpochMilli()
            assertEquals(at, current.nextAt)
            assertTrue(current.due(at))
            val skip = current.baselineFor(at).isNotBlank()
            if (!skip) full++
            current = current.finish(at, pass.copy(skipped = skip))
            current = MaintenanceState.parse(JSONObject(current.toJson().toString()))
            assertFalse(current.due(at))
        }
        assertEquals(5, full)
        assertFalse(current.due(plan.expires))
    }

    @Test fun sameIssueAggregatesAndOnlyVerifiedSuccessResetsTheBaseline() {
        var current = state.finish(now, pass)
        repeat(1000) { current = current.finish(now + it * HOUR, fail) }
        assertEquals(1000, current.findings.single().count)
        assertEquals("v1", current.baseline)
        assertEquals("", current.baselineFor(now + HOUR))
        val restored = current.finish(now + 1001 * HOUR, pass)
        assertFalse(restored.findings.single().active)
        assertEquals(1, restored.finish(now + 1002 * HOUR, fail).findings.single().recurrences)
    }

    @Test fun dedupeIncludesInputAndGrantAndOfflineWindowsCoalesce() {
        assertEquals(state.triggerKey("a", now), state.triggerKey("a", now + 100))
        assertNotEquals(state.triggerKey("a", now), state.triggerKey("b", now))
        assertNotEquals(state.triggerKey("a", now), state.copy(plan = plan.copy(version = 2)).triggerKey("a", now))
        val missed = state.deferred(now, "offline").deferred(now + DAY, "offline")
        assertFalse(missed.due(now + DAY))
        val recovered = missed.finish(now + 2 * DAY, pass)
        assertEquals(2 * DAY, recovered.lastMissedMs)
        assertFalse(recovered.due(now + 2 * DAY))
        assertFalse(recovered.copy(enabled = false, triggered = true).due(now + 3 * DAY))
        assertFalse(recovered.finish(now, CheckEvidence("revoked", "stop")).enabled)
    }

    @Test fun unknownBillingHardLimitsAndExpiredAuthorizationBlockRepair() {
        val allowed = plan.copy(repairs = 2)
        assertTrue(canReserveRepair(allowed, 0, 0, now))
        assertFalse(canReserveRepair(allowed, 0, 1, now))
        assertFalse(canReserveRepair(allowed, 2, 0, now))
        assertFalse(canReserveRepair(allowed, 0, 0, plan.expires))
        assertFalse(canReserveRepair(allowed.copy(dailyLimitMicros = 2_000_000), 0, 0, now))
        assertFalse(CheckEvidence("unavailable", "network").repairable)
        assertTrue(fail.repairable)
    }

    @Test fun sharedAdmissionIsAtomicAcrossOwnersAndNestedDirectories() {
        val registry = ExecutionRegistry()
        assertTrue(registry.acquire("delegation", 3, "/repo"))
        assertFalse(registry.acquire("worker", 3, "/repo/./module"))
        assertTrue(registry.acquire("worker", 3, "/repo-copy"))
        assertFalse(registry.acquire("worker", 3))
        val attempts = (1..50).map { java.util.concurrent.FutureTask { registry.acquire("review$it", 3) } }
        attempts.map { Thread(it).apply { start() } }.forEach { it.join() }
        assertEquals(1, attempts.count { it.get() })
        registry.release("worker")
        registry.release("worker")
        assertEquals(1, registry.available(3))
    }

    @Test fun branchesRejectUnknownConditionsAndNeverPromoteManualApprovalToTestEvidence() {
        val task = WorkTicket("child", "child", "test", repoCwd = "/repo", dependsOnTicketIds = listOf("p"),
            dependencyGate = DependencyGate.FAILURE)
        val parent = WorkTicket("p", "parent", "test", repoCwd = "/repo", stage = TicketStage.AWAITING_REVIEW)
        assertTrue(task.skipBranch(mapOf("p" to parent)))
        assertFalse(task.skipBranch(mapOf("p" to parent.copy(stage = TicketStage.BLOCKED_FAILED))))
        assertTrue(task.copy(dependencyGate = DependencyGate.VERIFIED).waitsFor(parent))
        assertTrue(task.copy(dependencyGate = DependencyGate.DELIVERED).waitsFor(parent))
        assertEquals(task.dependencyGate, WorkTicket.fromJson(task.toJson()).dependencyGate)
        assertThrows(InvalidPlan::class.java) { JSONObject("""{"dependencyGate":"x"}""").dependencyGate() }
    }

    @Test fun progressRequiresANewFixableFailureOnTheAuthorizedFile() {
        val g = RepairAuthorization(plan.id, 1, plan.file, "head", "missing", "v1", now + HOUR, "run")
        val progress = RepairProgress(g)
        val report = TicketVerification("p", null, "src", "head", "tree", true, "", "git", 1,
            0, 1, 0, 1, now, now + HOUR, "invalid", plan.file, "v2", "invalid-json")
        assertFalse(report.manual)
        assertFalse(report.hasEvidence)
        assertTrue(progress.canContinue(report, now))
        assertFalse(progress.canContinue(report.copy(input = "v3"), now))
        assertFalse(progress.canContinue(report.copy(code = "empty", input = "v1"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(ruleFile = "other"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(code = "unsupported"), now))
        assertFalse(RepairProgress(g).canContinue(report.copy(skipped = 1), now))
        assertFalse(RepairProgress(g).canContinue(report, g.deadline))
        val pass = report.copy(code = "pass", failed = 0, passed = 1, exitCode = 0, verificationId = "receipt")
        assertTrue(pass.matches("p", true, "", now))
        assertFalse(pass.copy(input = null).matches("p", true, "", now))
    }

    @Test fun pluginAndPcChecksRejectDifferentOrRevokedTargets() {
        val host = PcHostInfo("a", "test", tls = true, tlsFingerprint = "pinned", hasToken = true)
        val pc = plan.copy(identity = host.maintenanceIdentity())
        assertThrows(PermissionChanged::class.java) { pc.requireIdentity(host.copy(id = "b").maintenanceIdentity()) }
        assertThrows(PermissionChanged::class.java) { pc.requireIdentity(host.copy(tlsFingerprint = "other").maintenanceIdentity()) }
        assertThrows(PermissionChanged::class.java) { host.copy(hasToken = false).maintenanceIdentity() }
        assertThrows(PermissionChanged::class.java) { host.copy(tlsInsecure = true).maintenanceIdentity() }
        val plugin = HostPluginInfo("p", "plugin", "1", "test", author = "test", enabled = true, status = "active",
            requiredCapabilities = listOf("local"), grantedCapabilities = listOf("local"))
        val snapshot = HostPluginSnapshot(plugins = listOf(plugin))
        val authorized = plan.copy(identity = snapshot.maintenanceIdentity("p"))
        assertThrows(PermissionChanged::class.java) { snapshot.copy(safeMode = true).maintenanceIdentity("p") }
        for (changed in listOf(plugin.copy(enabled = false), plugin.copy(grantedCapabilities = emptyList()), plugin.copy(version = "2"))) {
            assertThrows(PermissionChanged::class.java) {
                authorized.requireIdentity(snapshot.copy(plugins = listOf(changed)).maintenanceIdentity("p"))
            }
        }
    }

    @Test fun sharedBudgetCoversAttemptsAndRejectsUnboundedCost() {
        val budget = ProjectBudget(2)
        budget.checkNext(1)
        assertThrows(IllegalStateException::class.java) { budget.checkNext(2) }
        assertThrows(IllegalStateException::class.java) { ProjectBudget(micros = 50_000).checkNext(0) }
        assertThrows(IllegalArgumentException::class.java) { ProjectBudget(-1).validate() }
    }

    @Test fun delayedAndMissedTriggersKeepTheOriginalClock() {
        val late = state.finish(now + 3 * HOUR, pass)
        assertEquals(plan.next(now), late.nextAt)
        assertEquals(3 * HOUR, late.lastMissedMs)
        val delayed = late.deferred(now + 4 * HOUR, "offline")
        assertTrue(delayed.due(now + 5 * HOUR))
        val missed = delayed.finish(now + 6 * HOUR, CheckEvidence("unavailable", "retry"))
        assertEquals(now + 4 * HOUR, missed.missedSince)
        val success = missed.finish(now + 8 * HOUR, pass)
        assertEquals(4 * HOUR, success.lastMissedMs)
        assertEquals(plan.next(now), success.nextAt)
        assertFalse(success.due(now + 8 * HOUR))
    }

    @Test fun malformedStoredEvidenceCannotBecomeAManualPass() {
        val raw = TicketVerification("preview","receipt","src","target","tree",true,"","Git",1,1,0,0,0,
            now,now + HOUR,"pass","config.json","input","pass").toJson()
        raw.remove("ruleFile")
        val report = TicketVerification.fromJson(raw)
        assertFalse(report.matches("preview", true, "", now))
    }

    @Test fun aRetryMustNotMoveTheNextCalendarRunOrDiscardTheMissedWindow() {
        val first = state.finish(now, pass)
        val failure = first.finish(now + HOUR, fail)
        assertEquals(first.nextAt, failure.nextAt)
        assertFalse(failure.due(now + HOUR))
        assertTrue(failure.due(failure.retryAt))
        assertEquals(first.nextAt, failure.finish(failure.retryAt, pass).nextAt)
        val late = state.finish(now + 10 * DAY + 3 * HOUR, pass)
        assertEquals(start.plusDays(11).toInstant().toEpochMilli(), late.nextAt)
        val hourly = state.copy(plan = plan.copy(intervalHours = 1)).finish(now + DAY + 1000, pass)
        assertEquals(now + DAY + HOUR, hourly.nextAt)
    }

    @Test fun failedOrMalformedReportsNeverBecomeSuccessfulTestEvidence() {
        val report = TicketVerification("p", "token", "s", "t", "tree", true, "check.cjs", "Node", 1, 1, 0, 0, 0,
            now, now + HOUR, "ok")
        for (field in listOf("exitCode", "skipped", "failed", "tests", "passed")) {
            val invalid = report.toJson().put(field, "invalid")
            val verified = runCatching { TicketVerification.fromJson(invalid) }.getOrNull()
            assertFalse(field, verified?.matches("p", true, "check.cjs", now) == true)
        }
        assertFalse(report.copy(testFile = "").matches("p", true, "", now))
        assertTrue(TicketVerification.fromJson(report.toJson()).matches("p", true, "check.cjs", now))
    }

    @Test fun failedVerificationWithoutCountersCannotDisplayNegativeTotals() {
        val raw = jsonOf("previewId" to "p", "sourceCommit" to "src", "targetHead" to "target",
            "integrationTree" to "tree", "squash" to true, "testFile" to "check.cjs", "ok" to false,
            "checkedAt" to now, "expiresAt" to now + HOUR, "message" to "未取得测试报告")
        val report = TicketVerification.fromJson(raw)
        assertFalse(report.hasEvidence)
        assertEquals(0, report.failed)
        assertEquals(0, report.skipped)
        assertNull(report.exitCode)
    }

    @Test fun restoredCancellationCannotDisplayAnApprovalFromAnOlderBuild() {
        val report = TicketVerification("p", "key", "src", "target", "tree", true, "", null,
            0, 0, 0, 0, null, now, now + HOUR, "manual")
        val legacy = WorkTicket("old", "old", "work", repoCwd = "/repo", cancelled = true, previewId = "p",
            verification = report, stage = TicketStage.AWAITING_REVIEW)
        val stopped = WorkTicket.fromJson(legacy.toJson())
        assertEquals(TicketStage.BLOCKED_FAILED, stopped.stage)
        assertNull(stopped.verification?.verificationId)
        val unresolved = WorkTicket.fromJson(legacy.copy(deliveryPending = true).toJson())
        assertEquals(TicketStage.AWAITING_REVIEW, unresolved.stage)
        assertEquals("key", unresolved.verification?.verificationId)
    }
}
