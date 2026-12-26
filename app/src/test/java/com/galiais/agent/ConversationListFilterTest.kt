package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.ConversationSummary
import org.json.JSONObject
import com.galiais.agent.engine.preserveUserImages
import com.galiais.agent.engine.codexParentThreadId
import com.galiais.agent.engine.codexSpawnedThreadIds
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ConversationFilterChip
import com.galiais.agent.ui.collaborationActions
import com.galiais.agent.ui.FILTER_ACTIVE
import com.galiais.agent.ui.FILTER_ALL
import com.galiais.agent.ui.buildConversationFilterChips
import com.galiais.agent.ui.engineFilterKey
import com.galiais.agent.ui.ensureSelectedFilterChip
import com.galiais.agent.ui.filterConversations
import com.galiais.agent.ui.groupConversationsByProject
import com.galiais.agent.ui.shouldShowConversationFilterBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationListFilterTest {
    @Test fun onlyNativeSpawnAndStartIdentifyDirectCodexChildren() {
        val spawn = JSONObject("""{"type":"collabAgentToolCall","tool":"spawnAgent","status":"completed",
            "senderThreadId":"root","receiverThreadIds":["child","child","root","",null],
            "agentsStates":{"foreign":{"status":"running"}}}""")
        assertEquals(listOf("child"), spawn.codexSpawnedThreadIds("root"))
        assertTrue(spawn.codexSpawnedThreadIds("foreign").isEmpty())
        assertTrue(JSONObject(spawn.toString()).put("status", "failed").codexSpawnedThreadIds("root").isEmpty())
        for (tool in listOf("wait", "sendMessage", "followupTask", "listAgents", "resumeAgent")) {
            assertTrue(spawn.put("tool", tool).codexSpawnedThreadIds("root").isEmpty())
        }
        val start = JSONObject("""{"type":"subAgentActivity","kind":"started","agentThreadId":"child","agentPath":"/worker"}""")
        assertEquals(listOf("child"), start.codexSpawnedThreadIds("root"))
        assertTrue(start.codexSpawnedThreadIds("child").isEmpty())
        assertTrue(start.put("kind", "interacted").codexSpawnedThreadIds("root").isEmpty())
        assertTrue(JSONObject("""{"type":"subAgentActivity","kind":"started","agentPath":"/worker"}""")
            .codexSpawnedThreadIds("root").isEmpty())
    }

    @Test fun collaborationMenuOnlyOffersRunnableActions() {
        fun actions(ready: Boolean, bots: Boolean, agents: Int) = collaborationActions(ready, bots, agents).map { it.title }
        assertEquals(listOf("Bot 中心"), actions(false, true, 2))
        assertTrue(actions(false, false, 0).isEmpty())
        assertEquals(listOf("Super-Agent 编排看板"), actions(true, false, 1))
        assertEquals(listOf("Bot 中心", "Super-Agent 编排看板"), actions(true, true, 1))
        assertEquals(listOf("多个 Agent 对比", "Bot 中心", "Super-Agent 编排看板"), actions(true, true, 2))
    }

    @Test
    fun nativeCodexChildrenStayOutOfInboxCountsAndProjectsButRemainSearchable() {
        val root = summary("parent")
        val worker = summary("worker", running = true, cwd = "/worker").copy(
            parent = root.key, parentKind = ConversationParentKind.SUBAGENT,
        )
        val fork = summary("fork").copy(parent = root.key, parentKind = ConversationParentKind.FORK)
        val delegated = summary("delegation").copy(parent = root.key, parentKind = ConversationParentKind.DELEGATION)
        val sessions = listOf(root, worker, fork, delegated)
        val visible = listOf(root, fork, delegated)
        assertEquals(visible, filterConversations(sessions, FILTER_ALL, "", emptySet()))
        assertEquals(visible, filterConversations(sessions, engineFilterKey("codex"), "  ", emptySet()))
        assertEquals(emptyList<ConversationSummary>(), filterConversations(sessions, FILTER_ACTIVE, "", emptySet()))
        assertEquals(listOf(ConversationFilterChip(FILTER_ALL, "全部", 3)), buildConversationFilterChips(sessions, emptySet()))
        assertEquals(listOf(worker), filterConversations(sessions, FILTER_ALL, "worker", emptySet()))
        assertEquals(listOf(worker), filterConversations(sessions, FILTER_ACTIVE, "", setOf(worker.key)))
        assertEquals(4, buildConversationFilterChips(sessions, setOf(worker.key)).first().count)
        assertEquals(listOf("/workspace"), com.galiais.agent.ui.buildConversationListProjection(
            sessions, FILTER_ALL, "", emptySet(), emptyList(), false, UNASSIGNED,
        ).projectGroups.map { it.first })
    }

    @Test
    fun codexSpawnMetadataRecognizesClonesWithoutConfusingCopiesOrOtherAgents() {
        val nested = JSONObject("""{"id":"child","source":{"subAgent":{"thread_spawn":{"parent_thread_id":"parent","depth":1}}}}""")
        assertEquals("parent", nested.codexParentThreadId())
        assertEquals("direct", nested.put("parentThreadId", "direct").codexParentThreadId())
        assertEquals(null, JSONObject("""{"id":"child","forkedFromId":"parent"}""").codexParentThreadId())
        assertEquals(null, JSONObject("""{"id":"child","parentThreadId":"child"}""").codexParentThreadId())
        val clone = EngineKind("cx_example", "Codex clone")
        val child = summary("child", clone).copy(parent = ConversationKey(clone, "parent"), parentKind = ConversationParentKind.SUBAGENT)
        val other = summary("child", EngineKind.CLAUDE).copy(
            parent = ConversationKey(EngineKind.CLAUDE, "parent"), parentKind = ConversationParentKind.SUBAGENT,
        )
        assertEquals(listOf(other), filterConversations(listOf(child, other), FILTER_ALL, "", emptySet()))
        for (invalid in listOf(null, child.key, ConversationKey(clone, " "), ConversationKey(EngineKind.CODEX, "parent"))) {
            val orphan = child.copy(parent = invalid)
            assertEquals(listOf(orphan), filterConversations(listOf(orphan), FILTER_ALL, "", emptySet()))
        }
        assertEquals(listOf(child), filterConversations(listOf(child), FILTER_ALL, "", emptySet(), historyResults = true))
    }

    @Test
    fun panelHidesCodexWorkersButKeepsApprovalAndExplicitDetail() {
        val worker = summary("worker").copy(parent = summary("parent").key, parentKind = ConversationParentKind.SUBAGENT)
        val sessions = listOf(worker.copy(running = true))
        assertTrue(filterConversations(sessions, FILTER_ALL, "", emptySet()).isEmpty())
        assertEquals(sessions, filterConversations(sessions, FILTER_ACTIVE, "", setOf(worker.key)))
        assertEquals(worker.title, filterConversations(sessions, FILTER_ALL, "worker", emptySet()).single().title)
    }

    @Test
    fun emptyWorkspaceAlwaysHasOnlyAllChip() {
        assertEquals(
            listOf(ConversationFilterChip(FILTER_ALL, "全部", 0)),
            buildConversationFilterChips(emptyList(), setOf(ConversationKey(EngineKind.CODEX, "missing"))),
        )
    }

    @Test
    fun singleIdleEngineHidesRedundantEngineAndActiveChips() {
        val sessions = listOf(summary("one"), summary("two"), summary("three"))

        assertEquals(
            listOf(ConversationFilterChip(FILTER_ALL, "全部", 3)),
            buildConversationFilterChips(sessions, setOf(ConversationKey(EngineKind.CODEX, "missing"))),
        )
    }

    @Test
    fun allFilterShowsBarOnlyForAtLeastThreeSessionsWithOtherChips() {
        val sessions = listOf(summary("codex-one"), summary("codex-two"), summary("claude", EngineKind.CLAUDE))
        val chips = buildConversationFilterChips(sessions, emptySet())

        assertTrue(shouldShowConversationFilterBar(3, chips, FILTER_ALL))
        assertFalse(shouldShowConversationFilterBar(2, chips, FILTER_ALL))
        assertFalse(shouldShowConversationFilterBar(3, chips.take(1), FILTER_ALL))
        assertFalse(shouldShowConversationFilterBar(0, buildConversationFilterChips(emptyList(), emptySet()), FILTER_ALL))
    }

    @Test
    fun selectedEngineKeepsBarAndAllResetWhenDeletionLeavesTwoSessions() {
        val codex = summary("codex-one")
        val deleted = summary("codex-two")
        val claude = summary("claude", EngineKind.CLAUDE)
        val sessions = listOf(codex, deleted, claude)
        val selected = engineFilterKey("codex")
        val before = buildConversationFilterChips(sessions, emptySet(), selected)

        assertTrue(shouldShowConversationFilterBar(3, before, selected))
        val remaining = sessions.filterNot { it.key == deleted.key }
        val after = ensureSelectedFilterChip(buildConversationFilterChips(remaining, emptySet(), selected), selected)

        assertTrue(shouldShowConversationFilterBar(2, after, selected))
        assertEquals(ConversationFilterChip(FILTER_ALL, "全部", 2), after.first())
        assertEquals(ConversationFilterChip(selected, "Codex", 1), after.single { it.key == selected })
        assertEquals(listOf(codex), filterConversations(remaining, selected, "", emptySet()))
        assertEquals(remaining, filterConversations(remaining, after.first().key, "", emptySet()))
    }

    @Test
    fun deletedSelectedEngineKeepsZeroCountChipNextToAllReset() {
        val codex = summary("codex-one")
        val otherCodex = summary("codex-two")
        val deleted = summary("claude", EngineKind.CLAUDE)
        val sessions = listOf(codex, otherCodex, deleted)
        val selected = engineFilterKey("claude")

        assertEquals(1, buildConversationFilterChips(sessions, emptySet(), selected).single { it.key == selected }.count)
        val remaining = sessions.filterNot { it.key == deleted.key }
        val baseChips = buildConversationFilterChips(remaining, emptySet(), selected)
        assertFalse(baseChips.any { it.key == selected })
        val chips = ensureSelectedFilterChip(baseChips, selected)

        assertEquals(
            listOf(
                ConversationFilterChip(FILTER_ALL, "全部", 2),
                ConversationFilterChip(selected, "Claude Code", 0),
            ),
            chips,
        )
        assertTrue(shouldShowConversationFilterBar(2, chips, selected))
        assertTrue(filterConversations(remaining, selected, "", emptySet()).isEmpty())
        assertEquals(remaining, filterConversations(remaining, chips.first().key, "", emptySet()))
        assertFalse(shouldShowConversationFilterBar(2, buildConversationFilterChips(remaining, emptySet()), FILTER_ALL))
    }

    @Test
    fun selectedActiveChipRemainsAfterLastRunningTaskOrApprovalFinishes() {
        val idle = summary("idle")
        val running = summary("running", running = true)
        val pending = summary("pending", EngineKind.CLAUDE)
        val cases = listOf(
            listOf(running, idle) to emptySet<ConversationKey>(),
            listOf(pending, idle) to setOf(pending.key),
        )

        cases.forEach { (sessions, pendingKeys) ->
            val before = buildConversationFilterChips(sessions, pendingKeys, FILTER_ACTIVE)
            assertEquals(1, before.single { it.key == FILTER_ACTIVE }.count)
            val finished = sessions.map { it.copy(running = false) }
            val baseChips = buildConversationFilterChips(finished, emptySet(), FILTER_ACTIVE)
            assertFalse(baseChips.any { it.key == FILTER_ACTIVE })
            val chips = ensureSelectedFilterChip(baseChips, FILTER_ACTIVE)

            assertEquals(ConversationFilterChip(FILTER_ALL, "全部", 2), chips.first())
            assertEquals(ConversationFilterChip(FILTER_ACTIVE, "进行中", 0), chips[1])
            assertTrue(shouldShowConversationFilterBar(2, chips, FILTER_ACTIVE))
            assertTrue(filterConversations(finished, FILTER_ACTIVE, "", emptySet()).isEmpty())
            assertEquals(finished, filterConversations(finished, chips.first().key, "", emptySet()))
        }
    }

    @Test
    fun selectedEngineKeepsItsCountWhenOnlyOneIdleEngineRemains() {
        val sessions = listOf(summary("one"), summary("two"))
        val selected = engineFilterKey("codex")
        val chips = ensureSelectedFilterChip(buildConversationFilterChips(sessions, emptySet(), selected), selected)

        assertEquals(
            listOf(
                ConversationFilterChip(FILTER_ALL, "全部", 2),
                ConversationFilterChip(selected, "Codex", 2),
            ),
            chips,
        )
        assertTrue(shouldShowConversationFilterBar(2, chips, selected))
    }

    @Test
    fun selectedFilterRetainsResetEvenWhenWorkspaceBecomesEmpty() {
        val baseChips = buildConversationFilterChips(emptyList(), emptySet())

        listOf(FILTER_ACTIVE, engineFilterKey("claude"), engineFilterKey("vendor:agent/preview")).forEach { selected ->
            val chips = ensureSelectedFilterChip(baseChips, selected)

            assertTrue(shouldShowConversationFilterBar(0, chips, selected))
            assertEquals(ConversationFilterChip(FILTER_ALL, "全部", 0), chips.first())
            assertEquals(listOf(FILTER_ALL, selected), chips.map { it.key })
            assertEquals(0, chips[1].count)
            assertFalse(chips[1].emphasizeWarning)
        }
    }

    @Test
    fun existingSelectedChipKeepsLabelCountAndWarningWithoutDuplicates() {
        val custom = EngineKind("vendor:agent/preview", "Custom Agent")
        val pending = summary("pending", custom)
        val chips = buildConversationFilterChips(listOf(pending), setOf(pending.key))

        listOf(FILTER_ALL, FILTER_ACTIVE, engineFilterKey(custom.id)).forEach { selected ->
            assertSame(chips, ensureSelectedFilterChip(chips, selected))
        }
        assertTrue(chips.single { it.key == FILTER_ACTIVE }.emphasizeWarning)
    }

    @Test
    fun singleRunningEngineShowsActiveAndEngineChipsWithoutWarning() {
        val sessions = listOf(summary("running", running = true), summary("idle"))

        assertEquals(
            listOf(
                ConversationFilterChip(FILTER_ALL, "全部", 2),
                ConversationFilterChip(FILTER_ACTIVE, "进行中", 1),
                ConversationFilterChip(engineFilterKey("codex"), "Codex", 2),
            ),
            buildConversationFilterChips(sessions, emptySet()),
        )
    }

    @Test
    fun pendingApprovalAloneMakesConversationActiveAndEmphasizesWarning() {
        val pending = summary("pending", engine = EngineKind.CLAUDE)

        assertEquals(
            listOf(
                ConversationFilterChip(FILTER_ALL, "全部", 1),
                ConversationFilterChip(FILTER_ACTIVE, "进行中", 1, emphasizeWarning = true),
                ConversationFilterChip(engineFilterKey("claude"), "Claude Code", 1),
            ),
            buildConversationFilterChips(listOf(pending, pending.copy(title = "Duplicate")), setOf(pending.key)),
        )
    }

    @Test
    fun activeCountIncludesRunningOrPendingWithoutDoubleCounting() {
        val running = summary("running", running = true)
        val pending = summary("pending", engine = EngineKind.CLAUDE)
        val both = summary("both", running = true)
        val sessions = listOf(running, pending, both, summary("idle"), both.copy(title = "Duplicate"))
        val pendingKeys = setOf(pending.key, both.key, ConversationKey(EngineKind.CODEX, "missing"))

        val chips = buildConversationFilterChips(sessions, pendingKeys)

        assertEquals(ConversationFilterChip(FILTER_ALL, "全部", 4), chips.first())
        assertEquals(ConversationFilterChip(FILTER_ACTIVE, "进行中", 3, emphasizeWarning = true), chips[1])
        assertEquals(3, chips.single { it.key == engineFilterKey("codex") }.count)
        assertEquals(listOf(running, pending, both), filterConversations(sessions, FILTER_ACTIVE, "", pendingKeys))
    }

    @Test
    fun unrelatedPendingRequestsDoNotEmphasizeRunningChip() {
        val running = summary("running", running = true)
        val chips = buildConversationFilterChips(
            listOf(running),
            setOf(ConversationKey(EngineKind.CLAUDE, running.key.id)),
        )

        assertFalse(chips.single { it.key == FILTER_ACTIVE }.emphasizeWarning)
    }

    @Test
    fun engineChipsPutBuiltinsFirstThenSortCustomLabelsIgnoringCase() {
        val alpha = EngineKind("z-custom", "alpha Agent")
        val beta = EngineKind("a-custom", "Beta Agent")
        val zeta = EngineKind("m-custom", "zeta Agent")
        val antigravity = EngineKind("antigravity", "Antigravity")
        val sessions = listOf(
            summary("zeta", engine = zeta),
            summary("agy", engine = antigravity),
            summary("claude", engine = EngineKind.CLAUDE),
            summary("beta", engine = beta),
            summary("codex-one"),
            summary("alpha", engine = alpha),
            summary("codex-two"),
        )

        assertEquals(
            listOf(
                ConversationFilterChip(FILTER_ALL, "全部", 7),
                ConversationFilterChip(engineFilterKey("codex"), "Codex", 2),
                ConversationFilterChip(engineFilterKey("claude"), "Claude Code", 1),
                ConversationFilterChip(engineFilterKey("antigravity"), "Antigravity", 1),
                ConversationFilterChip(engineFilterKey(alpha.id), alpha.label, 1),
                ConversationFilterChip(engineFilterKey(beta.id), beta.label, 1),
                ConversationFilterChip(engineFilterKey(zeta.id), zeta.label, 1),
            ),
            buildConversationFilterChips(sessions, emptySet()),
        )
    }

    @Test
    fun distinctEngineIdsWithSameLabelStaySeparateAndHaveStableOrder() {
        val first = EngineKind("custom-a", "Shared label")
        val second = EngineKind("custom-b", "Shared label")
        val sessions = listOf(summary("same-id", second), summary("same-id", first))

        assertEquals(
            listOf(FILTER_ALL, engineFilterKey(first.id), engineFilterKey(second.id)),
            buildConversationFilterChips(sessions, emptySet()).map { it.key },
        )
        assertEquals(listOf(sessions[1]), filterConversations(sessions, engineFilterKey(first.id), "", emptySet()))
    }

    @Test
    fun duplicateRoutesKeepFirstSnapshotBeforeCountingFilteringOrSearching() {
        val first = summary("same-id", title = "Original title")
        val duplicate = first.copy(title = "Duplicate title", running = true, cwd = "/duplicate")
        val otherEngine = summary("same-id", engine = EngineKind.CLAUDE)
        val sessions = listOf(first, duplicate, otherEngine, otherEngine.copy(preview = "Duplicate"))

        val chips = buildConversationFilterChips(sessions, emptySet())
        assertEquals(listOf(2, 1, 1), chips.map { it.count })
        assertFalse(chips.any { it.key == FILTER_ACTIVE })
        val filtered = filterConversations(sessions, FILTER_ALL, "", emptySet())
        assertEquals(listOf(first, otherEngine), filtered)
        assertSame(first, filtered[0])
        assertSame(otherEngine, filtered[1])
        assertTrue(filterConversations(sessions, FILTER_ACTIVE, "", emptySet()).isEmpty())
        assertTrue(filterConversations(sessions, FILTER_ALL, "duplicate", emptySet()).isEmpty())
    }

    @Test
    fun duplicateRoutesDoNotCreateExtraEngineChipsWhenLabelsChange() {
        val first = summary("same-id")
        val renamedEngine = first.copy(key = ConversationKey(EngineKind("codex", "Renamed Codex"), first.key.id))

        assertEquals(
            listOf(ConversationFilterChip(FILTER_ALL, "全部", 1)),
            buildConversationFilterChips(listOf(first, renamedEngine), emptySet()),
        )
    }

    @Test
    fun combinedEngineAndQueryMatchesEverySearchableFieldIgnoringCase() {
        val engine = EngineKind("custom-search", "Search Agent")
        val base = summary("target", engine = engine)
        val cases = listOf(
            "title" to base.copy(title = "Fix Needle handling"),
            "preview" to base.copy(preview = "Found a NeEdLe in history"),
            "cwd" to base.copy(cwd = "/workspace/NEEDLE/project"),
            "tag" to base.copy(tag = "release-Needle"),
            "gitBranch" to base.copy(gitBranch = "feature/needLE"),
            "engine label" to base.copy(key = ConversationKey(engine.copy(label = "Needle Agent"), base.key.id)),
        )
        val wrongEngine = summary("other-engine", title = "Needle", running = true)
        val noMatch = summary("no-match", engine = engine)

        cases.forEach { (field, matching) ->
            assertEquals(
                "Combined filter must match $field and exclude other engines",
                listOf(matching),
                filterConversations(
                    listOf(wrongEngine, noMatch, matching, matching.copy(title = "Duplicate")),
                    engineFilterKey(engine.id),
                    "  nEeDlE  ",
                    emptySet(),
                ),
            )
        }
    }

    @Test
    fun activeFilterAndQueryMustBothMatch() {
        val running = summary("running", title = "Release fix", running = true)
        val pending = summary("pending", preview = "RELEASE notes")
        val idle = summary("idle", title = "Release task")
        val differentQuery = summary("other", title = "Other task", running = true)

        assertEquals(
            listOf(running, pending),
            filterConversations(listOf(running, pending, idle, differentQuery), FILTER_ACTIVE, "release", setOf(pending.key)),
        )
    }

    @Test
    fun unknownFilterFallsBackToAllAndStillAppliesQueryAndDeduplication() {
        val codex = summary("codex", title = "Match this")
        val claude = summary("claude", engine = EngineKind.CLAUDE, preview = "MATCH this too")
        val sessions = listOf(codex, summary("unrelated"), claude, codex.copy(title = "Duplicate"))

        assertEquals(listOf(codex, claude), filterConversations(sessions, "removed-filter", "match", emptySet()))
        assertEquals(
            filterConversations(sessions, FILTER_ALL, "", emptySet()),
            filterConversations(sessions, "removed-filter", "", emptySet()),
        )
    }

    @Test
    fun whitespaceQueryAndMissingOptionalMetadataAreHandled() {
        val session = summary("empty-metadata", title = "", preview = "", cwd = null)

        assertEquals(listOf(session), filterConversations(listOf(session), FILTER_ALL, " \n\t ", emptySet()))
        assertTrue(filterConversations(listOf(session), FILTER_ALL, "absent", emptySet()).isEmpty())
        assertTrue(filterConversations(listOf(session), FILTER_ACTIVE, "", emptySet()).isEmpty())
        assertTrue(filterConversations(listOf(session), engineFilterKey("unknown-engine"), "", emptySet()).isEmpty())
        assertTrue(filterConversations(emptyList(), FILTER_ALL, "anything", emptySet()).isEmpty())
    }

    @Test
    fun engineFilterUsesFullEngineIdIncludingPunctuation() {
        val engine = EngineKind("vendor:agent/preview", "Custom Agent")
        val target = summary("same-id", engine)
        val other = summary("same-id")

        assertEquals("engine:vendor:agent/preview", engineFilterKey(engine.id))
        assertEquals(listOf(target), filterConversations(listOf(other, target), engineFilterKey(engine.id), "", emptySet()))
    }

    @Test
    fun projectGroupsKeepConfiguredOrderThenFirstDiscoveredOrder() {
        val discoveredZ = summary("discovered-z", cwd = " /discovered/z/// ")
        val configuredA = summary("configured-a", cwd = "/projects/a/")
        val discoveredA = summary("discovered-a", cwd = "/discovered/a")
        val configuredZ = summary("configured-z", cwd = "/projects/z")

        val groups = groupConversationsByProject(
            listOf(discoveredZ, configuredA, discoveredA, configuredZ),
            listOf(" /projects/z// ", "/empty", "/projects/a", "/projects/z/"),
            activeFilterOrSearch = false,
            unassignedProjectKey = UNASSIGNED,
        )

        assertEquals(
            listOf(
                "/projects/z" to listOf(configuredZ),
                "/empty" to emptyList(),
                "/projects/a" to listOf(configuredA),
                "/discovered/z" to listOf(discoveredZ),
                "/discovered/a" to listOf(discoveredA),
            ),
            groups,
        )
    }

    @Test
    fun activeFilterOrSearchHidesEmptyProjectsWithoutChangingNonemptyOrder() {
        val discovered = summary("discovered", cwd = "/discovered")
        val second = summary("second", cwd = "/second")
        val first = summary("first", cwd = "/first")

        assertEquals(
            listOf("/first" to listOf(first), "/second" to listOf(second), "/discovered" to listOf(discovered)),
            groupConversationsByProject(
                listOf(discovered, second, first),
                listOf("/empty", "/first", "/other-empty", "/second"),
                activeFilterOrSearch = true,
                unassignedProjectKey = UNASSIGNED,
            ),
        )
    }

    @Test
    fun noMatchesHaveNoGroupsWhenFilteringOrSearching() {
        assertTrue(
            groupConversationsByProject(emptyList(), listOf("/configured", UNASSIGNED), true, UNASSIGNED).isEmpty(),
        )
    }

    @Test
    fun emptyUnassignedGroupIsAlwaysHiddenWhileConfiguredEmptyProjectsRemain() {
        assertEquals(
            listOf("/second" to emptyList<ConversationSummary>(), "/first" to emptyList()),
            groupConversationsByProject(emptyList(), listOf(UNASSIGNED, "/second", "/first"), false, UNASSIGNED),
        )
        assertTrue(groupConversationsByProject(emptyList(), emptyList(), false, UNASSIGNED).isEmpty())
    }

    @Test
    fun unassignedConversationsRemainVisibleWithAndWithoutFiltering() {
        val first = summary("unassigned-one", cwd = null)
        val second = summary("unassigned-two", cwd = null)

        listOf(false, true).forEach { activeFilterOrSearch ->
            assertEquals(
                listOf(UNASSIGNED to listOf(first, second)),
                groupConversationsByProject(listOf(first, second), emptyList(), activeFilterOrSearch, UNASSIGNED),
            )
        }
    }

    @Test
    fun projectNormalizationMergesEquivalentPathsAndPreservesSessionOrder() {
        val first = summary("first", cwd = " /project/// ")
        val root = summary("root", cwd = " /// ")
        val second = summary("second", cwd = "/project")
        val blank = summary("blank", cwd = "   ")
        val unassigned = summary("unassigned", cwd = null)

        assertEquals(
            listOf("/" to listOf(root, blank), "/project" to listOf(first, second), UNASSIGNED to listOf(unassigned)),
            groupConversationsByProject(
                listOf(first, root, second, blank, unassigned),
                listOf(" / ", " /project/ ", "/project//", ""),
                activeFilterOrSearch = false,
                unassignedProjectKey = UNASSIGNED,
            ),
        )
    }

    @Test
    fun `exactConversationTime formats full date and time to seconds and guards zero`() {
        val originalTz = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            // 2026-12-20 22:09:15 GMT+8 == 2026-12-20T14:09:15Z
            val millis = java.time.Instant.parse("2026-12-20T14:09:15Z").toEpochMilli()
            assertEquals("2026-12-20 22:09:15", com.galiais.agent.ui.exactConversationTime(millis))
            assertEquals("", com.galiais.agent.ui.exactConversationTime(0L))
            assertEquals("", com.galiais.agent.ui.exactConversationTime(-5L))
        } finally {
            java.util.TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun `relativeTime guards zero and future timestamps without epoch fallback`() {
        assertEquals("", com.galiais.agent.ui.relativeTime(0L))
        assertEquals("", com.galiais.agent.ui.relativeTime(-100L))
        assertEquals("刚刚", com.galiais.agent.ui.relativeTime(System.currentTimeMillis() + 60_000L))
    }

    @Test
    fun `formatConversationTimestampsCopy formats updated and created timestamps cleanly`() {
        val originalTz = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            val updated = java.time.Instant.parse("2026-12-20T14:09:15Z").toEpochMilli()
            val created = java.time.Instant.parse("2026-12-19T05:15:02Z").toEpochMilli()
            assertEquals(
                "最近更新：2026-12-20 22:09:15\n创建时间：2026-12-19 13:15:02",
                com.galiais.agent.ui.formatConversationTimestampsCopy(updated, created),
            )
            assertEquals(
                "最近更新：2026-12-20 22:09:15",
                com.galiais.agent.ui.formatConversationTimestampsCopy(updated, 0L),
            )
        } finally {
            java.util.TimeZone.setDefault(originalTz)
        }
    }

    @Test
    fun `parseTimestampMs normalizes epoch seconds millis and ISO-8601 strings across all agents`() {
        val expected = java.time.Instant.parse("2026-12-20T14:09:15Z").toEpochMilli()
        assertEquals(expected, com.galiais.agent.engine.parseTimestampMs(expected))
        assertEquals(expected, com.galiais.agent.engine.parseTimestampMs(expected / 1000L))
        assertEquals(expected, com.galiais.agent.engine.parseTimestampMs("2026-12-20T14:09:15Z"))
        assertEquals(expected, com.galiais.agent.engine.parseTimestampMs("2026-12-20T22:09:15+08:00"))
        assertEquals(expected + 123L, com.galiais.agent.engine.parseTimestampMs("2026-12-20T14:09:15.123Z"))
        assertEquals(null, com.galiais.agent.engine.parseTimestampMs(0L))
        assertEquals(null, com.galiais.agent.engine.parseTimestampMs(""))
        assertEquals(null, com.galiais.agent.engine.parseTimestampMs(null))
    }

    @Test
    fun `all three agent message parsers extract per-message timestampMs and preserve across echoes`() {
        val ts = java.time.Instant.parse("2026-12-20T14:09:15Z").toEpochMilli()
        val hubUser = com.galiais.agent.engine.hubUserMessage(
            org.json.JSONObject().put("id", "u1").put("text", "构建安装").put("ts", ts),
        )
        assertEquals(ts, hubUser.timestampMs)

        val claudeUser = com.galiais.agent.engine.claudeUserMessage(
            org.json.JSONObject()
                .put("uuid", "c1")
                .put("timestamp", "2026-12-20T14:09:15Z")
                .put("message", org.json.JSONObject().put("content", "检查日志")),
        )
        assertEquals(ts, claudeUser?.timestampMs)

        val codexUser = com.galiais.agent.engine.codexUserMessage(
            org.json.JSONObject()
                .put("id", "x1")
                .put("startedAtMs", ts)
                .put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", "运行测试"))),
        )
        assertEquals(ts, codexUser.timestampMs)

        val codexAgent = com.galiais.agent.engine.codexAgentMessage(
            org.json.JSONObject().put("id", "a1").put("text", "完成").put("completedAtMs", ts + 5000L),
            live = false,
        )
        assertEquals(ts + 5000L, codexAgent.timestampMs)

        val echoWithoutTs = com.galiais.agent.engine.TimelineItem.UserMessage("u1", "构建安装")
        val merged = echoWithoutTs.preserveUserImages(hubUser) as com.galiais.agent.engine.TimelineItem.UserMessage
        assertEquals(ts, merged.timestampMs)
    }

    private fun summary(
        id: String,
        engine: EngineKind = EngineKind.CODEX,
        title: String = "Conversation $id",
        preview: String = "",
        cwd: String? = "/workspace",
        running: Boolean = false,
    ) = ConversationSummary(
        key = ConversationKey(engine, id),
        title = title,
        preview = preview,
        cwd = cwd,
        updatedAt = 1L,
        running = running,
    )

    private companion object {
        const val UNASSIGNED = "__test_unassigned__"
    }
}
