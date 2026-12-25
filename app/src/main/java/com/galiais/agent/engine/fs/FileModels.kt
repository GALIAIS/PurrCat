package com.galiais.agent.engine.fs

import androidx.compose.runtime.Immutable

import com.galiais.agent.engine.DEFAULT_WORKSPACE
import org.json.JSONObject
import java.util.UUID

/** 统一虚拟文件系统存储域。 */
enum class FileScope(
    val id: String,
    val label: String,
    val shortLabel: String,
    val defaultRoot: String,
    val isRootElevated: Boolean,
) {
    LINUX_WORKSPACE("linux_workspace", "Linux 工作区", "工作区", DEFAULT_WORKSPACE, false),
    LINUX_ROOT("linux_root", "Linux Root", "容器 Root", "/", true),
    HOST_ROOT("host_root", "手机 Root", "手机 Root", "/", true),
    ANDROID_STORAGE("android_storage", "手机存储", "手机存储", "/storage/emulated/0", false),
    ;

    companion object {
        fun of(id: String?): FileScope = entries.firstOrNull { it.id == id } ?: LINUX_WORKSPACE
    }
}

/** 唯一跨存储域文件引用。 */
@Immutable
data class FileRef(
    val scope: FileScope,
    val path: String,
) {
    val normalizedPath: String
        get() = normalizeVfsPath(path)

    val name: String
        get() {
            val norm = normalizedPath
            if (norm.startsWith("saf://")) {
                val withoutScheme = norm.removePrefix("saf://")
                val docSegment = withoutScheme.substringAfter('/', "")
                if (docSegment.isEmpty()) return withoutScheme.ifEmpty { "外部目录" }
                return ExternalStorageBridge.extractFallbackDisplayName(
                    rawUriString = null,
                    lastPathSegment = null,
                    treeDocId = docSegment,
                    defaultName = docSegment,
                )
            }
            return norm.substringAfterLast('/').ifEmpty { "/" }
        }

    val parentPath: String
        get() {
            val norm = normalizedPath
            if (norm == "/") return "/"
            if (norm.startsWith("saf://")) {
                val withoutScheme = norm.removePrefix("saf://")
                val slash = withoutScheme.indexOf('/')
                return if (slash < 0) norm else "saf://${withoutScheme.substring(0, slash)}"
            }
            return norm.substringBeforeLast('/').ifEmpty { "/" }
        }
}

/** 规范化 POSIX 虚拟路径（允许 SAF URI 透传；保留真实 POSIX 文件名中的首尾空白与换行符）。 */
fun normalizeVfsPath(raw: String): String {
    if (raw.isEmpty()) return "/"
    if (raw.startsWith("saf://") || raw.trimStart().startsWith("saf://")) {
        val trimmedSaf = raw.trim()
        return trimmedSaf.trimEnd('/').ifEmpty { trimmedSaf }
    }
    if (!raw.contains('/') && raw.isBlank()) return "/"
    val clean = if (raw.startsWith('/')) raw else raw.trim().replace('\\', '/')
    if (clean.isEmpty() || clean == "/") return "/"
    val parts = ArrayList<String>()
    for (seg in clean.split('/')) {
        if (seg.isEmpty() || seg == ".") continue
        if (seg == "..") {
            if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
        } else {
            parts.add(seg)
        }
    }
    return if (parts.isEmpty()) "/" else "/" + parts.joinToString("/")
}

fun joinVfsPath(dir: String, name: String): String {
    val cleanName = name.trim().trim('/')
    require(cleanName.isNotEmpty() && !cleanName.contains('/') && cleanName != "." && cleanName != "..") {
        "文件名无效：$name"
    }
    val base = normalizeVfsPath(dir)
    return if (base == "/") "/$cleanName" else "$base/$cleanName"
}

