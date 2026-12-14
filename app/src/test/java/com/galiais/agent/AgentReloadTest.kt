package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class AgentReloadTest {
    @Test fun channelIdentityAndBusyScope() {
        assertEquals("codex:cx_a", nativeProfileMuxChannel("cx_a"))
        assertEquals("claude:cc_123", nativeProfileMuxChannel("cc_123"))
        listOf("codex", "claude", "cx_", "cx_../b", "codex:cx_a", "ag_other", "cc_" + "a".repeat(30)).forEach {
            assertNull(nativeProfileMuxChannel(it))
        }
        val key = ConversationKey(EngineKind.of("cx_a"), "session")
        val idle = ConversationState(ConversationSummary(key, "Test", "", null, 0))
        assertFalse(idle.blocksAgentReload())
        assertTrue(idle.copy(running = true).blocksAgentReload())
        assertTrue(idle.copy(activeTurnId = "pending").blocksAgentReload())
        assertTrue(idle.copy(reverting = true).blocksAgentReload())
        assertTrue(idle.copy(backgroundTasks = listOf(BackgroundTaskEntry("1", "task"))).blocksAgentReload())
        assertTrue(idle.copy(queuedSubmissions = listOf(QueuedSubmission("1", "later", true))).blocksAgentReload())
        assertTrue(runCatching { ReloadRequest("cx_b", key = key) }.isFailure)
    }

    @Test fun waitsForOnlyTheTargetAndCoalescesRequests() = runBlocking {
        withTimeout(4_000) {
            var busy = true
            val calls = mutableListOf<ReloadRequest>()
            val queue = AgentReloadQueue(this, { it == "cx_a" && busy }, { _, run -> run() },
                { calls += it; "connected" }, {}, 5)
            val target = ReloadRequest("cx_a")
            val sibling = ReloadRequest("cx_b")
            queue.schedule(target.copy(action = ReloadAction.Tools))
            queue.schedule(target)
            queue.schedule(target)
            queue.schedule(sibling)
            queue.statuses.first { it[sibling.id]?.phase == ReloadPhase.Done }
            assertEquals(listOf(sibling), calls)
            assertEquals(ReloadPhase.Waiting, queue.statuses.value[target.id]?.phase)
            busy = false
            queue.statuses.first { it[target.id]?.phase == ReloadPhase.Done }
            assertEquals(listOf(sibling, target), calls)
        }
    }

    @Test fun rechecksAfterLockAndDefersIfDaemonBusy() = runBlocking {
        withTimeout(4_000) {
            var busy = false
            var locks = 0
            var attempts = 0
            val queue = AgentReloadQueue(this, { busy }, { _, run ->
                if (++locks == 1) busy = true
                run()
            }, { if (++attempts == 1) null else "connected" }, {}, 5)
            queue.schedule(ReloadRequest("codex"))
            yield()
            assertEquals(1, locks)
            assertEquals(0, attempts)
            busy = false
            queue.statuses.first { it["codex"]?.phase == ReloadPhase.Done }
            assertEquals(2, attempts)
            assertEquals(3, locks)
        }
    }

    @Test fun cancelledWorkDoesNotReturnAndFailedReloadCanRetry() = runBlocking {
        withTimeout(4_000) {
            val gate = CompletableDeferred<Unit>()
            var attempts = 0
            val queue = AgentReloadQueue(this, { false }, { _, run -> gate.await(); run() },
                { if (++attempts == 1) error("stop failed") else "connected" }, {}, 5)
            val request = ReloadRequest("cc_retry")
            queue.schedule(request)
            yield()
            queue.cancel(request.id)
            gate.complete(Unit)
            yield()
            assertTrue(queue.statuses.value.isEmpty())
            assertEquals(0, attempts)
            queue.schedule(request)
            queue.statuses.first { it[request.id]?.phase == ReloadPhase.Failed }
            assertTrue(queue.statuses.value.getValue(request.id).message.contains("stop failed"))
            queue.schedule(request)
            queue.statuses.first { it[request.id]?.phase == ReloadPhase.Done }
            assertEquals(2, attempts)
            queue.clear()
            assertTrue(queue.statuses.value.isEmpty())
        }
    }

    @Test fun runningRestartCannotBeCancelledOrDuplicated() = runBlocking {
        withTimeout(4_000) {
            val waiting = CompletableDeferred<Unit>()
            var calls = 0
            val queue = AgentReloadQueue(this, { false }, { _, run -> run() },
                { calls++; waiting.await(); "ok" }, {})
            val request = ReloadRequest("codex")
            queue.schedule(request)
            queue.statuses.first { it[request.id]?.phase == ReloadPhase.Running }
            queue.cancel(request.id)
            queue.schedule(request)
            assertEquals(ReloadPhase.Running, queue.statuses.value[request.id]?.phase)
            queue.clear()
            waiting.complete(Unit)
            yield()
            assertEquals(1, calls)
            assertTrue(queue.statuses.value.isEmpty())
        }
    }

    @Test fun toolsNeverClearAnUnappliedStartupChange() {
        val original = AgentRevision("initial", "original", "none")
        val initial = AgentRevisionState.initial(original)
        assertFalse(initial.hint.changed)
        val tools = initial.observed(original.copy(mcp = "new"))
        assertEquals(ReloadHint(false, true), tools.hint)
        val both = tools.observed(tools.revision.copy(configuration = "new"))
        assertEquals(ReloadHint(true, true), both.hint)
        val partial = both.applied(ReloadAction.Tools)
        assertEquals(ReloadHint(true, false), partial.hint)
        assertFalse(partial.applied(ReloadAction.Restart).hint.changed)
        assertTrue(AgentRevisionState.initial(original.copy(newerSkills = true)).hint.tools)
        assertTrue(AgentRevisionState.initial(original.copy(newerConfig = true)).hint.configuration)
        assertFalse(original.sameFiles(original.copy(skills = "removed")))
        assertTrue(original.sameFiles(original.copy(newerConfig = true)))
    }

    @Test fun readbackRejectsMissingOrBrokenServices() {
        val server = McpServerSummary("demo", "connected", 3)
        val expected = setOf("demo")
        assertTrue(verifiedMcpSummary(listOf(server), expected).contains("3 个工具"))
        assertTrue(runCatching { verifiedMcpSummary(emptyList(), expected) }.isFailure)
        assertTrue(runCatching { verifiedMcpSummary(listOf(server.copy(status = "failed")), expected) }.isFailure)
        assertTrue(runCatching { verifiedMcpSummary(listOf(server.copy(error = "offline")), expected) }.isFailure)
    }
}
