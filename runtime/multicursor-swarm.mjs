/**
 * PurrCat 高自由度多光标集群控制面（Hub-Side Swarm Control Plane）：
 * - 默认 16 个光标，不设硬上限（用户可自由设定 totalCursors >= 1 与 concurrencyLimit >= 0，0 表示无上限）；
 * - 支持多服务商 / 引擎 / 模型配额分配（exact / proportional / even / preserve 动态重平衡）；
 * - 支持多分组编队（groups：独立配色、并发限额、租约时长、速度倍率、目标窗口池、整组暂停/恢复/重平衡/清空）；
 * - 支持单光标细粒度定制（label / color / providerId / engine / model / role / priority / paused / speed / badgeStyle / targetPool）。
 */
import fs from "node:fs";
import path from "node:path";

export const DEFAULT_SWARM_CURSORS = 16;
export const DEFAULT_SWARM_CONCURRENCY = 16;

const BASE_PALETTE = [
  "#38BDF8", "#22C55E", "#F59E0B", "#A855F7",
  "#F43F5E", "#14B8A6", "#6366F1", "#EC4899",
];

export function goldenAngleColor(index) {
  if (index >= 0 && index < BASE_PALETTE.length) return BASE_PALETTE[index];
  const h = (index * 137.50776405) % 360;
  const s = 0.82;
  const l = 0.56;
  const c = (1 - Math.abs(2 * l - 1)) * s;
  const x = c * (1 - Math.abs(((h / 60) % 2) - 1));
  const m = l - c / 2;
  let r1 = 0, g1 = 0, b1 = 0;
  if (h < 60) [r1, g1, b1] = [c, x, 0];
  else if (h < 120) [r1, g1, b1] = [x, c, 0];
  else if (h < 180) [r1, g1, b1] = [0, c, x];
  else if (h < 240) [r1, g1, b1] = [0, x, c];
  else if (h < 300) [r1, g1, b1] = [x, 0, c];
  else [r1, g1, b1] = [c, 0, x];
  const hex = v => Math.round((v + m) * 255).toString(16).padStart(2, "0").toUpperCase();
  return `#${hex(r1)}${hex(g1)}${hex(b1)}`;
}