/** 校验并拆分相对路径（支持 `a/b/c.kt` 级联创建，严禁路径穿越 `..`、空段与 NUL 字符）。 */
fun splitValidatedRelativePath(rawRelativePath: String): List<String> {
    val normalized = rawRelativePath.replace('\\', '/').trim().trim('/')
    require(normalized.isNotEmpty()) { "路径不能为空" }
    require(!normalized.contains('\u0000')) { "路径包含非法字符" }
    val segments = normalized.split('/')
    require(segments.all { it.isNotEmpty() && it != "." && it != ".." }) {
        "路径不能包含空段、. 或 ..：$rawRelativePath"
    }
    return segments
}

/** 新建文件冲突策略。 */
enum class CreateConflictPolicy(val label: String) {
    FAIL_IF_EXISTS("重名时阻止"),
    AUTO_RENAME("自动编号重命名"),
    OVERWRITE_WITH_BACKUP("备份后覆盖"),
}

/** 独占创建遇到重名目标时抛出的结构化异常，便于 UI 弹出三选一决策。 */
class FileAlreadyExistsVfsException(
    val existingRef: FileRef,
    message: String = "目标文件已存在：${existingRef.name}",
) : IllegalStateException(message)

/** 基于修改时间、文件大小与内容 SHA-256 的精确修订锚点（解决同秒等长替换误判）。 */
@Immutable
data class FileRevision(
    val mtimeMs: Long,
    val sizeBytes: Long,
    val sha256: String,
) {
    fun encode(): String = "$mtimeMs:$sizeBytes:$sha256"

    fun contentDiffersFrom(other: FileRevision): Boolean = when {
        sha256.isNotEmpty() && other.sha256.isNotEmpty() -> sha256 != other.sha256
        else -> mtimeMs != other.mtimeMs || sizeBytes != other.sizeBytes
    }

    companion object {
        fun decode(raw: String?): FileRevision? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(':')
            if (parts.size < 2) return null
            val mtime = parts[0].toLongOrNull() ?: return null
            val size = parts[1].toLongOrNull() ?: return null
            val sha = parts.getOrNull(2).orEmpty()
            return FileRevision(mtime, size, sha)
        }
    }
}

/** 超大文件流式搜索命中项。 */
@Immutable
data class LargeSearchHit(
    val lineNumber: Int,
    val byteOffset: Long,
    val pageIndex: Int,
    val previewLine: String,
)

/** 文件或目录的完整元数据节点。 */
@Immutable
data class FileNode(
    val scope: FileScope,
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val isSymlink: Boolean = false,
    val symlinkTarget: String? = null,
    val isBrokenSymlink: Boolean = false,
    val size: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val permissions: String = "",
    val octalMode: String = "",
    val owner: String = "",
    val group: String = "",
    val selinuxContext: String? = null,
    val mimeType: String = "",
    val isSpecialFile: Boolean = false,
    val gitStatus: String? = null,
) {
    val ref: FileRef get() = FileRef(scope, path)
    val extension: String get() = if (isDirectory) "" else name.substringAfterLast('.', "").lowercase()
}

/** 挂载点信息。 */
@Immutable
data class MountInfo(
    val mountPoint: String,
    val fsType: String,
    val readOnly: Boolean,
    val device: String = "",
)

/** 目录递归统计结果。 */
@Immutable
data class DirStats(
    val totalBytes: Long,
    val fileCount: Int,
    val dirCount: Int,
)

/** 文件哈希摘要结果。 */
@Immutable
data class FileHashes(
    val md5: String,
    val sha1: String,
    val sha256: String,
    val sha512: String,
)

