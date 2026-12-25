package com.galiais.agent

import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.TurnFilesRevertResult
import com.galiais.agent.engine.formatTurnRevertNotice
import com.galiais.agent.ui.FileChangeSummary
import com.galiais.agent.ui.TurnBlock
import com.galiais.agent.ui.aggregateEditedFilesFromBlocks
import com.galiais.agent.ui.buildSelectedRevertSpecs
import com.galiais.agent.ui.isFullRevertSelection
import com.galiais.agent.ui.primaryDiffKind
import com.galiais.agent.ui.toRevertFileSpec
import com.galiais.agent.ui.turnFileRevertSummaryHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnFileRevertTest {
    private fun block(id: String, files: List<FileChangeSummary>): TurnBlock = TurnBlock(
        id = id,
        userMessage = null,
        traceItems = emptyList(),
        planItems = emptyList(),
        receipts = emptyList(),
        visualToolCalls = emptyList(),
        finalMessage = null,
        questionMessages = emptyList(),
        trailingNotices = emptyList(),
        editedFiles = files,
        durationMs = null,
        inProgress = false,
    )

    @Test
    fun aggregateEditedFilesMergesMultiTurnEditsInChronologicalOrder() {
        val d1 = FileDiff("src/App.kt", "update", "@@ -1 +1 @@\n-a\n+b\n")
        val d2 = FileDiff("src/App.kt", "update", "@@ -1 +1 @@\n-b\n+c\n")
        val dNew1 = FileDiff("src/New.kt", "add", "@@ -0,0 +1 @@\n+hello\n")
        val dNew2 = FileDiff("src/New.kt", "update", "@@ -1 +1 @@\n-hello\n+world\n")
        val dEarlier = FileDiff("src/Earlier.kt", "update", "@@ -1 +1 @@\n-x\n+y\n")

        val blocks = listOf(
            block("t0", listOf(FileChangeSummary("src/Earlier.kt", 1, 1, listOf(dEarlier)))),
            block(
                "t1",
                listOf(
                    FileChangeSummary("src/App.kt", 2, 1, listOf(d1)),
                    FileChangeSummary("src/New.kt", 1, 0, listOf(dNew1)),
                ),
            ),
            block(
                "t2",
                listOf(
                    FileChangeSummary("src/App.kt", 3, 2, listOf(d2)),
                    FileChangeSummary("src/New.kt", 1, 1, listOf(dNew2)),
                ),
            ),
        )

        val aggregated = aggregateEditedFilesFromBlocks(blocks, fromIndex = 1)
        assertEquals(2, aggregated.size)

        val appFile = aggregated[0]
        assertEquals("src/App.kt", appFile.path)
        assertEquals(5, appFile.added)
        assertEquals(3, appFile.removed)
        assertEquals(listOf(d1, d2), appFile.diffs)
        assertEquals("update", appFile.primaryDiffKind())

        val newFile = aggregated[1]
        assertEquals("src/New.kt", newFile.path)
        assertEquals(2, newFile.added)
        assertEquals(1, newFile.removed)
        assertEquals(listOf(dNew1, dNew2), newFile.diffs)
        assertEquals("add", newFile.primaryDiffKind())
        assertEquals("add", newFile.toRevertFileSpec().kind)
    }

    @Test
    fun buildSelectedRevertSpecsHonorsOptInAndPartialSelection() {
        val f1 = FileChangeSummary("a.kt", 1, 0, listOf(FileDiff("a.kt", "add", "")))
        val f2 = FileChangeSummary("b.kt", 2, 1, listOf(FileDiff("b.kt", "update", "")))
        val files = listOf(f1, f2)

        assertTrue(buildSelectedRevertSpecs(files, enabled = false, selectedPaths = setOf("a.kt", "b.kt")).isEmpty())
        assertTrue(buildSelectedRevertSpecs(files, enabled = true, selectedPaths = emptySet()).isEmpty())

        val partial = buildSelectedRevertSpecs(files, enabled = true, selectedPaths = setOf("b.kt"))
        assertEquals(listOf("b.kt"), partial.map { it.path })
        assertFalse(isFullRevertSelection(files, setOf("b.kt")))

        val full = buildSelectedRevertSpecs(files, enabled = true, selectedPaths = setOf("a.kt", "b.kt"))
        assertEquals(listOf("a.kt", "b.kt"), full.map { it.path })
        assertTrue(isFullRevertSelection(files, setOf("a.kt", "b.kt")))
    }

    @Test
    fun formatTurnRevertNoticeCoversAllOutcomes() {
        assertEquals(
            "会话已回退到此轮前，本地文件未改动",
            formatTurnRevertNotice(0, false, false, null),
        )
        assertEquals(
            "会话与工作区文件已回退到此轮前",
            formatTurnRevertNotice(0, false, true, null),
        )
        assertEquals(
            "会话已回退到此轮前，已撤回 2 个编辑文件",
            formatTurnRevertNotice(0, false, false, TurnFilesRevertResult(2, 0, 2)),
        )
        assertEquals(
            "会话已回退到此轮前；已撤回 1/2 个文件（1 个未还原：conflict.kt）",
            formatTurnRevertNotice(0, false, false, TurnFilesRevertResult(1, 1, 2, listOf("conflict.kt"))),
        )
        assertEquals(
            "会话已回退到此轮前；2 个文件未能自动还原（a.kt、b.kt）",
            formatTurnRevertNotice(0, false, false, TurnFilesRevertResult(0, 2, 2, listOf("a.kt", "b.kt", "c.kt"))),
        )
    }

    @Test
    fun turnFileRevertSummaryHintReflectsSelectionState() {
        assertEquals(
            "本地工作区文件不会还原。",
            turnFileRevertSummaryHint(true, enabled = false, allowPerFileSelection = true, selectedCount = 2, forEditResend = false),
        )
        assertEquals(
            "已勾选同时撤回 3 个编辑文件。",
            turnFileRevertSummaryHint(true, enabled = true, allowPerFileSelection = true, selectedCount = 3, forEditResend = false),
        )
        assertEquals(
            "未勾选需要撤回的文件，本地工作区文件不会被修改。",
            turnFileRevertSummaryHint(true, enabled = true, allowPerFileSelection = true, selectedCount = 0, forEditResend = true),
        )
        assertEquals(
            "已勾选同时通过远端检查点恢复此轮之后修改的文件。",
            turnFileRevertSummaryHint(true, enabled = true, allowPerFileSelection = false, selectedCount = 0, forEditResend = false),
        )
    }
}
