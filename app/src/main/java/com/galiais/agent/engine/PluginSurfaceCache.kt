package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal fun sduiCompiledNodeKey(node: JSONObject, index: Int): String {
    val explicit = node.optString("id").trim()
    if (explicit.isNotEmpty()) return explicit
    val type = node.optString("type").trim().lowercase()
    return "$type:$index"
}

private fun digestCompact(text: String): String {
    if (text.length <= 96) return text
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val hex = CharArray(24)
    val digits = "0123456789abcdef"
    for (i in 0 until 12) {
        val v = bytes[i].toInt() and 0xFF
        hex[i * 2] = digits[v ushr 4]
        hex[i * 2 + 1] = digits[v and 0x0F]
    }
    return String(hex)
}

@Immutable
class CompiledSduiTab(
    val id: String,
    val label: String,
    val signature: String,
    val action: JSONObject?,
    val children: List<CompiledSduiNode>,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is CompiledSduiTab &&
                id == other.id &&
                label == other.label &&
                signature == other.signature &&
                children == other.children
            )

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + signature.hashCode()
        result = 31 * result + children.hashCode()
        return result
    }
}

/**
 * 预编译不可变 SDUI AST 节点：
 * - 在后台线程一次性将 `org.json.JSONObject` 编译为 `@Immutable` 树并计算结构签名；
 * - 刷新时按 `key + signature` 复用未变化子树实例，使 Jetpack Compose 精确跳过未变卡片/图表/表格重组，
 *   消除主线程 `node.toString()` 与整页全量重建抖动。
 */
@Immutable
class CompiledSduiNode(
    val key: String,
    val type: String,
    val signature: String,
    val raw: JSONObject,
    val children: List<CompiledSduiNode> = emptyList(),
    val tabs: List<CompiledSduiTab> = emptyList(),
) {
    override fun equals(other: Any?): Boolean =
        this === other || (
            other is CompiledSduiNode &&
                key == other.key &&
                type == other.type &&
                signature == other.signature &&
                children == other.children &&
                tabs == other.tabs
            )

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + signature.hashCode()
        result = 31 * result + children.hashCode()
        result = 31 * result + tabs.hashCode()
        return result
    }
}

private fun uniqueAllocatedKey(base: String, used: MutableSet<String>): String {
    if (used.add(base)) return base
    var suffix = 1
    while (true) {
        val candidate = "$base#$suffix"
        if (used.add(candidate)) return candidate
        suffix++
    }
}

internal fun compileSduiNodes(
    nodes: List<JSONObject>,
    previous: List<CompiledSduiNode>? = null,
    depth: Int = 0,
): List<CompiledSduiNode> {
    if (nodes.isEmpty() || depth > 24) return emptyList()
    val prevByKey = previous?.associateBy { it.key }.orEmpty()
    val usedKeys = HashSet<String>(nodes.size * 2)
    return nodes.mapIndexed { idx, raw ->
        val stableKey = uniqueAllocatedKey(sduiCompiledNodeKey(raw, idx), usedKeys)
        val type = raw.optString("type").trim().lowercase()
        val sig = digestCompact(raw.toString())
        val prev = prevByKey[stableKey]
        if (prev != null && prev.type == type && prev.signature == sig) {
            return@mapIndexed prev
        }
        val childRaw = raw.optJSONArray("children")?.objects().orEmpty()
        val compiledChildren = if (childRaw.isEmpty()) {
            emptyList()
        } else {
            compileSduiNodes(childRaw, prev?.children, depth + 1)
        }
        val compiledTabs = if (type == "tabs") {
            val prevTabsById = prev?.tabs?.associateBy { it.id }.orEmpty()
            val rawTabList = raw.optJSONArray("tabs")?.objects().orEmpty()
            val usedTabIds = HashSet<String>(rawTabList.size * 2)
            rawTabList.mapIndexed { tIdx, tabObj ->
                val tabLabel = tabObj.optString("label", tabObj.optString("title", "标签 ${tIdx + 1}"))
                val rawTabId = tabObj.optString("id").trim().ifBlank { "$tIdx:$tabLabel" }
                val tabId = uniqueAllocatedKey(rawTabId, usedTabIds)
                val tabSig = digestCompact(tabObj.toString())
                val prevTab = prevTabsById[tabId]
                if (prevTab != null && prevTab.signature == tabSig) {
                    prevTab
                } else {
                    val tChildren = compileSduiNodes(tabObj.optJSONArray("children")?.objects().orEmpty(), prevTab?.children, depth + 1)
                    CompiledSduiTab(
                        id = tabId,
                        label = tabLabel,
                        signature = tabSig,
                        action = tabObj.optJSONObject("action"),
                        children = tChildren,
                    )
                }
            }
        } else {
            emptyList()
        }
        CompiledSduiNode(
            key = stableKey,
            type = type,
            signature = sig,
            raw = raw,
            children = compiledChildren,
            tabs = compiledTabs,
        )
    }
}