function writeJsonAtomicSync(filePath, obj) {
  fs.mkdirSync(path.dirname(filePath), {recursive: true, mode: 0o700});
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}`;
  fs.writeFileSync(tmp, JSON.stringify(obj, null, 2) + "\n", {mode: 0o600});
  fs.renameSync(tmp, filePath);
}

function normalizePositiveInt(v, fallback) {
  const n = Math.floor(Number(v));
  return Number.isFinite(n) && n >= 1 ? n : fallback;
}

function normalizeNonNegInt(v, fallback) {
  const n = Math.floor(Number(v));
  return Number.isFinite(n) && n >= 0 ? n : fallback;
}

function normalizeSpeed(v, fallback = 1.0) {
  const n = Number(v);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(0.25, Math.min(4.0, Math.round(n * 100) / 100));
}

function normalizeBadgeStyle(v, fallback = "pill") {
  const s = String(v || "").trim().toLowerCase();
  return ["pill", "compact", "dot", "hidden"].includes(s) ? s : fallback;
}

function normalizeStringList(arr) {
  if (!Array.isArray(arr)) return [];
  return [...new Set(arr.map(s => String(s || "").trim()).filter(Boolean))];
}

function defaultHostSwarm(hostId) {
  return {
    hostId,
    totalCursors: DEFAULT_SWARM_CURSORS,
    concurrencyLimit: DEFAULT_SWARM_CONCURRENCY,
    allocations: [],
    groups: [],
    cursors: [],
    updatedAtMs: Date.now(),
  };
}

function normalizeGroup(raw, idx = 0) {
  const gid = String(raw?.groupId || raw?.id || `group-${idx + 1}`).trim();
  const pol = raw?.groupPolicy && typeof raw.groupPolicy === "object" ? raw.groupPolicy : {};
  return {
    groupId: gid,
    groupName: String(raw?.groupName || raw?.name || gid).trim(),
    groupColor: String(raw?.groupColor || raw?.color || goldenAngleColor(idx)).trim(),
    paused: Boolean(raw?.paused),
    groupPolicy: {
      concurrencyLimit: normalizeNonNegInt(pol.concurrencyLimit ?? pol.concurrency, 0), // 0 = follow global
      leaseMs: normalizePositiveInt(pol.leaseMs, 60_000),
      speedMultiplier: normalizeSpeed(pol.speedMultiplier, 1.0),
      isolation: ["strict", "shared", "affinity", "window", "tab"].includes(String(pol.isolation || "").toLowerCase())
        ? String(pol.isolation).toLowerCase()
        : "strict",
      targetPool: normalizeStringList(pol.targetPool),
      autoRebalance: pol.autoRebalance !== false,
    },
  };
}

function normalizeAllocation(raw, idx = 0) {
  const id = String(raw?.id || `alloc-${idx + 1}`).trim();
  const count = raw?.count !== undefined && raw?.count !== null ? normalizeNonNegInt(raw.count, 0) : null;
  const weightNum = Number(raw?.weight);
  const weight = Number.isFinite(weightNum) && weightNum > 0 ? weightNum : 1;
  return {
    id,
    providerId: String(raw?.providerId || "default").trim(),
    providerName: String(raw?.providerName || raw?.providerId || "默认服务商").trim(),
    engine: String(raw?.engine || "codex").trim(),
    model: String(raw?.model || "").trim(),
    count,
    weight,
    groupId: String(raw?.groupId || "").trim(),
    role: String(raw?.role || "").trim(),
    priority: Number.isFinite(Number(raw?.priority)) ? Math.trunc(Number(raw.priority)) : 0,
  };
}

function ensureCursorSlots(swarm) {
  const total = normalizePositiveInt(swarm.totalCursors, DEFAULT_SWARM_CURSORS);
  swarm.totalCursors = total;
  const existingById = new Map();
  for (const c of (Array.isArray(swarm.cursors) ? swarm.cursors : [])) {
    if (c && c.agentId) existingById.set(String(c.agentId), c);
  }
  const next = [];
  for (let i = 0; i < total; i++) {
    const id = `cursor-${i + 1}`;
    const prev = existingById.get(id) || swarm.cursors?.[i];
    next.push({
      agentId: prev?.agentId || id,
      label: String(prev?.label || `光标 #${i + 1}`),
      color: String(prev?.color || goldenAngleColor(i)),
      groupId: String(prev?.groupId || ""),
      providerId: String(prev?.providerId || ""),
      providerName: String(prev?.providerName || ""),
      engine: String(prev?.engine || ""),
      model: String(prev?.model || ""),
      role: String(prev?.role || ""),
      priority: Number.isFinite(Number(prev?.priority)) ? Math.trunc(Number(prev.priority)) : 0,
      paused: Boolean(prev?.paused),
      speed: normalizeSpeed(prev?.speed, 1.0),
      badgeStyle: normalizeBadgeStyle(prev?.badgeStyle, "pill"),
      targetPool: normalizeStringList(prev?.targetPool),
      ttlMs: normalizePositiveInt(prev?.ttlMs, 45_000),
    });
  }
  swarm.cursors = next;
  return swarm;
}

/**
 * 按策略（exact / proportional / even / preserve）将 allocations 分配到全部光标槽位。
 */
