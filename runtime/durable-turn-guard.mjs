/**
 * Pi Durable 启发式崩毁续跑与工具提交守卫（Commit-Before-Execute，已加固）：
 * - `requestId` 幂等提交去重 + `releaseSubmission()` 预检失败回滚，杜绝死锁 `requestId`；
 * - 工具执行前先原子落盘 `executing` 意图，重启恢复时仅 `replay: "safe"` 可重放，非安全工具确定性收敛为 `interrupted`；
 * - `recoverUnfinishedOnBoot({activeTurnKeys})` 自动跳过当前仍在活跃运行的 Turn，防误杀活任务；
 * - 损坏状态文件自动保留 `.corrupt.<ts>` 备份而非静默清空；
 * - 有界 `_state.signals`（LRU 上限 256）并保护活跃 `"accepted"` 提交不被提前驱逐。
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const DEFAULT_RESTART_LIMIT = 5;
const DEFAULT_MAX_SUBMISSIONS = 2048;
const DEFAULT_MAX_TURNS = 256;
const DEFAULT_MAX_SIGNALS = 256;

const DEFAULT_SAFE_REPLAY_TOOLS = Object.freeze([
  "read_file", "view_file", "list_dir", "find_by_name", "grep_search", "glob",
  "ls", "cat", "stat", "search", "web_search", "fetch_url",
  "agent/ping", "agent/capabilities", "pc/screenshot", "pc/observe",
]);

function stableHash(value) {
  try {
    return crypto.createHash("sha256").update(JSON.stringify(value ?? null)).digest("hex").slice(0, 24);
  } catch {
    return crypto.createHash("sha256").update(String(value ?? "")).digest("hex").slice(0, 24);
  }
}

function writeFileAtomicSync(filePath, text) {
  const dir = path.dirname(filePath);
  fs.mkdirSync(dir, {recursive: true, mode: 0o700});
  const tmp = `${filePath}.tmp.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString("hex")}`;
  const fd = fs.openSync(tmp, fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL, 0o600);
  try {
    fs.writeFileSync(fd, text, "utf8");
    try { fs.fsyncSync(fd); } catch {}
  } finally {
    fs.closeSync(fd);
  }
  fs.renameSync(tmp, filePath);
}

export class DurableTurnGuard {
  constructor({
    statePath = null,
    restartLimit = DEFAULT_RESTART_LIMIT,
    maxSubmissions = DEFAULT_MAX_SUBMISSIONS,
    maxTurns = DEFAULT_MAX_TURNS,
    maxSignals = DEFAULT_MAX_SIGNALS,
    safeReplayTools = DEFAULT_SAFE_REPLAY_TOOLS,
    now = () => Date.now(),
  } = {}) {
    this.statePath = statePath ? String(statePath) : null;
    this.restartLimit = Math.max(1, Math.min(50, Math.floor(Number(restartLimit) || DEFAULT_RESTART_LIMIT)));
    this.maxSubmissions = Math.max(32, Math.floor(Number(maxSubmissions) || DEFAULT_MAX_SUBMISSIONS));
    this.maxTurns = Math.max(16, Math.floor(Number(maxTurns) || DEFAULT_MAX_TURNS));
    this.maxSignals = Math.max(16, Math.floor(Number(maxSignals) || DEFAULT_MAX_SIGNALS));
    this.safeReplayTools = new Set(Array.isArray(safeReplayTools) ? safeReplayTools.map(s => String(s).toLowerCase()) : DEFAULT_SAFE_REPLAY_TOOLS);
    this._now = typeof now === "function" ? now : () => Date.now();
    this.commitCount = 0;
    this.corruptBackupPath = null;
    this._state = this._loadInitial();
  }

  _emptyState() {
    return {
      version: 1,
      commitSeq: 0,
      submissions: {},
      turns: {},
      signals: {},
    };
  }

  _loadInitial() {
    if (!this.statePath) return this._emptyState();
    let raw;
    try {
      raw = fs.readFileSync(this.statePath, "utf8");
    } catch (err) {
      if (err?.code === "ENOENT") return this._emptyState();
      throw err;
    }
    try {
      const parsed = JSON.parse(raw);
      if (parsed && typeof parsed === "object" && parsed.version === 1) {
        return {
          version: 1,
          commitSeq: Number(parsed.commitSeq) || 0,
          submissions: parsed.submissions && typeof parsed.submissions === "object" ? parsed.submissions : {},
          turns: parsed.turns && typeof parsed.turns === "object" ? parsed.turns : {},
          signals: parsed.signals && typeof parsed.signals === "object" ? parsed.signals : {},
        };
      }
      throw new Error("invalid durable state schema");
    } catch {
      // Preserve corrupt state file as a backup before starting clean.
      const backup = `${this.statePath}.corrupt.${Date.now()}`;
      try {
        fs.copyFileSync(this.statePath, backup);
        this.corruptBackupPath = backup;
      } catch {}
      return this._emptyState();
    }
  }

  _pruneIfNeeded() {
    const subKeys = Object.keys(this._state.submissions);
    if (subKeys.length > this.maxSubmissions) {
      // Never evict active "accepted" submissions ahead of settled ones.
      const settled = subKeys
        .filter(k => this._state.submissions[k]?.status !== "accepted")
        .sort((a, b) => (this._state.submissions[a]?.acceptedAt || 0) - (this._state.submissions[b]?.acceptedAt || 0));
      const excess = subKeys.length - this.maxSubmissions;
      settled.slice(0, excess).forEach(k => delete this._state.submissions[k]);
    }
    const turnKeys = Object.keys(this._state.turns);
    if (turnKeys.length > this.maxTurns) {
      const removable = turnKeys
        .filter(k => {
          const st = this._state.turns[k]?.status;
          return st === "completed" || st === "failed" || st === "cancelled" || st === "interrupted" || st === "circuit_open";
        })
        .sort((a, b) => (this._state.turns[a]?.updatedAt || 0) - (this._state.turns[b]?.updatedAt || 0));
      removable.slice(0, turnKeys.length - this.maxTurns).forEach(k => delete this._state.turns[k]);
    }
    const sigKeys = Object.keys(this._state.signals);
    if (sigKeys.length > this.maxSignals) {
      sigKeys
        .sort((a, b) => (this._state.signals[a]?.deliveredAt || 0) - (this._state.signals[b]?.deliveredAt || 0))
        .slice(0, sigKeys.length - this.maxSignals)
        .forEach(k => delete this._state.signals[k]);
    }
  }

  _commit() {
    this._state.commitSeq = (Number(this._state.commitSeq) || 0) + 1;
    this.commitCount += 1;
    this._pruneIfNeeded();
    if (this.statePath) {
      writeFileAtomicSync(this.statePath, JSON.stringify(this._state, null, 2) + "\n");
    }
    return this._state.commitSeq;
  }

  isSafeReplayTool(toolName, explicitReplay) {
    if (explicitReplay === "safe") return true;
    if (explicitReplay === "unsafe" || explicitReplay === "interrupted") return false;
    const norm = String(toolName || "").trim().toLowerCase();
    return Boolean(norm && this.safeReplayTools.has(norm));
  }

  acceptSubmission(sessionKey, requestId, {turnId = "", restartLimit = null} = {}) {
    const sk = String(sessionKey || "").trim();
    const rid = String(requestId || "").trim();
    const now = this._now();
    if (!sk || !rid) {
      return {accepted: true, duplicate: false, requestId: rid, turnId};
    }
    const subKey = `${sk}:${rid}`;
    const existing = this._state.submissions[subKey];
    if (existing) {
      return {
        accepted: false,
        duplicate: true,
        status: existing.status,
        turnId: existing.turnId || turnId,
        summary: existing.summary ?? null,
      };
    }
    const limit = Math.max(1, Math.min(50, Math.floor(Number(restartLimit) || this.restartLimit)));
    this._state.submissions[subKey] = {
      sessionKey: sk,
      requestId: rid,
      turnId: String(turnId || rid),
      status: "accepted",
      acceptedAt: now,
      settledAt: null,
      summary: null,
    };
    const turnKey = `${sk}#${turnId || rid}`;
    this._state.turns[turnKey] = {
      sessionKey: sk,
      turnId: String(turnId || rid),
      requestId: rid,
      status: "running",
      restartCount: 0,
      restartLimit: limit,
      circuitOpen: false,
      startedAt: now,
      updatedAt: now,
      tools: {},
    };
    const seq = this._commit();
    return {accepted: true, duplicate: false, turnKey, commitSeq: seq};
  }

  /**
   * 预检阶段（写入会话或进入执行体前）被取消/抛错时回滚，避免永久锁死 `(sessionKey, requestId)`。
   */
  releaseSubmission(sessionKey, requestId, turnKey = "") {
    const sk = String(sessionKey || "").trim();
    const rid = String(requestId || "").trim();
    let changed = false;
    if (sk && rid) {
      const subKey = `${sk}:${rid}`;
      if (this._state.submissions[subKey]?.status === "accepted") {
        delete this._state.submissions[subKey];
        changed = true;
      }
    }
    const tk = String(turnKey || "").trim();
    if (tk && this._state.turns[tk]?.status === "running" && Object.keys(this._state.turns[tk].tools || {}).length === 0) {
      delete this._state.turns[tk];
      changed = true;
    }
    if (changed) this._commit();
    return changed;
  }

  commitToolIntent(turnKey, toolCallId, {name = "", replay = null, input = null} = {}) {
    const tk = String(turnKey || "").trim();
    const tid = String(toolCallId || "").trim();
    if (!tk || !tid) return null;
    const now = this._now();
    let turn = this._state.turns[tk];
    if (!turn) {
      turn = {
        sessionKey: tk.split("#")[0] || tk,
        turnId: tk.split("#")[1] || tk,
        requestId: "",
        status: "running",
        restartCount: 0,
        restartLimit: this.restartLimit,
        circuitOpen: false,
        startedAt: now,
        updatedAt: now,
        tools: {},
      };
      this._state.turns[tk] = turn;
    }
    if (turn.circuitOpen) {
      const err = new Error(`任务 ${tk} 连续重启达上限 (${turn.restartLimit})，已触发崩溃熔断`);
      err.code = "DURABLE_RESTART_LIMIT";
      throw err;
    }
    const existing = turn.tools[tid];
    if (existing && (existing.status === "completed" || existing.status === "failed" || existing.status === "interrupted")) {
      return {alreadySettled: true, record: existing};
    }
    const safe = this.isSafeReplayTool(name, replay);
    const rec = {
      toolCallId: tid,
      name: String(name || ""),
      replay: safe ? "safe" : "unsafe",
      inputHash: stableHash(input),
      status: "executing",
      attempts: (existing?.attempts || 0) + 1,
      committedAt: existing?.committedAt || now,
      updatedAt: now,
      parked: null,
      outcome: null,
    };
    turn.tools[tid] = rec;
    turn.updatedAt = now;
    const commitSeq = this._commit();
    return {alreadySettled: false, record: rec, commitSeq};
  }

  parkTool(turnKey, toolCallId, {kind = "wait", wakeAtMs = null, signalKey = "", checkpoint = null} = {}) {
    const turn = this._state.turns[String(turnKey || "")];
    const rec = turn?.tools?.[String(toolCallId || "")];
    if (!turn || !rec) return null;
    const now = this._now();
    if (kind === "wait" && signalKey && Object.hasOwn(this._state.signals, signalKey)) {
      const early = this._state.signals[signalKey];
      delete this._state.signals[signalKey];
      rec.status = "resumed";
      rec.parked = null;
      rec.resumedSignal = early;
      rec.updatedAt = now;
      turn.updatedAt = now;
      this._commit();
      return {parked: false, immediateSignal: early};
    }
    rec.status = "parked";
    rec.parked = {
      kind: kind === "sleep" ? "sleep" : "wait",
      wakeAtMs: kind === "sleep" && Number.isFinite(Number(wakeAtMs)) ? Number(wakeAtMs) : null,
      signalKey: kind === "wait" ? String(signalKey || "") : "",
      checkpoint: checkpoint ?? null,
      parkedAt: now,
    };
    rec.updatedAt = now;
    turn.updatedAt = now;
    const commitSeq = this._commit();
    return {parked: true, commitSeq, record: rec};
  }

  deliverSignal(signalKey, payload = null) {
    const key = String(signalKey || "").trim();
    if (!key) return {delivered: false, woken: []};
    const now = this._now();
    const woken = [];
    for (const [turnKey, turn] of Object.entries(this._state.turns)) {
      for (const rec of Object.values(turn.tools || {})) {
        if (rec.status === "parked" && rec.parked?.kind === "wait" && rec.parked.signalKey === key) {
          rec.status = "resumed";
          rec.resumedSignal = {payload, deliveredAt: now};
          rec.parked = null;
          rec.updatedAt = now;
          turn.updatedAt = now;
          woken.push({turnKey, toolCallId: rec.toolCallId, name: rec.name});
        }
      }
    }
    if (woken.length === 0) {
      this._state.signals[key] = {payload, deliveredAt: now};
    }
    const commitSeq = this._commit();
    return {delivered: true, woken, bufferedEarly: woken.length === 0, commitSeq};
  }

  pollDueWakes(nowMs = this._now()) {
    const due = [];
    let dirty = false;
    for (const [turnKey, turn] of Object.entries(this._state.turns)) {
      for (const rec of Object.values(turn.tools || {})) {
        if (rec.status === "parked" && rec.parked?.kind === "sleep" && rec.parked.wakeAtMs !== null && rec.parked.wakeAtMs <= nowMs) {
          const checkpoint = rec.parked.checkpoint;
          rec.status = "resumed";
          rec.parked = null;
          rec.updatedAt = nowMs;
          turn.updatedAt = nowMs;
          due.push({turnKey, toolCallId: rec.toolCallId, name: rec.name, checkpoint});
          dirty = true;
        }
      }
    }
    if (dirty) this._commit();
    return due;
  }

  settleToolIntent(turnKey, toolCallId, {status = "completed", ok = true, summary = null} = {}) {
    const turn = this._state.turns[String(turnKey || "")];
    const rec = turn?.tools?.[String(toolCallId || "")];
    if (!turn || !rec) return null;
    const now = this._now();
    rec.status = status === "failed" || !ok ? "failed" : (status === "interrupted" ? "interrupted" : "completed");
    rec.parked = null;
    rec.outcome = {ok: Boolean(ok), summary: summary ?? null, settledAt: now};
    rec.updatedAt = now;
    turn.updatedAt = now;
    return this._commit();
  }

  settleTurn(turnKey, {status = "completed", summary = null} = {}) {
    const turn = this._state.turns[String(turnKey || "")];
    if (!turn) return null;
    const now = this._now();
    turn.status = String(status || "completed");
    turn.updatedAt = now;
    // Settle any still-executing tool intents when a turn is cancelled/failed.
    if (turn.status !== "running") {
      for (const rec of Object.values(turn.tools || {})) {
        if (rec.status === "executing") {
          rec.status = turn.status === "completed" ? "completed" : "interrupted";
          rec.outcome = {ok: turn.status === "completed", summary: `turn_${turn.status}`, settledAt: now};
          rec.updatedAt = now;
        }
      }
    }
    if (turn.requestId) {
      const subKey = `${turn.sessionKey}:${turn.requestId}`;
      const sub = this._state.submissions[subKey];
      if (sub) {
        sub.status = turn.status;
        sub.settledAt = now;
        sub.summary = summary ?? null;
      }
    }
    return this._commit();
  }

  /**
   * 进程重启恢复扫描：
   * - 通过 `activeTurnKeys` 显式排除当前内存中仍在运行的 Turn，避免 `durable/recover` 误杀活任务；
   * - 未结清的 `executing` 工具：仅 `replay: "safe"` 标记 `pending_replay`，其余强制 `interrupted`；
   * - 递增 `restartCount`，达到 `restartLimit` 触发 `circuitOpen = true` 停止崩溃死循环。
   */
  recoverUnfinishedOnBoot({activeTurnKeys = null} = {}) {
    const liveSet = activeTurnKeys instanceof Set ? activeTurnKeys : new Set(Array.isArray(activeTurnKeys) ? activeTurnKeys : []);
    const now = this._now();
    const report = {
      recoveredTurns: 0,
      skippedLiveTurns: 0,
      replayedTools: [],
      interruptedTools: [],
      parkedTools: [],
      circuitBrokenTurns: [],
    };
    let dirty = false;
    for (const [turnKey, turn] of Object.entries(this._state.turns)) {
      if (turn.status !== "running") continue;
      if (liveSet.has(turnKey)) {
        report.skippedLiveTurns += 1;
        continue;
      }
      dirty = true;
      report.recoveredTurns += 1;
      turn.restartCount = (Number(turn.restartCount) || 0) + 1;
      const limit = Math.max(1, Number(turn.restartLimit) || this.restartLimit);
      turn.updatedAt = now;
      if (turn.restartCount >= limit) {
        turn.circuitOpen = true;
        turn.status = "circuit_open";
        report.circuitBrokenTurns.push({turnKey, restartCount: turn.restartCount, restartLimit: limit});
        for (const rec of Object.values(turn.tools || {})) {
          if (rec.status === "executing" || rec.status === "pending_replay") {
            rec.status = "interrupted";
            rec.outcome = {ok: false, summary: "restart_limit_circuit_open", settledAt: now};
            rec.updatedAt = now;
            report.interruptedTools.push({turnKey, toolCallId: rec.toolCallId, name: rec.name, reason: "restart_limit"});
          }
        }
        if (turn.requestId) {
          const sub = this._state.submissions[`${turn.sessionKey}:${turn.requestId}`];
          if (sub) {
            sub.status = "circuit_open";
            sub.settledAt = now;
          }
        }
        continue;
      }

      for (const rec of Object.values(turn.tools || {})) {
        if (rec.status === "executing") {
          if (rec.replay === "safe") {
            rec.status = "pending_replay";
            rec.updatedAt = now;
            report.replayedTools.push({turnKey, toolCallId: rec.toolCallId, name: rec.name, attempts: rec.attempts});
          } else {
            rec.status = "interrupted";
            rec.outcome = {ok: false, summary: "interrupted_on_restart", settledAt: now};
            rec.updatedAt = now;
            report.interruptedTools.push({turnKey, toolCallId: rec.toolCallId, name: rec.name, reason: "unsafe_replay"});
          }
        } else if (rec.status === "parked") {
          report.parkedTools.push({turnKey, toolCallId: rec.toolCallId, name: rec.name, parked: rec.parked});
        }
      }
    }
    if (dirty) this._commit();
    return report;
  }

  snapshot() {
    let activeTurns = 0;
    let parkedTools = 0;
    let circuitBroken = 0;
    for (const turn of Object.values(this._state.turns)) {
      if (turn.status === "running") activeTurns++;
      if (turn.circuitOpen) circuitBroken++;
      for (const rec of Object.values(turn.tools || {})) {
        if (rec.status === "parked") parkedTools++;
      }
    }
    return {
      version: this._state.version,
      commitSeq: this._state.commitSeq,
      commitCount: this.commitCount,
      restartLimit: this.restartLimit,
      submissionsCount: Object.keys(this._state.submissions).length,
      turnsCount: Object.keys(this._state.turns).length,
      activeTurns,
      parkedTools,
      circuitBroken,
      pendingSignals: Object.keys(this._state.signals).length,
      corruptBackupPath: this.corruptBackupPath,
    };
  }
}
