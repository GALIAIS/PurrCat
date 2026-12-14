package com.galiais.agent.engine

import android.util.Log
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** The coordinator uses the same engine adapters as chat; this boundary also permits lifecycle tests. */
internal interface SuperAgentHost {
    val settingsState: StateFlow<SettingsState>
    val snapshot: StateFlow<RuntimeSnapshot>
    val requests: StateFlow<List<PendingRequest>>
    val conversations: StateFlow<Map<ConversationKey, ConversationState>>
    val environment: String get() = "test"
    val hubAvailable: Boolean
    fun isInstalled(engineId: String): Boolean
    suspend fun checkSource(ticket: WorkTicket) {}
    fun checkGrant(ticket: WorkTicket) {}
    fun checkDelivery(ticket: WorkTicket) {}
    suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject
    suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions): ConversationKey
    suspend fun runTask(key: ConversationKey, prompt: String): String
    suspend fun execute(key: ConversationKey, prompt: String, role: String, cwd: String, ticket: WorkTicket? = null,
        guard: () -> Unit): String {
        guard()
        return runTask(key, prompt)
    }
    suspend fun interrupt(key: ConversationKey)
    suspend fun setEffort(key: ConversationKey, effort: String)
    fun title(key: ConversationKey, title: String)
    fun trust(cwd: String)
    fun untrust(cwd: String)
    fun notify(message: String)
    fun warn(message: String, error: Exception)
    fun state(key: ConversationKey): ConversationState? = conversations.value[key]
}

internal class RepositorySuperAgentHost(
    private val repo: ConversationRepository,
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
) : SuperAgentHost {
    override suspend fun checkSource(ticket: WorkTicket) = repo.maintenance.checkSource(ticket)
    override fun checkGrant(ticket: WorkTicket) = repo.maintenance.requireGrant(ticket)
    override fun checkDelivery(ticket: WorkTicket) = repo.maintenance.requireDeliveryAuthorization(ticket)
    override val settingsState get() = settings.state
    override val snapshot get() = runtime.snapshot
    override val requests get() = repo.requests
    override val conversations get() = repo.conversations
    override val hubAvailable get() = runtime.hubAvailable
    override fun isInstalled(engineId: String) = repo.hub.isInstalled(engineId)
    override val environment get() = repo.orchestrationEnv
    override suspend fun hubRequest(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
        val env = environment
        return when (method) {
            "tickets/list" -> {
                val legacy = try { runtime.hubRequest(method, params.put("migrate", true), timeoutMs) }
                catch (err: Exception) {
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    warn("旧工单导入失败", err)
                    notify("旧工单暂未导入，重连后重试")
                    JSONObject()
                }
                check(environment == env) { "运行环境已切换" }
                repo.agentStore.listTickets(env, legacy)
            }
            "tickets/save" -> repo.agentStore.saveTicket(params.getString("env"), params.getJSONObject("ticket"), params.getLong("expectedRevision"))
            "tickets/delete" -> repo.agentStore.deleteTicket(params.getString("env"), params.getString("ticketId"), params.getLong("revision"))
            else -> runtime.hubRequest(method, params, timeoutMs = timeoutMs)
        }
    }
    override suspend fun execute(key: ConversationKey, prompt: String, role: String, cwd: String, ticket: WorkTicket?,
        guard: () -> Unit): String {
        ensureLoaded(key)
        return repo.executionJournal.execute(key, role, cwd, ticket?.repair, ticket?.attemptId ?: com.galiais.agent.newId(), ticket?.repoCwd ?: cwd, {
            guard()
            check(isInstalled(key.engine.id)) { "Agent 不可用" }
            val provider = repo.state(key)?.providerId
            if (ticket?.repair != null) {
                val st = settings.state.value
                val expected = st.worker().providerId ?: st.defaultProviderIdFor(key.engine)
                check(provider.orEmpty() == expected.orEmpty()) { "维护服务商已变化" }
            }
            check(provider.isNullOrBlank() || settings.state.value.provider(provider)?.enabled == true) { "服务商不可用" }
            if (key.engine.isClaudeFamily) check(cwd in settings.state.value.trustedProjects) { "项目信任已撤销" }
        }) { repo.adapter(key.engine).runTask(key, prompt) }
    }
    override suspend fun create(engine: EngineKind, cwd: String, options: CreateOptions) = repo.create(engine, cwd, options)
    override suspend fun runTask(key: ConversationKey, prompt: String): String {
        ensureLoaded(key)
        return repo.adapter(key.engine).runTask(key, prompt)
    }
    override suspend fun interrupt(key: ConversationKey) = repo.adapter(key.engine).interrupt(key)
    private suspend fun ensureLoaded(key: ConversationKey) {
        if (repo.state(key)?.loaded != true) repo.withEngineOperation(key.engine.id) { repo.adapter(key.engine).load(key) }
    }
    override suspend fun setEffort(key: ConversationKey, effort: String) {
        ensureLoaded(key)
        repo.adapter(key.engine).setEffort(key, effort)
    }
    override fun title(key: ConversationKey, title: String) {
        if (key.engine.isCodexFamily) repo.codexFor(key.engine).assignTaskTitle(key, title)
        repo.update(key) { it.copy(summary = it.summary.copy(title = title)) }
    }
    override fun trust(cwd: String) = settings.trust(cwd)
    override fun untrust(cwd: String) = settings.untrust(cwd)
    override fun notify(message: String) = repo.notify(message)
    override fun warn(message: String, error: Exception) { Log.w("GALIAIS", message, error) }
}