function distributeAllocations(swarm, strategy = "exact") {
  ensureCursorSlots(swarm);
  const allocs = (swarm.allocations || []).map(normalizeAllocation);
  swarm.allocations = allocs;
  if (allocs.length === 0) return swarm;

  const strat = ["exact", "proportional", "even", "preserve"].includes(strategy) ? strategy : "exact";
  let targetTotal = swarm.totalCursors;

  // Compute exact slot count per allocation
  const counts = new Array(allocs.length).fill(0);
  if (strat === "exact") {
    let explicitSum = 0;
    const flexIndices = [];
    for (let i = 0; i < allocs.length; i++) {
      if (allocs[i].count !== null) {
        counts[i] = allocs[i].count;
        explicitSum += allocs[i].count;
      } else {
        flexIndices.push(i);
      }
    }
    if (explicitSum > targetTotal) {
      // No hard cap: expand totalCursors automatically when user allocates more exact cursors!
      targetTotal = explicitSum;
      swarm.totalCursors = targetTotal;
      ensureCursorSlots(swarm);
    }
    let rem = Math.max(0, targetTotal - explicitSum);
    if (flexIndices.length > 0 && rem > 0) {
      const totalW = flexIndices.reduce((acc, idx) => acc + allocs[idx].weight, 0) || flexIndices.length;
      const fracs = flexIndices.map(idx => {
        const raw = (rem * allocs[idx].weight) / totalW;
        const fl = Math.floor(raw);
        counts[idx] = fl;
        return {idx, frac: raw - fl};
      });
      let left = rem - fracs.reduce((a, f) => a + counts[f.idx], 0);
      fracs.sort((a, b) => b.frac - a.frac);
      for (let k = 0; k < left; k++) counts[fracs[k % fracs.length].idx] += 1;
    }
  } else if (strat === "even") {
    const base = Math.floor(targetTotal / allocs.length);
    let rem = targetTotal - base * allocs.length;
    for (let i = 0; i < allocs.length; i++) {
      counts[i] = base + (rem-- > 0 ? 1 : 0);
    }
  } else {
    // proportional or preserve: Hamilton largest-remainder apportionment by weight (or count if provided)
    const weights = allocs.map(a => (a.count !== null && a.count > 0 ? a.count : a.weight));
    const sumW = weights.reduce((a, b) => a + b, 0) || allocs.length;
    const fracs = weights.map((w, i) => {
      const raw = (targetTotal * w) / sumW;
      const fl = Math.floor(raw);
      counts[i] = fl;
      return {i, frac: raw - fl};
    });
    let left = targetTotal - counts.reduce((a, b) => a + b, 0);
    fracs.sort((a, b) => b.frac - a.frac);
    for (let k = 0; k < left; k++) counts[fracs[k % fracs.length].i] += 1;
  }

  const groupMap = new Map((swarm.groups || []).map(g => [g.groupId, g]));
  const applyAllocToCursor = (cursor, alloc, localNum, globalIdx) => {
    cursor.providerId = alloc.providerId;
    cursor.providerName = alloc.providerName;
    cursor.engine = alloc.engine;
    cursor.model = alloc.model;
    if (alloc.groupId) cursor.groupId = alloc.groupId;
    if (alloc.role) cursor.role = alloc.role;
    cursor.priority = alloc.priority;
    const grp = cursor.groupId ? groupMap.get(cursor.groupId) : null;
    if (grp?.groupColor) cursor.color = grp.groupColor;
    else if (!cursor.color) cursor.color = goldenAngleColor(globalIdx);
    const shortTag = alloc.role || alloc.model || alloc.providerName || alloc.engine || "AI";
    cursor.label = `${shortTag} #${localNum}`;
  };

  if (strat === "preserve") {
    // Keep cursors already matching an allocation's provider+model up to quota, reassign only surplus/unassigned.
    const remaining = [...counts];
    const unassigned = [];
    for (let i = 0; i < swarm.cursors.length; i++) {
      const c = swarm.cursors[i];
      const matchIdx = allocs.findIndex((a, ai) => remaining[ai] > 0 && a.providerId === c.providerId && a.model === c.model);
      if (matchIdx >= 0) {
        remaining[matchIdx] -= 1;
      } else {
        unassigned.push(i);
      }
    }
    let ptr = 0;
    for (let ai = 0; ai < allocs.length; ai++) {
      let localIdx = counts[ai] - remaining[ai];
      while (remaining[ai] > 0 && ptr < unassigned.length) {
        const ci = unassigned[ptr++];
        localIdx += 1;
        applyAllocToCursor(swarm.cursors[ci], allocs[ai], localIdx, ci);
        remaining[ai] -= 1;
      }
    }
  } else {
    let cursorIdx = 0;
    for (let ai = 0; ai < allocs.length; ai++) {
      for (let k = 0; k < counts[ai] && cursorIdx < swarm.cursors.length; k++) {
        applyAllocToCursor(swarm.cursors[cursorIdx], allocs[ai], k + 1, cursorIdx);
        cursorIdx++;
      }
    }
  }

  for (let i = 0; i < allocs.length; i++) {
    allocs[i].assignedCount = counts[i];
  }
  return swarm;
}

