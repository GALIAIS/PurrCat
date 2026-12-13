package com.galiais.agent.acceptance

import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.*
import com.galiais.agent.newId
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MaintenanceStoreTest {
    @Test fun concurrentClaimsRecoveryAndBudgetAreAtomic() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.galiais.agent.acceptance")
        val env = newId()
        val time = System.currentTimeMillis()
        val p = MaintenancePlan(target = "/repo", file = "test.json", repairs = 1)
        val s = MaintenanceState(p, nextAt = time, lastRepairInput = "input")
        val key = s.triggerKey("input", time)
        val ticket = WorkTicket("test", "fixture", "task", repoCwd = "/repo", revision = 1)
        val legacy = jsonOf("tickets" to JSONArray(listOf(ticket.toJson(), JSONObject())))
        val first = SuperAgentStore(app)
        try {
            assertEquals(1, first.listTickets(env, legacy).getInt("invalid"))
            assertEquals(1, first.listTickets(env, legacy).arr("tickets").length())
            assertEquals(0, first.listTickets("other", JSONObject()).arr("tickets").length())
            first.saveTicket(env, ticket.copy(revision = 2, stage = TicketStage.MERGED).toJson(), 1)
            assertTrue(runCatching { first.saveTicket(env, ticket.copy(revision = 3).toJson(), 2) }.isFailure)
            assertTrue(runCatching { first.deleteTicket(env, ticket.id, 1) }.isFailure)
            first.deleteTicket(env, ticket.id, 2)
            assertEquals(0, first.listTickets(env, legacy).arr("tickets").length())
            first.put(env, s)
            assertFalse(runCatching { first.put(env, s) }.isSuccess)
            val claims = (1..20).map { async { first.claim(env, s, key, time, "test") } }.awaitAll()
            assertEquals(1, claims.count { it })
            val g = RepairAuthorization(p.id, p.version, p.file, "head", "missing", "input", time + HOUR, key)
            val jobs = (1..10).map { i -> async {
                runCatching { first.reserve(env, "op$i", "工单", ConversationKey(EngineKind.CODEX, "child$i"), "dir$i", g, time) }.isSuccess
            } }.awaitAll()
            assertEquals(1, jobs.count { it })
        } finally { first.close() }

        val restored = SuperAgentStore(app)
        try {
            restored.recover(env)
            assertEquals(s, restored.goals(env).single())
            assertFalse(restored.claim(env, s, key, time, "重复"))
            val operation = restored.journal(env).single()
            assertEquals("unknown", operation.status)
            assertEquals("上次巡检中断", restored.history(env, p.id).single().message)
            restored.settle(env, operation.id, "acknowledged", UsageSettlement(100, 1, true))
            val g = RepairAuthorization(p.id, p.version, p.file, "head", "missing", "input", time + HOUR, key)
            assertTrue(runCatching { restored.reserve(env, "another", "工单", ConversationKey(EngineKind.CODEX, "new"), "new", g, time) }.isFailure)
            val stopped = s.copy(enabled = false, revision = 2)
            restored.put(env, stopped)
            assertFalse(restored.claim(env, s, "revoked", time, "test"))
            restored.erase(env, stopped)
            assertTrue(restored.goals(env).isEmpty())
            restored.setLimit(env, "project", ProjectBudget(calls = 2))
            val attempts = (1..12).map { i -> async {
                runCatching { restored.reserve(env, "shared$i", if (i % 2 == 0) "审查" else "委派",
                    ConversationKey(EngineKind.CODEX, "s$i"), "dir$i", null, time, "project") }.isSuccess
            } }.awaitAll()
            assertEquals(2, attempts.count { it })
            assertEquals(2, restored.spending(env, "project").used)
            assertEquals(2, restored.spending(env, "project").unknown)
            restored.setLimit(env, "project", ProjectBudget(micros = 2_000_000))
            assertTrue(runCatching { restored.reserve(env, "hard", "规划", ConversationKey(EngineKind.CODEX, "plan"),
                "plan", null, time, "project") }.isFailure)
        } finally { restored.close() }
    }
}
