package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineException
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.HubTurnOutcome
import com.galiais.agent.engine.HubTurnTracker
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.TurnFailedAfterDeliveryException
import com.galiais.agent.engine.TurnSubmitFailureAction
import com.galiais.agent.engine.classifyTurnSubmitFailure
import com.galiais.agent.engine.hasTurnProgressedBeyond
import com.galiais.agent.engine.resolvePromptHandshakeTimeoutMs
import com.galiais.agent.engine.shouldSynthesizeCompletedAgentMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class UniversalAgentTurnLifecycleTest {
    private val key = ConversationKey(EngineKind("external", "External Agent"), "session")
    private val user = TimelineItem.UserMessage("user-current", "继续")
    private val tool = TimelineItem.ToolCall("tool", "test", "{}", "passed", ItemStatus.COMPLETED)
    private val fileEdit = TimelineItem.FileEdit("edit", emptyList(), ItemStatus.COMPLETED)

    @Test
    fun rpcTimeoutAllowsNoDeadlineAndValidatesFiniteBoundaries() {
        assertEquals(0L, CliRpcConnection.NO_TIMEOUT_MS)
        assertEquals(1_800_000L, CliRpcConnection.MAX_TIMEOUT_MS)
        for (timeout in listOf(CliRpcConnection.NO_TIMEOUT_MS, 1L, 60_000L, CliRpcConnection.MAX_TIMEOUT_MS)) {
            assertTrue("timeout=$timeout", isValidRpcTimeoutMs(timeout))
        }
        for (timeout in listOf(Long.MIN_VALUE, -1L, CliRpcConnection.MAX_TIMEOUT_MS + 1L, Long.MAX_VALUE)) {
            assertFalse("timeout=$timeout", isValidRpcTimeoutMs(timeout))
        }
    }

    @Test
    fun promptTimeoutUsesShortHandshakeOnlyWhenHubAdvertisesAsyncSupport() {
        assertEquals(60_000L, resolvePromptHandshakeTimeoutMs(hubSupportsAsyncPrompt = true))
        assertEquals(CliRpcConnection.NO_TIMEOUT_MS, resolvePromptHandshakeTimeoutMs(hubSupportsAsyncPrompt = false))
    }

    @Test
    fun duplicateWaiterIsRejectedWithoutReplacingTheOriginal() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        val duplicate = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        assertFalse(tracker.registerWaiter(key, waiter))
        assertFalse(tracker.registerWaiter(key, duplicate))
        val outcome = HubTurnOutcome("turn", "end_turn", "done")
        tracker.completeTurn(key, outcome.turnId, outcome)
        assertSame(outcome, withTimeout(5_000) { waiter.await() })
        assertFalse(duplicate.isCompleted)
    }

    @Test
    fun concurrentRegistrationHasExactlyOneWinner() = runBlocking {
        val tracker = HubTurnTracker()
        val waiters = List(8) { CompletableDeferred<HubTurnOutcome>() }
        val executor = Executors.newFixedThreadPool(waiters.size)
        val ready = CountDownLatch(waiters.size)
        val start = CountDownLatch(1)
        try {
            val registrations = waiters.map { waiter ->
                executor.submit<Boolean> {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    tracker.registerWaiter(key, waiter)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val results = registrations.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
            val winner = waiters[results.indexOf(true)]
            val outcome = HubTurnOutcome("turn", "end_turn", "done")
            tracker.completeTurn(key, outcome.turnId, outcome)
            assertSame(outcome, withTimeout(5_000) { winner.await() })
            assertEquals(1, waiters.count { it.isCompleted })
        } finally {
            start.countDown()
            executor.shutdownNow()
            tracker.failAll(IllegalStateException("test cleanup"))
        }
    }

    @Test
    fun acceptanceMatchesOnlyTheCurrentClientMessageAndConversation() {
        val tracker = HubTurnTracker()
        val other = key.copy(engine = EngineKind("other", "Other Agent"))
        assertFalse(tracker.wasAccepted(key, "user-old"))
        tracker.markAccepted(key, "user-old", "turn-old")
        assertTrue(tracker.wasAccepted(key, "user-old"))
        assertFalse(tracker.wasAccepted(key, user.id))
        assertFalse(tracker.wasAccepted(other, "user-old"))
        tracker.markAccepted(key, user.id, "turn-current")
        assertTrue(tracker.wasAccepted(key, user.id))
        assertFalse(tracker.wasAccepted(key, "user-old"))
        tracker.markAccepted(key, null, null)
        assertTrue(tracker.wasAccepted(key, user.id))
        tracker.clearAccepted(key)
        assertFalse(tracker.wasAccepted(key, user.id))
    }

    @Test
    fun clearingAcceptancePreservesTheWaiterRegisteredBeforeSubmission() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        tracker.markAccepted(key, "user-old", "turn-old")
        assertTrue(tracker.registerWaiter(key, waiter))
        tracker.clearAccepted(key)
        assertFalse(tracker.wasAccepted(key, "user-old"))
        // 旧版 Hub 的通知可能不带 turnId；旧轮次标记不能阻塞它的完成。
        val outcome = HubTurnOutcome(null, "end_turn", "legacy reply")
        tracker.completeTurn(key, null, outcome)
        assertSame(outcome, withTimeout(5_000) { waiter.await() })
    }

    @Test
    fun completionBeforeAwaitIsRetainedAndReleasesTheRegistration() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        tracker.markAccepted(key, user.id, "turn-current")
        val outcome = HubTurnOutcome("turn-current", "end_turn", "finished early")
        tracker.completeTurn(key, outcome.turnId, outcome)
        assertTrue(waiter.isCompleted)
        assertSame(outcome, withTimeout(5_000) { waiter.await() })
        // 请求响应或异常可能晚于完成通知，送达凭据必须继续可查。
        assertTrue(tracker.wasAccepted(key, user.id))
        val nextWaiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, nextWaiter))
        val nextOutcome = HubTurnOutcome("turn-next", "end_turn", "next")
        tracker.completeTurn(key, nextOutcome.turnId, nextOutcome)
        assertSame(nextOutcome, withTimeout(5_000) { nextWaiter.await() })
    }

    @Test
    fun recoveredTurnCanFinishExactlyOnceWithoutReplacingLiveTurn() {
        val tracker = HubTurnTracker()
        assertTrue(tracker.restoreRunning(key, true, "existing"))
        assertFalse(tracker.claimTerminal(key, "stale"))
        assertTrue(tracker.claimTerminal(key, "existing"))
        assertFalse(tracker.restoreRunning(key, true, "existing"))
        assertFalse(tracker.claimTerminal(key, "existing"))
        assertTrue(tracker.markAccepted(key, "new", "new-turn"))
        assertFalse(tracker.restoreRunning(key, true, "other"))
        assertTrue(tracker.hasActiveTurn(key))
        assertTrue(tracker.claimTerminal(key, "new-turn"))
        assertFalse(tracker.hasActiveTurn(key))
    }

    @Test
    fun staleTerminalEventsCannotFinishTheActiveTurn() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        tracker.markAccepted(key, user.id, "turn-current")
        tracker.completeTurn(key, "turn-old", HubTurnOutcome("turn-old", "end_turn", "stale"))
        tracker.failTurn(key, "turn-old", EngineException(-32000, "stale failure"))
        assertFalse(waiter.isCompleted)
        assertFalse(tracker.registerWaiter(key, CompletableDeferred()))
        val outcome = HubTurnOutcome("turn-current", "end_turn", "current")
        tracker.completeTurn(key, outcome.turnId, outcome)
        assertSame(outcome, withTimeout(5_000) { waiter.await() })
    }

    @Test
    fun failureWakesAnAwaitingTaskAndReleasesTheRegistration() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        tracker.markAccepted(key, user.id, "turn-current")
        val observed = async(start = CoroutineStart.UNDISPATCHED) { runCatching { waiter.await() }.exceptionOrNull() }
        val error = EngineException(-32000, "Agent 执行失败")
        tracker.failTurn(key, "turn-current", error)
        assertSame(error, withTimeout(5_000) { observed.await() })
        assertTrue(tracker.wasAccepted(key, user.id))
        val nextWaiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, nextWaiter))
        val outcome = HubTurnOutcome("turn-next", "end_turn", "recovered")
        tracker.completeTurn(key, outcome.turnId, outcome)
        assertSame(outcome, withTimeout(5_000) { nextWaiter.await() })
    }

    @Test
    fun failureBeforeAwaitWorksWithoutTurnOrMessageIds() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        tracker.markAccepted(key, null, null)
        assertFalse(tracker.wasAccepted(key, user.id))
        val error = EngineException(-32000, "legacy failure")
        tracker.failTurn(key, null, error)
        assertTrue(waiter.isCompleted)
        assertSame(error, runCatching { withTimeout(5_000) { waiter.await() } }.exceptionOrNull())
    }

    @Test
    fun disconnectFailsEveryWaiterAndClearsAllAcceptanceAndTurnState() = runBlocking {
        val tracker = HubTurnTracker()
        val keys = listOf(key, key.copy(id = "other-session"))
        val waiters = keys.map { conversation ->
            CompletableDeferred<HubTurnOutcome>().also { waiter ->
                assertTrue(tracker.registerWaiter(conversation, waiter))
                tracker.markAccepted(conversation, user.id, "turn-old")
            }
        }
        val observed = waiters.map { waiter ->
            async(start = CoroutineStart.UNDISPATCHED) { runCatching { waiter.await() }.exceptionOrNull() }
        }
        val error = IllegalStateException("外部 Agent 连接已断开：连接被重置")
        tracker.failAll(error)
        tracker.failAll(IllegalStateException("外部 Agent 服务已断开"))
        observed.forEach { result ->
            val failure = withTimeout(5_000) { result.await() }
            assertTrue(failure is IllegalStateException)
            assertEquals(error.message, failure?.message)
        }
        keys.forEach { conversation ->
            assertFalse(tracker.wasAccepted(conversation, user.id))
            val nextWaiter = CompletableDeferred<HubTurnOutcome>()
            assertTrue(tracker.registerWaiter(conversation, nextWaiter))
            val outcome = HubTurnOutcome("turn-new", "end_turn", "reconnected")
            tracker.completeTurn(conversation, outcome.turnId, outcome)
            assertSame(outcome, withTimeout(5_000) { nextWaiter.await() })
        }
    }

    @Test
    fun unregisteringAnOldWaiterNeverRemovesItsReplacement() = runBlocking {
        val tracker = HubTurnTracker()
        val oldWaiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, oldWaiter))
        tracker.unregisterWaiter(key, oldWaiter)
        val nextWaiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, nextWaiter))
        tracker.unregisterWaiter(key, oldWaiter)
        assertFalse(tracker.registerWaiter(key, CompletableDeferred()))
        val outcome = HubTurnOutcome("turn-next", "end_turn", "next")
        tracker.completeTurn(key, outcome.turnId, outcome)
        assertSame(outcome, withTimeout(5_000) { nextWaiter.await() })
        assertFalse(oldWaiter.isCompleted)
    }

    @Test
    fun userMessageAndNoticesAloneDoNotProveDelivery() {
        assertFalse(hasTurnProgressedBeyond(emptyList(), user.id))
        assertFalse(hasTurnProgressedBeyond(listOf(user), user.id))
        val items = listOf(user, TimelineItem.Notice("info", "waiting"), TimelineItem.Notice("error", "failed", error = true))
        assertFalse(hasTurnProgressedBeyond(items, user.id))
    }

    @Test
    fun eachKindOfAgentOutputProvesTurnProgress() {
        val outputs = listOf(
            TimelineItem.AgentMessage("agent", "", streaming = true),
            TimelineItem.Reasoning("reasoning", "thinking"),
            tool,
            TimelineItem.CommandRun("command", "pwd", "/workspace", "/workspace", 0, ItemStatus.COMPLETED),
            fileEdit,
            TimelineItem.Plan("plan", "- [ ] Test"),
        )
        outputs.forEach { output ->
            assertTrue(output.id, hasTurnProgressedBeyond(listOf(user, TimelineItem.Notice("notice", "waiting"), output), user.id))
        }
    }

    @Test
    fun priorTurnOutputNeverProvesDeliveryOfTheNewMessage() {
        val items = listOf(
            TimelineItem.UserMessage("user-old", "old task"),
            TimelineItem.AgentMessage("agent-old", "old reply"),
            tool,
            fileEdit,
            user,
            TimelineItem.Notice("notice", "waiting"),
        )
        assertFalse(hasTurnProgressedBeyond(items, user.id))
        assertFalse(hasTurnProgressedBeyond(items, "missing-user"))
        assertTrue(hasTurnProgressedBeyond(items + TimelineItem.Reasoning("new-reasoning", "working"), user.id))
    }

    @Test
    fun deliveredTimeoutHandsOffToEventsWhileOtherDeliveredFailuresPreserveTheMessage() {
        assertEquals(TurnSubmitFailureAction.HANDOFF_TO_EVENT_STREAM, classifyTurnSubmitFailure(true, TimeoutException("timeout")))
        assertEquals(TurnSubmitFailureAction.FAIL_AFTER_DELIVERY, classifyTurnSubmitFailure(true, EngineException(-32000, "failed")))
    }

    @Test
    fun allUnacceptedSubmissionFailuresRollBackAndRestoreTheDraft() {
        assertEquals(TurnSubmitFailureAction.ROLLBACK_AND_RESTORE_DRAFT, classifyTurnSubmitFailure(false, TimeoutException("timeout")))
        assertEquals(TurnSubmitFailureAction.ROLLBACK_AND_RESTORE_DRAFT, classifyTurnSubmitFailure(false, IllegalStateException("failed")))
    }

    @Test
    fun blankCompletedTextNeverCreatesAnAgentBubble() {
        for (text in listOf("", " ", "\n\t")) {
            assertFalse(shouldSynthesizeCompletedAgentMessage(listOf(user, tool), text))
        }
    }

    @Test
    fun completedTextFillsATurnWithOnlyToolsOrAnEmptyAgentMessage() {
        assertTrue(shouldSynthesizeCompletedAgentMessage(listOf(user, tool, fileEdit), "final reply"))
        val items = listOf(user, TimelineItem.AgentMessage("empty", " \n", streaming = true), tool)
        assertTrue(shouldSynthesizeCompletedAgentMessage(items, "final reply"))
    }

    @Test
    fun existingAgentTextPreventsDuplicateBubblesEvenAfterFurtherToolsAndEdits() {
        for (streaming in listOf(false, true)) {
            val items = listOf(user, TimelineItem.AgentMessage("agent", "reply", streaming = streaming), tool, fileEdit)
            assertFalse(shouldSynthesizeCompletedAgentMessage(items, "final reply"))
        }
    }

    @Test
    fun previousTurnReplyDoesNotSuppressTheCurrentTurnFallback() {
        val items = listOf(
            TimelineItem.UserMessage("user-old", "old task"),
            TimelineItem.AgentMessage("agent-old", "old reply"),
            user,
            tool,
        )
        assertTrue(shouldSynthesizeCompletedAgentMessage(items, "current reply"))
    }

    @Test
    fun lateAcceptanceResponseNeverResurrectsAnAlreadyCompletedTurn() = runBlocking {
        val tracker = HubTurnTracker()
        val waiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, waiter))
        // 模拟极快轮次：sessions/started 与 sessions/completed 在 RPC 返回前就已到达
        tracker.markAccepted(key, user.id, "turn-fast")
        val firstOutcome = HubTurnOutcome("turn-fast", "end_turn", "fast reply")
        tracker.completeTurn(key, "turn-fast", firstOutcome)
        assertSame(firstOutcome, withTimeout(5_000) { waiter.await() })
        // RPC 迟到返回 {accepted: true, turnId: "turn-fast"} 时，不得将 turn-fast 复活进 activeTurnIds
        tracker.markAccepted(key, user.id, "turn-fast")
        assertTrue(tracker.wasAccepted(key, user.id))
        // 后续若未再 clearAccepted 就直接收到新轮次的完成事件，不能被已终结的 turn-fast 拦截
        val nextWaiter = CompletableDeferred<HubTurnOutcome>()
        assertTrue(tracker.registerWaiter(key, nextWaiter))
        val nextOutcome = HubTurnOutcome("turn-next", "end_turn", "next reply")
        tracker.completeTurn(key, "turn-next", nextOutcome)
        assertSame(nextOutcome, withTimeout(5_000) { nextWaiter.await() })
    }

    @Test
    fun deliveredFailureHasAnExplicitTypeAndPreservesTheExecutionCause() {
        assertTrue(IllegalStateException::class.java.isAssignableFrom(TurnFailedAfterDeliveryException::class.java))
        val cause = EngineException(-32000, "工具执行失败")
        val error = TurnFailedAfterDeliveryException("提示词已送达，本轮执行失败", cause)
        assertEquals("提示词已送达，本轮执行失败", error.message)
        assertSame(cause, error.cause)
        assertNull(TurnFailedAfterDeliveryException("提示词已送达").cause)
    }
}
