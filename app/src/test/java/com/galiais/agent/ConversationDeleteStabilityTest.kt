package com.galiais.agent

import com.galiais.agent.engine.ConversationDeleteTombstoneTracker
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.FILTER_ALL
import com.galiais.agent.ui.buildConversationListProjection
import com.galiais.agent.ui.shouldAnimateConversationListPlacement
import com.galiais.agent.ui.shouldComputeConversationProjectionSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationDeleteStabilityTest {

    @Test
    fun tombstoneTrackerPreservesSnapshotDuringInFlightAndBlocksTrailingResurrection() {
        val tracker = ConversationDeleteTombstoneTracker(ttlMs = 15_000L)
        val key = ConversationKey(EngineKind.CLAUDE, "sess-claude-01")
        val prevState = ConversationState(
            summary = ConversationSummary(
                key = key,
                title = "修复布局抖动",
                preview = "done",
                cwd = "/home/agent/workspace/PurrCat",
                updatedAt = 1_000L,
            ),
        )

        assertFalse(tracker.isBlocked(key, nowMs = 1_000L))
        assertNull(tracker.snapshot(key))

        tracker.beginDelete(key, prevState, nowMs = 1_000L)
        assertTrue(tracker.isInFlight(key))
        assertTrue(tracker.isBlocked(key, nowMs = 1_050L))
        val snap = tracker.snapshot(key)
        assertNotNull(snap)
        assertEquals("/home/agent/workspace/PurrCat", snap?.summary?.cwd)

        // IPC 删除完成后释放快照与 inFlight，但在 15s 墓碑窗口内继续拦截迟到事件与并发刷新闪回
        tracker.finishDelete(key)
        assertFalse(tracker.isInFlight(key))
        assertNull(tracker.snapshot(key))
        assertTrue(tracker.isBlocked(key, nowMs = 5_000L))
        assertTrue(tracker.isBlocked(key, nowMs = 16_000L))
        assertFalse(tracker.isBlocked(key, nowMs = 16_001L))
    }

    @Test
    fun tombstoneTrackerSupportsRollbackAndExplicitClear() {
        val tracker = ConversationDeleteTombstoneTracker(ttlMs = 15_000L)
        val key = ConversationKey(EngineKind.CODEX, "thread-01")
        val prevState = ConversationState(ConversationSummary(key, "测试", "", "/tmp/proj", 100L))

        tracker.beginDelete(key, prevState, nowMs = 2_000L)
        assertTrue(tracker.isBlocked(key, nowMs = 2_010L))

        // 后端删除抛错且尚未落盘时，回滚立即放行状态恢复
        tracker.rollbackDelete(key)
        assertFalse(tracker.isInFlight(key))
        assertFalse(tracker.isBlocked(key, nowMs = 2_020L))
        assertNull(tracker.snapshot(key))

        // 归档后短期墓碑生效；取消归档或重建会话时 clear 立即解除拦截
        tracker.markTombstone(key, nowMs = 3_000L)
        assertTrue(tracker.isBlocked(key, nowMs = 3_500L))
        tracker.clear(key)
        assertFalse(tracker.isBlocked(key, nowMs = 3_501L))
    }

    @Test
    fun atomicProjectionAvoidsThresholdSourceFlipAndGroupsConsistently() {
        // 301 -> 300 条会话删除时始终走同步原子计算，不会在异步/同步状态源之间跳变
        assertTrue(shouldComputeConversationProjectionSync(itemCount = 301, query = ""))
        assertTrue(shouldComputeConversationProjectionSync(itemCount = 300, query = ""))
        assertTrue(shouldComputeConversationProjectionSync(itemCount = 301, query = "claude"))
        assertFalse(shouldComputeConversationProjectionSync(itemCount = 2_500, query = ""))
        assertFalse(shouldComputeConversationProjectionSync(itemCount = 800, query = "claude"))

        val summaries = (1..4).map { idx ->
            ConversationSummary(
                key = ConversationKey(EngineKind.CODEX, "id-$idx"),
                title = "会话 $idx",
                preview = "内容 $idx",
                cwd = if (idx <= 2) "/work/a" else "/work/b",
                updatedAt = idx * 100L,
            )
        }
        val before = buildConversationListProjection(
            scopedSummaries = summaries,
            filterKey = FILTER_ALL,
            query = "",
            pendingKeys = emptySet(),
            configuredProjects = listOf("/work/a", "/work/b"),
            activeFilterOrSearch = false,
            unassignedProjectKey = "__unassigned__",
        )
        assertEquals(4, before.filtered.size)
        assertEquals(2, before.projectGroups.size)
        assertEquals(2, before.projectGroups[0].second.size)

        val afterDelete = buildConversationListProjection(
            scopedSummaries = summaries.filterNot { it.key.id == "id-2" },
            filterKey = FILTER_ALL,
            query = "",
            pendingKeys = emptySet(),
            configuredProjects = listOf("/work/a", "/work/b"),
            activeFilterOrSearch = false,
            unassignedProjectKey = "__unassigned__",
        )
        assertEquals(3, afterDelete.filtered.size)
        assertEquals(listOf("id-1"), afterDelete.projectGroups[0].second.map { it.key.id })
        assertEquals(listOf("id-3", "id-4"), afterDelete.projectGroups[1].second.map { it.key.id })
    }

    @Test
    fun placementAnimationIsGatedToSteadyStateListMutations() {
        // 正常稳态删除/新增会话：启用平滑淡出与临界阻尼位移
        assertTrue(
            shouldAnimateConversationListPlacement(
                initialSyncDone = true,
                reducedMotion = false,
                query = "",
                filterChangedThisFrame = false,
            ),
        )
        // 冷启动未完成同步、无障碍减弱动效、正在输入搜索词、或切换筛选芯片当帧：全部禁用位移动效，杜绝整屏乱飞
        assertFalse(shouldAnimateConversationListPlacement(initialSyncDone = false, reducedMotion = false, query = "", filterChangedThisFrame = false))
        assertFalse(shouldAnimateConversationListPlacement(initialSyncDone = true, reducedMotion = true, query = "", filterChangedThisFrame = false))
        assertFalse(shouldAnimateConversationListPlacement(initialSyncDone = true, reducedMotion = false, query = "bug", filterChangedThisFrame = false))
        assertFalse(shouldAnimateConversationListPlacement(initialSyncDone = true, reducedMotion = false, query = "", filterChangedThisFrame = true))
    }
}