@Immutable
data class CachedPluginSurface(
    val pluginId: String,
    val surfaceId: String,
    val slotId: String,
    val mode: String,
    val generationId: String,
    val cwd: String,
    val payload: HostPluginSduiPayload,
    val cachedAtMs: Long,
    val fromDisk: Boolean = false,
) {
    val identityKey: String get() = surfaceIdentityKey(pluginId, surfaceId, slotId)
}

internal fun surfaceIdentityKey(pluginId: String, surfaceId: String, slotId: String = ""): String =
    "$pluginId|$surfaceId|$slotId"

internal fun surfaceExactKey(
    mode: String,
    generationId: String,
    cwd: String,
    pluginId: String,
    surfaceId: String,
    slotId: String = "",
): String = "$mode|$generationId|$cwd|$pluginId|$surfaceId|$slotId"

/**
 * 多级插件 SDUI 渲染缓存（内存 LRU + 轻量磁盘 SWR 快照）：
 * - 切入插件页或切换插件时 0ms 瞬时渲染首帧，彻底消除“每次重新加载”的空白闪屏；
 * - 后台静默校验 revision，内容未变时零传输、零解析、零重组。
 */
class PluginSurfaceCache(
    private val maxMemoryEntries: Int = 48,
    private val maxDiskEntries: Int = 16,
    private val maxDiskPayloadBytes: Int = 180 * 1024,
    private val diskMaxAgeMs: Long = 15 * 60_000L,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val diskMutex = Mutex()
    private val exactLru = LinkedHashMap<String, CachedPluginSurface>(32, 0.75f, true)
    private val latestByIdentity = LinkedHashMap<String, CachedPluginSurface>(24, 0.75f, true)
    private val snapshotsFlow = MutableStateFlow<Map<String, CachedPluginSurface>>(emptyMap())
    val snapshots: StateFlow<Map<String, CachedPluginSurface>> = snapshotsFlow.asStateFlow()

    @Volatile
    private var diskFile: File? = null
    private var diskHydrated = false
    private var persistJob: Job? = null
    private val diskPersistCounter = AtomicInteger(0)
    val diskPersistCount: Int get() = diskPersistCounter.get()
    val deltaCoalescer: DualCadenceSduiCoalescer = DualCadenceSduiCoalescer(
        uiCadenceMs = 100L,
        persistCadenceMs = 1000L,
        onPersistFlush = { scheduleDiskPersist() },
    )

    fun attachDiskFile(file: File) {
        val shouldHydrate = synchronized(lock) {
            if (diskFile == file && diskHydrated) return@synchronized false
            diskFile = file
            diskHydrated = true
            true
        }
        if (shouldHydrate) {
            scope.launch { hydrateFromDisk(file) }
        }
    }

    fun peekExact(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        slotId: String = "",
    ): CachedPluginSurface? = synchronized(lock) {
        exactLru[surfaceExactKey(mode, generationId, cwd, pluginId, surfaceId, slotId)]
    }

    /** 优先返回精确代际缓存；若代际刚切换或冷启动则回退到最近快照用于 SWR 首帧零闪白展示。 */
    fun peekForOpen(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        slotId: String = "",
    ): Pair<CachedPluginSurface?, Boolean> = synchronized(lock) {
        val exact = exactLru[surfaceExactKey(mode, generationId, cwd, pluginId, surfaceId, slotId)]
        if (exact != null) return@synchronized exact to false
        val fallback = latestByIdentity[surfaceIdentityKey(pluginId, surfaceId, slotId)]
        fallback to (fallback != null)
    }

    fun peekLatest(pluginId: String, surfaceId: String, slotId: String = ""): CachedPluginSurface? = synchronized(lock) {
        latestByIdentity[surfaceIdentityKey(pluginId, surfaceId, slotId)]
    }

    fun isFresh(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        ttlMs: Long,
        slotId: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val hit = peekExact(mode, generationId, cwd, pluginId, surfaceId, slotId) ?: return false
        return (nowMs - hit.cachedAtMs) in 0L..ttlMs
    }

    fun put(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        payload: HostPluginSduiPayload,
        slotId: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): CachedPluginSurface {
        val entry = CachedPluginSurface(
            pluginId = pluginId,
            surfaceId = surfaceId,
            slotId = slotId,
            mode = mode,
            generationId = generationId,
            cwd = cwd,
            payload = payload,
            cachedAtMs = nowMs,
            fromDisk = false,
        )
        val exactKey = surfaceExactKey(mode, generationId, cwd, pluginId, surfaceId, slotId)
        val idKey = entry.identityKey
        var needDiskSync = false
        synchronized(lock) {
            if (payload.cachePolicy == "no-store") {
                val removedExact = exactLru.remove(exactKey)
                val removedLatest = latestByIdentity.remove(idKey)
                needDiskSync = removedExact?.payload?.cachePolicy == "persist" || removedLatest?.payload?.cachePolicy == "persist"
            } else {
                val prevLatest = latestByIdentity[idKey]
                exactLru[exactKey] = entry
                while (exactLru.size > maxMemoryEntries) {
                    val eldest = exactLru.entries.iterator().next().key
                    exactLru.remove(eldest)
                }
                latestByIdentity[idKey] = entry
                while (latestByIdentity.size > maxMemoryEntries) {
                    val eldest = latestByIdentity.entries.iterator().next().key
                    latestByIdentity.remove(eldest)
                }
                needDiskSync = payload.cachePolicy == "persist" || prevLatest?.payload?.cachePolicy == "persist"
            }
            snapshotsFlow.value = latestByIdentity.toMap()
        }
        deltaCoalescer.push(SduiDeltaOp.Set(listOf(idKey, "revision"), payload.revision), nowMs)
        if (needDiskSync) scheduleDiskPersist()
        return entry
    }

    /** 将增量 [SduiDeltaOp] 合并至已有缓存页面的原始节点状态并重新编译复用未变子树。 */
    fun applySurfaceDelta(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        ops: List<SduiDeltaOp>,
        slotId: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): CachedPluginSurface? {
        val current = peekExact(mode, generationId, cwd, pluginId, surfaceId, slotId) ?: return null
        if (ops.isEmpty()) return current
        val baseObj = JSONObject()
            .put("pluginId", current.payload.pluginId)
            .put("surfaceId", current.payload.surfaceId)
            .put("title", current.payload.title)
            .put("subtitle", current.payload.subtitle)
            .put("revision", current.payload.revision)
            .put("refreshIntervalMs", current.payload.refreshIntervalMs)
            .put("cachePolicy", current.payload.cachePolicy)
            .put("hidden", current.payload.hidden)
            .put("nodes", JSONArray().apply { current.payload.nodes.forEach { put(it) } })
        val merged = applySduiDeltaOps(baseObj, ops)
        val nextPayload = HostPluginSduiPayload.fromJson(merged, previous = current.payload)
        return put(mode, generationId, cwd, pluginId, surfaceId, nextPayload, slotId, nowMs)
    }

    /** 校验 `unchanged: true` 命中后更新时间戳；若该代际尚不在 `exactLru`（例如磁盘/跨代 SWR 命中），自动晋升入 `exactLru`。 */
    fun touchOrPromote(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        payload: HostPluginSduiPayload,
        slotId: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (payload.cachePolicy == "no-store") return
        val exactKey = surfaceExactKey(mode, generationId, cwd, pluginId, surfaceId, slotId)
        val existing = synchronized(lock) { exactLru[exactKey] }
        if (existing == null || existing.payload != payload) {
            put(mode, generationId, cwd, pluginId, surfaceId, payload, slotId, nowMs)
            return
        }
        synchronized(lock) {
            val cur = exactLru[exactKey] ?: return
            val updated = cur.copy(cachedAtMs = nowMs, fromDisk = false)
            exactLru[exactKey] = updated
            latestByIdentity[updated.identityKey] = updated
            snapshotsFlow.value = latestByIdentity.toMap()
        }
    }

    fun clearPlugin(pluginId: String) {
        synchronized(lock) {
            exactLru.entries.removeAll { it.value.pluginId == pluginId }
            latestByIdentity.entries.removeAll { it.value.pluginId == pluginId }
            snapshotsFlow.value = latestByIdentity.toMap()
        }
        scheduleDiskPersist()
    }

    fun clearAll() {
        synchronized(lock) {
            exactLru.clear()
            latestByIdentity.clear()
            snapshotsFlow.value = emptyMap()
        }
        scheduleDiskPersist()
    }

    fun close() {
        synchronized(lock) {
            persistJob?.cancel()
            persistJob = null
        }
        scope.cancel()
    }

    private fun scheduleDiskPersist() {
        val jobToStart: Job = synchronized(lock) {
            val file = diskFile ?: return
            persistJob?.cancel()
            // 在锁内创建 LAZY 协程并赋值 persistJob，避免并发 put() 互相覆盖导致孤儿写入任务
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(1000L)
                diskMutex.withLock {
                    if (writeToDisk(file)) {
                        diskPersistCounter.incrementAndGet()
                    }
                }
            }
            persistJob = job
            job
        }
        jobToStart.start()
    }

    private fun writeToDisk(file: File): Boolean {
        return runCatching {
            val now = System.currentTimeMillis()
            // 隐私安全默认策略：仅当插件显式声明 cachePolicy == "persist" 且在 TTL 内时才写入磁盘，
            // 敏感/默认 memory-only/no-store 插件绝不明文落盘。
            val entries = synchronized(lock) {
                latestByIdentity.values
                    .filter {
                        it.payload.cachePolicy == "persist" &&
                            !it.payload.hidden &&
                            it.payload.nodes.isNotEmpty() &&
                            (now - it.cachedAtMs) in 0L..diskMaxAgeMs
                    }
                    .sortedByDescending { it.cachedAtMs }
                    .take(maxDiskEntries)
            }
            if (entries.isEmpty()) {
                if (file.exists()) file.delete()
                return@runCatching false
            }
            val arr = JSONArray()
            for (e in entries) {
                val nodesArr = JSONArray()
                e.payload.nodes.forEach { nodesArr.put(it) }
                val payloadJson = JSONObject()
                    .put("pluginId", e.payload.pluginId)
                    .put("surfaceId", e.payload.surfaceId)
                    .put("title", e.payload.title)
                    .put("subtitle", e.payload.subtitle)
                    .put("revision", e.payload.revision)
                    .put("refreshIntervalMs", e.payload.refreshIntervalMs)
                    .put("cachePolicy", e.payload.cachePolicy)
                    .put("hidden", e.payload.hidden)
                    .put("nodes", nodesArr)
                if (payloadJson.toString().length > maxDiskPayloadBytes) continue
                arr.put(
                    JSONObject()
                        .put("pluginId", e.pluginId)
                        .put("surfaceId", e.surfaceId)
                        .put("slotId", e.slotId)
                        .put("mode", e.mode)
                        .put("generationId", e.generationId)
                        .put("cwd", e.cwd)
                        .put("cachedAtMs", e.cachedAtMs)
                        .put("payload", payloadJson),
                )
            }
            val root = JSONObject().put("version", 2).put("entries", arr)
            val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            file.parentFile?.mkdirs()
            try {
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString(), Charsets.UTF_8)
                }
                true
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }.getOrDefault(false)
    }

    private suspend fun hydrateFromDisk(file: File) {
        diskMutex.withLock {
            if (!file.isFile) return@withLock
            runCatching {
                val now = System.currentTimeMillis()
                val raw = file.readText(Charsets.UTF_8)
                if (raw.isBlank()) return@runCatching
                val root = JSONObject(raw)
                // 旧版 v1 未做隐私分层，直接清理以防旧敏感正文残留磁盘
                if (root.optInt("version", 0) != 2) {
                    file.delete()
                    return@runCatching
                }
                val arr = root.optJSONArray("entries") ?: return@runCatching
                val loaded = LinkedHashMap<String, CachedPluginSurface>()
                for (i in 0 until arr.length().coerceAtMost(maxDiskEntries)) {
                    val item = arr.optJSONObject(i) ?: continue
                    val payloadObj = item.optJSONObject("payload") ?: continue
                    val cachedAt = item.optLong("cachedAtMs", 0L)
                    if ((now - cachedAt) !in 0L..diskMaxAgeMs) continue
                    val pluginId = item.optString("pluginId")
                    val surfaceId = item.optString("surfaceId")
                    val slotId = item.optString("slotId")
                    if (pluginId.isBlank() || (surfaceId.isBlank() && slotId.isBlank())) continue
                    val payload = HostPluginSduiPayload.fromJson(payloadObj)
                    if (payload.cachePolicy != "persist") continue
                    val entry = CachedPluginSurface(
                        pluginId = pluginId,
                        surfaceId = surfaceId,
                        slotId = slotId,
                        mode = item.optString("mode"),
                        generationId = item.optString("generationId"),
                        cwd = item.optString("cwd"),
                        payload = payload,
                        cachedAtMs = cachedAt,
                        fromDisk = true,
                    )
                    loaded[entry.identityKey] = entry
                }
                if (loaded.isNotEmpty()) {
                    synchronized(lock) {
                        for ((k, v) in loaded) {
                            if (k !in latestByIdentity) {
                                latestByIdentity[k] = v
                            }
                        }
                        snapshotsFlow.value = latestByIdentity.toMap()
                    }
                }
            }
        }
    }
}

