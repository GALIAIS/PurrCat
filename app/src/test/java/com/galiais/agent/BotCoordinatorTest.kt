package com.galiais.agent

import com.galiais.agent.engine.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BotCoordinatorTest {
    private class Fixture(parent: CoroutineScope) : SuperAgentHost, BotStore {
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob())
        var now = 1_000L
        override var environment = "linux/main"
        override val settingsState = MutableStateFlow(SettingsState(defaultCwd = "/repo", projects = listOf("/repo"),
            trustedProjects = setOf("/repo"), maxParallelWorkers = 2))
        override val snapshot = MutableStateFlow(RuntimeSnapshot("ready", "ready"))
        override val requests = MutableStateFlow<List<PendingRequest>>(emptyList())
        override val conversations = MutableStateFlow<Map<ConversationKey, ConversationState>>(emptyMap())
        override val hubAvailable = true
        var installed = true
        override fun isInstalled(engineId: String) = installed
        val bots = listOf("甲", "乙", "丙").mapIndexed { i, name ->
            BotProfile(name = name, route = RoleRouteConfig(if (i == 1) "claude" else "codex", "", "model-$i", "high"),
                instructions = "职责-$name", privateMemory = "私密-$name", avatar = BotAvatar(i))
        }
        val group = BotRoom(title = "讨论", members = bots.map { it.id }, cwd = "/repo", notes = "共享资料")
        val direct = BotRoom(title = "专属", members = listOf(bots.first().id), cwd = "/repo")
        val disk = mutableMapOf(environment to BotSpace(environment, bots, listOf(group, direct)))
        val registry = ExecutionRegistry()
        val manager = BotCoordinator(this, this, scope, registry) { now }
        val data get() = checkNotNull(manager.state.value.space)
        val calls = mutableListOf<String>()
        val active = mutableListOf<CompletableDeferred<String>>()
        val created = mutableListOf<CreateOptions>()
        val interrupted = mutableListOf<String>()
        var fail = false
        var createGate: CompletableDeferred<Unit>? = null
        var saveGate: CompletableDeferred<Unit>? = null
        var writes = 0
        override suspend fun load(env: String) = disk[env] ?: BotSpace(env)
        override suspend fun save(before: BotSpace, after: BotSpace) {
            writes++
            saveGate?.await()
            check(!fail)
            assertEquals(before, load(before.env))
            disk[before.env] = after
        }
        override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey {
            assertTrue(load(environment).rounds.any { it.steps.any { s -> s.phase == BotPhase.STARTING } })
            created += options
            val k = ConversationKey(engine, created.size.toString())
            createGate?.await()
            conversations.value += k to ConversationState(ConversationSummary(k, "", "", cwd, 0), loaded = true,
                providerId = options.providerId?.ifBlank { null })
            return k
        }
        override suspend fun runTask(key: ConversationKey, prompt: String): String {
            assertTrue(load(environment).rounds.any { it.steps.any { s -> s.key == key && s.phase == BotPhase.RUNNING } })
            calls += prompt
            val response = CompletableDeferred<String>()
            active += response
            return response.await()
        }
        override suspend fun interrupt(key: ConversationKey) { interrupted += key.id }
        override fun title(key: ConversationKey, title: String) = Unit
        override fun notify(message: String) = Unit
        override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long) = error("Unexpected RPC")
        override suspend fun setEffort(key: ConversationKey, effort: String) = error("Unexpected effort change")
        override fun trust(cwd: String) = error("Unexpected grant")
        override fun untrust(cwd: String) = error("Unexpected revocation")
        override fun warn(message: String, error: Exception) = throw error
        suspend fun send(text: String = "请分析", mode: BotMode = BotMode.PARALLEL, room: BotRoom = group) =
            manager.send(environment, room.id, text, mode)
        suspend fun waitFor(condition: () -> Boolean) = withTimeout(4000) { while (!condition()) delay(2) }
        suspend fun waitCalls(n: Int) = waitFor { calls.size >= n }
        suspend fun idle() = waitFor { data.rounds.none { it.active } }
    }

    private fun runScenario(block: suspend Fixture.() -> Unit) = runBlocking {
        val f = Fixture(this)
        try {
            f.manager.connect()
            f.block()
        } finally { f.scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun avatarPoolBalancesSmallGroupsAndUsesEveryCombinationOnce() {
        val pool = BotAvatarPool(random = kotlin.random.Random(12345))
        val first = List(6) { pool.draw() }
        for (trait in listOf(BotAvatar::background, BotAvatar::coat, BotAvatar::markings,
            BotAvatar::accessory, BotAvatar::expression)) assertEquals(6, first.map(trait).distinct().size)
        val seen = BooleanArray(BotAvatar.COUNT)
        fun record(avatar: BotAvatar) {
            val index = avatar.background + BotAvatar.BACKGROUNDS * (avatar.coat + BotAvatar.COATS *
                (avatar.markings + BotAvatar.MARKINGS * (avatar.accessory + BotAvatar.ACCESSORIES *
                    (avatar.expression + BotAvatar.EXPRESSIONS * (avatar.outline + BotAvatar.OUTLINES * avatar.collar)))))
            check(index == avatar.code && !seen[index])
            seen[index] = true
        }
        first.forEach(::record)
        repeat(BotAvatar.COUNT - first.size) { record(pool.draw()) }
        assertTrue(seen.all { it })
        assertFalse(pool.available)
        assertThrows(IllegalStateException::class.java) { pool.draw() }
    }

    @Test fun missingAndDuplicateAvatarsAreRepairedOnceWithoutChangingProfiles() = runScenario {
        val old = JSONObject(BotCodec.encode(bots.first())).apply { remove("avatar") }
        val legacy = BotCodec.profile(old)
        assertFalse(legacy.avatar.valid)
        val migrated = listOf(legacy, bots[1], bots[2].copy(avatar = bots[1].avatar),
            legacy.copy(id = "bad", name = "丁", avatar = BotAvatar(BotAvatar.COUNT)))
        environment = "legacy"
        val prior = BotSpace(environment, migrated, listOf(group))
        disk[environment] = prior
        manager.connect()
        assertEquals(1, writes)
        assertEquals(bots[1], data.profiles[1])
        assertEquals(prior.rooms, data.rooms)
        val repaired = data.profiles
        assertEquals(migrated.size, repaired.map { it.avatar }.distinct().size)
        for ((before, after) in migrated.zip(repaired)) {
            assertTrue(after.avatar.valid)
            assertEquals(before, after.copy(avatar = before.avatar))
            assertEquals(after, BotCodec.profile(JSONObject(BotCodec.encode(after))))
        }
        environment = "linux/main"
        manager.connect()
        environment = "legacy"
        manager.connect()
        assertEquals(1, writes)
        assertEquals(repaired, data.profiles)
        assertEquals(data, disk[environment])
    }

    @Test fun competingAvatarDraftsKeepDistinctFacesAfterRenameAndRemoval() = runScenario {
        val template = bots.first().copy(avatar = BotAvatar(4567))
        val drafts = listOf("Aa", "BB").map { template.copy(id = it, name = it) }
        coroutineScope { drafts.forEach { launch { manager.saveProfile(environment, it) } } }
        val first = data.profile("Aa")
        val second = data.profile("BB")
        assertNotEquals(first.avatar, second.avatar)
        assertEquals(data.profiles.size, data.profiles.map { it.avatar }.distinct().size)
        manager.deleteProfile(environment, first.id)
        val renamed = second.copy(name = "丁", route = bots[1].route)
        manager.saveProfile(environment, renamed, second)
        assertEquals(renamed, data.profile(second.id))
        assertEquals(renamed, disk.getValue(environment).profile(second.id))
        assertEquals(bots, data.profiles.take(3))
    }

    @Test fun changingOnlyTheAvatarKeepsSchedulesAndRunningTurnsIntact() = runScenario {
        manager.schedule(environment, direct.id, "提醒", BotMode.PARALLEL, emptyList(), 15, true)
        val plans = data.routines
        send(room = direct)
        waitCalls(1)
        val previous = bots.first()
        val changed = previous.copy(avatar = BotAvatar(42))
        val rounds = data.rounds
        manager.saveProfile(environment, changed, previous)
        assertEquals(changed, data.profiles.first())
        assertEquals(plans, data.routines)
        assertEquals(rounds, data.rounds)
        assertTrue(runCatching { manager.saveProfile(environment, changed.copy(instructions = "不同职责"), changed) }.isFailure)
        active.single().complete("收到")
        idle()
        assertTrue(data.rounds.single().completed)
        assertTrue(runCatching { manager.saveProfile(environment, changed.copy(name = "新名"), changed) }.isFailure)
    }

    @Test fun mentionsKeepOrderRejectUnresolvedAndIgnoreEmail() = runScenario {
        assertEquals(group.members, data.targets(group, "a@b.com", emptyList()))
        assertEquals(listOf(bots[1].id), data.targets(group, "请@乙 处理", emptyList()))
        assertEquals(group.members, data.targets(group, "@everyone", emptyList()))
        assertEquals(listOf(bots[1].id, bots[0].id), data.targets(group, "@乙 @甲，@乙", emptyList()))
        assertThrows(IllegalStateException::class.java) { data.targets(group, "@不在场", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { data.targets(group, "@乙", listOf(bots.first().id)) }
        assertThrows(IllegalArgumentException::class.java) { data.withProfile(bots[1].copy(name = "甲")) }
        assertThrows(IllegalStateException::class.java) { data.withoutProfile(bots.first().id) }
    }

    @Test fun relayPersistsBeforeDispatchAndNeverRunsGeneratedMentions() = runScenario {
        saveGate = CompletableDeferred()
        val send = scope.launch { send("@乙 @甲 审查", BotMode.RELAY) }
        waitFor { writes > 0 }
        assertTrue(created.isEmpty())
        saveGate!!.complete(Unit)
        send.join()
        waitCalls(1)
        assertTrue(calls.first().contains("职责-乙"))
        assertTrue(bots.none { calls.first().contains(it.privateMemory) })
        assertTrue(calls.first().contains("共享资料"))
        assertEquals("plan", created.first().permissionMode)
        assertFalse(created.first().allowDelegation)
        active[0].complete("证据-乙 @丙 @everyone")
        waitCalls(2)
        assertTrue(calls[1].contains("证据-乙"))
        assertEquals("read-only", created[1].sandboxMode)
        assertEquals("model-0", created[1].model)
        assertEquals("high", created[1].effort)
        active[1].complete("完成")
        idle()
        assertEquals(2, calls.size)
        assertTrue(data.rounds.single().completed)
        assertEquals(data, disk[environment])
    }

    @Test fun panelWaitsForEveryPeerAndKeepsRepliesIndependent() = runScenario {
        send(mode = BotMode.PANEL)
        waitCalls(2)
        active[1].complete("丙的证据")
        waitFor { data.rounds.single().steps.count { it.phase == BotPhase.DONE } == 1 }
        assertEquals(2, calls.size)
        active[0].complete("乙的证据")
        waitCalls(3)
        assertTrue(calls.last().contains("你是主持人"))
        assertTrue(calls.last().contains("职责-甲"))
        assertTrue(calls.last().contains("丙的证据") && calls.last().contains("乙的证据"))
        active.last().complete("汇总")
        idle()
        assertTrue(data.rounds.single().completed)
    }

    @Test fun concurrencyLimitAndRoomQueueSeparateCurrentRoundFromPriorAnswers() = runScenario {
        send()
        send("@甲 继续")
        waitCalls(2)
        assertEquals(2, created.size)
        active[0].complete("首个结果")
        waitCalls(3)
        assertFalse(calls.last().contains("首个结果"))
        active[1].complete("其他结果")
        active[2].complete("第三份")
        waitCalls(4)
        assertTrue(calls.last().contains("首个结果"))
        assertTrue(calls.last().contains("第三份"))
        active[3].complete("结束")
        idle()
    }

    @Test fun directMemoryAndHistoryNeverCrossIntoGroups() = runScenario {
        send("私人问题", room = direct)
        waitCalls(1)
        assertTrue(calls[0].contains("私密-甲"))
        active[0].complete("私人回答")
        idle()
        send("@甲 新问题")
        waitCalls(2)
        assertTrue(bots.none { calls[1].contains(it.privateMemory) })
        assertFalse(calls[1].contains("私人问题") || calls[1].contains("私人回答"))
        assertThrows(IllegalStateException::class.java) { data.withRoom(direct.copy(members = group.members)) }
        active[1].complete("群回答")
        idle()
    }

    @Test fun failureBlocksDependentTurnsAndRetryReusesOnlyCompletedWork() = runScenario {
        send(mode = BotMode.RELAY)
        waitCalls(1)
        active[0].complete("已通过")
        waitCalls(2)
        active[1].completeExceptionally(IllegalStateException("secret-token"))
        idle()
        val task = data.rounds.single()
        assertEquals(listOf(BotPhase.DONE, BotPhase.FAILED, BotPhase.STOPPED), task.steps.map { it.phase })
        assertFalse(BotCodec.encode(task).contains("secret-token"))
        manager.retry(environment, task.id)
        waitCalls(3)
        assertTrue(calls.last().contains("职责-乙") && calls.last().contains("已通过"))
        active.last().complete("修复")
        waitCalls(4)
        active.last().complete("复核")
        idle()
        assertTrue(data.rounds.last().completed)
        assertEquals(4, calls.size)
    }

    @Test fun stoppingInterruptsOnlyLiveMembersAndCancelsQueue() = runScenario {
        send()
        waitCalls(2)
        manager.stop(environment, data.rounds.first().id)
        waitFor { interrupted.size == 2 }
        active.forEach { it.complete("晚到回复") }
        assertTrue(data.rounds.single().steps.all { it.phase == BotPhase.STOPPED })
        assertEquals(2, created.size)
        assertTrue(data.rounds.single().steps.none { it.text.contains("晚到") })
    }

    @Test fun cancelledCreationAndRevokedInstallationNeverSend() = runScenario {
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.isNotEmpty() }
        installed = false
        createGate!!.complete(Unit)
        idle()
        assertTrue(calls.isEmpty())
        assertTrue(data.rounds.single().steps.first().text.contains("未安装"))
        installed = true
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.size == 2 }
        manager.stop(environment, data.rounds.last().id)
        createGate!!.complete(Unit)
        idle()
        assertTrue(calls.isEmpty())
    }

    @Test fun offlineRecoveryDoesNotReplayAndSwitchRejectsOldCallbacks() = runScenario {
        send(mode = BotMode.RELAY)
        waitCalls(1)
        val old = environment
        environment = "other"
        manager.connect()
        active.first().complete("不能跨环境写入")
        assertTrue(data.rounds.isEmpty())
        assertTrue(runCatching { manager.send(old, group.id, "过期", BotMode.RELAY) }.isFailure)
        environment = old
        manager.connect()
        assertEquals(BotPhase.INTERRUPTED, data.rounds.single().steps.first().phase)
        assertFalse(data.rounds.single().active)
        assertEquals(1, calls.size)
    }

    @Test fun schedulesCoalesceMissedIntervalsAndPauseIndependentlyOfActiveTurns() = runScenario {
        manager.schedule(environment, group.id, "@甲 报告", BotMode.PARALLEL, emptyList(), 17, true)
        now += 5 * 17 * 60_000L
        manager.runDue(environment)
        waitCalls(1)
        assertEquals(now + 17 * 60_000L, data.routines.single().due)
        now += 17 * 60_000L
        manager.runDue(environment)
        assertEquals(1, data.rounds.size)
        manager.toggleRoutine(environment, data.routines.single())
        assertTrue(data.rounds.single().active)
        active.first().complete("报告")
        idle()
        now += 17 * 60_000L
        manager.runDue(environment)
        assertEquals(1, calls.size)
        manager.toggleRoutine(environment, data.routines.single(), delete = true)
        assertTrue(data.routines.isEmpty())
        assertTrue(data.rounds.single().completed)
    }

    @Test fun oneShotIsConsumedOnceAndSerializedWithExactRouteAndSession() = runScenario {
        manager.schedule(environment, direct.id, "一次", BotMode.PARALLEL, emptyList(), 2, false)
        now += 120_000
        manager.runDue(environment)
        waitCalls(1)
        active.single().complete("回复")
        idle()
        manager.runDue(environment)
        assertNull(data.routines.single().due)
        fun parsed(value: Any) = JSONObject(BotCodec.encode(value))
        val task = data.rounds.single()
        assertEquals(task, BotCodec.round(parsed(task)))
        assertEquals(direct, BotCodec.room(parsed(direct)))
        assertEquals(bots.first(), BotCodec.profile(parsed(bots.first())))
        assertEquals(data.routines.first(), BotCodec.routine(parsed(data.routines.first())))
    }

    @Test fun editRoomsForceSequentialApprovalAndRejectBackgroundExecution() = runScenario {
        val edit = group.copy(id = "new", allowEdits = true)
        manager.saveRoom(environment, edit)
        assertTrue(runCatching { manager.schedule(environment, edit.id, "任务", BotMode.RELAY, emptyList(), 1, true) }.isFailure)
        send(room = edit)
        waitCalls(1)
        assertEquals(BotMode.RELAY, data.rounds.single().mode)
        assertEquals("workspace-write", created.single().sandboxMode)
        assertEquals("user", created.single().approvalsReviewer)
        assertEquals("untrusted", created.single().permissionMode)
        manager.stop(environment, data.rounds.single().id)
    }

    @Test fun sharedAdmissionWaitsForOtherWorkersAndReleasesOnStop() = runScenario {
        val sync = MutableStateFlow(true)
        manager.observe(sync)
        assertTrue(registry.acquire("review", 2))
        assertTrue(registry.acquire("worker", 2, "/repo"))
        send(mode = BotMode.RELAY)
        yield()
        assertTrue(created.isEmpty())
        registry.release("review")
        waitCalls(1)
        manager.stop(environment, data.rounds.single().id)
        waitFor { registry.available(2) == 1 }
        registry.release("worker")
        assertEquals(2, registry.available(2))
    }

    @Test fun changingProviderOrNotesSuspendsSchedulesUntilReviewed() = runScenario {
        manager.schedule(environment, group.id, "检查", BotMode.RELAY, emptyList(), 1, true)
        manager.saveRoom(environment, group.copy(notes = "变更"), group)
        now += 60_000
        manager.runDue(environment)
        assertNull(data.routines.single().due)
        assertTrue(data.routines.single().notice.isNotBlank())
        assertTrue(created.isEmpty())
        manager.toggleRoutine(environment, data.routines.single())
        now += 60_000
        manager.runDue(environment)
        waitCalls(1)
        assertTrue(calls.single().contains("变更"))
        manager.stop(environment, data.rounds.single().id)
    }

    @Test fun missingProviderCloneAndUntrustedProjectDoNotFallBackToGlobalDefaults() = runScenario {
        manager.saveProfile(environment, bots.first().copy(route = RoleRouteConfig("codex", "missing")), bots.first())
        manager.saveProfile(environment, bots.last().copy(route = RoleRouteConfig("cx_gone")), bots.last())
        settingsState.value = settingsState.value.copy(trustedProjects = emptySet())
        send()
        idle()
        assertTrue(created.isEmpty())
        val errors = data.rounds.single().steps.map { it.text }
        assertTrue(errors[0].contains("服务商"))
        assertTrue(errors[1].contains("信任"))
        assertTrue(errors[2].contains("分身"))
    }

    @Test fun savingTheSessionMustFinishBeforeTheModelStarts() = runScenario {
        createGate = CompletableDeferred()
        send(mode = BotMode.RELAY)
        waitFor { created.isNotEmpty() }
        fail = true
        createGate!!.complete(Unit)
        waitFor { manager.state.value.failure != null }
        assertTrue(calls.isEmpty())
        assertEquals(BotPhase.STARTING, disk.getValue(environment).rounds.single().steps.first().phase)
        fail = false
        manager.connect()
        assertTrue(data.rounds.none { it.active })
    }

    @Test fun deletionAndRecreationCannotAttachPrivateContextToANewRoster() = runScenario {
        send(room = direct)
        waitCalls(1)
        active.single().complete("私聊证据")
        idle()
        manager.schedule(environment, direct.id, "例行", BotMode.RELAY, emptyList(), 5, true)
        manager.deleteRoom(environment, direct.id)
        val replacement = BotRoom(title = direct.title, cwd = direct.cwd, members = bots.map { it.id })
        manager.saveRoom(environment, replacement)
        send("@甲 查看", room = replacement)
        waitCalls(2)
        assertFalse(calls.last().contains("私聊证据"))
        assertTrue(data.routines.isEmpty())
        active.last().complete("完成")
        idle()
    }

    @Test fun diskFailurePreventsExecutionAndRetainsOriginalData() = runScenario {
        val before = data
        fail = true
        assertTrue(runCatching { send() }.isFailure)
        assertEquals(before, disk[environment])
        assertTrue(created.isEmpty())
        assertNotNull(manager.state.value.failure)
    }
}
