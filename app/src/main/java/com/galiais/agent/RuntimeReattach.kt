package com.galiais.agent

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files

private const val DIRECT_MUX_SOCKET_BUFFER_BYTES = 256 * 1024

internal fun connectUnixDomainSocket(socket: LocalSocket, file: File) {
    fun connect(path: String) = socket.connect(
        LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM),
    )
    if (file.path.toByteArray().size < 108) return connect(file.path)
    // A full profile id on a secondary Android user can exceed sockaddr_un.sun_path.
    val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
        OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC
    val fd = Os.open(file.parentFile!!.path, flags, 0)
    try {
        check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode)) { "后台通道目录无效" }
        ParcelFileDescriptor.dup(fd).use { connect("/proc/self/fd/${it.fd}/${file.name}") }
    } finally {
        Os.close(fd)
    }
}

internal fun isDirectMuxGenerationValid(sockFile: File, expectedGeneration: String?): Boolean {
    if (expectedGeneration.isNullOrBlank()) return true
    val parent = sockFile.parentFile ?: return false
    val channel = sockFile.name.removeSuffix(".sock")
    if (channel.isBlank()) return false
    val genFile = File(parent, "$channel.generation")
    if (Files.isSymbolicLink(genFile.toPath()) || !genFile.isFile) return false
    if (genFile.length() > 4096L) return false
    return runCatching { genFile.readText(Charsets.UTF_8) == expectedGeneration }.getOrDefault(false)
}

/**
 * 尝试直连同 UID 持有的常驻 `guest-mux` Unix Domain Socket，彻底省去重复 fork `su` / `chroot` / 4 份 Node 代理进程。
 * 若通道尚未启动、世代不匹配或发生权限/连接错误，安全关闭并返回 null，由上层无缝回退至标准 `launch-*.sh` 路径。
 */
internal fun tryOpenDirectMuxSocket(sockFile: File, expectedGeneration: String?): LocalSocket? {
    val stat = try {
        Os.lstat(sockFile.path)
    } catch (_: ErrnoException) {
        return null
    }
    if (!OsConstants.S_ISSOCK(stat.st_mode)) return null
    if (stat.st_uid != Process.myUid()) return null
    if (!isDirectMuxGenerationValid(sockFile, expectedGeneration)) return null
    val socket = LocalSocket()
    return try {
        connectUnixDomainSocket(socket, sockFile)
        runCatching { socket.sendBufferSize = DIRECT_MUX_SOCKET_BUFFER_BYTES }
        runCatching { socket.receiveBufferSize = DIRECT_MUX_SOCKET_BUFFER_BYTES }
        socket
    } catch (_: IOException) {
        runCatching { socket.close() }
        null
    } catch (_: ErrnoException) {
        runCatching { socket.close() }
        null
    } catch (_: RuntimeException) {
        runCatching { socket.close() }
        null
    }
}

internal fun shouldFastReattachRuntime(
    checkpointChanged: Boolean,
    hasHealthyBaseline: Boolean,
    recovered: Boolean,
    linuxReady: Boolean,
    vmProvisioned: Boolean,
    daemonPresent: Boolean,
    generationMatched: Boolean,
    runtimeScriptPresent: Boolean,
): Boolean = !checkpointChanged &&
    hasHealthyBaseline &&
    !recovered &&
    linuxReady &&
    vmProvisioned &&
    daemonPresent &&
    generationMatched &&
    runtimeScriptPresent

/**
 * 判断启动/划卡重连瞬间是否应延迟短暂宽限期（450ms）再显示首页 RuntimeCard，避免 50–150ms 无感直连闪烁「正在重新连接后台引擎」。
 * 停止态、待命态、报错态、维护态、停止中及首次安装均立即显示（0ms 延迟）。
 */
internal fun shouldDeferTransientRuntimeCard(
    state: String,
    reattached: Boolean,
    firstTimeSetup: Boolean,
    installed: Boolean,
): Boolean {
    if (firstTimeSetup) return false
    return when (state) {
        "connecting" -> true
        "preparing" -> installed
        "starting-engine" -> reattached || installed
        else -> false
    }
}

internal fun resolveFastReattachCodexVersion(codexInfo: JSONObject?, fallback: String): String =
    codexInfo?.optString("userAgent")
        ?.substringAfter('/', "")
        ?.substringBefore(' ')
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: fallback

internal data class ParallelReattachResult(
    val gatewayInfo: JSONObject,
    val hubInfo: JSONObject,
    val codexInfo: JSONObject?,
    val claudeInfo: JSONObject?,
)

/**
 * 并行重连已存活的常驻 mux 通道（gateway / agent-hub 必选，codex / claude 可选），
 * 将原先串行 ~2.2s 的 4 次启动压缩至单次并行直连（~20–60ms）。
 */
