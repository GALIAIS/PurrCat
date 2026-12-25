package com.galiais.agent

import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.SwarmEdge
import com.galiais.agent.engine.SwarmMember
import com.galiais.agent.engine.SwarmMessage
import com.galiais.agent.engine.SwarmSnapshot
import com.galiais.agent.engine.SwarmSummary
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.parseSwarmListItems
import com.galiais.agent.engine.parseSwarmSnapshot
import com.galiais.agent.ui.NativeSubagentSource
import com.galiais.agent.ui.aggregateNativeSubagents
import com.galiais.agent.ui.builtInSlashCommands
import com.galiais.agent.ui.computeSwarmGraphEdges
import com.galiais.agent.ui.isNativeSubagentToolCall
import com.galiais.agent.ui.isSlashCommandAvailableWhileRunning
import com.galiais.agent.ui.describeToolCall
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwarmIntegrationTest {
    @Test fun idleBoardDoesNotOccupyTheChatHeader() {
        assertFalse(com.galiais.agent.ui.showSwarmActivity(0, 0, 0, false))
        assertTrue(com.galiais.agent.ui.showSwarmActivity(1, 0, 0, false))
        assertTrue(com.galiais.agent.ui.showSwarmActivity(0, 1, 0, false))
        assertTrue(com.galiais.agent.ui.showSwarmActivity(0, 0, 1, false))
        assertTrue(com.galiais.agent.ui.showSwarmActivity(0, 0, 0, true))
    }

    @Test
    fun swarmInsertionPreservesDraftAndMovesCaret() {
        val draft = com.galiais.agent.ui.ChatDraftSession("test")
        draft.value = androidx.compose.ui.text.input.TextFieldValue("前后", androidx.compose.ui.text.TextRange(1))
        draft.insertAtSelection("@qa")
        assertEquals("前@qa后", draft.value.text)
        assertEquals(4, draft.value.selection.start)
        draft.value = draft.value.copy(selection = androidx.compose.ui.text.TextRange(4, 1))
        draft.insertAtSelection("反馈")
        assertEquals("前反馈后", draft.value.text)
    }


    @Test
    fun parseSwarmSnapshotHandlesFullAndAbsentPayloads() {
        assertNull(parseSwarmSnapshot(null))
        assertNull(parseSwarmSnapshot(JSONObject("""{"hasSwarm":false}""")))

        val raw = JSONObject(
            """
            {
              "hasSwarm": true,
              "swarmId": "coord-123",
              "coordinatorId": "coord-123",
              "selfMember": "coordinator",
              "title": "Architecture Swarm",
              "head": 4,
              "etag": "v1:4:abc",
              "summary": {"active": 2, "waiting": 1, "stopped": 0, "killed": 1, "totalWorkers": 3, "totalMessages": 4, "unread": 1, "alertCount": 1},
              "channels": [{"name": "main", "topic": "", "createdBy": "coordinator", "archived": false, "count": 3}],
              "members": [
                {"name": "coordinator", "role": "coordinator", "isRoleWorker": false, "conversationId": "coord-123", "model": "Neon", "workspace": "inherit", "status": "working", "killed": false, "posts": 2, "steps": 10, "channels": ["*"]},
                {"name": "backend", "role": "worker", "isRoleWorker": false, "conversationId": "w-1", "model": "Carbon", "workspace": "share", "status": "working", "killed": false, "posts": 2, "steps": 6, "activity": "edit_file", "failure": {"kind": "quota", "text": "429 limit"}, "channels": ["main", "api"]}
              ],
              "messages": [
                {"seq": 1, "agent": "coordinator", "text": "@backend start", "time": "2026-12-23T12:00:00Z", "channel": "main", "mentions": ["backend"], "all": false, "citations": []},
                {"seq": 2, "agent": "backend", "text": "Done per #1", "time": "2026-12-23T12:01:00Z", "channel": "main", "mentions": [], "all": true, "citations": [1]}
              ],
              "edges": [{"from": "coordinator", "to": "backend", "count": 1, "direct": 1, "viaAll": 0}],
              "plan": {"goal": {"title": "Ship Swarm", "line": "Full board"}, "tasks": {"backend": "Build reader"}, "threads": [{"id": "t1", "title": "Core", "goal": "Done", "tasks": ["backend"]}]},
              "view": {"version": 2, "asOfSeq": 2, "headline": "On track", "phase": {"label": "Build", "index": 2, "total": 3}, "attention": [{"id": "a1", "kind": "blocked", "severity": "high", "title": "Quota", "why": "429", "refs": [{"seq": 2}]}], "workstreams": [{"id": "ws1", "title": "Runtime", "owners": ["backend"], "state": "active", "progress": {"done": 2, "total": 3}, "refs": [{"seq": 2}]}]},
              "narrator": {"name": "narrator", "conversationId": "n-1", "state": "watching", "stale": false, "lag": 0, "lastReadSeq": 2},
              "systemAttention": [{"id": "sys1", "kind": "quota", "member": "backend", "conversationId": "w-1", "text": "backend 触及配额上限", "detail": "429"}],
              "screenshots": [{"path": "/home/agent/.gemini/antigravity-cli/brain/coord-123/s1.png", "seq": 2, "caption": "UI done"}]
            }
            """.trimIndent(),
        )
        val snap = parseSwarmSnapshot(raw)
        assertNotNull(snap)
        val full = requireNotNull(snap).copy(etag = "same")
        assertTrue(full.sameWindowAs(full.copy()))
        assertFalse(full.sameWindowAs(full.copy(messagesOffset = full.messagesOffset + 1)))
        assertFalse(full.sameWindowAs(full.copy(messages = emptyList())))
        assertEquals("Architecture Swarm", snap.title)
        assertEquals(2, snap.summary.active)
        assertEquals(2, snap.members.size)
        assertEquals("quota", snap.members[1].failure?.kind)
        assertEquals(listOf(1), snap.messages[1].citations)
        assertEquals("Build", snap.view?.phaseLabel)
        assertEquals(2, snap.view?.phaseIndex)
        assertEquals(1, snap.systemAttention.size)
        assertEquals(1, snap.screenshots.size)

        val listed = parseSwarmListItems(
            JSONArray("""[{"swarmId":"coord-123","coordinatorId":"coord-123","title":"Architecture Swarm","memberCount":4,"liveWorkerCount":2,"updatedAtMs":1700000000000}]"""),
        )
        assertEquals(1, listed.size)
        assertEquals("Architecture Swarm", listed[0].title)
        assertEquals(2, listed[0].liveWorkerCount)
    }

    @Test
    fun toolCallMetaFormatsAllNativeSwarmTools() {
        val addMeta = describeToolCall("swarm", """{"action":"add","name":"auditor","n":3,"model":"Carbon"}""")
        assertEquals("多代理集群", addMeta.badge)
        assertTrue(addMeta.summary.contains("auditor × 3"))
        assertTrue(addMeta.summary.contains("Carbon"))

        val killMeta = describeToolCall("swarm", """{"action":"kill","name":"auditor-1"}""")
        assertEquals("结束 auditor-1", killMeta.summary)

        val chMeta = describeToolCall("swarm", """{"action":"channel","op":"create","channel":"backend"}""")
        assertEquals("频道创建 #backend", chMeta.summary)

        val postMeta = describeToolCall("post_message", """{"channel":"backend","text":"API schema ready"}""")
        assertEquals("集群看板发言", postMeta.badge)
        assertTrue(postMeta.summary.contains("#backend"))
        assertTrue(postMeta.summary.contains("API schema ready"))

        val readMeta = describeToolCall("read_board", """{"status":true}""")
        assertEquals("读取集群看板", readMeta.badge)
        assertEquals("查看成员状态表", readMeta.summary)

        val waitMeta = describeToolCall("swarm_wait", """{"since":12,"wake":"mentioned"}""")
        assertEquals("集群休眠等待", waitMeta.badge)
        assertTrue(waitMeta.summary.contains("#12"))
        assertTrue(waitMeta.summary.contains("@提及"))
    }

    @Test
    fun drawerAggregationTracksSwarmAddAndKillLifecycle() {
        val addWorker = TimelineItem.ToolCall(
            id = "tc-add",
            name = "swarm",
            input = """{"action":"add","name":"backend","workspace":"share","brief":"Implement reader"}""",
            result = """{"conversationId":"conv-backend-1"}""",
            status = ItemStatus.COMPLETED,
        )
        val statusCheck = TimelineItem.ToolCall(
            id = "tc-status",
            name = "swarm",
            input = """{"action":"status"}""",
            result = "ok",
            status = ItemStatus.COMPLETED,
        )
        val killWorker = TimelineItem.ToolCall(
            id = "tc-kill",
            name = "swarm",
            input = """{"action":"kill","name":"backend"}""",
            result = "killed",
            status = ItemStatus.COMPLETED,
        )

        assertTrue(isNativeSubagentToolCall(addWorker))
        assertFalse(isNativeSubagentToolCall(statusCheck))
        assertFalse(isNativeSubagentToolCall(killWorker))

        val whileRunning = aggregateNativeSubagents(
            items = listOf(addWorker, statusCheck),
            sessionRunning = true,
            engine = EngineKind.of("antigravity"),
        )
        assertEquals(1, whileRunning.size)
        assertEquals(NativeSubagentSource.ANTIGRAVITY, whileRunning[0].source)
        assertEquals(ItemStatus.RUNNING, whileRunning[0].status)
        assertEquals("backend", whileRunning[0].title)

        val afterKill = aggregateNativeSubagents(
            items = listOf(addWorker, statusCheck, killWorker),
            sessionRunning = true,
            engine = EngineKind.of("antigravity"),
        )
        assertEquals(1, afterKill.size)
        assertEquals(ItemStatus.COMPLETED, afterKill[0].status)
    }

    @Test
    fun slashCommandsAndGraphReplayComputation() {
        val agyCmds = builtInSlashCommands(EngineKind.of("antigravity"))
        val boardCmd = agyCmds.firstOrNull { it.name == "swarm-board" }
        assertNotNull(boardCmd)
        assertEquals("swarm-board", boardCmd!!.localAction)
        assertTrue(isSlashCommandAvailableWhileRunning(boardCmd))

        val snap = SwarmSnapshot(
            swarmId = "s1",
            coordinatorId = "s1",
            selfMember = "coordinator",
            title = "Test",
            head = 3,
            etag = "e1",
            summary = SwarmSummary(),
            channels = emptyList(),
            members = listOf(
                SwarmMember("coordinator", "coordinator", false, "s1", "", "inherit", "working", false, "any", 0, 0, 1, 1, 0, 1, "", "", null, listOf("*")),
                SwarmMember("a", "worker", false, "ca", "", "share", "working", false, "mentioned", 0, 0, 1, 2, 0, 1, "", "", null, listOf("main")),
                SwarmMember("b", "worker", false, "cb", "", "share", "waiting", false, "mentioned", 0, 0, 1, 3, 0, 1, "", "", null, listOf("main")),
                SwarmMember("narrator", "narrator", true, "cn", "", "inherit", "waiting", false, "any", 0, 0, 0, 0, 0, 1, "", "", null, listOf("*")),
            ),
            messages = listOf(
                SwarmMessage(1, "coordinator", "@a hi", "", 0, "main", null, listOf("a"), false, emptyList(), emptyList()),
                SwarmMessage(2, "a", "@all update", "", 0, "main", null, emptyList(), true, emptyList(), emptyList()),
                SwarmMessage(3, "b", "@a thanks", "", 0, "main", null, listOf("a"), false, emptyList(), emptyList()),
            ),
            messagesOffset = 0,
            totalChannelMessages = 3,
            edges = listOf(SwarmEdge("coordinator", "a", 1, 1, 0)),
            plan = null,
            view = null,
            narrator = null,
            systemAttention = emptyList(),
            screenshots = emptyList(),
        )

        val step1 = computeSwarmGraphEdges(snap, maxSeq = 1, expandAll = true)
        assertEquals(1, step1.size)
        assertEquals("coordinator", step1[0].from)
        assertEquals("a", step1[0].to)

        val directOnly = computeSwarmGraphEdges(snap, maxSeq = 3, expandAll = false)
        assertEquals(2, directOnly.size)
        assertTrue(directOnly.all { it.viaAll == 0 })

        val withAll = computeSwarmGraphEdges(snap, maxSeq = 3, expandAll = true)
        assertTrue(withAll.any { it.from == "a" && it.to == "b" && it.viaAll == 1 })
        assertTrue(withAll.none { it.from == "narrator" || it.to == "narrator" })
    }
}
