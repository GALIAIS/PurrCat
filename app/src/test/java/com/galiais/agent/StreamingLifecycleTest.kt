package com.galiais.agent

import com.galiais.agent.engine.ClaudeBlockIdTracker
import com.galiais.agent.engine.CLAUDE_THINKING_DISPLAYS
import com.galiais.agent.engine.ConversationOptions
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.ui.claudeThinkingDisplayOptions
import com.galiais.agent.ui.reasoningSummaryOptions
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.appendStreamingText
import com.galiais.agent.engine.claudeStreamBoundaryMatches
import com.galiais.agent.engine.codexHistoryItemIsStreaming
import com.galiais.agent.engine.evictClaudeAbandonedStreamBlocks
import com.galiais.agent.engine.extractPartialJsonStringField
import com.galiais.agent.engine.finishStreaming
import com.galiais.agent.engine.resolveClaudeThinkingDisplay
import com.galiais.agent.engine.resolveCodexWireReasoningSummary
import com.galiais.agent.ui.STREAM_FINISH_DURATION_MS
import com.galiais.agent.ui.finishingRevealStep
import com.galiais.agent.ui.initialStreamReveal
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class StreamingLifecycleTest {
    @Test fun turnBoundarySurvivesEveryChunkSplitWithoutHidingCode() {
        fun render(chunks: List<String>): String {
            var msg = TimelineItem.AgentMessage("reply", "", streaming = true)
            for (chunk in chunks) msg = msg.appendStreamingText(chunk) as TimelineItem.AgentMessage
            return msg.text
        }
        val sample = "完毕。\n<end_of_turn>\nuser\nnext"
        for (i in 0..sample.length) assertEquals("完毕。", render(listOf(sample.take(i), sample.drop(i))))
        assertEquals("完毕。", render(sample.map(Char::toString)))
        val code = "示例\n~~~\n<end_of_turn>\n~~~\n结束"
        assertEquals(code, render(code.map(Char::toString)))
        assertEquals("新消息", render(listOf("新", "消息")))
    }

    @Test fun claudeDisplayOptionsPersistAndMapToSessionSettings() {
        val modes = mapOf("auto" to "auto", "summarized" to "detailed", "highlights" to "highlights", "omitted" to "none")
        assertEquals(modes.keys, CLAUDE_THINKING_DISPLAYS)
        assertEquals(modes.keys.toList(), claudeThinkingDisplayOptions.map { it.first })
        val conversationLabels = reasoningSummaryOptions(EngineKind.CLAUDE).toMap()
        for ((display, label) in claudeThinkingDisplayOptions) {
            val summary = SettingsState(claudeThinkingDisplay = display).defaultReasoningSummaryFor(EngineKind.CLAUDE)
            assertEquals(modes.getValue(display), summary)
            assertEquals(conversationLabels[summary], label)
            val data = JSONObject().put("version", 2).put("reasoningSummary", summary)
            assertEquals(summary, ConversationOptions.fromJson(data, EngineKind.CLAUDE).reasoningSummary)
            if (summary == "highlights") {
                assertThrows(IllegalArgumentException::class.java) { ConversationOptions.fromJson(data, EngineKind.CODEX) }
            }
        }
    }

    @Test
    fun codexResumeKeepsOnlyTheUnfinishedTailLive() {
        for (kind in listOf("agentMessage", "reasoning", "plan")) {
            val item = JSONObject().put("type", kind).put("text", "Already received text")
            assertTrue(codexHistoryItemIsStreaming("inProgress", item, true))
            assertFalse(codexHistoryItemIsStreaming("inProgress", item, false))
            assertFalse(codexHistoryItemIsStreaming("completed", item, true))
            item.put("completedAtMs", 10L)
            assertFalse(codexHistoryItemIsStreaming("inProgress", item, true))
        }
        assertFalse(codexHistoryItemIsStreaming("inProgress", JSONObject().put("type", "agentMessage").put("status", "completed"), true))
    }
    @Test
    fun claudeClosesIndividualBlocksBeforeTheMessageOrTurnEnds() {
        val thought = TimelineItem.Reasoning("msg:0", "thinking", true, startedAtMs = 10L)
        val reply = TimelineItem.AgentMessage("msg:1", "reply", true)
        val unrelated = TimelineItem.AgentMessage("msg-other:1", "other", true)
        fun boundary(items: List<TimelineItem>, event: String, index: Int, now: Long) = items.map {
            if (claudeStreamBoundaryMatches(it.id, "msg", event, index)) it.finishStreaming(now) else it
        }
        val blockStopped = boundary(listOf(thought, reply, unrelated), "content_block_stop", 0, 30L)
        assertFalse((blockStopped[0] as TimelineItem.Reasoning).streaming)
        assertEquals(20L, (blockStopped[0] as TimelineItem.Reasoning).durationMs)
        assertTrue((blockStopped[1] as TimelineItem.AgentMessage).streaming)
        // A tool block starts without a text stop event: prior text must still settle.
        val toolStarted = boundary(blockStopped, "content_block_start", 2, 40L)
        assertFalse((toolStarted[1] as TimelineItem.AgentMessage).streaming)
        assertSame(unrelated, toolStarted[2])
        val messageStopped = boundary(toolStarted, "message_stop", -1, 50L)
        assertEquals(30L, (messageStopped[0] as TimelineItem.Reasoning).completedAtMs)
        assertSame(unrelated, messageStopped[2])
    }

    @Test
    fun completedCodexReasoningAndRepliesAcceptTailDataWithoutRestartingAnimations() {
        val liveThought = TimelineItem.Reasoning("reason", "", true, mapOf(0 to "First"), 10L)
        val thought = liveThought.finishStreaming(30L).appendStreamingText(" tail", summaryIndex = 0) as TimelineItem.Reasoning
        assertEquals("First tail", thought.summaryText)
        assertFalse(thought.streaming)
        assertEquals(30L, thought.completedAtMs)
        val reply = TimelineItem.AgentMessage("reply", "Hello", true).finishStreaming(30L)
            .appendStreamingText(" world") as TimelineItem.AgentMessage
        assertEquals("Hello world", reply.text)
        assertFalse(reply.streaming)
        assertTrue((liveThought.appendStreamingText(" live", 1) as TimelineItem.Reasoning).streaming)
    }

    @Test
    fun finishingIsIdempotentAndPreservesContentAcrossAllThreeAgents() {
        for (agent in listOf("codex", "claude", "antigravity")) {
            val items = listOf(
                TimelineItem.AgentMessage("$agent-message", "Partial answer", true),
                TimelineItem.Reasoning("$agent-thought", "Partial thought", true, startedAtMs = 1L),
                TimelineItem.Plan("$agent-plan", "Plan", streaming = true),
                TimelineItem.UserMessage("$agent-user", "Question"),
            )
            val stopped = items.map { it.finishStreaming(10L) }
            assertEquals("Partial answer", (stopped[0] as TimelineItem.AgentMessage).text)
            assertFalse((stopped[0] as TimelineItem.AgentMessage).streaming)
            assertFalse((stopped[1] as TimelineItem.Reasoning).streaming)
            assertFalse((stopped[2] as TimelineItem.Plan).streaming)
            assertSame(items[3], stopped[3])
            stopped.forEach { assertSame(it, it.finishStreaming(20L)) }
        }
    }

    @Test
    fun completedHistoryNeverReplaysFromAStaleVirtualChunkOffset() {
        val text = "Completed 😀 answer"
        assertEquals(text.length, initialStreamReveal(text, false, 1204, 1200))
        assertEquals(text.length, initialStreamReveal(text, false, 0, 1200))
        assertEquals(4, initialStreamReveal(text, true, 1204, 1200))
        assertEquals(0, initialStreamReveal(text, true, 300, 1200))
    }

    @Test
    fun remainingTextFinishesWithinTheDeadlineAtAnyRefreshRate() {
        for (frame in listOf(8.33f, 16.67f, 33.33f)) {
            for (size in listOf(1, 80, 10_000, 100_000)) {
                var remaining = size
                var elapsed = 0f
                while (remaining > 0 && elapsed <= STREAM_FINISH_DURATION_MS + frame) {
                    remaining -= finishingRevealStep(remaining, frame, elapsed)
                    elapsed += frame
                }
                assertEquals("backlog=$size frame=$frame", 0, remaining)
            }
        }
        assertEquals(1000, finishingRevealStep(1000, 1000f, 1000f))
    }

    @Test
    fun codexReasoningSummaryTextFallsBackToRawTextWhenSummaryPartsEmptyOrBlank() {
        val emptyMapThought = TimelineItem.Reasoning(
            id = "rs_1",
            text = "Checking GPT-6-Astra reasoning text delta",
            streaming = false,
            summaryParts = emptyMap(),
        )
        assertEquals("Checking GPT-6-Astra reasoning text delta", emptyMapThought.summaryText)

        val blankPartsThought = TimelineItem.Reasoning(
            id = "rs_2",
            text = "Fallback raw reasoning content",
            streaming = false,
            summaryParts = mapOf(0 to "", 1 to "   "),
        )
        assertEquals("Fallback raw reasoning content", blankPartsThought.summaryText)

        val realPartsThought = TimelineItem.Reasoning(
            id = "rs_3",
            text = "Raw text",
            streaming = false,
            summaryParts = mapOf(0 to "Part A", 1 to "Part B"),
        )
        assertEquals("Part A\n\nPart B", realPartsThought.summaryText)
    }

    @Test
    fun codexAndClaudeReasoningSummaryDefaultsEnableVisibleThinking() {
        assertEquals("detailed", resolveCodexWireReasoningSummary("auto"))
        assertEquals("detailed", resolveCodexWireReasoningSummary(null))
        assertEquals("detailed", resolveCodexWireReasoningSummary("detailed"))
        assertEquals("concise", resolveCodexWireReasoningSummary("concise"))
        assertEquals("none", resolveCodexWireReasoningSummary("none"))

        assertEquals("summarized", resolveClaudeThinkingDisplay("auto"))
        assertEquals("summarized", resolveClaudeThinkingDisplay("detailed"))
        assertEquals("summarized", resolveClaudeThinkingDisplay(null))
        assertEquals("highlights", resolveClaudeThinkingDisplay("highlights"))
        assertEquals("omitted", resolveClaudeThinkingDisplay("none"))
        assertEquals("omitted", resolveClaudeThinkingDisplay("omitted"))
    }

    @Test
    fun claudeSplitAssistantEnvelopesAlignWithStreamEventsWithoutOverwritingThinking() {
        val liveTracker = ClaudeBlockIdTracker()
        val sThink = liveTracker.allocateStreamBlock("msg_01", streamIndex = 0, blockType = "thinking")
        liveTracker.recordToolBlock("msg_01", streamIndex = 1, toolUseId = "toolu_1")
        val sText = liveTracker.allocateStreamBlock("msg_01", streamIndex = 2, blockType = "text")

        // Claude SDK splits one API response into separate 1-element assistant envelopes (each content index = 0)
        val cThink = liveTracker.allocateCommittedBlock("msg_01", msgUuid = "uuid-a", blockType = "thinking", blockPositionInEnvelope = 0)
        val cText = liveTracker.allocateCommittedBlock("msg_01", msgUuid = "uuid-b", blockType = "text", blockPositionInEnvelope = 0)
        assertNotEquals(cThink, cText)
        assertEquals(sThink, cThink)
        assertEquals(sText, cText)
        // Idempotent replay of the same msgUuid reuses the exact same block ID
        assertEquals(cThink, liveTracker.allocateCommittedBlock("msg_01", msgUuid = "uuid-a", blockType = "thinking", blockPositionInEnvelope = 0))

        // History replay tracker produces the exact same IDs
        val historyTracker = ClaudeBlockIdTracker()
        val hThink = historyTracker.allocateCommittedBlock("msg_01", msgUuid = "uuid-a", blockType = "thinking", blockPositionInEnvelope = 0)
        val hText = historyTracker.allocateCommittedBlock("msg_01", msgUuid = "uuid-b", blockType = "text", blockPositionInEnvelope = 0)
        assertEquals(sThink, hThink)
        assertEquals(sText, hText)

        // Boundary matching and abandoned_blocks eviction work with type-namespaced IDs
        val resolver: (String) -> Int? = { id -> liveTracker.streamIndexOf("msg_01", id) }
        assertTrue(claudeStreamBoundaryMatches(sThink, "msg_01", "content_block_stop", 0, resolver))
        assertFalse(claudeStreamBoundaryMatches(sText, "msg_01", "content_block_stop", 0, resolver))
        assertTrue(claudeStreamBoundaryMatches(sThink, "msg_01", "content_block_start", 2, resolver))

        val items = listOf(
            TimelineItem.Reasoning(sThink, "deep thought", streaming = false),
            TimelineItem.ToolCall("toolu_1", "Read", "{}", null, com.galiais.agent.engine.ItemStatus.RUNNING),
            TimelineItem.AgentMessage(sText, "partial reply", streaming = true),
        )
        val kept = evictClaudeAbandonedStreamBlocks(items, "msg_01", fromBlockIndex = 1, liveTracker.streamItemIdsForMessage("msg_01"))
        assertEquals(listOf(sThink), kept.map { it.id })
    }

    @Test
    fun partialJsonFieldExtractorHandlesIncompleteClaudeToolInputDeltas() {
        assertEquals("grep -rn \"foo\" src/", extractPartialJsonStringField("""{"command":"grep -rn \"foo\" src/""", "command"))
        assertEquals("/workspace/App.kt", extractPartialJsonStringField("""{"file_path": "/workspace/App.kt", "old_str""", "file_path", "path"))
        assertNull(extractPartialJsonStringField("""{"command":""}""", "command"))
        assertNull(extractPartialJsonStringField("""{"other": 123}""", "command"))
    }
}