/** 浏览器多标签页状态。 */
@Immutable
data class FileTab(
    val id: String = UUID.randomUUID().toString().take(8),
    val scope: FileScope,
    val path: String,
    val backStack: List<String> = emptyList(),
    val forwardStack: List<String> = emptyList(),
) {
    /** History may point into a different storage scope. At a fresh tab, walk up to the root. */
    val backTarget: FileRef?
        get() {
            val last = backStack.lastOrNull()
            if (last != null) return FileRef(FileScope.of(last.substringBefore('|')), last.substringAfter('|', "/"))
            val parent = FileRef(scope, path).parentPath
            return if (parent == path) null else FileRef(scope, parent)
        }

    val title: String
        get() = displayTitle()

    fun displayTitle(safTrees: List<MountedSafTree> = emptyList()): String = when {
        path.startsWith("saf://") -> {
            val withoutScheme = path.removePrefix("saf://")
            val treeId = withoutScheme.substringBefore('/')
            val docSegment = withoutScheme.substringAfter('/', "")
            val treeName = safTrees.firstOrNull { it.id == treeId }?.displayName?.ifBlank { null }
                ?: treeId.ifBlank { "外部目录" }
            if (docSegment.isEmpty()) "SAF·$treeName"
            else ExternalStorageBridge.extractFallbackDisplayName(null, null, docSegment, treeName)
        }
        path.startsWith(DIRECT_PREFIX) && scope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT) ->
            (safTrees.externalDisplayPath(path) ?: path).trimEnd('/').substringAfterLast('/')
        path == "/" -> scope.shortLabel
        path == DEFAULT_WORKSPACE && scope == FileScope.LINUX_WORKSPACE -> "workspace"
        path == "/storage/emulated/0" -> "内部存储"
        else -> path.substringAfterLast('/').ifBlank { scope.shortLabel }
    }
}

/** Removing a grant invalidates both the document tree and its direct Linux bindings. */
internal class RemovedTree(id: String?, private val bindings: List<String>, private val fallback: String) {
    private val root = id?.let { "saf://$it" }

    fun contains(scope: FileScope, path: String): Boolean = when (scope) {
        FileScope.ANDROID_STORAGE -> root != null && (path == root || path.startsWith("$root/"))
        FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT -> bindings.any { path == it || path.startsWith("$it/") }
        FileScope.HOST_ROOT -> false
    }

    private fun removedEntry(entry: String) =
        contains(FileScope.of(entry.substringBefore('|')), entry.substringAfter('|', "/"))

    fun cleanTab(tab: FileTab): FileTab = tab.copy(
        path = when {
            !contains(tab.scope, tab.path) -> tab.path
            tab.scope == FileScope.ANDROID_STORAGE -> fallback
            else -> DEFAULT_WORKSPACE
        },
        backStack = tab.backStack.filterNot(::removedEntry),
        forwardStack = tab.forwardStack.filterNot(::removedEntry),
    )
}

enum class ClipboardMode { COPY, CUT }

@Immutable
data class FileClipboard(
    val mode: ClipboardMode,
    val items: List<FileRef>,
)

enum class ConflictPolicy(val label: String) {
    ASK("逐个询问"),
    OVERWRITE("覆盖已有"),
    SKIP("跳过同名"),
    RENAME("自动重命名"),
}

enum class SortField(val label: String) {
    NAME("名称"),
    SIZE("大小"),
    MODIFIED("修改时间"),
    EXTENSION("类型"),
}

enum class ViewMode(val label: String) {
    DETAILED("详细列表"),
    COMPACT("紧凑列表"),
    GRID("缩略图网格"),
}

enum class MediaFilter(val label: String) {
    ALL("全部"),
    CODE("代码"),
    IMAGE("图片"),
    VIDEO("视频"),
    AUDIO("音频"),
    DOC("文档"),
    ARCHIVE("压缩包"),
}

enum class TransferPhase { RUNNING, COMPLETED, FAILED, CANCELLED }

