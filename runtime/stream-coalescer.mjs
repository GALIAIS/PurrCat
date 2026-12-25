/**
 * Pi Chord Delta 启发式慢消费者增量折并与双节奏流式泵（已修复乱序合并与原型路径安全）：
 * - 7 种精确操作码：`r`(replace) / `s`(set) / `d`(delete) / `a`(append) / `t`(trim-front) / `p`(splice) / `m`(permute)；
 * - `appendText()` 使用分片数组收集再单次 `join("")`，彻底绕开 V8 Rope 字符串反复展平；
 * - 严格按祖先/后代路径关系清理折叠索引，彻底消除 `Set->Append->Set` 或 `Delete(parent)` 导致的乱序损坏；
 * - 严格校验路径段仅为原始 string / safe integer，拒绝 `__proto__`/`constructor`/`prototype` 与可转换对象；
 * - `DualCadenceStreamPump` 支持 100ms UI / 1000ms 持久化双节奏推送、关闭门禁与回调异常隔离。
 */

const FORBIDDEN_SEGMENTS = new Set(["__proto__", "constructor", "prototype"]);

export class UnsafePathError extends Error {
  constructor(segment) {
    super(`拒绝不安全的增量路径段: ${String(segment)}`);
    this.name = "UnsafePathError";
    this.code = "UNSAFE_PATH";
  }
}

export function assertSafePath(segments) {
  if (!Array.isArray(segments)) throw new UnsafePathError(segments);
  const out = new Array(segments.length);
  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i];
    if (typeof seg === "string") {
      if (FORBIDDEN_SEGMENTS.has(seg)) throw new UnsafePathError(seg);
      out[i] = seg;
    } else if (typeof seg === "number" && Number.isSafeInteger(seg) && seg >= 0) {
      out[i] = seg;
    } else {
      throw new UnsafePathError(typeof seg);
    }
  }
  return out;
}

export class RopeSafeTextBuffer {
  constructor(initial = "") {
    this._chunks = initial ? [String(initial)] : [];
    this._length = initial ? String(initial).length : 0;
  }

  get length() { return this._length; }

  append(chunk) {
    if (!chunk) return this._length;
    const s = String(chunk);
    if (!s.length) return this._length;
    this._chunks.push(s);
    this._length += s.length;
    return this._length;
  }

  trimFront(count) {
    const n = Math.max(0, Math.floor(Number(count) || 0));
    if (n <= 0) return;
    if (n >= this._length) {
      this._chunks = [];
      this._length = 0;
      return;
    }
    const flat = this.toString();
    // Avoid splitting a UTF-16 surrogate pair in half
    let cut = n;
    const code = flat.charCodeAt(cut);
    if (code >= 0xdc00 && code <= 0xdfff && cut > 0) cut += 1;
    const sliced = flat.slice(cut);
    const owned = sliced.length ? (" " + sliced).slice(1) : "";
    this._chunks = owned ? [owned] : [];
    this._length = owned.length;
  }

  toString() {
    if (this._chunks.length === 0) return "";
    if (this._chunks.length === 1) return this._chunks[0];
    const joined = this._chunks.join("");
    this._chunks = [joined];
    return joined;
  }

  drain() {
    const out = this.toString();
    this._chunks = [];
    this._length = 0;
    return out;
  }
}

function pathKey(segments) {
  return JSON.stringify(segments);
}

