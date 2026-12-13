package com.galiais.agent.engine

import com.galiais.agent.GaliaisApplication

internal class PermissionChanged(message: String) : IllegalStateException(message)

internal fun MaintenancePlan.requireIdentity(actual: String) {
    if (actual.isBlank() || identity.isNotBlank() && identity != actual) throw PermissionChanged("目标身份已变化，请重新授权")
}

internal fun PcHostInfo.maintenanceIdentity(): String {
    if (!hasToken || tlsInsecure || !(tls && tlsFingerprint.isNotBlank() || transport == "relay" && pairId.isNotBlank()))
        throw PermissionChanged("请先配对电脑并固定 TLS 证书或中继身份")
    return fingerprint(id, transport, address, port, url, relayUrl, pairId, tlsFingerprint, permissionLevel, updatedAt)
}

internal fun HostPluginSnapshot.maintenanceIdentity(id: String): String {
    val plugin = plugins.singleOrNull { it.id == id }
    if (safeMode || plugin == null || !plugin.enabled || plugin.status != "active" ||
        !plugin.grantedCapabilities.containsAll(plugin.requiredCapabilities)) throw PermissionChanged("插件不可用或授权已撤销")
    return fingerprint(id, plugin.version, plugin.executionTier, plugin.grantedCapabilities.sorted(), plugin.dirPath)
}

internal fun MaintenancePlan.fileParams() = jsonOf("repoCwd" to target, "file" to file, "identity" to identity, "branch" to branch)

internal class MaintenanceExecutor(private val repo: ConversationRepository) {
    private val pc get() = (repo.runtime.app as GaliaisApplication).computerUse

    suspend fun inspect(plan: MaintenancePlan, baseline: String = "", bindOnly: Boolean = false): Pair<MaintenancePlan, CheckEvidence> {
        check(repo.runtime.snapshot.value.ready && repo.runtime.hubAvailable) { "请启动运行环境" }
        val now = System.currentTimeMillis()
        plan.validate(now)
        return when (plan.kind) {
            CheckKind.FILE -> {
                val raw = repo.runtime.hubRequest("maintenance/inspect", plan.fileParams().put("baseline", baseline), 45_000)
                plan.requireIdentity(raw.getString("identity"))
                val bound = plan.copy(identity = raw.getString("identity"), branch = raw.getString("branch"))
                val code = raw.getString("code")
                check((code == "pass") == raw.getBoolean("ok") && (plan.branch.isBlank() || plan.branch == bound.branch))
                bound to CheckEvidence(code, raw.getString("message"), raw.getString("input"),
                    raw.getString("head"), raw.optBoolean("skipped"))
            }
            CheckKind.USAGE -> {
                val since = plan.midnight(now)
                val data = repo.runtime.hubRequest("maintenance/usage", jsonOf("since" to since, "until" to now), 15_000)
                val amount = data.getLong("micros")
                val unknown = data.getInt("unknown")
                val calls = data.getInt("requests")
                val label = "今日 $calls 次 · 估算 ${amount / 1_000_000.0} 美元"
                val evidence = when {
                    calls == 0 -> CheckEvidence("no-data", "今日暂无用量数据")
                    unknown > 0 -> CheckEvidence("unknown", "$label · $unknown 次费用待核算")
                    amount > checkNotNull(plan.dailyLimitMicros) -> CheckEvidence("over", "超过告警金额 · $label")
                    else -> CheckEvidence("pass", label)
                }
                plan to evidence.copy(input = fingerprint(since, calls, amount, unknown))
            }
            CheckKind.PLUGIN -> {
                val id = repo.extensions.refreshHostPlugins().maintenanceIdentity(plan.target)
                plan.requireIdentity(id)
                plan.copy(identity = id) to CheckEvidence("pass", "插件已启用，所需权限齐全", id)
            }
            CheckKind.COMPUTER -> {
                pc.refreshHosts()
                fun identity() = pc.hosts.value.singleOrNull { it.id == plan.target }?.maintenanceIdentity()
                    ?: throw PermissionChanged("电脑已解绑")
                val id = identity()
                plan.requireIdentity(id)
                val bound = plan.copy(identity = id)
                if (bindOnly) return bound to CheckEvidence("bound", "已核对配对信息")
                val answer = pc.pingHost(plan.target)
                pc.refreshHosts()
                bound.requireIdentity(identity())
                val evidence = when {
                    answer.emergencyStopActive -> throw PermissionChanged("电脑已紧急停止")
                    !answer.ok || answer.platform.isBlank() -> CheckEvidence("offline", "电脑离线或回执不完整")
                    else -> CheckEvidence("pass", "已连接 · ${answer.platform.take(32)} · ${answer.latencyMs} 毫秒", id)
                }
                bound to evidence
            }
        }
    }
}