/** 后台流式传输任务状态。 */
@Immutable
data class TransferJob(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val phase: TransferPhase = TransferPhase.RUNNING,
    val currentItem: String = "",
    val doneItems: Int = 0,
    val totalItems: Int = 1,
    val bytesCopied: Long = 0L,
    val totalBytes: Long = -1L,
    val speedBytesPerSec: Long = 0L,
    val error: String? = null,
) {
    val progress: Float?
        get() = when {
            totalBytes > 0L -> (bytesCopied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            totalItems > 0 -> (doneItems.toFloat() / totalItems.toFloat()).coerceIn(0f, 1f)
            else -> null
        }
    val active: Boolean get() = phase == TransferPhase.RUNNING
}

/** 书签条目。 */
@Immutable
data class FileBookmark(
    val id: String,
    val title: String,
    val scope: FileScope,
    val path: String,
    val builtIn: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("scope", scope.id)
        .put("path", path)

    companion object {
        fun fromJson(obj: JSONObject): FileBookmark? {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            val path = obj.optString("path").takeIf { it.isNotBlank() } ?: return null
            return FileBookmark(
                id = id,
                title = obj.optString("title").ifBlank { path.substringAfterLast('/').ifEmpty { "/" } },
                scope = FileScope.of(obj.optString("scope")),
                path = path,
                builtIn = false,
            )
        }
    }
}

/** SAF 持久化挂载的外部目录（支持关联 Linux 工作区镜像实现增量同步与改动写回）。 */
@Immutable
data class MountedSafTree(
    val id: String,
    val uriString: String,
    val displayName: String,
    val workspaceMirrorPath: String? = null,
    val lastSyncedAtMs: Long = 0L,
    val directDocuments: List<String> = emptyList(),
) {
    internal val directRoots: Map<String, String> by lazy {
        directDocuments.associateBy { directGuestPath(id, it) }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("uri", uriString)
        .put("name", displayName)
        .apply {
            if (!workspaceMirrorPath.isNullOrBlank()) put("mirrorPath", workspaceMirrorPath)
            if (directDocuments.isNotEmpty()) put("directDocuments", org.json.JSONArray(directDocuments))
            if (lastSyncedAtMs > 0L) put("lastSyncedAtMs", lastSyncedAtMs)
        }

    companion object {
        fun fromJson(obj: JSONObject): MountedSafTree? {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            val uri = obj.optString("uri").takeIf { it.isNotBlank() } ?: return null
            val mirror = localMirrorPath(obj.optString("mirrorPath", ""))
            return MountedSafTree(
                id = id,
                uriString = uri,
                displayName = obj.optString("name", "外部目录"),
                workspaceMirrorPath = mirror,
                lastSyncedAtMs = if (mirror == null) 0L else obj.optLong("lastSyncedAtMs", 0L),
                directDocuments = obj.optJSONArray("directDocuments")?.let { paths ->
                    (0 until minOf(32, paths.length())).mapNotNull { paths.opt(it) as? String }.distinct()
                }.orEmpty(),
            )
        }
    }
}

/** 外部 SAF 目录与 Linux 工作区双向增量同步结果。 */
@Immutable
data class SafSyncSummary(
    val tree: MountedSafTree,
    val mirrorPath: String,
    val copiedFiles: Int,
    val skippedFiles: Int,
    val totalBytes: Long,
)

/** 解析切换存储域时的目标路径：优先恢复该域上次停留目录（含已挂载 SAF 目录），并在无整机存储权限时自动落入已挂载 SAF 目录。 */
internal fun resolveScopeSwitchTarget(
    targetScope: FileScope,
    rememberedPath: String?,
    defaultPath: String,
    mountedSafTrees: List<MountedSafTree>,
    hasDirectAndroidStorageAccess: Boolean,
): String {
    val cleanRemembered = rememberedPath?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeVfsPath)
    if (targetScope == FileScope.ANDROID_STORAGE) {
        if (cleanRemembered != null) {
            if (cleanRemembered.startsWith("saf://")) {
                val treeId = cleanRemembered.removePrefix("saf://").substringBefore('/')
                if (mountedSafTrees.any { it.id == treeId }) return cleanRemembered
            } else if (hasDirectAndroidStorageAccess || mountedSafTrees.isEmpty()) {
                return cleanRemembered
            }
        }
        if (!hasDirectAndroidStorageAccess && mountedSafTrees.isNotEmpty()) {
            return "saf://${mountedSafTrees.last().id}"
        }
        return defaultPath
    }
    return cleanRemembered ?: defaultPath
}

/** A copy must never resolve into the source tree or any other live external workspace. */
internal fun localMirrorPath(path: String?): String? =
    path?.trim()?.takeIf { it.startsWith('/') }?.let(::normalizeVfsPath)
        ?.takeUnless { it == "/" || it == "/mnt" || directRoot(it) != null }

/** 计算外部 SAF 目录在 Linux 工作区中的确定性镜像路径（重名目录自动追加短 ID 区分）。 */
internal fun resolveSafMirrorPath(
    tree: MountedSafTree,
    existingTrees: List<MountedSafTree>,
    workspaceRoot: String = DEFAULT_WORKSPACE,
): String {
    localMirrorPath(tree.workspaceMirrorPath)?.let { return it }
    val localRoot = localMirrorPath(workspaceRoot) ?: DEFAULT_WORKSPACE
    val safeName = ExternalStorageBridge.sanitizeFilename(tree.displayName)
        .replace(Regex("\\s+"), "_")
        .ifBlank { "mount_${tree.id.take(4)}" }
    val base = normalizeVfsPath("$localRoot/mounts/$safeName")
    val claimed = existingTrees.any { it.id != tree.id && it.workspaceMirrorPath == base }
    return if (!claimed) base else normalizeVfsPath("$localRoot/mounts/${safeName}_${tree.id.take(4)}")
}

/** 按文件大小与整秒修改时间判断增量同步是否可跳过未变动文件。 */
internal fun shouldSkipSyncFile(srcSize: Long, srcMtimeMs: Long, dstSize: Long, dstMtimeMs: Long): Boolean {
    if (srcSize < 0L || dstSize < 0L || srcSize != dstSize) return false
    if (srcMtimeMs <= 0L || dstMtimeMs <= 0L) return false
    return (dstMtimeMs / 1000L) >= (srcMtimeMs / 1000L)
}

/** 搜索结果（兼容文件名搜索与全文内容 Grep 搜索）。 */
@Immutable
data class SearchHit(
    val scope: FileScope,
    val path: String,
    val name: String,
    val isDirectory: Boolean = false,
    val lineNumber: Int? = null,
    val previewLine: String? = null,
    val size: Long = 0L,
)

/** 磁盘占用分析行。 */
@Immutable
data class DiskUsageEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val bytes: Long,
    val fileCount: Int = 0,
)

