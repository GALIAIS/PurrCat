package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pi Chord Delta 启发式 Android 端线程安全慢消费者增量折并与双节奏合并器（已加固）：
 * - 完整支持 Chord 7 种操作码：`Replace(r)` / `Set(s)` / `Delete(d)` / `Append(a)` /
 *   `TrimFront(t)` / `Splice(p)` / `Permute(m)`；
 * - 严格按祖先/后代路径重叠关系清理折叠索引，彻底消除 `Set->Append->Set` 与 `Delete(parent)` 乱序数据损坏；
 * - 全程 `synchronized(lock)` 线程安全，可安全在 `Dispatchers.Default`/`IO`/`Main` 并发调用；
 * - 内置 `applySduiDeltaOps(root, ops)` 不可变/结构化 JSON 状态合并器，直接支撑 [PluginSurfaceCache]。
 */
sealed class SduiDeltaOp {
    data class Replace(val snapshot: Any?) : SduiDeltaOp()
    data class Set(val path: List<String>, val value: Any?) : SduiDeltaOp()
    data class Append(val path: List<String>, val text: String) : SduiDeltaOp()
    data class Delete(val path: List<String>) : SduiDeltaOp()
    data class TrimFront(val path: List<String>, val count: Int) : SduiDeltaOp()
    data class Splice(val path: List<String>, val index: Int, val deleteCount: Int, val items: List<Any?> = emptyList()) : SduiDeltaOp()
    data class Permute(val path: List<String>, val order: List<Int>) : SduiDeltaOp()
}

class UnsafeDeltaPathException(segment: String) : IllegalArgumentException("拒绝不安全的增量路径段: $segment")

private fun pathsOverlap(a: List<String>, b: List<String>): Boolean {
    val minLen = minOf(a.size, b.size)
    for (i in 0 until minLen) {
        if (a[i] != b[i]) return false
    }
    return true
}

