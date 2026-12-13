package com.galiais.agent.engine.fs

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.system.Os
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.WorkspaceFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.security.MessageDigest
import java.util.UUID

internal const val DIRECT_PREFIX = "/mnt/purrcat-"
private val volumeId = Regex("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}|[A-Fa-f0-9]{8}(?:-[A-Fa-f0-9]{4}){3}-[A-Fa-f0-9]{12}")

internal data class DirectWorkspace(val treeId: String, val docId: String, val source: File, val guest: String)

internal class DirectAccessRequired : IllegalStateException("系统未开放本地路径读写权限，请授权所有文件访问或同步副本")
internal data class DirectAvailability(val issue: String? = null, val requestAccess: Boolean = false)

private val mountChange = Mutex()
private val validGuest = Regex("/mnt/purrcat-[a-f0-9]{20}")
private val primaryVolume = Regex("/storage/emulated/[0-9]+")

/** Only the platform external-storage provider has a documented volume:relative/path layout. */
internal fun resolveDirectWorkspace(
    treeId: String, authority: String?, treeDocId: String, docId: String, primaryStorage: File,
): DirectWorkspace {
    require(authority == "com.android.externalstorage.documents") { "该存储仅支持文档访问，请同步副本" }
    val grant = treeDocId.trimEnd('/')
    require(':' in grant && (docId == grant || docId.startsWith(if (grant.endsWith(':')) grant else "$grant/"))) {
        "目录超出授权范围"
    }
    require(':' in docId && docId.length <= 4096) { "外部目录标识无效" }
    val volume = docId.substringBefore(':')
    val relative = docId.substringAfter(':')
    val base = when {
        volume == "primary" -> primaryStorage
        volumeId.matches(volume) -> File("/storage", volume)
        else -> error("该存储卷不支持直接挂载，请同步副本")
    }
    require(relative.split('/').all { part ->
        part.isNotBlank() && part != "." && part != ".." &&
            part.none { it.isISOControl() || it in ":|\\" }
    }) { "请选择具体的项目目录" }
    val key = MessageDigest.getInstance("SHA-256").digest("$treeId\u0000$docId".toByteArray())
        .take(10).joinToString("") { "%02x".format(it) }
    return DirectWorkspace(treeId, docId, File(base, relative), DIRECT_PREFIX + key)
}

internal fun directWorkspace(context: Context, tree: MountedSafTree, docId: String): DirectWorkspace {
    val uri = Uri.parse(tree.uriString)
    val access = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
    check(access?.isReadPermission == true && access.isWritePermission) { "请重新挂载目录并授予读写权限" }
    val mount = resolveDirectWorkspace(tree.id, uri.authority, DocumentsContract.getTreeDocumentId(uri), docId,
        Environment.getExternalStorageDirectory())
    val dir = mount.source
    check(dir.canonicalFile == dir.absoluteFile) { "不支持通过链接挂载外部目录" }
    if (!dir.isDirectory || !dir.canRead() || !dir.canWrite() || !dir.canExecute()) {
        if (!LocalFsHelper.hasAllFilesAccess(context)) throw DirectAccessRequired()
        error("无法读写该目录，请检查存储设备或同步副本")
    }
    return mount
}

internal fun directMountRecord(mount: DirectWorkspace): String {
    val path = mount.source.absolutePath
    val volume = path.removePrefix("/storage/").substringBefore('/')
    val base = if (volume == "emulated") "/storage/emulated/" + path.removePrefix("/storage/emulated/").substringBefore('/') else "/storage/$volume"
    require(validGuest.matches(mount.guest) && path.startsWith("$base/") &&
        (primaryVolume.matches(base) || volumeId.matches(volume)) &&
        path.substring(base.length + 1).split('/').all { part ->
            part.isNotBlank() && part != "." && part != ".." && part.none { it.isISOControl() || it in ":|\\" }
        }) { "无效的工作区挂载路径" }
    return "$path|${mount.guest}\n"
}

