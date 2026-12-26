package com.galiais.agent

import com.galiais.agent.engine.*
import com.galiais.agent.ui.groupIntoTurnBlocks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolDetailsTest {
    @Test fun finalOnlyPythonCommandKeepsItsWorkspaceAndDoesNotBorrowOtherTurns() {
        val user = TimelineItem.UserMessage("u", "edit", turnId = "t")
        val reply = TimelineItem.AgentMessage("r", "done")
        val cmd = TimelineItem.CommandRun("python", "python3 fix.py", "/work/project", "", 0, ItemStatus.COMPLETED)
        val base = listOf<TimelineItem>(user, reply)
        val final = base.withFinalEdits(listOf(cmd), "t")
        assertEquals(listOf("u", "python", "r"), final.map { it.id })
        assertEquals(listOf("project"), completedShellProjects(final, listOf("other", "project")))
        assertEquals(base, base.withFinalEdits(listOf(cmd), "other"))
        val pending = listOf(user, cmd.copy(status = ItemStatus.RUNNING), reply)
        assertEquals(final, pending.withFinalEdits(listOf(cmd), "t"))
        assertEquals(final, final.withFinalEdits(listOf(cmd, cmd), "t"))
        val result = TimelineItem.ToolCall("exec", "functions.exec", "", "ok", ItemStatus.COMPLETED)
        assertEquals(emptyList<String>(), completedShellProjects(base.withFinalEdits(listOf(result), "t"), emptyList()))
        assertNull(completedShellProjects(listOf(result.copy(kind = "delegation")), emptyList()))
        assertNull(completedShellProjects(listOf(result.copy(kind = "automationSteer")), emptyList()))
    }

    @Test fun scriptAndNativeDiffUseOneCanonicalFileForTotals() {
        val user = TimelineItem.UserMessage("u", "edit", turnId = "t")
        val native = TimelineItem.FileEdit("a", listOf(FileDiff("/work/file.py", "update", "@@ -1 +1 @@\n-a\n+b\n")), ItemStatus.COMPLETED)
        val cmd = TimelineItem.CommandRun("python", "python3 fix.py", "/work", "", 0, ItemStatus.COMPLETED)
        val base = listOf<TimelineItem>(user, native, cmd)
        val step = FileDiff("file.py", "update", "@@ -1 +1,2 @@\n-b\n+c\n+d\n")
        val live = base.insertShellStepEdit(cmd.id, listOf(step), user.id, "/work")
        assertEquals("/work/file.py", (live.last() as TimelineItem.FileEdit).changes.single().path)
        val final = live.withTurnEdits(listOf(step.copy(diff = step.diff.replace("-b", "-a"), worktree = true)), user.id, "/work")
        val row = groupIntoTurnBlocks(final, emptyMap(), false).single().editedFiles.single()
        assertEquals(2, row.added)
        assertEquals(1, row.removed)
    }

    @Test fun nativeTurnSettlementKeepsDenialsDurationsAndUnconfirmedCodexPreviews() {
        val user = TimelineItem.UserMessage("q", "edit")
        val denied = TimelineItem.ToolCall("denied", "write", "{}", null, ItemStatus.DECLINED)
        val tool = denied.copy(id = "run", status = ItemStatus.RUNNING)
        val edit = TimelineItem.FileEdit("preview", listOf(FileDiff("a.kt", "update", "-a\n+b")), ItemStatus.RUNNING)
        val reply = TimelineItem.AgentMessage("answer", "done", streaming = true)
        for (engine in listOf(EngineKind.CODEX, EngineKind.CLAUDE)) {
            val state = ConversationState(
                summary = ConversationSummary(ConversationKey(engine, "s"), "demo", "", null, 0),
                items = listOf(user, denied, tool, edit, reply),
                activeTurnId = "t", running = true, turnStartedAt = 10L, focusText = "busy",
            )
            for (failure in listOf(true, false)) {
                val id = "t".takeIf { engine == EngineKind.CODEX }
                val settled = state.settleNativeTurn(null, failure, endedAt = 60, turnId = id)
                val expected = if (failure) ItemStatus.FAILED else ItemStatus.COMPLETED
                assertEquals(50L, settled.turnDurations[user.id])
                if (id != null) assertEquals(50L, settled.turnDurations[id])
                assertEquals(denied, settled.items[1])
                assertEquals(tool.copy(status = expected), settled.items[2])
                assertEquals(if (id == null) edit.copy(status = expected) else edit, settled.items[3])
                assertFalse((settled.items.last() as TimelineItem.AgentMessage).streaming)
                assertNull(settled.activeTurnId)
                assertFalse(settled.running)
                assertEquals(settled, settled.settleNativeTurn(null, failure, endedAt = 80, turnId = id))
            }
        }
    }

    @Test fun worktreeTotalSurvivesReplayWithoutCountingNativeRowsTwice() {
        val user = TimelineItem.UserMessage("u", "修改", turnId = "t")
        val native = FileDiff("/repo/a.kt", "update", "@@ -1 +1 @@\n-prior\n+native\n")
        val first = TimelineItem.FileEdit("first", listOf(native), ItemStatus.COMPLETED)
        val second = first.copy(id = "second", changes = listOf(native.copy(diff = "@@ -1 +1 @@\n-native\n+next\n")))
        val patch = FileDiff("a.kt", "update", "@@ -1 +1,2 @@\n-prior\n+last\n+extra\n", worktree = true)
        val history = listOf(user, first, second)
        val merged = history.withTurnEdits(listOf(patch), user.id, "/repo")
        val cached = merged.associateBy { it.id }
        for (items in listOf(merged, history.restoreTurnEdits(cached, "/repo"),
                merged.withTurnEdits(listOf(patch), user.id, "/repo"),
                merged.withTurnEdits(listOf(native), user.id, "/repo"))) {
            val block = groupIntoTurnBlocks(items, emptyMap(), false).single()
            assertEquals(listOf(first, second), block.traceItems)
            val summary = block.editedFiles.single()
            assertEquals(2 to 1, summary.added to summary.removed)
            assertEquals(patch.copy(path = native.path), summary.diffs.single())
        }
        val changed = listOf(user.copy(turnId = "other"))
        assertEquals(changed, changed.restoreTurnEdits(cached, "/repo"))
    }

    @Test fun codexFinalEditsMergeOnlyConfirmedItemsFromThisTurn() {
        val pending = TimelineItem.FileEdit("e", listOf(FileDiff("a.kt", "update", "-old\n+new")), ItemStatus.RUNNING)
        val denied = pending.copy(id = "denied", status = ItemStatus.DECLINED)
        val user = TimelineItem.UserMessage("u", "修改", turnId = "t")
        val answer = TimelineItem.AgentMessage("a", "完成", phase = "final_answer")
        val old = listOf(user, pending, denied, answer)
        val done = pending.copy(status = ItemStatus.COMPLETED)
        val extra = done.copy(id = "other", changes = listOf(FileDiff("b.kt", "add", "+ok")))
        val items = listOf(done.copy(changes = emptyList()), done.copy(id = "denied"), extra, extra, pending.copy(id = "running"))
        assertSame(old, old.withFinalEdits(items, "different"))
        val merged = old.withFinalEdits(items, "t")
        assertEquals(listOf(user, done, denied, extra, answer), merged)
        assertEquals(merged, merged.withFinalEdits(items, "t"))
    }

    @Test fun claudeResultWithoutStartNeedsUnambiguousEvidence() {
        val create = JSONObject("""{"tool_use_result":{"type":"create","filePath":"src/f.kt","content":"ok","originalFile":null}}""")
        val read = JSONObject("""{"toolUseResult":{"filePath":"file.kt","content":"example"}}""")
        fun recover(message: JSONObject, status: ItemStatus = ItemStatus.COMPLETED, single: Boolean = true) =
            missingClaudeEdit("tool", status, message, JSONObject(), single)
        assertNull(recover(read))
        assertNull(recover(create, ItemStatus.FAILED))
        assertNull(recover(create, single = false))
        val file = checkNotNull(recover(create)).changes.single()
        assertEquals("src/f.kt", file.path)
        assertEquals("add", file.kind)
        assertTrue(file.diff.contains("+ok"))
    }

    @Test fun onlySuccessfulShellPathsSelectSubprojects() {
        val projects = listOf("app", "app2", "项目 A", "other")
        val command = TimelineItem.CommandRun("cmd", "cd '项目 A' && python fix.py", "/workspace/app2", "other/", 0, ItemStatus.COMPLETED)
        val failed = command.copy(exitCode = 1)
        val tool = TimelineItem.ToolCall("tool", "functions.exec", """{"code":"write('app/f.kt')"}""", null, ItemStatus.COMPLETED)
        assertEquals(listOf("app2", "项目 A"), completedShellProjects(listOf(command), projects))
        assertNull(completedShellProjects(listOf(failed, tool.copy(status = ItemStatus.FAILED)), projects))
        assertEquals(listOf("app"), completedShellProjects(listOf(failed, tool), projects))
        assertNull(completedShellProjects(listOf(tool.copy(result = """{"isError":true}""")), projects))
        assertNull(completedShellProjects(listOf(tool.copy(result = """{"exitCode":1}""")), projects))
        assertTrue(completedShellProjects(listOf(command), emptyList())!!.isEmpty())
    }

    @Test fun toolPatchesNeedConfirmationAndRespectTheActualResult() {
        val patch = "*** Begin Patch\n*** Update File: a.kt\n@@\n-before\n+after\n*** Add File: b.kt\n+new\n*** End Patch"
        val call = TimelineItem.ToolCall("tool", "functions.apply_patch", jsonOf("input" to patch).toString(), null, ItemStatus.COMPLETED)
        val edit = call.confirmedEdit() as TimelineItem.FileEdit
        assertEquals(listOf("a.kt", "b.kt"), edit.changes.map { it.path })
        assertEquals(listOf(1 to 1, 1 to 0), groupIntoTurnBlocks(listOf(edit), emptyMap(), false).single().editedFiles.map { it.added to it.removed })
        for (unconfirmed in listOf(call.copy(input = patch.dropLast(2)), call.copy(status = ItemStatus.FAILED),
            call.copy(name = "read"), call.copy(status = ItemStatus.DECLINED), call.copy(status = ItemStatus.RUNNING),
            call.copy(result = """{"isError":true}"""), call.copy(input = jsonOf("input" to patch, "dryRun" to true).toString()))) {
            assertSame(unconfirmed, unconfirmed.confirmedEdit())
        }
        val large = jsonOf("path" to "old.kt", "oldText" to "x", "newText" to "y".repeat(5000))
        val mcp = call.copy(name = "mcp__galiais__galiais_file_edit", input = editToolInput("galiais_file_edit", large))
        assertEquals(5000, JSONObject(mcp.input).getString("newText").length)
        val diff = "@@ -1 +1 @@\n-old\n+new\n"
        val result = jsonOf("ok" to true, "data" to jsonOf("path" to "/repo/old.kt", "diff" to diff, "edited" to true))
        assertEquals(FileDiff("/repo/old.kt", "update", diff), (mcp.confirmedEdit(result.toString()) as TimelineItem.FileEdit).changes.single())
        assertSame(mcp, mcp.confirmedEdit("""{"edited":false,"unchanged":true}"""))
    }

    @Test fun traceKeepsOneExpandableRowPerFileAndPerOperation() {
        val user = TimelineItem.UserMessage("u", "更新")
        val a = FileDiff("src/a.kt", "update", "@@ -1 +1,2 @@\n-old\n+new\n+extra\n")
        val b = FileDiff("test/b.kt", "add", "@@ -0,0 +1 @@\n+test\n")
        val next = a.copy(diff = "@@ -2 +2 @@\n-extra\n+final\n")
        val batch = TimelineItem.FileEdit("batch", listOf(a, b, next), ItemStatus.COMPLETED)
        val marker = TimelineItem.CommandRun("check", "ls", null, "", 0, ItemStatus.COMPLETED)
        val again = batch.copy(id = "again", changes = listOf(next))
        val input = listOf(user, batch, marker, again)
        for (active in listOf(true, false)) {
            val block = groupIntoTurnBlocks(input, emptyMap(), active).single()
            val rows = block.traceItems.filterIsInstance<TimelineItem.FileEdit>()
            assertEquals(listOf(listOf(a, next), listOf(b), listOf(next)), rows.map { it.changes })
            assertEquals(marker, block.traceItems[2])
            assertEquals(4, block.traceItems.map { it.id }.distinct().size)
            assertEquals(listOf("src/a.kt", "test/b.kt"), block.editedFiles.map { it.path })
            assertEquals(listOf(4 to 3, 1 to 0), block.editedFiles.map { it.added to it.removed })
        }
        assertEquals(3, batch.changes.size)
    }

    @Test fun lateClaudeAnnouncementDoesNotReplaceConfirmedPatchWithInputEstimate() {
        val input = TimelineItem.FileEdit("edit", listOf(FileDiff("/repo/f", "update", "-old\n+new")), ItemStatus.RUNNING)
        val applied = input.copy(status = ItemStatus.COMPLETED, changes = listOf(FileDiff("/repo/f", "update", "-old\n-old\n+new\n+new")))
        assertEquals(applied, input.preserveToolDetails(applied, preserveStatus = true))
    }

    @Test fun reloadingHistoryKeepsLocalFileSummaryOnlyForTheSameTurn() {
        val user = TimelineItem.UserMessage("local", "修改", turnId = "t1")
        val reply = TimelineItem.AgentMessage("m", "完成")
        val file = FileDiff("a.txt", "update", "-a\n+b\n")
        val edit = TimelineItem.FileEdit("turn-diff-local", listOf(file), ItemStatus.COMPLETED)
        val key = ConversationKey(EngineKind.CODEX, "s")
        val state = ConversationState(ConversationSummary(key, "", "", "/repo", 0), listOf(user, edit, reply))
        val confirmed = user.copy(id = "confirmed")
        val merged = state.mergeHistoryItems(state, listOf(confirmed, reply))
        assertEquals(listOf(file), merged.filterIsInstance<TimelineItem.FileEdit>().flatMap { it.changes })
        assertEquals(reply, merged.last())
        val native = edit.copy(id = "native", changes = listOf(file.copy(path = "/repo/a.txt")))
        assertEquals(listOf(confirmed, native, reply), state.mergeHistoryItems(state, listOf(confirmed, native, reply)))
        val other = listOf(user.copy(id = "other", turnId = "t2"), reply.copy(id = "other-m"))
        assertEquals(other, state.mergeHistoryItems(state, other))
        assertTrue(state.mergeHistoryItems(state, emptyList()).isEmpty())
    }

    @Test fun codexDiffOnlyTurnAddsOneCardWithoutDuplicatingNativeChanges() {
        val raw = "diff --git a/a.txt b/a.txt\n@@ -1 +1 @@\n-a\n+b\n" +
            "diff --git a/子 目录/新.kt b/子 目录/新.kt\nnew file mode 100644\n@@ -0,0 +1 @@\n+new\n"
        val user = TimelineItem.UserMessage("user", "修改", turnId = "current")
        val reply = TimelineItem.AgentMessage("m", "完成", phase = "final_answer")
        val key = ConversationKey(EngineKind.CODEX, "s")
        val state = ConversationState(ConversationSummary(key, "", "", "/repo", 0), listOf(user, reply),
            running = true, activeTurnId = "current")
        assertSame(state, state.receiveCodexDiff("old", raw))
        val live = state.receiveCodexDiff("current", raw)
        assertEquals(raw, live.turnDiff)
        assertEquals(state.items, live.items)
        val ended = live.copy(running = false, activeTurnId = null).receiveCodexDiff("current", raw)
        val again = ended.receiveCodexDiff("current", raw)
        assertEquals(ended.items, again.items)
        assertEquals(reply, again.items.last())
        val block = groupIntoTurnBlocks(again.items, emptyMap(), false).single()
        assertEquals(listOf("a.txt", "子 目录/新.kt"), block.editedFiles.map { it.path })
        assertEquals(2, block.editedFiles.sumOf { it.added })
        assertEquals(1, block.editedFiles.sumOf { it.removed })
        val native = JSONObject("""{"changes":[{"path":"/repo/a.txt","kind":{"type":"update"},"diff":"-a\\n+b"}]}""").codexChanges()
        val edit = TimelineItem.FileEdit("file", native, ItemStatus.COMPLETED)
        val next = TimelineItem.UserMessage("next", "下一个")
        val mixed = listOf(user, edit, reply, next).withTurnEdits(splitMultiFileDiff(raw), user.id, "/repo")
        val turns = groupIntoTurnBlocks(mixed, emptyMap(), true)
        assertEquals(listOf("/repo/a.txt", "子 目录/新.kt"), turns.first().editedFiles.map { it.path })
        assertTrue(turns.last().editedFiles.isEmpty())
        val history = listOf(user, edit, reply).withTurnEdits(splitMultiFileDiff(raw), null, state.summary.cwd)
        assertEquals(turns.first().editedFiles, groupIntoTurnBlocks(history, emptyMap(), false).single().editedFiles)
        assertSame(mixed, mixed.withTurnEdits(splitMultiFileDiff(raw), "missing", "/repo"))
    }

    @Test fun codexRawCreatedAndDeletedContentsAndEmptyPreviewsHaveAccurateStats() {
        val changes = JSONObject("""{"changes":[{"path":"add","kind":"add","diff":"a\nb"},
            {"path":"del","kind":{"type":"delete"},"diff":"x"}]}""").codexChanges()
        val user = TimelineItem.UserMessage("u", "修改")
        val preview = TimelineItem.FileEdit("prior", listOf(FileDiff("/repo/add", "add", "")), ItemStatus.COMPLETED)
        val items = listOf(user, preview).withTurnEdits(changes, user.id, "/repo")
        val files = groupIntoTurnBlocks(items, emptyMap(), false).single().editedFiles
        assertEquals(listOf("/repo/add", "del"), files.map { it.path })
        assertEquals(2, files.first().added)
        assertEquals(1, files.last().removed)
        assertEquals(1, files.first().diffs.size)
    }

    @Test fun claudeStructuredPatchReportsAppliedHunksAndDoesNotBorrowOtherToolResults() {
        val raw = JSONObject("""{"tool_use_result":{"filePath":"/repo/file.kt","structuredPatch":[
            {"oldStart":3,"oldLines":1,"newStart":3,"newLines":2,"lines":["-a","+b","+c"]},
            {"oldStart":9,"oldLines":1,"newStart":10,"newLines":1,"lines":["-d","+e"]}]}}""")
        val edit = TimelineItem.FileEdit("e", emptyList(), ItemStatus.RUNNING)
        val result = edit.claudeResult(ItemStatus.COMPLETED, raw, JSONObject(), true)
        val files = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("u", "修改"), result), emptyMap(), false).single().editedFiles
        assertEquals("/repo/file.kt", files.single().path)
        assertEquals(3, files.single().added)
        assertEquals(2, files.single().removed)
        assertTrue(edit.claudeResult(ItemStatus.FAILED, raw, JSONObject(), true).changes.isEmpty())
        assertTrue(edit.claudeResult(ItemStatus.COMPLETED, raw, JSONObject(), false).changes.isEmpty())
        val write = JSONObject("""{"toolUseResult":{"filePath":"file.kt","originalFile":"old","content":"new"}}""")
        assertEquals("update", edit.claudeResult(ItemStatus.COMPLETED, write, JSONObject(), true).changes.single().kind)
    }

    @Test fun editedFilesOnlyCountConfirmedPathsAndKeepStatusOnlyCompletions() {
        val diff = FileDiff("a.txt", "update", "@@ -1 +1 @@\n-a\n+b\n")
        val pending = TimelineItem.FileEdit("e", listOf(diff), ItemStatus.RUNNING)
        val items = listOf(
            TimelineItem.UserMessage("u", "修改"),
            pending.copy(id = "no", status = ItemStatus.DECLINED),
            pending.copy(id = "failed", status = ItemStatus.FAILED),
            pending.copy(id = "not-acknowledged"),
            pending.copy(id = "blank", changes = listOf(diff.copy(path = "")), status = ItemStatus.COMPLETED),
            pending.copy(changes = emptyList(), status = ItemStatus.COMPLETED).preserveToolDetails(pending),
            TimelineItem.AgentMessage("m", "完成"),
        )
        val files = groupIntoTurnBlocks(items, emptyMap(), false).single().editedFiles
        assertEquals(listOf("a.txt"), files.map { it.path })
        assertEquals(listOf(diff), files.single().diffs)
    }

    @Test fun statusOnlyUpdatesKeepInputsOutputsAndToolNames() {
        val original = TimelineItem.ToolCall("t", "read_file", "{\"Path\":\"/workspace/sample.txt\"}", "File content", ItemStatus.RUNNING)
        val update = TimelineItem.ToolCall("t", "工具调用", "{}", null, ItemStatus.COMPLETED)
        assertEquals(original.copy(status = ItemStatus.COMPLETED), update.preserveToolDetails(original))
    }

    @Test fun repeatedClaudeAnnouncementsDoNotEraseCompletedResultsOrRestartTools() {
        val finished = TimelineItem.ToolCall("t", "Read", "{\"file_path\":\"sample.txt\"}", "File content", ItemStatus.COMPLETED)
        val announced = finished.copy(result = null, input = "{}", status = ItemStatus.RUNNING)
        assertEquals(finished, announced.preserveToolDetails(finished, preserveStatus = true))
        val command = TimelineItem.CommandRun("c", "cat sample.txt", "/workspace", "OUT", 0, ItemStatus.COMPLETED)
        assertEquals(command, command.copy(command = "", output = "", cwd = null, exitCode = null, status = ItemStatus.RUNNING)
            .preserveToolDetails(command, preserveStatus = true))
    }

    @Test fun structuredResultsKeepBothOutputStreamsAndErrors() {
        assertEquals("OUT\nstderr:\nERR", toolValueText(JSONObject().put("stdout", "OUT").put("stderr", "ERR")))
        assertTrue(toolValueText(JSONObject().put("error", JSONObject().put("message", "Access denied"))).contains("Access denied"))
        assertTrue(toolValueText(JSONObject().put("stdout", "").put("stderr", "").put("error", "Access denied")).contains("Access denied"))
        assertEquals("false", toolValueText(false))
    }

    @Test fun embeddedResourcesAndCodexContentItemsRemainReadable() {
        val content = JSONArray().put(JSONObject().put("type", "inputText").put("text", "CODEX_OUTPUT"))
            .put(JSONObject().put("type", "resource").put("resource", JSONObject().put("text", "RESOURCE_OUTPUT")))
        assertEquals("CODEX_OUTPUT\nRESOURCE_OUTPUT", toolOutputText(content))
        assertEquals("same", toolOutputText("same", JSONArray().put(JSONObject().put("type", "text").put("text", "same"))))
    }

    @Test fun stringEncodedAcpArgumentsCanBeClassifiedWithoutLosingTheOriginalText() {
        assertEquals("cat sample.txt", toolInputObject("{\"CommandLine\":\"cat sample.txt\"}")?.getString("CommandLine"))
        assertNull(toolInputObject("unstructured arguments"))
    }

    @Test fun piBashTerminalMetadataSuppliesCommandOutputCwdAndExitCode() {
        val update = JSONObject()
            .put("sessionUpdate", "tool_call_update")
            .put("title", "printf HELLO")
            .put("_meta", JSONObject()
                .put("terminal_info", JSONObject().put("terminal_id", "pi-bash").put("cwd", "/workspace"))
                .put("terminal_output", JSONObject().put("terminal_id", "pi-bash").put("data", "HELLO\n"))
                .put("terminal_exit", JSONObject().put("terminal_id", "pi-bash").put("exit_code", 0)))
        val blocks = JSONArray().put(JSONObject().put("type", "terminal").put("terminalId", "pi-bash")).objects()
        val terminal = acpTerminalEvent(update, blocks)
        assertEquals("HELLO\n", terminal.outputDelta)
        assertEquals(0, terminal.exitCode)
        assertEquals("/workspace", terminal.cwd)
        assertTrue(terminal.isTerminal)
        // A terminal content block only references the pty; it is not output text.
        assertEquals("", toolValueText(blocks.first()))
        assertEquals("printf HELLO", acpCommandTitle("printf HELLO", false))
        assertNull(acpCommandTitle("bash", false))
        assertNull(acpCommandTitle("printf HELLO", true))
    }

    @Test fun ompEvalEchoedScriptIsNotRenderedAsResult() {
        val code = "const files = await tools.demo.search();\nreturn files;"
        val input = JSONObject().put("language", "js").put("code", code)
        val echo = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js]\n$code"))
        val titledEcho = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js] Find retry\n$code"))
        val output = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "src/retry.ts\n"))
        val raw = JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "src/retry.ts\n")))
            .put("details", JSONObject().put("cells", JSONArray().put(JSONObject().put("language", "js").put("code", code))))
        assertEquals("src/retry.ts\n", toolOutputTextWithoutInputEcho(raw, JSONArray().put(echo).put(output), input))
        assertEquals("src/retry.ts\n", toolOutputTextWithoutInputEcho(raw, JSONArray().put(titledEcho).put(output),
            JSONObject().put("cells", JSONArray().put(JSONObject().put("language", "js").put("title", "Find retry").put("code", code)))))
        // Multiple eval cells are joined into one start block by OMP.
        val multiCellEcho = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", "[js]\nreturn 1\n[py]\nprint(2)"))
        assertEquals("1\n2", toolOutputTextWithoutInputEcho(
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "1\n2"))),
            JSONArray().put(multiCellEcho),
            JSONObject().put("cells", JSONArray()
                .put(JSONObject().put("language", "js").put("code", "return 1"))
                .put(JSONObject().put("language", "py").put("code", "print(2)"))),
        ))
        // A result block that merely repeats the output is not the script.
        val plainRaw = JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "done")))
        val done = JSONObject().put("type", "content").put("content", JSONObject().put("type", "text").put("text", "done"))
        assertEquals("done", toolOutputTextWithoutInputEcho(plainRaw, JSONArray().put(done), input))
        // OMP truncates long start text with an ellipsis.
        val longCode = "x".repeat(5000)
        val truncated = JSONObject().put("type", "content")
            .put("content", JSONObject().put("type", "text").put("text", longCode.take(3999) + "…"))
        assertEquals("ok", toolOutputTextWithoutInputEcho(
            JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ok"))),
            JSONArray().put(truncated),
            JSONObject().put("language", "js").put("code", longCode),
        ))
    }

    @Test fun multiCellEvalInputCountsAsScript() {
        assertTrue(hasToolScriptInput(JSONObject().put("cells", JSONArray()
            .put(JSONObject().put("language", "js").put("code", "return 1"))
            .put(JSONObject().put("language", "py").put("code", "print(2)")))))
        assertFalse(hasToolScriptInput(JSONObject().put("command", "ls -la")))
    }

    @Test fun codexThreadStatusIdleDuringResumeOrActiveTurnKeepsRunningUntilSettled() {
        // thread/resume during sendInternal must not clear running and discard ShellTurnEdits baseline.
        assertTrue(resolveCodexThreadStatusRunning("idle", currentRunning = true, activeTurnId = null, preparingSend = true))
        // idle arriving right before turn/completed must keep running until turn/completed settles.
        assertTrue(resolveCodexThreadStatusRunning("idle", currentRunning = true, activeTurnId = "turn-1", preparingSend = false))
        // notLoaded always detaches and stops.
        assertFalse(resolveCodexThreadStatusRunning("notLoaded", currentRunning = true, activeTurnId = "turn-1", preparingSend = true))
        // idle on an inactive thread clears running.
        assertFalse(resolveCodexThreadStatusRunning("idle", currentRunning = false, activeTurnId = null, preparingSend = false))
        assertFalse(resolveCodexThreadStatusRunning("idle", currentRunning = true, activeTurnId = null, preparingSend = false))
        assertTrue(resolveCodexThreadStatusRunning("active", currentRunning = false, activeTurnId = null, preparingSend = false))
    }

    @Test fun insertShellStepEditPlacesLiveFileRowsAfterCommandDedupesNativeAndRestoresOnReload() {
        val user = TimelineItem.UserMessage("u1", "修改代码", turnId = "t1")
        val cmd1 = TimelineItem.CommandRun("cmd1", "python3 fix.py", "file:///repo/PurrCat", "", 0, ItemStatus.COMPLETED)
        val cmd2 = TimelineItem.CommandRun("cmd2", "python3 add_test.py", "file:///repo/PurrCat", "", 0, ItemStatus.COMPLETED)
        val native = TimelineItem.FileEdit("native1", listOf(FileDiff("/repo/PurrCat/Native.kt", "update", "@@ -1 +1 @@\n-old\n+new\n")), ItemStatus.COMPLETED)
        val step1Diff = FileDiff("PurrCat/A.kt", "update", "@@ -1 +1,2 @@\n-a\n+b\n+c\n")
        val dupNative = FileDiff("PurrCat/Native.kt", "update", "@@ -1 +1 @@\n-old\n+new\n")
        val step2Diff = FileDiff("PurrCat/Test.kt", "add", "@@ -0,0 +1 @@\n+test\n")

        val base = listOf(user, native, cmd1, cmd2)
        val after1 = base.insertShellStepEdit("cmd1", listOf(step1Diff, dupNative), user.id, "/repo")
        val after2 = after1.insertShellStepEdit("cmd2", listOf(step2Diff), user.id, "/repo")
        // dupNative was skipped; shell-step-cmd1 appears right after cmd1; shell-step-cmd2 right after cmd2.
        assertEquals(listOf("u1", "native1", "cmd1", "shell-step-cmd1", "cmd2", "shell-step-cmd2"), after2.map { it.id })
        val step1Item = after2[3] as TimelineItem.FileEdit
        assertEquals(listOf(step1Diff), step1Item.changes)

        // When turn-end net diff arrives (worktree=true), trace keeps per-step rows without duplicating paths, while summary uses net diff.
        val netDiff = FileDiff("PurrCat/A.kt", "update", "@@ -1 +1,3 @@\n-a\n+b\n+c\n+d\n", worktree = true)
        val settled = after2.withTurnEdits(listOf(netDiff), user.id, "/repo")
        val block = groupIntoTurnBlocks(settled, emptyMap(), running = false).single()
        assertEquals(listOf("native1", "cmd1", "shell-step-cmd1", "cmd2", "shell-step-cmd2"), block.traceItems.map { it.id })
        val summaryA = block.editedFiles.single { it.path == "PurrCat/A.kt" }
        assertEquals(3 to 1, summaryA.added to summaryA.removed)

        // Reloading history from Codex (which only returns user + cmd1 + cmd2) restores shell-step rows and net summary!
        val cached = settled.associateBy { it.id }
        val reloaded = listOf(user, native, cmd1, cmd2).restoreTurnEdits(cached, "/repo")
        val reloadedBlock = groupIntoTurnBlocks(reloaded, emptyMap(), running = false).single()
        assertEquals(listOf("native1", "cmd1", "shell-step-cmd1", "cmd2", "shell-step-cmd2"), reloadedBlock.traceItems.map { it.id })
        assertEquals(3 to 1, reloadedBlock.editedFiles.single { it.path == "PurrCat/A.kt" }.let { it.added to it.removed })
    }

    @Test fun galiaisCtlFileEditAndCreateBecomeConfirmedFileEdits() {
        val editArgs = jsonOf("action" to "fileEdit", "params" to jsonOf("path" to "/repo/Main.kt", "oldText" to "a", "newText" to "b".repeat(4500)))
        val largeInput = editToolInput("galiais_ctl", editArgs)
        assertEquals(4500, JSONObject(largeInput).getJSONObject("params").getString("newText").length)
        val editCall = TimelineItem.ToolCall(
            id = "ctl-1", name = "galiais_ctl", input = largeInput,
            result = jsonOf("ok" to true, "data" to jsonOf("path" to "/repo/Main.kt", "diff" to "@@ -1 +1 @@\n-a\n+b\n", "edited" to true)).toString(),
            status = ItemStatus.COMPLETED,
        )
        val editItem = editCall.confirmedEdit() as TimelineItem.FileEdit
        assertEquals("/repo/Main.kt", editItem.changes.single().path)
        assertEquals("update", editItem.changes.single().kind)

        val createArgs = jsonOf("action" to "fileCreate", "params" to jsonOf("path" to "/repo/New.kt", "content" to "line1\nline2\n"))
        val createCall = TimelineItem.ToolCall(
            id = "ctl-2", name = "mcp__galiais__galiais_ctl", input = editToolInput("mcp__galiais__galiais_ctl", createArgs),
            result = jsonOf("ok" to true, "data" to jsonOf("path" to "/repo/New.kt", "created" to true)).toString(),
            status = ItemStatus.COMPLETED,
        )
        val createItem = createCall.confirmedEdit() as TimelineItem.FileEdit
        assertEquals("/repo/New.kt", createItem.changes.single().path)
        assertEquals("add", createItem.changes.single().kind)
        assertTrue(createItem.changes.single().diff.contains("+line1"))
    }

    @Test fun codexFileUriPathsFrontmatterAddsAndHeaderlessMultiDiffsParseAccurately() {
        val frontmatter = "---\ntitle: demo\n---\nhello\n"
        val changes = JSONObject().put("changes", JSONArray()
            .put(jsonOf("path" to "file:///repo/doc.md", "kind" to jsonOf("type" to "add"), "diff" to frontmatter))
            .put(jsonOf("path" to "file://localhost/repo/old.kt", "kind" to jsonOf("type" to "update", "move_path" to "file:///repo/new.kt"), "diff" to "@@ -1 +1 @@\n-x\n+y\n"))
        ).codexChanges()
        assertEquals("/repo/doc.md", changes[0].path)
        assertTrue(changes[0].diff.contains("+---") && changes[0].diff.contains("+hello"))
        assertEquals("/repo/old.kt", changes[1].path)

        val headerless = "--- a/src/A.kt\n+++ b/src/A.kt\n@@ -1 +1 @@\n-old\n+new\n" +
            "--- /dev/null\n+++ b/src/New.kt\n@@ -0,0 +1 @@\n+created\n"
        val split = splitMultiFileDiff(headerless)
        assertEquals(listOf("src/A.kt", "src/New.kt"), split.map { it.path })
        assertEquals(listOf("update", "add"), split.map { it.kind })
    }

    @Test fun claudeNotebookEditStagedAndLargeWriteUpdateResultsResolveAccurately() {
        val nbRaw = JSONObject("""{"tool_use_result":{"notebook_path":"/repo/nb.ipynb","edit_mode":"replace","old_source":"x = 1","new_source":"x = 2\ny = 3"}}""")
        val nbEdit = TimelineItem.FileEdit("nb", emptyList(), ItemStatus.RUNNING).claudeResult(ItemStatus.COMPLETED, nbRaw, JSONObject(), true)
        assertEquals("/repo/nb.ipynb", nbEdit.changes.single().path)
        assertEquals("update", nbEdit.changes.single().kind)
        assertTrue(nbEdit.changes.single().diff.contains("-x = 1") && nbEdit.changes.single().diff.contains("+y = 3"))

        val stagedRaw = JSONObject("""{"tool_use_result":{"filePath":"/repo/s.kt","staged":true,"structuredPatch":[{"oldStart":1,"oldLines":1,"newStart":1,"newLines":1,"lines":["-a","+b"]}]}}""")
        val stagedEdit = TimelineItem.FileEdit("st", listOf(FileDiff("/repo/s.kt", "update", "-a\n+b")), ItemStatus.RUNNING)
            .claudeResult(ItemStatus.COMPLETED, stagedRaw, JSONObject(), true)
        assertEquals("", stagedEdit.changes.single().diff)

        val largeWriteRaw = JSONObject("""{"tool_use_result":{"type":"update","filePath":"/repo/big.kt","originalFile":null,"structuredPatch":[]}}""")
        val largeWrite = TimelineItem.FileEdit("w", listOf(FileDiff("/repo/big.kt", "add", "+lots")), ItemStatus.RUNNING)
            .claudeResult(ItemStatus.COMPLETED, largeWriteRaw, JSONObject(), true)
        assertEquals("update", largeWrite.changes.single().kind)
    }
}