/**
 * 跨导航保留插件页视图状态（有界 LRU，严格绑定 `mode + generationId + cwd + pluginId + surfaceId + slotId`）：
 * 同一插件代际和工作区内切回无感续接滚动与页签；热重载、切换环境或换目录自动隔离，绝不泄漏旧表单或旧状态。
 */
class PluginSurfaceViewMemory(private val maxEntries: Int = 32) {
    class Entry(
        val scopeKey: String,
        val pluginId: String,
    ) {
        @Volatile var scrollIndex: Int = 0
        @Volatile var scrollOffset: Int = 0
        val tabIndices = ConcurrentHashMap<String, Int>()
        val lastServerTabIndices = ConcurrentHashMap<String, Int>()
        val expandedStates = ConcurrentHashMap<String, Boolean>()
        val formValues = ConcurrentHashMap<String, Any>()
        val lastServerFormValues = ConcurrentHashMap<String, String>()
    }

    private val lock = Any()
    private val lru = LinkedHashMap<String, Entry>(16, 0.75f, true)

    fun forSurface(
        mode: String,
        generationId: String,
        cwd: String,
        pluginId: String,
        surfaceId: String,
        slotId: String = "",
    ): Entry {
        val key = surfaceExactKey(mode, generationId, cwd, pluginId, surfaceId, slotId)
        return synchronized(lock) {
            lru[key] ?: Entry(scopeKey = key, pluginId = pluginId).also { created ->
                lru[key] = created
                while (lru.size > maxEntries) {
                    val eldest = lru.entries.iterator().next().key
                    lru.remove(eldest)
                }
            }
        }
    }

