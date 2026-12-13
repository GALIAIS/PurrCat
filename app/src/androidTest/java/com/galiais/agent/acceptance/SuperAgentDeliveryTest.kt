package com.galiais.agent.acceptance

import android.app.job.JobScheduler
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import kotlinx.coroutines.*
import org.junit.Rule
import org.junit.Test

/** Real Android UI, coordinator, hub, Node and Git. No provider, login or Agent required. */
class SuperAgentDeliveryTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun verifiedIntegrationAndStaleConfirmation() = runBlocking {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("liveRuntime") == "true")
        val runtime = app.runtime
        val files = WorkspaceFiles(runtime, app.envSsh)
        val id = "proof-" + System.nanoTime()
        val root = "$DEFAULT_WORKSPACE/$id"
        val downstream = "after-$id"
        val coordinator = app.superAgent
        fun ticket() = coordinator.tickets.value.single { it.id == id }
        suspend fun git(vararg args: String): String {
            val result = files.exec(listOf("git", *args), root)
            check(result.exitCode == 0) { result.stderr }
            return result.stdout.trim()
        }
        // setContent returns before the first Compose root is attached on some devices.
        fun awaitLabel(label: String, timeoutMs: Long = 30_000) {
            compose.waitUntil(timeoutMs) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
        }
        fun click(label: String) {
            awaitLabel(label)
            compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)
        }
        suspend fun idle() = withTimeout(60_000) {
            while (id in coordinator.busyTickets.value) delay(100)
        }
        IsolatedTestDisplay().use { display ->
            try {
                withTimeout(180_000) {
                    while (!runtime.snapshot.value.bound) delay(100)
                    withContext(Dispatchers.Main) {
                        runtime.switchMode(RUNTIME_MODE_PROOT)
                        if (runtime.snapshot.value.idle) runtime.start()
                    }
                    while (!runtime.snapshot.value.ready || !app.conversations.initialSyncDone.value) {
                        check(runtime.snapshot.value.state != "error") { runtime.snapshot.value.message }
                        delay(150)
                    }
                }
                files.createDirectory(root)
                try {
                    git("init", "-b", "main")
                    git("config", "user.name", "Acceptance")
                    git("config", "user.email", "acceptance@example.invalid")
                    files.write("$root/result", "initial")
                    files.write("$root/verify.cjs", """
                        require('node:test')('result', () =>
                          require('node:assert').equal(require('node:fs').readFileSync('result', 'utf8'), 'verified'));
                    """.trimIndent())
                    git("add", ".")
                    git("commit", "-m", "baseline")
                    val repo = app.conversations
                    val maintenance = repo.maintenance
                    val simulatedKey = ConversationKey(EngineKind.CODEX, "fixture-$id")
                    val project = repo.executionJournal.resources(root).getString("project")
                    repo.agentStore.setLimit(repo.orchestrationEnv, project, ProjectBudget(1))
                    var sent = 0
                    suspend fun send() = repo.executionJournal.execute(simulatedKey, "工单", root, guard = {}) { sent++; "ok" }
                    check(send() == "ok")
                    check(runCatching { send() }.isFailure && sent == 1)
                    val amount = repo.agentStore.spending(repo.orchestrationEnv, project)
                    check(amount.used == 1 && amount.unknown == 1)
                    repo.agentStore.setLimit(repo.orchestrationEnv, project, ProjectBudget())
                    if (InstrumentationRegistry.getArguments().getString("systemSchedule") == "true") {
                        scheduledRecovery(app, root, git("rev-parse", "HEAD"))
                    }
                    val plan = MaintenancePlan(target = root, file = "result", charging = false, onCommit = true)
                    withContext(Dispatchers.Main) {
                        val evidence = maintenance.trial(plan)
                        check(evidence.passed && evidence.head == git("rev-parse", "HEAD"))
                        check(maintenance.plans.value.none { it.plan.id == plan.id })
                        maintenance.enable(plan)
                    }
                    suspend fun awaitPlan(test: (MaintenanceState) -> Boolean) = withTimeout(30_000) {
                        while (maintenance.plans.value.none { it.plan.id == plan.id && test(it) }) delay(100)
                    }
                    try {
                        awaitPlan { it.lastPassed > 0 || it.missedSince > 0 }
                        check(app.getSystemService(android.app.job.JobScheduler::class.java).allPendingJobs.any {
                            it.service.className.endsWith("MaintenanceJobService") && it.isPersisted
                        })
                        inst.runOnMainSync {
                            display.activity.setContent {
                                GaliaisTheme(ThemeConfig.DEFAULT, dark = false, reducedMotion = true) {
                                    MaintenanceBoard(app, root, {}, {})
                                }
                            }
                        }
                        click("维护报告")
                        awaitLabel("复制报告", 15_000)
                        click("关闭")
                        // Exercise native ref notifications without changing the commit graph used by the delivery assertions.
                        val first = maintenance.plans.value.first { it.plan.id == plan.id }
                        val sha = git("rev-parse", "HEAD")
                        git("branch", "event", sha)
                        git("switch", "event")
                        awaitPlan { it.triggered || !it.enabled || it.revision > first.revision }
                        git("switch", "main")
                        git("branch", "-d", "event")
                    } finally {
                        withContext(Dispatchers.Main) { maintenance.pause(plan.id) }
                        awaitPlan { !it.enabled }
                        withTimeout(10_000) { while (plan.id in maintenance.running.value) delay(50) }
                        withContext(Dispatchers.Main) { maintenance.erase(plan.id) }
                    }
                    check(maintenance.plans.value.none { it.plan.id == plan.id })
                    val params = jsonOf("repoCwd" to root, "ticketId" to id)
                    val wt = runtime.hubRequest("worktree/prepare", params)
                    val dir = wt.getString("worktreePath")
                    val record = WorkTicket(id, "验证交付", "fixture", repoCwd = root, repoRoot = wt.getString("repoRoot"),
                        worktreePath = dir, targetCwd = dir, branch = wt.getString("branch"), isolated = true,
                        baseBranch = "main", baseCommit = wt.getString("baseCommit"), stage = TicketStage.AWAITING_REVIEW,
                        revision = 1)
                    files.write("$dir/result", "verified")
                    runtime.hubRequest("tickets/save", jsonOf("ticket" to record.toJson()))
                    val dependent = WorkTicket(downstream, "等待实测", "fixture", repoCwd = root, revision = 1,
                        dependsOnTicketIds = listOf(id), dependencyGate = DependencyGate.VERIFIED,
                        stage = TicketStage.BLOCKED_FAILED)
                    repo.agentStore.saveTicket(repo.orchestrationEnv, dependent.toJson(), 0)
                    withContext(Dispatchers.Main) {
                        app.settings.trust(root)
                        coordinator.loadPersisted()
                        coordinator.refreshTicketDiff(id)
                    }
                    suspend fun verify() = withContext(Dispatchers.Main) {
                        val preview = checkNotNull(ticket().previewId) { ticket().diffWarning.orEmpty() }
                        val result = coordinator.verifyTicket(id, preview, testFile = "verify.cjs")
                        check(result.first) { result.second + " " + ticket().verification }
                        check(ticket().verification!!.passed == 1)
                    }
                    inst.runOnMainSync {
                        display.activity.setContent {
                            GaliaisTheme(ThemeConfig.DEFAULT, dark = false, reducedMotion = true) {
                                TicketDeliveryHost(app, id) {}
                            }
                        }
                    }
                    click("生成集成版本")
                    compose.waitUntil(30_000) { ticket().verification != null || ticket().error != null }
                    idle()
                    check(ticket().verification?.verificationId != null) { ticket().error ?: "未收到人工验收凭据" }
                    awaitLabel("人工验收并合并", 10_000)
                    compose.onNodeWithText("下游工单要求实测通过，人工验收后仍会等待。").assertExists()
                    compose.onNodeWithText("人工验收并合并").assertExists()
                    check(ticket().verification?.manual == true && dependent.waitsFor(ticket()))
                    compose.onNode(hasSetTextAction()).performTextReplacement("verify.cjs")
                    verify()
                    awaitLabel("确认合并", 30_000)
                    compose.onNodeWithText("所选测试通过").assertExists()
                    check(!dependent.waitsFor(ticket()))
                    files.write("$dir/result", "late edit")
                    click("确认合并")
                    compose.waitUntil(30_000) { ticket().verification?.verificationId == null }
                    idle()
                    check(ticket().stage == TicketStage.AWAITING_REVIEW)
                    check(git("show", "HEAD:result") == "initial")
                    check(files.exec(listOf("cat", "result"), dir).stdout == "late edit")
                    files.write("$dir/result", "verified")
                    withContext(Dispatchers.Main) { coordinator.refreshTicketDiff(id) }
                    click("运行所选测试")
                    click("确认合并")
                    compose.waitUntil(30_000) { ticket().stage == TicketStage.MERGED }
                    idle()
                    check(ticket().deliveredCommit == git("rev-parse", "HEAD"))
                    check(git("show", "HEAD:result") == "verified")
                    check(git("rev-list", "--count", "HEAD") == "2")
                } finally {
                    withContext(Dispatchers.Main) {
                        app.settings.untrust(root)
                        if (coordinator.tickets.value.any { it.id == downstream }) coordinator.removeTicket(downstream)
                        if (coordinator.tickets.value.any { it.id == id }) coordinator.removeTicket(id)
                    }
                    files.remove(root)
                }
            } finally {
                withContext(Dispatchers.Main) { if (runtime.snapshot.value.bound) runtime.stop() }
                withTimeoutOrNull(10_000) { while (!runtime.snapshot.value.idle && runtime.snapshot.value.bound) delay(100) }
            }
        }
        Unit
    }

    // Require an actual JobService callback. Never force a job or override battery state.
    private suspend fun scheduledRecovery(app: GaliaisApplication, root: String, head: String) {
        val repo = app.conversations
        val manager = repo.maintenance
        val plan = MaintenancePlan(target = root, file = "result", charging = true)
        check(deviceBlock(app, plan) == null) { "需要充电且满足巡检条件" }
        val scheduler = app.getSystemService(JobScheduler::class.java)
        fun state() = manager.plans.value.singleOrNull { it.plan.id == plan.id }
        fun wakeups() = scheduler.allPendingJobs.filter { it.service.className == MaintenanceJobService::class.java.name }
        val owners = (1..app.settings.state.value.maxParallelWorkers).map { "fixture-${plan.id}-$it" }
        try {
            try {
                owners.forEach { check(repo.executionRegistry.acquire(it, owners.size)) }
                withContext(Dispatchers.Main) { manager.enable(plan) }
                withTimeout(15_000) {
                    while (state()?.missedSince == null || state()?.missedSince == 0L) delay(100)
                }
                val deferred = checkNotNull(state())
                check(deferred.status == "等待执行槽位" && deferred.lastPassed == 0L)
                check(wakeups().any { it.isPersisted && it.isRequireCharging && it.extras.getLong("due") == deferred.retryAt })
                check(manager.history(plan.id).isEmpty())
            } finally {
                owners.forEach { repo.executionRegistry.release(it) }
            }
            withTimeout(180_000) {
                while ((state()?.lastPassed ?: 0L) == 0L) delay(200)
            }
            val completed = checkNotNull(state())
            check(completed.lastHead == head && completed.missedSince == 0L && completed.lastMissedMs >= 60_000)
            val run = manager.history(plan.id).single()
            check(run.source == "系统调度" && run.head == head)
            withTimeout(10_000) {
                while (wakeups().none { it.extras.getLong("due") == completed.nextAt }) delay(100)
            }
            println("SYSTEM_JOB_VERIFIED delayMs=${completed.lastMissedMs}")
        } finally {
            withContext(Dispatchers.Main) { manager.pause(plan.id) }
            withTimeout(15_000) {
                while (state()?.enabled == true || plan.id in manager.running.value) delay(100)
            }
            withContext(Dispatchers.Main) { manager.erase(plan.id) }
        }
        check(state() == null && wakeups().none { it.isRequireCharging })
    }
}
