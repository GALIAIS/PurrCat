package com.galiais.agent.engine

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val BOT_DISCUSSION_ROLE = "Bot 讨论"

internal fun BotStep.options(edit: Boolean): CreateOptions {
    val engine = EngineKind.of(route.engineId)
    return CreateOptions(
        providerId = route.providerId, model = route.model, effort = route.effort,
        permissionMode = when {
            engine.isCodexFamily -> "untrusted"
            engine.isPiFamily || edit -> "default"
            else -> "plan"
        },
        approvalsReviewer = "user",
        sandboxMode = if (edit) "workspace-write" else "read-only",
        collaborationMode = if (edit) "default" else "plan",
        allowDelegation = false,
    )
}

internal data class BotState(val space: BotSpace? = null, val failure: String? = null)

/** All dispatch decisions run on the repository scope. Disk commits precede publication and side effects. */
internal class BotCoordinator(
    private val host: SuperAgentHost,
    private val disk: BotStore,
    private val scope: CoroutineScope,
    private val registry: ExecutionRegistry = ExecutionRegistry(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(BotState())
    val state = mutable.asStateFlow()
    private val jobs = mutableMapOf<Pair<String, String>, Job>()
    private var epoch = 0L
    private var online = false
    private var wake: Job? = null

    fun observe(sync: StateFlow<Boolean>) {
        scope.launch { registry.released.collect { pump() } }
        scope.launch {
            combine(host.snapshot, host.settingsState, sync) { snapshot, settings, ready ->
                Triple(host.environment, snapshot.ready && ready, settings.maxParallelWorkers)
            }.distinctUntilChanged().collect { (env, ready) ->
                if (env != state.value.space?.env || ready != online) connect(env, ready) else pump()
            }
        }
    }

    suspend fun connect(env: String = host.environment, ready: Boolean = host.snapshot.value.ready) {
        mutex.withLock {
            epoch++
            online = false
            wake?.cancel()
            val previous = state.value.space
            val oldJobs = jobs.values.toList()
            jobs.clear()
            oldJobs.forEach { it.cancel() }
            if (env != previous?.env) mutable.value = BotState()
            try {
                val saved = if (previous?.env == env) previous else disk.load(env)
                val restored = if (saved === previous) saved else saved.repairAvatars()
                val next = if (restored.rounds.any { it.active }) {
                    restored.copy(rounds = restored.rounds.map { if (it.active) it.stopped(true) else it })
                } else restored
                if (saved !== next) disk.save(saved, next)
                if (host.environment != env) return
                mutable.value = BotState(next)
                online = ready
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.value = BotState(failure = "无法读取 Bot 数据，原记录已保留")
                return
            }
        }
        pump()
    }

    private fun space(env: String): BotSpace {
        check(host.environment == env) { "运行环境已切换" }
        return checkNotNull(state.value.space?.takeIf { it.env == env }) { "请重新打开 Bot 中心" }
    }

    private suspend fun change(env: String, block: BotSpace.() -> BotSpace) {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val old = space(env)
            val next = old.block()
            if (next === old) return
            check(next.env == env)
            // A cancelled writer must not leave a committed round absent from the in-memory queue.
            withContext(NonCancellable) {
                try {
                    disk.save(old, next)
                } catch (_: Exception) {
                    online = false
                    epoch++
                    wake?.cancel()
                    val running = old.rounds.flatMap { it.steps }.filter { it.phase == BotPhase.RUNNING }.mapNotNull { it.key }
                    jobs.values.toList().forEach { it.cancel() }
                    jobs.clear()
                    interrupt(env, running)
                    mutable.value = BotState(failure = "保存失败，Bot 已暂停。请检查存储空间和原会话")
                    error("Bot 数据未保存")
                }
                mutable.value = BotState(next)
            }
        }
        pump()
    }

    suspend fun saveProfile(env: String, profile: BotProfile, original: BotProfile? = null) = change(env) {
        check(profiles.find { it.id == profile.id } == original) { "Bot 已变化，请重新打开" }
        val next = withProfile(profile)
        next.rooms.filter { profile.id in it.members && it.allowEdits }.forEach {
            val engine = EngineKind.of(profile.route.engineId)
            require(engine.isCodexFamily || engine.isClaudeFamily) { "此 Bot 正在协作编辑房间中使用" }
        }
        next
    }
    suspend fun deleteProfile(env: String, id: String) = change(env) { withoutProfile(id) }
    suspend fun saveRoom(env: String, room: BotRoom, original: BotRoom? = null) = change(env) {
        check(rooms.find { it.id == room.id } == original) { "房间已变化，请重新打开" }
        withRoom(room)
    }
    suspend fun deleteRoom(env: String, id: String) = change(env) { withoutRoom(id) }

    private fun BotSpace.newRound(
        room: BotRoom, prompt: String, recipients: List<String>, mode: BotMode, quote: String = "", routine: String? = null,
    ): BotRound {
        require(prompt.isNotBlank() && prompt.length <= 32000 && quote.length <= 8000) { "正文限 32000 字，引用限 8000 字" }
        require(recipients.isNotEmpty() && recipients.distinct() == recipients && room.members.containsAll(recipients)) { "请重新选择成员" }
        val effective = when {
            recipients.size == 1 -> BotMode.PARALLEL
            room.allowEdits -> BotMode.RELAY
            else -> mode
        }
        val order = if (effective == BotMode.PANEL) recipients.drop(1) + recipients.first() else recipients
        val settings = host.settingsState.value
        val steps = order.map { id ->
            val p = profile(id)
            val engine = EngineKind.of(p.route.engineId)
            val provider = p.route.providerId ?: settings.defaultProviderIdFor(engine).orEmpty()
            val model = p.route.model ?: settings.defaultModelFor(engine).takeIf {
                settings.defaultProviderIdFor(engine).orEmpty() == provider
            }
            BotStep(id, p.name, p.route.copy(providerId = provider, model = model))
        }
        return BotRound(room = room.id, prompt = prompt.trim(), mode = effective, steps = steps,
            created = clock(), quote = quote, routine = routine)
    }

    suspend fun send(env: String, roomId: String, prompt: String, mode: BotMode, selected: List<String> = emptyList(), quote: String = "") =
        change(env) {
            check(online && host.snapshot.value.ready) { "请先启动运行环境" }
            val r = room(roomId)
            val task = newRound(r, prompt, targets(r, prompt, selected), mode, quote)
            copy(rounds = rounds + task)
        }

    suspend fun retry(env: String, id: String) = change(env) {
        check(online && host.snapshot.value.ready) { "请先启动运行环境" }
        val old = round(id)
        check(!old.active && !old.completed && rounds.none { it.room == old.room && it.active }) { "请先等待房间空闲" }
        val targets = if (old.chair != null) listOf(old.steps.last().bot) + old.steps.dropLast(1).map { it.bot }
            else old.steps.map { it.bot }
        val attempt = newRound(room(old.room), old.prompt, targets, old.mode, old.quote)
        check(old.steps.none { s -> s.key?.let { host.state(it)?.running } == true }) { "原会话仍在运行" }
        copy(rounds = rounds + attempt.copy(steps = attempt.steps.mapIndexed { i, next ->
            old.steps[i].takeIf { it.phase == BotPhase.DONE } ?: next
        }))
    }

    suspend fun stop(env: String, id: String) {
        var running = emptyList<ConversationKey>()
        change(env) {
            val task = round(id)
            check(task.active) { "任务已结束" }
            running = task.steps.filter { it.phase == BotPhase.RUNNING }.mapNotNull { it.key }
            replace(task.stopped(false))
        }
        jobs.filterKeys { it.first == id }.values.toList().forEach { it.cancel() }
        interrupt(env, running)
    }

    private fun interrupt(env: String, keys: List<ConversationKey>) {
        keys.forEach { key ->
            scope.launch {
                if (host.environment != env || !host.snapshot.value.ready) return@launch
                try { host.interrupt(key) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { host.notify("未能确认中断，请检查原会话") }
            }
        }
    }

    private fun BotSpace.binding(r: BotRoom, ids: List<String>): String {
        val settings = host.settingsState.value
        return fingerprint(r.id, r.cwd, r.allowEdits, r.notes, ids.map { id ->
            val bot = profile(id)
            val engine = EngineKind.of(bot.route.engineId)
            val provider = bot.route.providerId ?: settings.defaultProviderIdFor(engine)
            val p = settings.provider(provider)
            listOf(id, bot.route.engineId, provider.orEmpty(), bot.route.model ?: settings.defaultModelFor(engine),
                bot.route.effort, p?.baseUrl, p?.protocol, p?.enabled, settings.agentProfile(engine.id)?.baseEngineId,
                bot.instructions, bot.privateMemory.takeIf { r.members.size == 1 })
        })
    }

    suspend fun schedule(env: String, roomId: String, prompt: String, mode: BotMode, selected: List<String>,
        minutes: Long, repeat: Boolean) = change(env) {
        val r = room(roomId)
        val recipients = targets(r, prompt, selected)
        require(!r.allowEdits && recipients.none { EngineKind.of(profile(it).route.engineId).isPiFamily }) {
            "定时任务仅支持具备计划模式的讨论成员"
        }
        newRound(r, prompt, recipients, mode)
        val task = BotRoutine(room = roomId, prompt = prompt.trim(), mode = mode, targets = recipients,
            minutes = minutes, repeat = repeat, due = null, binding = binding(r, recipients))
        copy(routines = routines + task.copy(due = task.next(clock())))
    }

    suspend fun toggleRoutine(env: String, task: BotRoutine, delete: Boolean = false) = change(env) {
        check(task in routines) { "计划已变化，请重新查看" }
        if (delete) copy(routines = routines - task)
        else {
            if (task.due == null) require(task.targets.none { EngineKind.of(profile(it).route.engineId).isPiFamily }) { "成员不支持定时任务" }
            copy(routines = routines.map {
                if (it != task) it else it.copy(due = if (it.due == null) it.next(clock()) else null,
                    binding = binding(room(task.room), task.targets), notice = "")
            })
        }
    }

    internal suspend fun runDue(env: String) = change(env) {
        val now = clock()
        val added = mutableListOf<BotRound>()
        val updated = routines.map { r ->
            if (!online || !host.snapshot.value.ready || r.due == null || r.due > now) r else {
                val room = room(r.room)
                val changed = r.binding != binding(room, r.targets)
                if (changed) r.copy(due = null, notice = "成员配置或房间记忆已变化，请核对后重新启用")
                else {
                    if (rounds.none { it.routine == r.id && it.active }) {
                        added += newRound(room, r.prompt, r.targets, r.mode, routine = r.id)
                    }
                    r.copy(due = if (r.repeat) r.next(now) else null)
                }
            }
        }
        copy(rounds = rounds + added, routines = updated)
    }

    private fun pump() {
        val data = state.value.space ?: return
        if (!online || !host.snapshot.value.ready || data.env != host.environment) return
        wake?.cancel()
        val generation = epoch
        wake = data.routines.mapNotNull { it.due }.minOrNull()?.let { at ->
            scope.launch {
                delay((at - clock()).coerceIn(1L, 3_600_000L))
                if (epoch == generation && host.environment == data.env && at <= clock()) {
                    try { runDue(data.env) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { host.notify("定时任务未能派发，请检查 Bot 中心") }
                } else if (epoch == generation) pump()
            }
        }
        val limit = host.settingsState.value.maxParallelWorkers.coerceAtLeast(1)
        for (task in data.rounds.filter { it.active }.distinctBy { it.room }) {
            for (step in task.readySteps()) {
                if (jobs.size >= limit) return
                val token = task.id to step.bot
                if (token in jobs) continue
                val room = data.room(task.room)
                val write = room.cwd.takeIf { room.allowEdits || EngineKind.of(step.route.engineId).isPiFamily }
                val owner = "bot:$generation:${task.id}:${step.bot}"
                if (!registry.acquire(owner, limit, write)) continue
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try { runStep(data.env, generation, task.id, step) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { host.notify("任务状态异常，请核对原会话") }
                }
                jobs[token] = job
                job.invokeOnCompletion {
                    jobs.remove(token, job)
                    registry.release(owner)
                    if (generation == epoch) pump()
                }
                job.start()
            }
        }
    }

    private suspend fun runStep(env: String, generation: Long, id: String, waiting: BotStep) {
        val engine = EngineKind.of(waiting.route.engineId)
        var step = waiting
        var detail = "创建失败，请核对 Agent 和模型设置"
        fun current(): BotRound {
            if (generation != epoch || !online || env != host.environment || !host.snapshot.value.ready) throw CancellationException()
            return space(env).round(id).also {
                if (it.steps.none { s -> s.bot == step.bot && s.phase.active }) throw CancellationException()
            }
        }
        suspend fun persist(value: BotStep) {
            change(env) { replace(current().update(value)) }
            step = value
        }
        try {
            val task = current()
            if (waiting !in task.readySteps()) return
            val data = space(env)
            val room = data.room(task.room)
            fun verify() {
                current()
                val settings = host.settingsState.value
                fun verifyThat(ok: Boolean, message: String) {
                    if (!ok) { detail = message; error(message) }
                }
                verifyThat(host.isInstalled(engine.id), "Agent 未安装或不可用")
                verifyThat(!AgentCatalog.isClonedProfile(engine.id) || settings.agentProfile(engine.id) != null, "分身已移除")
                verifyThat(room.cwd == settings.defaultCwd || room.cwd in settings.projects, "项目已移除")
                verifyThat(!engine.isClaudeFamily || room.cwd in settings.trustedProjects, "请先在 Claude Code 中信任该项目")
                val provider = waiting.route.providerId
                verifyThat(provider.isNullOrBlank() || settings.provider(provider)?.enabled == true, "服务商已停用或移除")
                verifyThat(!room.allowEdits || engine.isCodexFamily || engine.isClaudeFamily, "此 Agent 不支持协作编辑")
                verifyThat(task.routine == null || !room.allowEdits && !engine.isPiFamily, "此任务不能自动运行")
            }
            verify()
            persist(step.copy(phase = BotPhase.STARTING))
            verify()
            val key = host.create(engine, room.cwd, waiting.options(room.allowEdits))
            verify()
            check(key.engine == engine)
            host.title(key, "${room.title} · ${waiting.name}")
            persist(step.copy(session = key.id, phase = BotPhase.RUNNING))
            val prompt = withContext(Dispatchers.Default) { data.promptFor(task, waiting) }
            verify()
            detail = "执行未完成，请查看原会话"
            val role = if (room.allowEdits || engine.isPiFamily) "Bot 执行" else BOT_DISCUSSION_ROLE
            val reply = host.execute(key, prompt, role, room.cwd) {
                verify()
                val st = checkNotNull(host.state(key))
                check(st.providerId.orEmpty() == waiting.route.providerId.orEmpty() && !st.running)
            }
            current()
            check(reply.isNotBlank())
            val limit = 140000 / task.steps.size
            val text = if (reply.length <= limit) reply else reply.take(limit) + "\n完整回答见原会话"
            persist(step.copy(phase = BotPhase.DONE, text = text))
            if (space(env).round(id).completed) host.notify("${room.title} · 已完成")
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive && generation == epoch && online && host.environment == env &&
                state.value.space?.rounds?.any { it.id == id && it.steps.any { s -> s.bot == step.bot && s.phase.active } } == true) {
                persist(step.copy(phase = BotPhase.INTERRUPTED, text = "会话已中断，请核对结果"))
            }
            throw e
        } catch (_: Exception) {
            if (generation == epoch && state.value.space?.env == env && env == host.environment) {
                persist(step.copy(phase = BotPhase.FAILED, text = detail))
                host.notify("${waiting.name} · $detail")
            }
        }
    }
}