export class MultiCursorSwarmStore {
  constructor({filePath = null} = {}) {
    this.filePath = filePath ? String(filePath) : null;
    this._hosts = new Map();
    this._load();
  }

  _load() {
    if (!this.filePath) return;
    try {
      const raw = JSON.parse(fs.readFileSync(this.filePath, "utf8"));
      if (raw && typeof raw === "object" && raw.hosts && typeof raw.hosts === "object") {
        for (const [hid, cfg] of Object.entries(raw.hosts)) {
          const normalized = {
            ...defaultHostSwarm(hid),
            ...cfg,
            hostId: hid,
            groups: Array.isArray(cfg.groups) ? cfg.groups.map(normalizeGroup) : [],
            allocations: Array.isArray(cfg.allocations) ? cfg.allocations.map(normalizeAllocation) : [],
          };
          this._hosts.set(hid, ensureCursorSlots(normalized));
        }
      }
    } catch {}
  }

  _save() {
    if (!this.filePath) return;
    const hosts = {};
    for (const [k, v] of this._hosts.entries()) hosts[k] = v;
    writeJsonAtomicSync(this.filePath, {version: 1, hosts});
  }

  getHostSwarm(hostId = "default") {
    const hid = String(hostId || "default").trim() || "default";
    let sw = this._hosts.get(hid);
    if (!sw) {
      sw = ensureCursorSlots(defaultHostSwarm(hid));
      this._hosts.set(hid, sw);
    }
    return sw;
  }

  configure(hostId, {totalCursors, concurrencyLimit} = {}) {
    const sw = this.getHostSwarm(hostId);
    if (totalCursors !== undefined) sw.totalCursors = normalizePositiveInt(totalCursors, sw.totalCursors);
    if (concurrencyLimit !== undefined) sw.concurrencyLimit = normalizeNonNegInt(concurrencyLimit, sw.concurrencyLimit);
    ensureCursorSlots(sw);
    if (sw.allocations.length > 0) distributeAllocations(sw, "preserve");
    sw.updatedAtMs = Date.now();
    this._save();
    return this.snapshot(hostId);
  }

  allocate(hostId, allocations = [], {strategy = "exact"} = {}) {
    const sw = this.getHostSwarm(hostId);
    sw.allocations = Array.isArray(allocations) ? allocations.map(normalizeAllocation) : [];
    distributeAllocations(sw, strategy);
    sw.updatedAtMs = Date.now();
    this._save();
    return this.snapshot(hostId);
  }

  rebalance(hostId, {strategy = "proportional"} = {}) {
    const sw = this.getHostSwarm(hostId);
    distributeAllocations(sw, strategy);
    sw.updatedAtMs = Date.now();
    this._save();
    return this.snapshot(hostId);
  }

  upsertGroup(hostId, rawGroup) {
    const sw = this.getHostSwarm(hostId);
    const next = normalizeGroup(rawGroup, sw.groups.length);
    const idx = sw.groups.findIndex(g => g.groupId === next.groupId);
    if (idx >= 0) sw.groups[idx] = next;
    else sw.groups.push(next);
    sw.updatedAtMs = Date.now();
    this._save();
    return {group: next, swarm: this.snapshot(hostId)};
  }

  deleteGroup(hostId, groupId) {
    const sw = this.getHostSwarm(hostId);
    const gid = String(groupId || "").trim();
    sw.groups = sw.groups.filter(g => g.groupId !== gid);
    for (const c of sw.cursors) {
      if (c.groupId === gid) c.groupId = "";
    }
    sw.updatedAtMs = Date.now();
    this._save();
    return this.snapshot(hostId);
  }

