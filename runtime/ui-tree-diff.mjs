// 增量无障碍/UI 树 Diff 引擎：
// LRU 32 基线缓存 + 5 级降级阈值 + 密码字段自动脱敏，大幅降低 Computer Use / Mobile Use Token 消耗。
import crypto from "node:crypto";

const DEFAULT_MAX_BASELINES = 32;
const DEFAULT_MAX_DIFF_RATIO = 0.65;
const DEFAULT_MAX_NODE_SWING_RATIO = 0.60;
const DEFAULT_MAX_DIFF_NODES = 180;
const DEFAULT_BASELINE_TTL_MS = 10 * 60 * 1000;

const PASSWORD_ROLE_RE = /password|securetext|pin_input|passcode/i;

/** 对单个 UI/AX 节点做规范化与密码字段脱敏。 */
export function normalizeUiNode(raw, index = 0) {
  if (!raw || typeof raw !== "object") return null;
  const id = String(raw.id || raw.nodeId || raw.ref || `n${index}`);
  const role = String(raw.role ?? raw.className ?? raw.class ?? raw.type ?? "");
  const name = String(raw.name ?? raw.text ?? raw.label ?? raw.title ?? raw.contentDesc ?? "");
  const isPassword = Boolean(raw.isPassword || raw.password || raw.secure || PASSWORD_ROLE_RE.test(role));
  const value = isPassword
    ? "[REDACTED_PASSWORD]"
    : String(raw.value ?? raw.hint ?? "");
  const bounds = raw.bounds && typeof raw.bounds === "object"
    ? {
        x: Math.round(Number(raw.bounds.x ?? raw.bounds.left ?? 0)),
        y: Math.round(Number(raw.bounds.y ?? raw.bounds.top ?? 0)),
        w: Math.round(Number(raw.bounds.w ?? raw.bounds.width ?? ((raw.bounds.right ?? 0) - (raw.bounds.left ?? 0)))),
        h: Math.round(Number(raw.bounds.h ?? raw.bounds.height ?? ((raw.bounds.bottom ?? 0) - (raw.bounds.top ?? 0)))),
      }
    : (typeof raw.bounds === "string" ? raw.bounds : null);
  const state = {
    enabled: raw.enabled !== false,
    focused: Boolean(raw.focused),
    selected: Boolean(raw.selected || raw.checked),
    clickable: Boolean(raw.clickable),
    editable: Boolean(raw.editable),
    isPassword,
  };
  const stableKey = `${id}|${role}|${raw.resourceId || raw.automationId || ""}`;
  return {
    id,
    stableKey,
    role,
    name: isPassword ? "[REDACTED_PASSWORD]" : name,
    value,
    bounds,
    state,
    ...(raw.resourceId ? {resourceId: String(raw.resourceId)} : {}),
    ...(raw.automationId ? {automationId: String(raw.automationId)} : {}),
    ...(raw.parentId ? {parentId: String(raw.parentId)} : {}),
  };
}

function nodeFingerprint(node) {
  return JSON.stringify([node.role, node.name, node.value, node.bounds, node.state, node.resourceId || "", node.automationId || ""]);
}

function flattenUiTree(treeOrNodes) {
  if (!treeOrNodes) return [];
  if (Array.isArray(treeOrNodes)) {
    return treeOrNodes.map((n, i) => normalizeUiNode(n, i)).filter(Boolean);
  }
  if (Array.isArray(treeOrNodes.nodes)) {
    return treeOrNodes.nodes.map((n, i) => normalizeUiNode(n, i)).filter(Boolean);
  }
  const out = [];
  const walk = (node, parentId = null) => {
    if (!node || typeof node !== "object" || out.length >= 2000) return;
    const norm = normalizeUiNode({...node, ...(parentId ? {parentId} : {})}, out.length);
    if (norm) out.push(norm);
    const children = Array.isArray(node.children) ? node.children : [];
    for (const ch of children) walk(ch, norm?.id || parentId);
  };
  walk(treeOrNodes, null);
  return out;
}

export class AxBaselineStore {
  constructor({
    maxBaselines = DEFAULT_MAX_BASELINES,
    maxDiffRatio = DEFAULT_MAX_DIFF_RATIO,
    maxNodeSwingRatio = DEFAULT_MAX_NODE_SWING_RATIO,
    maxDiffNodes = DEFAULT_MAX_DIFF_NODES,
    ttlMs = DEFAULT_BASELINE_TTL_MS,
  } = {}) {
    this.maxBaselines = maxBaselines;
    this.maxDiffRatio = maxDiffRatio;
    this.maxNodeSwingRatio = maxNodeSwingRatio;
    this.maxDiffNodes = maxDiffNodes;
    this.ttlMs = ttlMs;
    this.entries = new Map();
  }