// Include the exact map in the daemon generation. A detached process cannot retain stale grants.
internal fun writeDirectMountList(context: Context, mounts: Collection<DirectWorkspace>): String {
    val dest = File(context.filesDir, "workspace-mounts.list")
    if (mounts.isEmpty() && !dest.exists()) return ""
    val bytes = mounts.sortedBy { it.guest }.joinToString("") { directMountRecord(it) }.toByteArray()
    val tmp = File.createTempFile("direct-", ".tmp", context.filesDir)
    try {
        tmp.writeBytes(bytes)
        Os.rename(tmp.absolutePath, dest.absolutePath)
    } finally { tmp.delete() }
    return if (bytes.isEmpty()) "" else ":" + MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
}

private suspend fun <T> changingMounts(action: suspend () -> T): T {
    check(mountChange.tryLock()) { "正在更新工作区，请稍后再试" }
    return try { withContext(NonCancellable) { action() } } finally { mountChange.unlock() }
}

private fun GaliaisApplication.checkWorkspaceChange() {
    check(runtime.snapshot.value.ready) { "请先启动运行环境" }
    check(conversations.conversations.value.values.none { it.running } && conversations.requests.value.isEmpty() &&
        conversations.cliUpdates.states.value.values.none { it.installing } &&
        conversations.hub.statuses.value.values.none { it.installing }) { "请先结束当前任务、审批和安装" }
}

private suspend fun GaliaisApplication.restartForMounts() {
    runtime.restart()
    withTimeout(20_000) { runtime.snapshot.first { !it.ready } }
    val result = withTimeout(120_000) { runtime.snapshot.first { it.ready || it.state == "error" } }
    check(result.ready) { result.message.ifBlank { "运行环境重启失败" } }
}

internal suspend fun GaliaisApplication.useExternalWorkspace(path: String): String = changingMounts {
    val mount = withContext(Dispatchers.IO) {
        val (tree, _, docId) = fileManager.parseSafRef(path)
        directWorkspace(this@useExternalWorkspace, tree, docId)
    }
    val already = fileManager.directMount(mount.guest) != null
    if (!already) {
        checkWorkspaceChange()
        withContext(Dispatchers.IO) { fileManager.updateDirectMount(mount, true) }
    }
    try {
        if (!already) restartForMounts()
        // A successful cd alone might be an empty mount point. Prove both views see the same file.
        val leaf = ".purrcat-${UUID.randomUUID()}"
        val token = UUID.randomUUID().toString()
        val testFile = File(mount.source, leaf)
        withContext(Dispatchers.IO) {
            check(testFile.createNewFile()) { "无法在项目目录创建检查文件" }
            try {
                testFile.writeText(token)
                val check = WorkspaceFiles(runtime, envSsh).exec(listOf("sh", "-c",
                    "test -w . && test \"\$(cat -- \"\$1\")\" = \"\$2\"", "check", leaf, token), mount.guest)
                check(check.exitCode == 0) { "Linux 无法直接读写此目录，请同步副本" }
            } finally { testFile.delete() }
        }
        mount.guest
    } catch (error: Exception) {
        if (!already) {
            withContext(Dispatchers.IO) { fileManager.updateDirectMount(mount, false) }
            // A failed probe can occur after the guest has already acquired the new binding.
            runCatching {
                if (runtime.snapshot.value.ready) restartForMounts() else runtime.stop()
            }.onFailure { runtime.stop(); error.addSuppressed(it) }
        }
        throw error
    }
}

internal suspend fun GaliaisApplication.removeExternalTree(tree: MountedSafTree) = changingMounts {
    val current = fileManager.mountedSafTrees.value.singleOrNull { it.id == tree.id } ?: return@changingMounts
    val direct = current.directDocuments.isNotEmpty()
    if (direct && !runtime.snapshot.value.idle) checkWorkspaceChange()
    val paths = withContext(Dispatchers.IO) {
        val paths = fileManager.directPathsFor(current)
        fileManager.unmountSafTree(tree.id)
        paths
    }
    settings.state.value.projects.filter { project -> paths.any { project == it || project.startsWith("$it/") } }
        .forEach { settings.untrust(it); settings.removeProject(it) }
    if (direct && runtime.snapshot.value.ready) {
        try { restartForMounts() } catch (error: Exception) { runtime.stop(); throw error }
    }
}