class PendingSduiOps(
    maxOps: Int = 10_000,
) {
    private val maxOpsLimit: Int = maxOps.coerceAtLeast(16)
    private val lock = Any()
    private val forbidden = setOf("__proto__", "constructor", "prototype")

    private class AppendBucket(val opIndex: Int, val path: List<String>, val buffer: StringBuilder)
    private class SetEntry(val opIndex: Int, val path: List<String>)

    private val ops = ArrayList<Any>()
    private val appendBuckets = HashMap<String, AppendBucket>()
    private val setIndex = HashMap<String, SetEntry>()
    private var collapsed = false
    private var collapsedSnapshot: Any? = null

    var pushedCount: Int = 0
        private set
    var foldedCount: Int = 0
        private set
    var collapseCount: Int = 0
        private set

    val size: Int get() = synchronized(lock) { if (collapsed) 1 else ops.size }
    val isCollapsed: Boolean get() = synchronized(lock) { collapsed }

    private fun validatePath(path: List<String>): String {
        val sb = StringBuilder(path.size * 8)
        for (seg in path) {
            if (seg in forbidden) throw UnsafeDeltaPathException(seg)
            sb.append(seg.length).append(':').append(seg).append('/')
        }
        return sb.toString()
    }

    private fun invalidateOverlappingLocked(targetPath: List<String>) {
        val aIt = appendBuckets.entries.iterator()
        while (aIt.hasNext()) {
            if (pathsOverlap(aIt.next().value.path, targetPath)) aIt.remove()
        }
        val sIt = setIndex.entries.iterator()
        while (sIt.hasNext()) {
            if (pathsOverlap(sIt.next().value.path, targetPath)) sIt.remove()
        }
    }

    fun push(op: SduiDeltaOp, snapshotProvider: (() -> Any?)? = null) = synchronized(lock) {
        pushedCount++
        if (op is SduiDeltaOp.Replace) {
            ops.clear()
            appendBuckets.clear()
            setIndex.clear()
            collapsed = true
            collapsedSnapshot = op.snapshot
            return@synchronized
        }
        val path = when (op) {
            is SduiDeltaOp.Set -> op.path
            is SduiDeltaOp.Append -> op.path
            is SduiDeltaOp.Delete -> op.path
            is SduiDeltaOp.TrimFront -> op.path
            is SduiDeltaOp.Splice -> op.path
            is SduiDeltaOp.Permute -> op.path
            is SduiDeltaOp.Replace -> emptyList()
        }
        val key = validatePath(path)
        if (collapsed) {
            if (snapshotProvider != null) collapsedSnapshot = snapshotProvider()
            foldedCount++
            return@synchronized
        }
        when (op) {
            is SduiDeltaOp.Append -> {
                val existing = appendBuckets[key]
                if (existing != null) {
                    existing.buffer.append(op.text)
                    foldedCount++
                    return@synchronized
                }
                invalidateOverlappingLocked(path)
                val sb = StringBuilder(op.text.length.coerceAtLeast(32)).append(op.text)
                val idx = ops.size
                ops.add(op.path to sb)
                appendBuckets[key] = AppendBucket(idx, path, sb)
            }
            is SduiDeltaOp.Set -> {
                val prev = setIndex[key]
                if (prev != null) {
                    ops[prev.opIndex] = op
                    foldedCount++
                    return@synchronized
                }
                invalidateOverlappingLocked(path)
                val idx = ops.size
                ops.add(op)
                setIndex[key] = SetEntry(idx, path)
            }
            is SduiDeltaOp.Delete,
            is SduiDeltaOp.TrimFront,
            is SduiDeltaOp.Splice,
            is SduiDeltaOp.Permute -> {
                invalidateOverlappingLocked(path)
                ops.add(op)
            }
            is SduiDeltaOp.Replace -> Unit
        }

        if (ops.size > maxOpsLimit) {
            collapsed = true
            collapseCount++
            collapsedSnapshot = snapshotProvider?.invoke()
            ops.clear()
            appendBuckets.clear()
            setIndex.clear()
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun drain(snapshotProvider: (() -> Any?)? = null): List<SduiDeltaOp> = synchronized(lock) {
        if (collapsed) {
            val snap = snapshotProvider?.invoke() ?: collapsedSnapshot
            ops.clear()
            appendBuckets.clear()
            setIndex.clear()
            collapsed = false
            collapsedSnapshot = null
            return@synchronized listOf(SduiDeltaOp.Replace(snap))
        }
        if (ops.isEmpty()) return@synchronized emptyList()
        val result = ArrayList<SduiDeltaOp>(ops.size)
        for (entry in ops) {
            when (entry) {
                is SduiDeltaOp -> result.add(entry)
                is Pair<*, *> -> {
                    val p = entry.first as List<String>
                    val sb = entry.second as StringBuilder
                    result.add(SduiDeltaOp.Append(p, sb.toString()))
                }
            }
        }
        ops.clear()
        appendBuckets.clear()
        setIndex.clear()
        result
    }
}

/**
 * 将折并后的 [SduiDeltaOp] 列表安全应用到 JSON 状态对象（副本返回，不污染原对象）。
 */
fun applySduiDeltaOps(base: JSONObject, ops: List<SduiDeltaOp>): JSONObject {
    var root = JSONObject(base.toString())
    for (op in ops) {
        when (op) {
            is SduiDeltaOp.Replace -> {
                root = when (val snap = op.snapshot) {
                    is JSONObject -> JSONObject(snap.toString())
                    is String -> runCatching { JSONObject(snap) }.getOrElse { JSONObject() }
                    else -> JSONObject()
                }
            }
            is SduiDeltaOp.Set -> {
                if (op.path.isEmpty()) continue
                val parent = ensureObjectParent(root, op.path) ?: continue
                parent.put(op.path.last(), op.value ?: JSONObject.NULL)
            }
            is SduiDeltaOp.Append -> {
                if (op.path.isEmpty()) continue
                val parent = ensureObjectParent(root, op.path) ?: continue
                val leaf = op.path.last()
                val cur = if (parent.has(leaf) && !parent.isNull(leaf)) parent.optString(leaf, "") else ""
                parent.put(leaf, cur + op.text)
            }
            is SduiDeltaOp.TrimFront -> {
                if (op.path.isEmpty() || op.count <= 0) continue
                val parent = ensureObjectParent(root, op.path) ?: continue
                val leaf = op.path.last()
                val cur = if (parent.has(leaf) && !parent.isNull(leaf)) parent.optString(leaf, "") else ""
                parent.put(leaf, if (op.count >= cur.length) "" else cur.substring(op.count))
            }
            is SduiDeltaOp.Delete -> {
                if (op.path.isEmpty()) continue
                val parent = findObjectParent(root, op.path) ?: continue
                parent.remove(op.path.last())
            }
            is SduiDeltaOp.Splice -> {
                if (op.path.isEmpty()) continue
                val parent = ensureObjectParent(root, op.path) ?: continue
                val leaf = op.path.last()
                val arr = parent.optJSONArray(leaf) ?: JSONArray()
                val list = ArrayList<Any?>(arr.length() + op.items.size)
                for (i in 0 until arr.length()) list.add(arr.opt(i))
                val idx = op.index.coerceIn(0, list.size)
                val del = op.deleteCount.coerceIn(0, list.size - idx)
                repeat(del) { list.removeAt(idx) }
                list.addAll(idx, op.items)
                parent.put(leaf, JSONArray(list))
            }
            is SduiDeltaOp.Permute -> {
                if (op.path.isEmpty()) continue
                val parent = findObjectParent(root, op.path) ?: continue
                val leaf = op.path.last()
                val arr = parent.optJSONArray(leaf) ?: continue
                if (op.order.size != arr.length()) continue
                val next = JSONArray()
                for (srcIdx in op.order) {
                    if (srcIdx !in 0 until arr.length()) return root
                    next.put(arr.opt(srcIdx))
                }
                parent.put(leaf, next)
            }
        }
    }
    return root
}

private fun ensureObjectParent(root: JSONObject, path: List<String>): JSONObject? {
    var cur: JSONObject = root
    for (i in 0 until path.size - 1) {
        val seg = path[i]
        val next = cur.optJSONObject(seg) ?: JSONObject().also { cur.put(seg, it) }
        cur = next
    }
    return cur
}

private fun findObjectParent(root: JSONObject, path: List<String>): JSONObject? {
    var cur: JSONObject = root
    for (i in 0 until path.size - 1) {
        cur = cur.optJSONObject(path[i]) ?: return null
    }
    return cur
}

/**
 * 线程安全双节奏节流调度器（默认 100ms UI 推送 / 1000ms 磁盘落盘，支持手动时钟驱动计次测试）。
 */
class DualCadenceSduiCoalescer(
    private val uiCadenceMs: Long = 100L,
    private val persistCadenceMs: Long = 1000L,
    maxOps: Int = 10_000,
    private val onUiFlush: (List<SduiDeltaOp>) -> Unit = {},
    private val onPersistFlush: () -> Unit = {},
) {
    private val lock = Any()
    val pending = PendingSduiOps(maxOps = maxOps)
    private var lastUiFlushAt: Long = -1L
    private var lastPersistFlushAt: Long = -1L
    private var lastSeenNowMs: Long = Long.MIN_VALUE
    private var persistDirty: Boolean = false

    @Volatile
    var uiFlushCount: Int = 0
        private set

    @Volatile
    var persistFlushCount: Int = 0
        private set

    private fun monotonicNowLocked(nowMs: Long): Long {
        if (nowMs > lastSeenNowMs) lastSeenNowMs = nowMs
        return lastSeenNowMs
    }

    fun push(op: SduiDeltaOp, nowMs: Long, snapshotProvider: (() -> Any?)? = null) {
        var uiBatch: List<SduiDeltaOp>? = null
        var runPersist = false
        synchronized(lock) {
            val t = monotonicNowLocked(nowMs)
            pending.push(op, snapshotProvider)
            persistDirty = true
            if (lastUiFlushAt < 0L) lastUiFlushAt = t
            if (lastPersistFlushAt < 0L) lastPersistFlushAt = t
            if (pending.size > 0 && t - lastUiFlushAt >= uiCadenceMs) {
                val drained = pending.drain(snapshotProvider)
                if (drained.isNotEmpty()) {
                    lastUiFlushAt = t
                    uiFlushCount++
                    uiBatch = drained
                }
            }
            if (persistDirty && t - lastPersistFlushAt >= persistCadenceMs) {
                persistDirty = false
                lastPersistFlushAt = t
                persistFlushCount++
                runPersist = true
            }
        }
        uiBatch?.let(onUiFlush)
        if (runPersist) onPersistFlush()
    }

    fun tick(nowMs: Long, snapshotProvider: (() -> Any?)? = null) {
        var uiBatch: List<SduiDeltaOp>? = null
        var runPersist = false
        synchronized(lock) {
            val t = monotonicNowLocked(nowMs)
            if (pending.size > 0 && lastUiFlushAt >= 0L && t - lastUiFlushAt >= uiCadenceMs) {
                val drained = pending.drain(snapshotProvider)
                if (drained.isNotEmpty()) {
                    lastUiFlushAt = t
                    uiFlushCount++
                    uiBatch = drained
                }
            }
            if (persistDirty && lastPersistFlushAt >= 0L && t - lastPersistFlushAt >= persistCadenceMs) {
                persistDirty = false
                lastPersistFlushAt = t
                persistFlushCount++
                runPersist = true
            }
        }
        uiBatch?.let(onUiFlush)
        if (runPersist) onPersistFlush()
    }

    fun flushAll(nowMs: Long, snapshotProvider: (() -> Any?)? = null) {
        var uiBatch: List<SduiDeltaOp>? = null
        var runPersist = false
        synchronized(lock) {
            val t = monotonicNowLocked(nowMs)
            if (pending.size > 0) {
                val drained = pending.drain(snapshotProvider)
                if (drained.isNotEmpty()) {
                    lastUiFlushAt = t
                    uiFlushCount++
                    uiBatch = drained
                }
            }
            if (persistDirty) {
                persistDirty = false
                lastPersistFlushAt = t
                persistFlushCount++
                runPersist = true
            }
        }
        uiBatch?.let(onUiFlush)
        if (runPersist) onPersistFlush()
    }
}