  setGroupPaused(hostId, groupId, paused) {
    const sw = this.getHostSwarm(hostId);
    const gid = String(groupId || "").trim();
    let affected = 0;
    for (const g of sw.groups) {
      if (!gid || g.groupId === gid) g.paused = Boolean(paused);
    }
    for (const c of sw.cursors) {
      if (!gid || c.groupId === gid) {
        c.paused = Boolean(paused);
        affected++;
      }
    }
    sw.updatedAtMs = Date.now();
    this._save();
    return {groupId: gid, paused: Boolean(paused), affected, swarm: this.snapshot(hostId)};
  }

  assignCursors(hostId, {agentIds = [], groupId, providerId, providerName, engine, model, role, priority, color, badgeStyle, speed, targetPool} = {}) {
    const sw = this.getHostSwarm(hostId);
    const ids = new Set(normalizeStringList(agentIds));
    const grp = groupId ? sw.groups.find(g => g.groupId === groupId) : null;
    let updated = 0;
    for (const c of sw.cursors) {
      if (ids.size > 0 && !ids.has(c.agentId)) continue;
      if (groupId !== undefined) c.groupId = String(groupId || "").trim();
      if (providerId !== undefined) c.providerId = String(providerId || "").trim();
      if (providerName !== undefined) c.providerName = String(providerName || "").trim();
      if (engine !== undefined) c.engine = String(engine || "").trim();
      if (model !== undefined) c.model = String(model || "").trim();
      if (role !== undefined) c.role = String(role || "").trim();
      if (priority !== undefined && Number.isFinite(Number(priority))) c.priority = Math.trunc(Number(priority));
      if (color !== undefined && String(color).trim()) c.color = String(color).trim();
      else if (grp?.groupColor) c.color = grp.groupColor;
      if (badgeStyle !== undefined) c.badgeStyle = normalizeBadgeStyle(badgeStyle, c.badgeStyle);
      if (speed !== undefined) c.speed = normalizeSpeed(speed, c.speed);
      if (targetPool !== undefined) c.targetPool = normalizeStringList(targetPool);
      updated++;
    }
    sw.updatedAtMs = Date.now();
    this._save();
    return {updated, swarm: this.snapshot(hostId)};
  }

  updateCursor(hostId, agentId, patch = {}) {
    const sw = this.getHostSwarm(hostId);
    const id = String(agentId || "").trim();
    if (!id) throw new Error("agentId 不能为空");
    let cur = sw.cursors.find(c => c.agentId === id);
    if (!cur) {
      cur = {
        agentId: id,
        label: String(patch.label || id),
        color: String(patch.color || goldenAngleColor(sw.cursors.length)),
        groupId: "",
        providerId: "",
        providerName: "",
        engine: "",
        model: "",
        role: "",
        priority: 0,
        paused: false,
        speed: 1.0,
        badgeStyle: "pill",
        targetPool: [],
        ttlMs: 45_000,
      };
      sw.cursors.push(cur);
      if (sw.cursors.length > sw.totalCursors) sw.totalCursors = sw.cursors.length;
    }
    if (patch.label !== undefined && String(patch.label).trim()) cur.label = String(patch.label).trim();
    if (patch.color !== undefined && String(patch.color).trim()) cur.color = String(patch.color).trim();
    if (patch.groupId !== undefined) cur.groupId = String(patch.groupId || "").trim();
    if (patch.providerId !== undefined) cur.providerId = String(patch.providerId || "").trim();
    if (patch.providerName !== undefined) cur.providerName = String(patch.providerName || "").trim();
    if (patch.engine !== undefined) cur.engine = String(patch.engine || "").trim();
    if (patch.model !== undefined) cur.model = String(patch.model || "").trim();
    if (patch.role !== undefined) cur.role = String(patch.role || "").trim();
    if (patch.priority !== undefined && Number.isFinite(Number(patch.priority))) cur.priority = Math.trunc(Number(patch.priority));
    if (patch.paused !== undefined) cur.paused = Boolean(patch.paused);
    if (patch.speed !== undefined) cur.speed = normalizeSpeed(patch.speed, cur.speed);
    if (patch.badgeStyle !== undefined) cur.badgeStyle = normalizeBadgeStyle(patch.badgeStyle, cur.badgeStyle);
    if (patch.targetPool !== undefined) cur.targetPool = normalizeStringList(patch.targetPool);
    if (patch.ttlMs !== undefined) cur.ttlMs = normalizePositiveInt(patch.ttlMs, cur.ttlMs);
    sw.updatedAtMs = Date.now();
    this._save();
    return {cursor: {...cur}, swarm: this.snapshot(hostId)};
  }