    fun clearPlugin(pluginId: String) {
        synchronized(lock) {
            lru.entries.removeAll { it.value.pluginId == pluginId }
        }
    }

    fun clearAll() {
        synchronized(lock) { lru.clear() }
    }
}

/** 工具箱中展示的插件应用入口条目（聚合 `toolbox.app`、兼容旧 `nav.tab` 及全部带页面/面板/命令的激活插件）。 */
@Immutable
data class ToolboxPluginApp(
    val plugin: HostPluginInfo,
    val displayName: String,
    val description: String,
    val badge: String,
    val primarySurfaceId: String?,
    val primaryPanelId: String?,
    val primaryCommand: String?,
    val slotId: String?,
    val priority: Int,
    val pinned: Boolean,
    val recentRank: Int,
) {
    val hasDirectPage: Boolean get() = !primarySurfaceId.isNullOrBlank() || !primaryPanelId.isNullOrBlank()
}

internal fun resolveToolboxPluginApps(
    snapshot: HostPluginSnapshot,
    pinnedIds: List<String> = emptyList(),
    recentIds: List<String> = emptyList(),
): List<ToolboxPluginApp> {
    if (snapshot.safeMode) return emptyList()
    val pinnedIndex = pinnedIds.withIndex().associate { it.value to it.index }
    val recentIndex = recentIds.withIndex().associate { it.value to it.index }
    val apps = mutableListOf<ToolboxPluginApp>()
    for (plugin in snapshot.extensionPlugins) {
        if (plugin.status != "active" || !plugin.enabled) continue
        val featuredSlot = plugin.uiSlots
            .filter { it.slot == "toolbox.app" || it.slot == "nav.tab" }
            .sortedWith(
                compareByDescending<HostPluginUiSlot> { if (it.slot == "toolbox.app") 1 else 0 }
                    .thenByDescending { it.priority }
                    .thenBy { it.id },
            )
            .firstOrNull()
        val primarySurfaceId = featuredSlot?.surfaceId?.takeIf { sid -> plugin.surfaces.any { it.id == sid } }
            ?: plugin.surfaces.firstOrNull()?.id
        val primaryPanelId = featuredSlot?.panelId?.takeIf { pid -> plugin.panels.any { it.id == pid } }
            ?: plugin.panels.firstOrNull()?.id
        val primaryCommand = featuredSlot?.command?.takeIf { it.isNotBlank() }
            ?: plugin.commands.firstOrNull()?.name
        if (featuredSlot == null && primarySurfaceId == null && primaryPanelId == null && primaryCommand == null) {
            continue
        }
        val slotLabel = featuredSlot?.label?.trim().orEmpty()
        val displayName = when {
            plugin.name.isNotBlank() && slotLabel.isNotBlank() && slotLabel.length >= plugin.name.length -> slotLabel
            plugin.name.isNotBlank() -> plugin.name
            slotLabel.isNotBlank() -> slotLabel
            else -> plugin.id
        }
        val desc = featuredSlot?.description?.ifBlank { plugin.description }
            ?: plugin.surfaces.firstOrNull { it.id == primarySurfaceId }?.description?.ifBlank { plugin.description }
            ?: plugin.description
        apps += ToolboxPluginApp(
            plugin = plugin,
            displayName = displayName,
            description = desc,
            badge = featuredSlot?.badge?.takeIf { it.isNotBlank() }
                ?: if (slotLabel.isNotBlank() && slotLabel != displayName) slotLabel else "",
            primarySurfaceId = primarySurfaceId,
            primaryPanelId = primaryPanelId,
            primaryCommand = primaryCommand,
            slotId = featuredSlot?.id,
            priority = featuredSlot?.priority ?: 0,
            pinned = plugin.id in pinnedIndex,
            recentRank = recentIndex[plugin.id] ?: Int.MAX_VALUE,
        )
    }
    return apps.sortedWith(
        compareBy<ToolboxPluginApp> { pinnedIndex[it.plugin.id] ?: Int.MAX_VALUE }
            .thenBy { it.recentRank }
            .thenByDescending { it.priority }
            .thenBy { it.displayName.lowercase() },
    )
}