internal fun connectChannelsInParallel(
    startGateway: () -> JSONObject,
    startHub: () -> JSONObject,
    startCodex: (() -> JSONObject)?,
    startClaude: (() -> JSONObject)?,
    onOptionalFailure: (String, Exception) -> Unit,
): ParallelReattachResult {
    val pool = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
        Thread(r, "galiais-reattach").apply { isDaemon = true }
    }
    try {
        val gwFut = pool.submit<JSONObject> { startGateway() }
        val hubFut = pool.submit<JSONObject> { startHub() }
        val codexFut = startCodex?.let { fn ->
            pool.submit<JSONObject?> {
                try { fn() } catch (e: Exception) { onOptionalFailure("codex", e); null }
            }
        }
        val claudeFut = startClaude?.let { fn ->
            pool.submit<JSONObject?> {
                try { fn() } catch (e: Exception) { onOptionalFailure("claude", e); null }
            }
        }
        fun unwrap(label: String, fut: java.util.concurrent.Future<JSONObject>): JSONObject = try {
            fut.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause as? Exception ?: e
            throw IllegalStateException("$label：${cause.message ?: "引擎连接失败"}", cause)
        }
        val gwInfo = unwrap("协议网关", gwFut)
        val hubInfo = unwrap("Agent 服务", hubFut)
        val codexInfo = runCatching { codexFut?.get() }.getOrNull()
        val claudeInfo = runCatching { claudeFut?.get() }.getOrNull()
        return ParallelReattachResult(gwInfo, hubInfo, codexInfo, claudeInfo)
    } finally {
        pool.shutdownNow()
    }
}

internal enum class MuxReloadProbeStatus {
    /** 套接字不存在或连接被明确拒绝。 */
    UNAVAILABLE,
    /** 超时、权限不足、旧版协议或回执中断，无法确认是否空闲。 */
    UNKNOWN,
    /** 守护进程空闲。 */
    IDLE,
    /** 无活跃回合或审批，仅残留旧连接未确认的重放通知。 */
    REPLAY_ONLY,
    /** 无活跃回合或审批，但尚有客户端连接（升级刚杀旧进程时可能正在 detach）。 */
    CLIENT_ONLY,
    /** 存在活跃任务（运行中回合、待审批请求、恢复/终止中）或旧版仅返回 busy=true。 */
    ACTIVE_WORK,
}

internal fun isRecoverableMuxProbeIoError(error: java.io.IOException): Boolean {
    if (error is java.net.SocketTimeoutException) return true
    val msg = error.message.orEmpty()
    return msg.contains("Try again", ignoreCase = true) ||
        msg.contains("Resource temporarily unavailable", ignoreCase = true) ||
        msg.contains("EAGAIN", ignoreCase = true) ||
        msg.contains("EWOULDBLOCK", ignoreCase = true) ||
        msg.contains("timed out", ignoreCase = true) ||
        msg.contains("ETIMEDOUT", ignoreCase = true) ||
        msg.contains("ECONNREFUSED", ignoreCase = true) ||
        msg.contains("Connection refused", ignoreCase = true) ||
        msg.contains("ENOENT", ignoreCase = true) ||
        msg.contains("No such file", ignoreCase = true) ||
        msg.contains("EACCES", ignoreCase = true) ||
        msg.contains("EPERM", ignoreCase = true) ||
        msg.contains("Permission denied", ignoreCase = true) ||
        msg.contains("EPIPE", ignoreCase = true) ||
        msg.contains("Broken pipe", ignoreCase = true) ||
        msg.contains("ECONNRESET", ignoreCase = true) ||
        msg.contains("Connection reset", ignoreCase = true)
}

internal fun classifyMuxProbeFailure(error: java.io.IOException, connected: Boolean): MuxReloadProbeStatus {
    if (connected || error is java.net.SocketTimeoutException || !isRecoverableMuxProbeIoError(error)) {
        return MuxReloadProbeStatus.UNKNOWN
    }
    val message = error.message.orEmpty()
    val absent = listOf("ENOENT", "No such file", "ECONNREFUSED", "Connection refused")
        .any { message.contains(it, ignoreCase = true) }
    return if (absent) MuxReloadProbeStatus.UNAVAILABLE else MuxReloadProbeStatus.UNKNOWN
}

internal fun classifyMuxReloadReply(
    reply: JSONObject,
    peerPid: Int,
    expectedChannel: String,
): MuxReloadProbeStatus {
    check(reply.getInt("pid") == peerPid && reply.getString("channel") == expectedChannel) { "后台引擎身份不匹配" }
    val busy = reply.getBoolean("busy")
    if (!busy) return MuxReloadProbeStatus.IDLE
    if (!reply.has("activeWork")) return MuxReloadProbeStatus.ACTIVE_WORK
    if (reply.optBoolean("activeWork", false)) return MuxReloadProbeStatus.ACTIVE_WORK
    if (reply.optBoolean("hasClient", false)) return MuxReloadProbeStatus.CLIENT_ONLY
    return MuxReloadProbeStatus.REPLAY_ONLY
}

internal fun isProtectedMuxStatus(status: MuxReloadProbeStatus, upgrading: Boolean): Boolean = when (status) {
    MuxReloadProbeStatus.UNAVAILABLE, MuxReloadProbeStatus.IDLE -> false
    MuxReloadProbeStatus.REPLAY_ONLY -> !upgrading
    MuxReloadProbeStatus.UNKNOWN, MuxReloadProbeStatus.CLIENT_ONLY, MuxReloadProbeStatus.ACTIVE_WORK -> true
}