  checkExecutionAllowed(hostId, agentId) {
    const sw = this.getHostSwarm(hostId);
    const cur = sw.cursors.find(c => c.agentId === String(agentId || "").trim());
    if (!cur) return {allowed: true, cursor: null};
    if (cur.paused) return {allowed: false, reason: `光标 ${cur.label} (${cur.agentId}) 已暂停`, cursor: cur};
    if (cur.groupId) {
      const grp = sw.groups.find(g => g.groupId === cur.groupId);
      if (grp?.paused) return {allowed: false, reason: `编队 ${grp.groupName} (${grp.groupId}) 已暂停`, cursor: cur};
    }
    return {allowed: true, cursor: cur};
  }

  enrichParamsForCursor(hostId, params = {}) {
    const sw = this.getHostSwarm(hostId);
    const id = String(params?.agentId || "").trim();
    const cur = id ? sw.cursors.find(c => c.agentId === id) : null;
    if (!cur) return params;
    const grp = cur.groupId ? sw.groups.find(g => g.groupId === cur.groupId) : null;
    const effectiveSpeed = normalizeSpeed(params.speed ?? (cur.speed * (grp?.groupPolicy?.speedMultiplier || 1.0)), 1.0);
    return {
      ...params,
      label: params.label || cur.label,
      color: params.color || cur.color,
      groupId: params.groupId ?? cur.groupId,
      providerId: params.providerId ?? cur.providerId,
      engine: params.engine ?? cur.engine,
      model: params.model ?? cur.model,
      role: params.role ?? cur.role,
      priority: params.priority ?? cur.priority,
      speed: effectiveSpeed,
      badgeStyle: params.badgeStyle || cur.badgeStyle,
    };
  }

  snapshot(hostId, desktopStatus = null) {
    const sw = this.getHostSwarm(hostId);
    const liveById = new Map();
    if (desktopStatus && Array.isArray(desktopStatus.cursors)) {
      for (const lc of desktopStatus.cursors) {
        if (lc?.agentId) liveById.set(String(lc.agentId), lc);
      }
    }
    const mergedCursors = sw.cursors.map(c => {
      const live = liveById.get(c.agentId);
      if (!live) return {...c, online: false, x: 0, y: 0, actionState: c.paused ? "paused" : "idle"};
      liveById.delete(c.agentId);
      return {
        ...c,
        online: true,
        x: live.x ?? 0,
        y: live.y ?? 0,
        actionState: c.paused ? "paused" : (live.actionState || "idle"),
        targetKey: live.targetKey || "",
        targetTitle: live.targetTitle || "",
        updatedAtMs: live.updatedAtMs || sw.updatedAtMs,
      };
    });
    // Include any ad-hoc live desktop cursors spawned directly by agents
    for (const live of liveById.values()) {
      mergedCursors.push({...live, online: true});
    }
    return {
      ok: true,
      hostId: sw.hostId,
      defaultCursors: DEFAULT_SWARM_CURSORS,
      totalCursors: sw.totalCursors,
      unlimited: true,
      concurrencyLimit: sw.concurrencyLimit,
      allocations: sw.allocations.map(a => ({...a})),
      groups: sw.groups.map(g => ({
        ...g,
        groupPolicy: {...g.groupPolicy},
        memberCount: mergedCursors.filter(c => c.groupId === g.groupId).length,
      })),
      cursors: mergedCursors,
      activeCursors: mergedCursors.filter(c => c.online).length,
      leases: Array.isArray(desktopStatus?.leases) ? desktopStatus.leases : [],
      focuslessMode: desktopStatus?.focuslessMode || "unknown",
      overlaySupported: Boolean(desktopStatus?.overlaySupported),
      updatedAtMs: sw.updatedAtMs,
    };
  }
}