function pathsOverlap(a, b) {
  const minLen = Math.min(a.length, b.length);
  for (let i = 0; i < minLen; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

/**
 * 慢消费者增量折并器：
 * 仅在“无中间重叠路径干扰”的前提下就地折叠同路径 `a` / `s`，杜绝乱序状态损坏。
 */
export class PendingOps {
  constructor({maxOps = 10_000} = {}) {
    this.maxOps = Math.max(16, Math.floor(Number(maxOps) || 10_000));
    this._ops = [];
    this._appendBuckets = new Map(); // pathKey -> { opIndex, path, buffer }
    this._setIndex = new Map();      // pathKey -> { opIndex, path }
    this._collapsed = false;
    this._collapsedSnapshot = undefined;
    this.pushedCount = 0;
    this.foldedCount = 0;
    this.collapseCount = 0;
  }

  get size() {
    return this._collapsed ? 1 : this._ops.length;
  }

  get collapsed() {
    return this._collapsed;
  }

  _invalidateOverlapping(targetPath) {
    for (const [k, entry] of this._appendBuckets.entries()) {
      if (pathsOverlap(entry.path, targetPath)) {
        this._appendBuckets.delete(k);
      }
    }
    for (const [k, entry] of this._setIndex.entries()) {
      if (pathsOverlap(entry.path, targetPath)) {
        this._setIndex.delete(k);
      }
    }
  }

  push(op, snapshotProvider = null) {
    if (!Array.isArray(op) || op.length < 2) {
      throw new Error("无效 Delta 操作元组");
    }
    this.pushedCount += 1;
    const code = op[0];
    if (code === "r") {
      this._ops = [["r", op[1]]];
      this._appendBuckets.clear();
      this._setIndex.clear();
      this._collapsed = true;
      this._collapsedSnapshot = op[1];
      return;
    }

    const segs = assertSafePath(op[1]);
    if (this._collapsed) {
      if (typeof snapshotProvider === "function") {
        this._collapsedSnapshot = snapshotProvider();
        this._ops = [["r", this._collapsedSnapshot]];
      }
      this.foldedCount += 1;
      return;
    }

    const pk = pathKey(segs);
    if (code === "a") {
      const chunk = String(op[2] ?? "");
      const existing = this._appendBuckets.get(pk);
      if (existing) {
        existing.buffer.append(chunk);
        this.foldedCount += 1;
        return;
      }
      // Appending invalidates any prior setIndex on this or overlapping paths so a future Set cannot rewrite behind this Append.
      this._invalidateOverlapping(segs);
      const buffer = new RopeSafeTextBuffer(chunk);
      const idx = this._ops.length;
      this._ops.push(["a", segs, buffer]);
      this._appendBuckets.set(pk, {opIndex: idx, path: segs, buffer});
    } else if (code === "s") {
      const prevSet = this._setIndex.get(pk);
      // Safe to fold in-place ONLY if prevSet is still live (no overlapping Append/Delete invalidated it)
      if (prevSet !== undefined) {
        this._ops[prevSet.opIndex] = ["s", segs, op[2]];
        this.foldedCount += 1;
        return;
      }
      this._invalidateOverlapping(segs);
      const idx = this._ops.length;
      this._ops.push(["s", segs, op[2]]);
      this._setIndex.set(pk, {opIndex: idx, path: segs});
    } else if (code === "d" || code === "t" || code === "p" || code === "m") {
      this._invalidateOverlapping(segs);
      this._ops.push([code, segs, ...op.slice(2)]);
    } else {
      throw new Error(`未知 Delta 操作码: ${code}`);
    }

    if (this._ops.length > this.maxOps) {
      this._collapsed = true;
      this.collapseCount += 1;
      this._collapsedSnapshot = typeof snapshotProvider === "function" ? snapshotProvider() : null;
      this._ops = [["r", this._collapsedSnapshot]];
      this._appendBuckets.clear();
      this._setIndex.clear();
    }
  }

  drain(snapshotProvider = null) {
    if (this._collapsed) {
      const snap = typeof snapshotProvider === "function" ? snapshotProvider() : this._collapsedSnapshot;
      this._ops = [];
      this._collapsed = false;
      this._collapsedSnapshot = undefined;
      return [["r", snap]];
    }
    const materialized = this._ops.map(op => {
      if (op[0] === "a" && op[2] instanceof RopeSafeTextBuffer) {
        return ["a", op[1], op[2].toString()];
      }
      return op;
    });
    this._ops = [];
    this._appendBuckets.clear();
    this._setIndex.clear();
    return materialized;
  }
}

export class DualCadenceStreamPump {
  constructor({
    uiIntervalMs = 100,
    persistIntervalMs = 1000,
    maxOps = 10_000,
    onUiFlush = () => {},
    onPersistFlush = () => {},
    snapshotProvider = null,
  } = {}) {
    this.uiIntervalMs = Math.max(10, Number(uiIntervalMs) || 100);
    this.persistIntervalMs = Math.max(50, Number(persistIntervalMs) || 1000);
    this._pendingUi = new PendingOps({maxOps});
    this._persistDirty = false;
    this._closed = false;
    this._uiTimer = null;
    this._persistTimer = null;
    this._onUiFlush = onUiFlush;
    this._onPersistFlush = onPersistFlush;
    this._snapshotProvider = snapshotProvider;
    this.uiFlushCount = 0;
    this.persistFlushCount = 0;
  }

  push(op) {
    if (this._closed) return;
    this._pendingUi.push(op, this._snapshotProvider);
    this._persistDirty = true;
    if (!this._uiTimer) {
      this._uiTimer = setTimeout(() => {
        this._uiTimer = null;
        try { this.flushUi(); } catch {}
      }, this.uiIntervalMs);
      this._uiTimer.unref?.();
    }
    if (!this._persistTimer) {
      this._persistTimer = setTimeout(() => {
        this._persistTimer = null;
        try { this.flushPersist(); } catch {}
      }, this.persistIntervalMs);
      this._persistTimer.unref?.();
    }
  }

  flushUi() {
    if (this._uiTimer) {
      clearTimeout(this._uiTimer);
      this._uiTimer = null;
    }
    if (this._pendingUi.size === 0) return [];
    const ops = this._pendingUi.drain(this._snapshotProvider);
    if (ops.length > 0) {
      this.uiFlushCount += 1;
      this._onUiFlush(ops);
    }
    return ops;
  }

  flushPersist() {
    if (this._persistTimer) {
      clearTimeout(this._persistTimer);
      this._persistTimer = null;
    }
    if (!this._persistDirty) return false;
    this._persistDirty = false;
    this.persistFlushCount += 1;
    const snap = typeof this._snapshotProvider === "function" ? this._snapshotProvider() : null;
    this._onPersistFlush(snap);
    return true;
  }

  flushAll() {
    this.flushUi();
    this.flushPersist();
  }

  close() {
    if (this._closed) return;
    this._closed = true;
    this.flushAll();
  }

  stats() {
    return {
      uiFlushCount: this.uiFlushCount,
      persistFlushCount: this.persistFlushCount,
      pushedCount: this._pendingUi.pushedCount,
      foldedCount: this._pendingUi.foldedCount,
      collapseCount: this._pendingUi.collapseCount,
    };
  }
}