  _touch(key, entry) {
    this.entries.delete(key);
    this.entries.set(key, entry);
    while (this.entries.size > this.maxBaselines) {
      const oldest = this.entries.keys().next().value;
      this.entries.delete(oldest);
    }
  }

  clear(scopeKey = null) {
    if (scopeKey) this.entries.delete(String(scopeKey));
    else this.entries.clear();
  }

  /**
   * 对比最新 UI 树与基线，按 5 项降级阈值决定返回紧凑增量 Diff 还是全量树：
   * 1) 无基线或已过期；2) 前台应用/窗口上下文变化；3) 节点总数波动超 60%；
   * 4) 变更节点数超上限（180）；5) Diff 序列化体积超过全量 65%。
   */
  diffOrFull(scopeKey, rawTree, {appContext = "", forceFull = false, now = Date.now()} = {}) {
    const key = String(scopeKey || "default");
    const nodes = flattenUiTree(rawTree);
    const byKey = new Map();
    const fpByKey = new Map();
    const keyCounts = new Map();
    for (const n of nodes) {
      const base = n.stableKey;
      const seen = keyCounts.get(base) || 0;
      keyCounts.set(base, seen + 1);
      const uniqueKey = seen === 0 ? base : `${base}#${seen}`;
      byKey.set(uniqueKey, n);
      fpByKey.set(uniqueKey, nodeFingerprint(n));
    }
    const baselineId = crypto.randomBytes(6).toString("hex");
    const prev = this.entries.get(key);
    const saveNext = () => this._touch(key, {
      baselineId,
      appContext: String(appContext || ""),
      capturedAt: now,
      nodesCount: nodes.length,
      byKey,
      fpByKey,
    });

    const fallbackFull = (fallbackReason) => {
      saveNext();
      return {
        mode: "full",
        baselineId,
        appContext: String(appContext || ""),
        totalNodes: nodes.length,
        fallbackReason,
        passwordNodesRedacted: nodes.filter(n => n.state.isPassword).length,
        nodes,
      };
    };

    if (forceFull) return fallbackFull("forced_full");
    if (!prev) return fallbackFull("no_baseline");
    if (now - prev.capturedAt > this.ttlMs) return fallbackFull("baseline_expired");
    if (String(appContext || "") && prev.appContext && String(appContext) !== prev.appContext) {
      return fallbackFull("app_context_changed");
    }
    const maxCount = Math.max(prev.nodesCount, nodes.length, 1);
    if (Math.abs(nodes.length - prev.nodesCount) / maxCount > this.maxNodeSwingRatio) {
      return fallbackFull("node_count_swing");
    }

    const added = [];
    const changed = [];
    const removed = [];
    let unchangedCount = 0;

    for (const [k, node] of byKey.entries()) {
      const prevFp = prev.fpByKey.get(k);
      if (prevFp === undefined) {
        added.push(node);
      } else if (prevFp !== fpByKey.get(k)) {
        const oldNode = prev.byKey.get(k);
        const delta = {id: node.id, role: node.role};
        if (oldNode.name !== node.name) delta.name = node.name;
        if (oldNode.value !== node.value) delta.value = node.value;
        if (JSON.stringify(oldNode.bounds) !== JSON.stringify(node.bounds)) delta.bounds = node.bounds;
        if (JSON.stringify(oldNode.state) !== JSON.stringify(node.state)) delta.state = node.state;
        changed.push(delta);
      } else {
        unchangedCount++;
      }
    }
    for (const [k, oldNode] of prev.byKey.entries()) {
      if (!byKey.has(k)) removed.push({id: oldNode.id, role: oldNode.role, name: oldNode.name});
    }

    const touched = added.length + changed.length + removed.length;
    if (touched > this.maxDiffNodes) return fallbackFull("diff_node_limit_exceeded");

    const diffPayload = {
      mode: "diff",
      baselineId,
      previousBaselineId: prev.baselineId,
      appContext: String(appContext || ""),
      totalNodes: nodes.length,
      unchangedCount,
      passwordNodesRedacted: nodes.filter(n => n.state.isPassword).length,
      added,
      changed,
      removed,
    };
    const fullBytes = Buffer.byteLength(JSON.stringify(nodes), "utf8");
    const diffBytes = Buffer.byteLength(JSON.stringify({added, changed, removed}), "utf8");
    if (fullBytes > 0 && diffBytes / fullBytes > this.maxDiffRatio) {
      return fallbackFull("diff_size_ratio_exceeded");
    }

    saveNext();
    return {
      ...diffPayload,
      savedBytes: Math.max(0, fullBytes - diffBytes),
      compressionRatio: fullBytes > 0 ? Number((1 - diffBytes / fullBytes).toFixed(3)) : 0,
    };
  }
}