/** 回收站记录。 */
@Immutable
data class TrashEntry(
    val id: String,
    val originalScope: FileScope,
    val originalPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val deletedAtMs: Long,
    val trashFilePath: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("scope", originalScope.id)
        .put("originalPath", originalPath)
        .put("name", name)
        .put("isDirectory", isDirectory)
        .put("size", size)
        .put("deletedAtMs", deletedAtMs)
        .put("trashFilePath", trashFilePath)

    companion object {
        fun fromJson(obj: JSONObject): TrashEntry? {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            val trashPath = obj.optString("trashFilePath").takeIf { it.isNotBlank() } ?: return null
            return TrashEntry(
                id = id,
                originalScope = FileScope.of(obj.optString("scope")),
                originalPath = obj.optString("originalPath"),
                name = obj.optString("name"),
                isDirectory = obj.optBoolean("isDirectory"),
                size = obj.optLong("size"),
                deletedAtMs = obj.optLong("deletedAtMs"),
                trashFilePath = trashPath,
            )
        }
    }
}

/** 压缩包内部条目。 */
@Immutable
data class ArchiveItem(
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressedSize: Long = -1L,
    val modifiedMs: Long = 0L,
)

/** APK 静态信息摘要。 */
@Immutable
data class ApkInspectInfo(
    val packageName: String,
    val appLabel: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val abis: List<String>,
    val permissions: List<String>,
    val signingSha256: String?,
)

/** 文件大小人类可读格式。 */
fun formatFileSize(bytes: Long): String {
    if (bytes < 0L) return "—"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.2f MB", mb)
    return String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
}
