import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createHash} from "node:crypto";

/**
 * Antigravity 原生多代理集群（Swarm）只读状态解析引擎：
 * - 支持按协调者或任意成员会话定位 `.system_generated/swarm/` 目录；
 * - 增量安全读取 `members.json`、`board.jsonl`、`plan.json`、`view.json` 及各成员 `transcript.jsonl` 尾部；
 * - 实现完整的 `@name` / 编号前缀 / `@all` / `@#channel` 提及、频道可见性、未读计数、互动边图、截图进度帧与配额/卡死检测。
 */

export const SWARM_MAIN_CHANNEL = "main";
export const SWARM_ALL_CHANNELS = "*";

const MAX_JSON_BYTES = 64 * 1024;
const MAX_BOARD_BYTES = 4 * 1024 * 1024;
const TRANSCRIPT_TAIL_BYTES = 256 * 1024;
const STUCK_MS = 10 * 60 * 1000;
const TOOL_ERROR_STALE_MS = 60 * 1000;
const SCAN_CACHE_TTL_MS = 3000;

const NAME_RUNE_RE = /[\p{L}\p{Nd}_-]/u;
const CHANNEL_NAME_RE = /^[a-z][a-z0-9-]{0,23}$/;
const RESERVED_CHANNELS = new Set(["main", "all", "here"]);
const ALL_CHANNEL_ROLES = new Set(["coordinator", "narrator", "monitor"]);
const ROLE_WORKER_NAME_RE = /^(?:narrator|monitor)(?:-\d+)?$/i;
const SCREENSHOT_LINE_RE = /^Screenshot:\s*(.+?)\s*(?:\|\s*(.*))?$/i;
const SCREENSHOT_EXT_RE = /\.(?:png|jpe?g|webp)$/i;
const QUOTA_ERR_RE = /RESOURCE_EXHAUSTED|\b429\b|quota|rate.?limit|capacity|credits?\s+exhausted/i;
const SEQ_REF_RE = /(?:^|[^\p{L}\p{Nd}_])#(\d{1,6})(?![\p{L}\p{Nd}_])/gu;
const VALID_ATT_KINDS = new Set(["decision", "failure", "review", "stuck", "quota", "error", "fyi"]);
const VALID_ATT_SEVERITY = new Set(["high", "med", "low"]);
const VALID_WS_STATES = new Set(["queued", "active", "blocked", "review", "done", "failed"]);
const ATT_KIND_RANK = {decision: 0, failure: 1, review: 2, stuck: 3, quota: 4, error: 4, fyi: 5};
const SAFE_CONV_SEG_RE = /^[a-zA-Z0-9._-]{1,128}$/;

function namedToken(lowerText, lowerName) {
  if (!lowerName) return false;
  for (let i = lowerText.indexOf("@"); i >= 0; i = lowerText.indexOf("@", i + 1)) {
    if (i > 0) {
      const before = [...lowerText.slice(Math.max(0, i - 2), i)].pop();
      if (before && NAME_RUNE_RE.test(before)) continue;
    }
    if (!lowerText.startsWith(lowerName, i + 1)) continue;
    const j = i + 1 + lowerName.length;
    if (j >= lowerText.length) return true;
    const nextChar = String.fromCodePoint(lowerText.codePointAt(j));
    if (!NAME_RUNE_RE.test(nextChar)) return true;
  }
  return false;
}

export function matchesSwarmMemberMention(text, memberName) {
  const lower = String(text || "").toLowerCase();
  const lowerName = String(memberName || "").toLowerCase();
  if (!lowerName) return false;
  if (namedToken(lower, lowerName)) return true;
  const m = /^(.+)-\d+$/.exec(lowerName);
  return m ? namedToken(lower, m[1]) : false;
}

export function extractSwarmMentions(text, names) {
  const lower = String(text || "").toLowerCase();
  const uniqueNames = Array.isArray(names) ? names : [];
  const mentions = uniqueNames.filter(n => {
    const ln = String(n || "").toLowerCase();
    if (!ln) return false;
    if (namedToken(lower, ln)) return true;
    const m = /^(.+)-\d+$/.exec(ln);
    return m ? namedToken(lower, m[1]) : false;
  });
  return {mentions, all: namedToken(lower, "all")};
}

export function extractSwarmChannelMentions(text) {
  const lower = String(text || "").toLowerCase();
  const out = [];
  for (let i = lower.indexOf("@#"); i >= 0; i = lower.indexOf("@#", i + 1)) {
    if (i > 0) {
      const before = [...lower.slice(Math.max(0, i - 2), i)].pop();
      if (before && NAME_RUNE_RE.test(before)) continue;
    }
    let j = i + 2;
    while (j < lower.length) {
      const ch = String.fromCodePoint(lower.codePointAt(j));
      if (!NAME_RUNE_RE.test(ch)) break;
      j += ch.length;
    }
    const name = lower.slice(i + 2, j);
    if ((name === SWARM_MAIN_CHANNEL || (CHANNEL_NAME_RE.test(name) && !RESERVED_CHANNELS.has(name))) && !out.includes(name)) {
      out.push(name);
    }
  }
  return out;
}

export function extractSeqCitations(text, maxSeq = Infinity) {
  const out = [];
  const src = String(text || "");
  for (const m of src.matchAll(SEQ_REF_RE)) {
    const seq = Number(m[1]);
    if (Number.isInteger(seq) && seq > 0 && seq <= maxSeq && !out.includes(seq)) {
      out.push(seq);
    }
  }
  return out;
}

export function channelOfMessage(msg) {
  return typeof msg?.channel === "string" && msg.channel.trim() ? msg.channel.trim() : SWARM_MAIN_CHANNEL;
}

export function controlOfMessage(msg) {
  return msg?.control && typeof msg.control === "object" && !Array.isArray(msg.control) ? msg.control : null;
}

export function resolveSwarmRole(role, name) {
  const r = String(role || "").trim().toLowerCase();
  if (r && r !== "worker") return r;
  const n = String(name || "").trim().toLowerCase();
  if (n === "coordinator") return "coordinator";
  if (/^narrator(?:-\d+)?$/.test(n)) return "narrator";
  if (/^monitor(?:-\d+)?$/.test(n)) return "monitor";
  return r || "worker";
}

export function isSwarmRoleWorker(role, name) {
  const resolved = resolveSwarmRole(role, name);
  return resolved !== "worker" && resolved !== "coordinator";
}

export function effectiveSwarmChannels(role, storedChannels, name) {
  const r = resolveSwarmRole(role, name);
  if (ALL_CHANNEL_ROLES.has(r) || ROLE_WORKER_NAME_RE.test(String(name || ""))) {
    return [SWARM_ALL_CHANNELS];
  }
  const clean = Array.isArray(storedChannels)
    ? storedChannels.map(c => String(c || "").trim()).filter(Boolean)
    : [];
  if (clean.includes(SWARM_ALL_CHANNELS)) return [SWARM_ALL_CHANNELS];
  const out = [SWARM_MAIN_CHANNEL];
  for (const ch of clean) {
    if (!out.includes(ch)) out.push(ch);
  }
  return out;
}

function controlTouchesMember(msg, name) {
  const ctrl = controlOfMessage(msg);
  return Boolean(ctrl && (ctrl.op === "subscribe" || ctrl.op === "unsubscribe") && Array.isArray(ctrl.members) && ctrl.members.includes(name));
}

function storedChannelSet(map, name) {
  const v = map && typeof map === "object" ? map[name] : null;
  return Array.isArray(v) ? v : null;
}

export function buildSwarmChannelRegistry(messages) {
  const byName = new Map();
  for (const m of (messages || [])) {
    const ctrl = controlOfMessage(m);
    if (!ctrl || typeof ctrl.channel !== "string" || !ctrl.channel.trim()) continue;
    const chName = ctrl.channel.trim();
    if (ctrl.op === "create" && !byName.has(chName)) {
      byName.set(chName, {
        name: chName,
        topic: typeof ctrl.topic === "string" ? ctrl.topic.trim() : "",
        createdBy: String(m.agent || ""),
        archived: false,
      });
    } else if (ctrl.op === "archive") {
      const entry = byName.get(chName) || {name: chName, topic: "", createdBy: "", archived: false};
      entry.archived = true;
      byName.set(chName, entry);
    }
  }
  return [...byName.values()];
}

export function currentSwarmChannels(name, stored, messages) {
  let current = Array.isArray(stored) ? [...stored] : [SWARM_MAIN_CHANNEL];
  for (const m of (messages || [])) {
    if (!controlTouchesMember(m, name)) continue;
    const ctrl = controlOfMessage(m);
    const explicitNext = storedChannelSet(ctrl?.next, name);
    if (explicitNext) {
      current = [...explicitNext];
    } else if (ctrl?.op === "subscribe" && ctrl.channel) {
      if (!current.includes(ctrl.channel)) current.push(ctrl.channel);
    } else if (ctrl?.op === "unsubscribe" && ctrl.channel) {
      current = current.filter(c => c !== ctrl.channel);
    }
  }
  return current;
}

function channelsTimelineForMember(name, current, messages) {
  let set = Array.isArray(current) ? [...current] : [SWARM_MAIN_CHANNEL];
  const first = messages.find(m => controlTouchesMember(m, name));
  if (first) {
    const ctrl = controlOfMessage(first);
    const explicitPrev = storedChannelSet(ctrl?.prev, name);
    if (explicitPrev) {
      set = [...explicitPrev];
    } else if (ctrl?.op === "subscribe" && ctrl.channel) {
      set = set.filter(c => c !== ctrl.channel);
    }
  }
  return messages.map(m => {
    if (controlTouchesMember(m, name)) {
      const ctrl = controlOfMessage(m);
      const explicitNext = storedChannelSet(ctrl?.next, name);
      if (explicitNext) {
        set = [...explicitNext];
      } else if (ctrl?.op === "subscribe" && ctrl.channel) {
        if (!set.includes(ctrl.channel)) set = [...set, ctrl.channel];
      } else if (ctrl?.op === "unsubscribe" && ctrl.channel) {
        set = set.filter(c => c !== ctrl.channel);
      }
    }
    return set;
  });
}

function activeChannelPredicateTimeline(registry, messages) {
  const regMap = new Map((registry || []).map(c => [c.name, c]));
  if (!regMap.size) return messages.map(() => null);
  const created = new Map();
  const archived = new Map();
  for (const m of messages) {
    const ctrl = controlOfMessage(m);
    if (ctrl?.op === "create") created.set(ctrl.channel, Number(m.seq) || 0);
    if (ctrl?.op === "archive") archived.set(ctrl.channel, Number(m.seq) || 0);
  }
  return messages.map(m => {
    const seq = Number(m.seq) || 0;
    return chName => {
      const info = regMap.get(chName);
      if (!info) return false;
      if (created.has(chName) && seq < created.get(chName)) return false;
      if (info.archived) return archived.has(chName) && seq < archived.get(chName);
      return true;
    };
  });
}

export function countVisibleUnreadForMember(name, role, currentChannels, messages, lastReadSeq, registry) {
  if (!Array.isArray(messages) || messages.length === 0) return 0;
  const sets = channelsTimelineForMember(name, currentChannels, messages);
  const activeFns = activeChannelPredicateTimeline(registry, messages);
  const cursor = Number(lastReadSeq) || 0;
  let count = 0;
  for (let i = 0; i < messages.length; i++) {
    const msg = messages[i];
    const seq = Number(msg.seq) || 0;
    if (seq <= cursor || controlOfMessage(msg) || msg.agent === name) continue;
    const ch = channelOfMessage(msg);
    const eff = effectiveSwarmChannels(role, sets[i], name);
    const allAccess = eff.includes(SWARM_ALL_CHANNELS);
    let visible = ch === SWARM_MAIN_CHANNEL || msg.agent === name || allAccess || eff.includes(ch);
    if (!visible) {
      if (matchesSwarmMemberMention(msg.text, name) || namedToken(String(msg.text || "").toLowerCase(), "all")) {
        visible = true;
      } else if (activeFns[i]) {
        const chMentions = extractSwarmChannelMentions(msg.text);
        visible = chMentions.some(c => c !== SWARM_MAIN_CHANNEL && (allAccess || eff.includes(c)) && activeFns[i](c));
      }
    }
    if (visible) count++;
  }
  return count;
}

function isSafeBrainRelativeConvId(convId) {
  const s = String(convId || "").trim();
  if (!s || s.includes("\\") || s.includes("\0") || s.startsWith("/") || s.includes("..")) return false;
  const segs = s.split("/").filter(Boolean);
  if (segs.length === 1) return SAFE_CONV_SEG_RE.test(segs[0]);
  if (segs.length === 4 && segs[0] === "v1") return segs.every(seg => SAFE_CONV_SEG_RE.test(seg));
  return false;
}

function resolveContainedPath(rootDir, ...parts) {
  const base = path.resolve(rootDir);
  const full = path.resolve(base, ...parts);
  if (full !== base && !full.startsWith(base + path.sep)) return null;
  return full;
}

function validateBrainImagePath(brainRoot, rawPath) {
  const p = String(rawPath || "").trim();
  if (!p || !path.isAbsolute(p) || p.includes("\0") || p.includes("\\") || !SCREENSHOT_EXT_RE.test(p)) return null;
  try {
    const realBrain = fs.realpathSync(brainRoot);
    const realTarget = fs.realpathSync(p);
    if (!realTarget.startsWith(realBrain + path.sep)) return null;
    const st = fs.statSync(realTarget);
    return st.isFile() ? realTarget : null;
  } catch {
    return null;
  }
}

async function readJsonCapped(filePath, maxBytes = MAX_JSON_BYTES) {
  try {
    const st = await fsp.stat(filePath);
    if (!st.isFile() || st.size <= 0 || st.size > maxBytes) return {ok: false, error: st.size > maxBytes ? "oversize" : "empty", mtimeMs: st.mtimeMs || 0};
    const raw = await fsp.readFile(filePath, "utf8");
    return {ok: true, data: JSON.parse(raw), mtimeMs: st.mtimeMs || 0, raw};
  } catch (err) {
    return {ok: false, error: err?.code === "ENOENT" ? "missing" : String(err?.message || err), mtimeMs: 0};
  }
}

function sanitizeNarratorView(raw, headSeq, rosterNames, brainRoot) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const rosterSet = new Set((rosterNames || []).map(String));
  const cleanStr = (v, maxLen = 280) => String(v ?? "").replace(/\s+/g, " ").trim().slice(0, maxLen);
  const cleanShort = obj => {
    if (!obj || typeof obj !== "object") return null;
    const title = cleanStr(obj.title, 80);
    const line = cleanStr(obj.line, 160);
    return (title || line) ? {title, line} : null;
  };
  const cleanRefs = arr => {
    if (!Array.isArray(arr)) return [];
    const out = [];
    for (const r of arr.slice(0, 12)) {
      if (!r || typeof r !== "object") continue;
      if (Number.isInteger(r.seq) && r.seq > 0) {
        out.push({seq: r.seq, verified: r.seq <= headSeq});
      } else if (typeof r.member === "string" && r.member.trim()) {
        const mem = r.member.trim();
        out.push({member: mem, verified: rosterSet.has(mem)});
      }
    }
    return out;
  };

  const goal = raw.goal && typeof raw.goal === "object"
    ? {title: cleanStr(raw.goal.title, 120), line: cleanStr(raw.goal.line, 200)}
    : null;
  const phase = raw.phase && typeof raw.phase === "object"
    ? {
        label: cleanStr(raw.phase.label, 60),
        index: Number.isFinite(Number(raw.phase.index)) ? Math.max(0, Math.floor(Number(raw.phase.index))) : 0,
        total: Number.isFinite(Number(raw.phase.total)) ? Math.max(0, Math.floor(Number(raw.phase.total))) : 0,
      }
    : null;

  const attention = Array.isArray(raw.attention)
    ? raw.attention.slice(0, 30).map((it, idx) => {
        if (!it || typeof it !== "object") return null;
        const kind = VALID_ATT_KINDS.has(String(it.kind || "").toLowerCase()) ? String(it.kind).toLowerCase() : "fyi";
        const severity = VALID_ATT_SEVERITY.has(String(it.severity || "").toLowerCase()) ? String(it.severity).toLowerCase() : "med";
        return {
          id: cleanStr(it.id, 48) || `att-${idx}`,
          kind,
          severity,
          title: cleanStr(it.title, 160),
          why: cleanStr(it.why, 240),
          short: cleanShort(it.short),
          refs: cleanRefs(it.refs),
        };
      }).filter(Boolean).sort((a, b) => (ATT_KIND_RANK[a.kind] ?? 9) - (ATT_KIND_RANK[b.kind] ?? 9))
    : [];

  const workstreams = Array.isArray(raw.workstreams)
    ? raw.workstreams.slice(0, 40).map((ws, idx) => {
        if (!ws || typeof ws !== "object") return null;
        const state = VALID_WS_STATES.has(String(ws.state || "").toLowerCase()) ? String(ws.state).toLowerCase() : "queued";
        const prog = ws.progress && typeof ws.progress === "object"
          ? {
              done: Math.max(0, Math.floor(Number(ws.progress.done) || 0)),
              total: Math.max(0, Math.floor(Number(ws.progress.total) || 0)),
            }
          : null;
        return {
          id: cleanStr(ws.id, 48) || `ws-${idx}`,
          title: cleanStr(ws.title, 120),
          owners: Array.isArray(ws.owners) ? ws.owners.map(o => cleanStr(o, 40)).filter(Boolean).slice(0, 8) : [],
          state,
          note: cleanStr(ws.note, 240),
          short: cleanShort(ws.short),
          progress: prog && prog.total > 0 ? prog : null,
          refs: cleanRefs(ws.refs),
        };
      }).filter(Boolean)
    : [];

  const threads = Array.isArray(raw.threads)
    ? raw.threads.slice(0, 12).map((th, idx) => {
        if (!th || typeof th !== "object") return null;
        return {
          id: cleanStr(th.id, 48) || `t-${idx}`,
          title: cleanStr(th.title, 80),
          goal: cleanStr(th.goal, 180),
          now: cleanStr(th.now, 140),
          workstreams: Array.isArray(th.workstreams) ? th.workstreams.map(x => cleanStr(x, 48)).filter(Boolean) : [],
          attention: Array.isArray(th.attention) ? th.attention.map(x => cleanStr(x, 48)).filter(Boolean) : [],
        };
      }).filter(Boolean)
    : [];

  const milestones = Array.isArray(raw.milestones)
    ? raw.milestones.slice(0, 20).map((m, idx) => m && typeof m === "object" ? {id: cleanStr(m.id, 48) || `m-${idx}`, text: cleanStr(m.text, 200), refs: cleanRefs(m.refs)} : null).filter(Boolean)
    : [];

  const risks = Array.isArray(raw.risks)
    ? raw.risks.slice(0, 20).map((r, idx) => r && typeof r === "object" ? {id: cleanStr(r.id, 48) || `r-${idx}`, text: cleanStr(r.text, 200), refs: cleanRefs(r.refs)} : null).filter(Boolean)
    : [];

  const nowMap = {};
  if (raw.now && typeof raw.now === "object" && !Array.isArray(raw.now)) {
    for (const [k, v] of Object.entries(raw.now)) {
      if (k && typeof v === "string") nowMap[cleanStr(k, 40)] = cleanStr(v, 100);
    }
  }

  const reelFrames = [];
  if (raw.reel && Array.isArray(raw.reel.frames)) {
    for (const fr of raw.reel.frames.slice(0, 24)) {
      if (!fr || typeof fr !== "object") continue;
      const safePath = validateBrainImagePath(brainRoot, fr.path);
      if (!safePath) continue;
      reelFrames.push({
        path: safePath,
        seq: Number.isInteger(fr.seq) && fr.seq > 0 ? fr.seq : 0,
        caption: cleanStr(fr.caption, 140),
      });
    }
  }

  const feedbackAck = raw.feedback_ack && typeof raw.feedback_ack === "object"
    ? {
        throughSeq: Math.max(0, Math.floor(Number(raw.feedback_ack.through_seq) || 0)),
        text: cleanStr(raw.feedback_ack.text, 200),
      }
    : null;

  return {
    version: Math.max(1, Math.floor(Number(raw.version) || 1)),
    asOfSeq: Math.max(0, Math.floor(Number(raw.as_of_seq) || 0)),
    updatedAt: cleanStr(raw.updated_at, 40),
    headline: cleanStr(raw.headline, 240),
    runningSummary: cleanStr(raw.running_summary, 200),
    goal: goal && (goal.title || goal.line) ? goal : null,
    phase: phase && phase.label ? phase : null,
    attention,
    workstreams,
    threads,
    milestones,
    risks,
    now: nowMap,
    reel: reelFrames,
    feedbackAck: feedbackAck && feedbackAck.text ? feedbackAck : null,
  };
}

function sanitizePlan(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const cleanStr = (v, maxLen = 180) => String(v ?? "").replace(/\s+/g, " ").trim().slice(0, maxLen);
  const goal = raw.goal && typeof raw.goal === "object"
    ? {title: cleanStr(raw.goal.title, 120), line: cleanStr(raw.goal.line, 200)}
    : null;
  const tasks = {};
  if (raw.tasks && typeof raw.tasks === "object" && !Array.isArray(raw.tasks)) {
    for (const [k, v] of Object.entries(raw.tasks)) {
      if (k && typeof v === "string") tasks[cleanStr(k, 40)] = cleanStr(v, 180);
    }
  }
  const threads = Array.isArray(raw.threads)
    ? raw.threads.slice(0, 12).map((th, idx) => {
        if (!th || typeof th !== "object") return null;
        return {
          id: cleanStr(th.id, 48) || `t-${idx}`,
          title: cleanStr(th.title, 80),
          goal: cleanStr(th.goal, 180),
          tasks: Array.isArray(th.tasks) ? th.tasks.map(x => cleanStr(x, 40)).filter(Boolean) : [],
        };
      }).filter(Boolean)
    : [];
  if (!goal && !Object.keys(tasks).length && !threads.length) return null;
  return {goal, tasks, threads};
}

function normalizeStepType(step) {
  return String(step?.type || "").trim().toUpperCase().replace(/^CORTEX_STEP_TYPE_/, "");
}

function stepToolCalls(step) {
  if (Array.isArray(step?.tool_calls)) return step.tool_calls;
  if (Array.isArray(step?.toolCalls)) return step.toolCalls;
  return [];
}

function summarizeToolActivity(tc) {
  const name = String(tc?.name || tc?.tool || "").trim();
  const rawArgs = tc?.args && typeof tc.args === "object"
    ? tc.args
    : (tc?.arguments && typeof tc.arguments === "object" ? tc.arguments : {});
  const args = rawArgs;
  const summary = String(args.toolSummary || args.Description || args.description || "").trim();
  if (summary) return summary.slice(0, 96);
  const pathArg = String(args.Path || args.path || args.file_path || "").trim();
  if (pathArg) return `${name}: ${path.basename(pathArg)}`.slice(0, 96);
  const cmd = String(args.CommandLine || args.command || "").trim();
  if (cmd) return `${name}: ${cmd.split(/\r?\n/)[0]}`.slice(0, 96);
  return name.slice(0, 64);
}

function extractThinkingHeading(text) {
  const lines = String(text || "").split(/\r?\n/).map(l => l.trim()).filter(Boolean);
  for (let i = lines.length - 1; i >= 0; i--) {
    const m = /^\*\*(.+?)\*\*$/.exec(lines[i]) || /^#{1,4}\s+(.+)$/.exec(lines[i]);
    if (m && m[1].trim()) return m[1].trim().slice(0, 96);
  }
  return lines[0] ? lines[0].slice(0, 96) : "";
}

async function readUndeliveredBgClears(brainRoot, convId) {
  const dir = resolveContainedPath(brainRoot, convId, ".system_generated", "messages", "undelivered");
  const clearedIds = new Set();
  let allStopped = false;
  if (!dir) return {clearedIds, allStopped};
  try {
    const entries = await fsp.readdir(dir);
    for (const entry of entries.slice(0, 64)) {
      const msgPath = resolveContainedPath(brainRoot, convId, ".system_generated", "messages", `${entry}.json`);
      if (!msgPath) continue;
      const raw = await fsp.readFile(msgPath, "utf8").catch(() => "");
      if (!raw) continue;
      if (/background tasks have been stopped/i.test(raw)) allStopped = true;
      for (const m of raw.matchAll(/Task id\s+"([^"]+)"\s+(?:finished|stopped|cancelled|canceled|killed)/gi)) {
        clearedIds.add(m[1]);
      }
    }
  } catch {}
  return {clearedIds, allStopped};
}

async function inspectMemberTranscript(brainRoot, convId, memberMeta) {
  const out = {
    steps: 0,
    activity: "",
    activityKind: "",
    stopped: null,
    failure: null,
    mtimeMs: 0,
    hasTranscript: false,
  };
  if (!isSafeBrainRelativeConvId(convId)) return out;
  const tp = resolveContainedPath(brainRoot, convId, ".system_generated", "logs", "transcript.jsonl");
  if (!tp) return out;
  let fh = null;
  try {
    fh = await fsp.open(tp, "r");
    const st = await fh.stat();
    if (!st.isFile() || st.size <= 0) return out;
    out.hasTranscript = true;
    out.mtimeMs = st.mtimeMs || 0;
    const readLen = Math.min(st.size, TRANSCRIPT_TAIL_BYTES);
    const offset = Math.max(0, st.size - readLen);
    const buf = Buffer.alloc(readLen);
    const {bytesRead} = await fh.read(buf, 0, readLen, offset);
    if (bytesRead <= 0) return out;
    let text = buf.subarray(0, bytesRead).toString("utf8");
    if (offset > 0) {
      const firstNl = text.indexOf("\n");
      if (firstNl >= 0) text = text.slice(firstNl + 1);
    }
    const rawLines = text.split(/\r?\n/).filter(l => l.trim().startsWith("{"));
    const parsed = [];
    for (const line of rawLines) {
      try {
        const obj = JSON.parse(line);
        if (obj && typeof obj === "object") parsed.push(obj);
      } catch {}
    }
    if (!parsed.length) return out;
    const last = parsed[parsed.length - 1];
    const maxStepIndex = parsed.reduce((acc, s) => Number.isFinite(s.step_index) ? Math.max(acc, Math.floor(s.step_index) + 1) : acc, 0);
    out.steps = Math.max(maxStepIndex, parsed.length);

    // Track non-daemon background commands started during recent steps
    const bgRunning = new Map();
    let lastTurnIdx = 0;
    for (let i = 0; i < parsed.length; i++) {
      const s = parsed[i];
      const t = normalizeStepType(s);
      if (t === "USER_INPUT" || t === "SYSTEM_MESSAGE") lastTurnIdx = i;
      if (t === "SYSTEM_MESSAGE") {
        const body = String(s.content || s.text || s.message || "");
        if (/background tasks have been stopped/i.test(body)) bgRunning.clear();
        for (const m of body.matchAll(/Task id\s+"([^"]+)"\s+(?:finished|stopped|cancelled|canceled|killed)/gi)) {
          bgRunning.delete(m[1]);
        }
      }
      if (t === "PLANNER_RESPONSE") {
        for (const tc of stepToolCalls(s)) {
          const tn = String(tc?.name || "").toLowerCase();
          const tcArgs = tc?.args || tc?.arguments || {};
          if (tn === "manage_task" && String(tcArgs?.Action || "").toLowerCase() === "kill" && tcArgs?.TaskId) {
            bgRunning.delete(String(tcArgs.TaskId));
          }
        }
      }
      if (t === "TOOL_RESULT" || t === "TOOL_RESULTS") {
        const results = Array.isArray(s.results) ? s.results : [s];
        for (const r of results) {
          const rName = String(r?.name || r?.tool || "").toLowerCase();
          const rStatus = String(r?.status || "").toUpperCase();
          const rOut = String(r?.output || r?.content || r?.result || "");
          if (rName === "run_command" && (rStatus === "RUNNING" || /running as a background task/i.test(rOut))) {
            const tm = /task id:\s*([^\s"]+)/i.exec(rOut);
            if (tm && !/IsDaemon.*true/i.test(rOut)) {
              bgRunning.set(tm[1], r?.summary || "后台命令运行中");
            }
          }
        }
      }
    }
    if (bgRunning.size > 0) {
      const {clearedIds, allStopped} = await readUndeliveredBgClears(brainRoot, convId);
      if (allStopped) bgRunning.clear();
      else clearedIds.forEach(id => bgRunning.delete(id));
    }

    const lastType = normalizeStepType(last);
    const lastErrText = String(last.error || last.message || last.content || "").trim();
    if (lastType === "ERROR_MESSAGE") {
      const isQuota = QUOTA_ERR_RE.test(lastErrText);
      out.failure = {kind: isQuota ? "quota" : "error", text: lastErrText.slice(0, 220) || (isQuota ? "模型配额耗尽" : "模型请求失败"), sinceMs: out.mtimeMs};
      out.stopped = true;
    } else if (lastType === "PLANNER_RESPONSE") {
      const tcs = stepToolCalls(last);
      const isDoneSwarmWait = tcs.length > 0 &&
        tcs.every(tc => String(tc?.name || tc?.tool || "").toLowerCase() === "swarm_wait") &&
        String(last.status || "").toUpperCase() === "DONE";
      if (tcs.length === 0 || isDoneSwarmWait) {
        out.stopped = true;
      } else {
        out.stopped = false;
        out.activity = summarizeToolActivity(tcs[tcs.length - 1]);
        out.activityKind = "tool";
      }
    } else if (lastType === "TOOL_RESULT" || lastType === "TOOL_RESULTS") {
      const results = Array.isArray(last.results) ? last.results : [last];
      const hasDoneWait = results.some(r => String(r?.name || r?.tool || "").toLowerCase() === "swarm_wait" && String(r?.status || "DONE").toUpperCase() === "DONE");
      const failedRes = results.find(r => String(r?.status || "").toUpperCase() === "ERROR" || r?.is_error === true);
      if (failedRes && Date.now() - out.mtimeMs > TOOL_ERROR_STALE_MS) {
        const errTxt = String(failedRes.error || failedRes.output || "工具执行失败").slice(0, 220);
        out.failure = {kind: QUOTA_ERR_RE.test(errTxt) ? "quota" : "error", text: errTxt, sinceMs: out.mtimeMs};
      }
      out.stopped = hasDoneWait;
    } else if (lastType === "THINKING" || lastType === "THOUGHT") {
      out.stopped = false;
      out.activity = extractThinkingHeading(last.thinking || last.content || last.text || "");
      out.activityKind = "thinking";
    } else {
      out.stopped = false;
    }

    if (out.stopped && bgRunning.size > 0 && lastType !== "ERROR_MESSAGE") {
      const firstBg = [...bgRunning.values()][0];
      out.stopped = false;
      out.activity = String(firstBg || "后台命令运行中");
      out.activityKind = "background";
    }

    if (!out.stopped && !out.activity) {
      for (let i = parsed.length - 1; i >= lastTurnIdx; i--) {
        const s = parsed[i];
        const t = normalizeStepType(s);
        const sTcs = stepToolCalls(s);
        if (t === "PLANNER_RESPONSE" && sTcs.length) {
          out.activity = summarizeToolActivity(sTcs[sTcs.length - 1]);
          out.activityKind = "tool";
          break;
        }
        if (t === "THINKING" || t === "THOUGHT" || (t === "PLANNER_RESPONSE" && s.thinking)) {
          const heading = extractThinkingHeading(s.thinking || s.content || s.text || "");
          if (heading) {
            out.activity = heading;
            out.activityKind = "thinking";
            break;
          }
        }
      }
    }
  } catch {
    if (memberMeta?.wake_mode) out.stopped = true;
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
  return out;
}

const swarmIndexCache = new Map(); // brainRoot -> {ts, entries:[{coordinatorId, swarmDir, members, mtimeMs}]}

async function scanBrainSwarms(brainRoot) {
  const now = Date.now();
  const cached = swarmIndexCache.get(brainRoot);
  if (cached && now - cached.ts < SCAN_CACHE_TTL_MS) return cached.entries;
  const entries = [];
  const inspectDir = async (coordRelId, swarmDir) => {
    const membersPath = path.join(swarmDir, "members.json");
    const parsed = await readJsonCapped(membersPath, 512 * 1024);
    if (!parsed.ok || !parsed.data || typeof parsed.data !== "object") return;
    const boardStat = await fsp.stat(path.join(swarmDir, "board.jsonl")).catch(() => null);
    entries.push({
      coordinatorId: coordRelId,
      swarmDir,
      title: String(parsed.data.title || "").trim(),
      members: parsed.data.members && typeof parsed.data.members === "object" ? parsed.data.members : {},
      mtimeMs: Math.max(parsed.mtimeMs || 0, boardStat?.mtimeMs || 0),
    });
  };
  try {
    const topDirs = await fsp.readdir(brainRoot, {withFileTypes: true});
    for (const d of topDirs) {
      if (!d.isDirectory()) continue;
      if (d.name === "v1") {
        const realms = await fsp.readdir(path.join(brainRoot, "v1"), {withFileTypes: true}).catch(() => []);
        for (const r of realms) {
          if (!r.isDirectory()) continue;
          const actors = await fsp.readdir(path.join(brainRoot, "v1", r.name), {withFileTypes: true}).catch(() => []);
          for (const a of actors) {
            if (!a.isDirectory()) continue;
            const convs = await fsp.readdir(path.join(brainRoot, "v1", r.name, a.name), {withFileTypes: true}).catch(() => []);
            for (const c of convs) {
              if (!c.isDirectory()) continue;
              const rel = `v1/${r.name}/${a.name}/${c.name}`;
              await inspectDir(rel, path.join(brainRoot, "v1", r.name, a.name, c.name, ".system_generated", "swarm"));
            }
          }
        }
      } else if (SAFE_CONV_SEG_RE.test(d.name)) {
        await inspectDir(d.name, path.join(brainRoot, d.name, ".system_generated", "swarm"));
      }
    }
  } catch {}
  entries.sort((a, b) => (b.mtimeMs || 0) - (a.mtimeMs || 0));
  swarmIndexCache.set(brainRoot, {ts: now, entries});
  return entries;
}

async function resolveSwarmForConversationIds(brainRoot, convIds) {
  const cleanIds = [...new Set((convIds || []).map(x => String(x || "").trim()).filter(isSafeBrainRelativeConvId))];
  for (const cid of cleanIds) {
    const directDir = resolveContainedPath(brainRoot, cid, ".system_generated", "swarm");
    if (!directDir) continue;
    const mRes = await readJsonCapped(path.join(directDir, "members.json"), 512 * 1024);
    if (mRes.ok && mRes.data && typeof mRes.data === "object") {
      return {
        coordinatorId: cid,
        swarmDir: directDir,
        selfMember: "coordinator",
        membersDoc: mRes.data,
        membersMtimeMs: mRes.mtimeMs,
      };
    }
  }
  if (!cleanIds.length) return null;
  const all = await scanBrainSwarms(brainRoot);
  const idSet = new Set(cleanIds);
  for (const sw of all) {
    if (idSet.has(sw.coordinatorId)) {
      return {coordinatorId: sw.coordinatorId, swarmDir: sw.swarmDir, selfMember: "coordinator", membersDoc: {title: sw.title, members: sw.members}, membersMtimeMs: sw.mtimeMs};
    }
    for (const [name, meta] of Object.entries(sw.members)) {
      if (meta && idSet.has(String(meta.conversation_id || "").trim())) {
        return {coordinatorId: sw.coordinatorId, swarmDir: sw.swarmDir, selfMember: name, membersDoc: {title: sw.title, members: sw.members}, membersMtimeMs: sw.mtimeMs};
      }
    }
  }
  return null;
}

async function readBoardFile(boardPath) {
  try {
    const st = await fsp.stat(boardPath);
    if (!st.isFile() || st.size <= 0) return {msgs: [], mtimeMs: 0, size: 0};
    let text;
    if (st.size > MAX_BOARD_BYTES) {
      const fh = await fsp.open(boardPath, "r");
      try {
        const buf = Buffer.alloc(MAX_BOARD_BYTES);
        const {bytesRead} = await fh.read(buf, 0, MAX_BOARD_BYTES, st.size - MAX_BOARD_BYTES);
        text = buf.subarray(0, bytesRead).toString("utf8");
        const nl = text.indexOf("\n");
        if (nl >= 0) text = text.slice(nl + 1);
      } finally {
        await fh.close().catch(() => {});
      }
    } else {
      text = await fsp.readFile(boardPath, "utf8");
    }
    const msgs = [];
    for (const line of text.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed.startsWith("{")) continue;
      try {
        const m = JSON.parse(trimmed);
        if (m && typeof m === "object") msgs.push(m);
      } catch {}
    }
    return {msgs, mtimeMs: st.mtimeMs || 0, size: st.size};
  } catch {
    return {msgs: [], mtimeMs: 0, size: 0};
  }
}

function parseTimestampMs(raw) {
  if (typeof raw === "number" && Number.isFinite(raw)) return raw > 1e12 ? raw : raw * 1000;
  if (typeof raw === "string" && raw.trim()) {
    const n = Date.parse(raw);
    if (Number.isFinite(n)) return n;
  }
  return 0;
}

export async function readSwarmForConversation({
  home = process.env.HOME || os.homedir() || "/home/agent",
  conversationIds = [],
  tail = 200,
  channel = "",
} = {}) {
  const agyRoot = path.join(home, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  const located = await resolveSwarmForConversationIds(brainRoot, conversationIds);
  if (!located) {
    return {hasSwarm: false};
  }

  const {coordinatorId, swarmDir, selfMember, membersDoc, membersMtimeMs} = located;
  const rawMembersMap = membersDoc?.members && typeof membersDoc.members === "object" ? membersDoc.members : {};
  const boardRes = await readBoardFile(path.join(swarmDir, "board.jsonl"));
  const rawMsgs = boardRes.msgs;
  const headSeq = rawMsgs.reduce((acc, m) => Math.max(acc, Number(m.seq) || 0), 0);
  const registry = buildSwarmChannelRegistry(rawMsgs);

  // Ensure coordinator is always represented in the roster
  const memberEntries = new Map();
  if (!rawMembersMap.coordinator) {
    memberEntries.set("coordinator", {conversation_id: coordinatorId, role: "coordinator", killed: false});
  }
  for (const [name, meta] of Object.entries(rawMembersMap)) {
    if (!name || !meta || typeof meta !== "object") continue;
    memberEntries.set(name, meta);
  }
  const allRosterNames = [...memberEntries.keys()];
  const taskRosterNames = allRosterNames.filter(n => !isSwarmRoleWorker(memberEntries.get(n)?.role, n));

  // Derive message list with mentions, channel mentions, seq citations, screenshots, and edges
  const postStats = new Map();
  const edgeMap = new Map();
  const screenshots = [];
  const enrichedMessages = rawMsgs.map(m => {
    const seq = Number(m.seq) || 0;
    const agent = String(m.agent || "");
    const text = String(m.text || "");
    const ch = channelOfMessage(m);
    const ctrl = controlOfMessage(m);
    const timeMs = parseTimestampMs(m.time);
    const {mentions, all} = ctrl ? {mentions: [], all: false} : extractSwarmMentions(text, allRosterNames);
    const chMentions = ctrl ? [] : extractSwarmChannelMentions(text);
    const citations = ctrl ? [] : extractSeqCitations(text, headSeq || seq);

    if (!ctrl && agent) {
      const prev = postStats.get(agent) || {posts: 0, lastPostSeq: 0, lastPostTimeMs: 0};
      prev.posts += 1;
      if (seq >= prev.lastPostSeq) {
        prev.lastPostSeq = seq;
        prev.lastPostTimeMs = timeMs;
      }
      postStats.set(agent, prev);

      // Extract worker-flagged screenshots
      for (const line of text.split(/\r?\n/)) {
        const sm = SCREENSHOT_LINE_RE.exec(line.trim());
        if (!sm) continue;
        const safePath = validateBrainImagePath(brainRoot, sm[1]);
        if (safePath) {
          screenshots.push({path: safePath, seq, agent, caption: String(sm[2] || "").trim().slice(0, 140), timeMs});
        }
      }

      // Build @mention interaction edges (between task workers + coordinator)
      if (!isSwarmRoleWorker(memberEntries.get(agent)?.role, agent)) {
        const directTargets = mentions.filter(t => t !== agent && taskRosterNames.includes(t));
        const bump = (to, direct, viaAll) => {
          const k = `${agent}\u0000${to}`;
          const prevEdge = edgeMap.get(k) || {from: agent, to, count: 0, direct: 0, viaAll: 0};
          prevEdge.count += 1;
          if (direct) prevEdge.direct += 1;
          if (viaAll) prevEdge.viaAll += 1;
          edgeMap.set(k, prevEdge);
        };
        directTargets.forEach(t => bump(t, true, false));
        if (all) {
          for (const t of taskRosterNames) {
            if (t !== agent && !directTargets.includes(t)) bump(t, false, true);
          }
        }
      }
    }

    return {
      seq,
      agent,
      text,
      time: typeof m.time === "string" ? m.time : "",
      timeMs,
      channel: ch,
      control: ctrl,
      mentions,
      all,
      channelMentions: chMentions,
      citations,
    };
  });

  // Inspect each member's transcript for live state, activity & failures
  const nowMs = Date.now();
  const systemAttention = [];
  const members = [];
  for (const [name, meta] of memberEntries.entries()) {
    const role = resolveSwarmRole(meta.role, name);
    const convId = String(meta.conversation_id || (name === "coordinator" ? coordinatorId : "")).trim();
    const killed = Boolean(meta.killed);
    const tr = killed ? {steps: 0, activity: "", activityKind: "", stopped: true, failure: null, mtimeMs: 0, hasTranscript: false} : await inspectMemberTranscript(brainRoot, convId, meta);
    const status = killed
      ? "killed"
      : tr.hasTranscript
        ? (tr.stopped ? "waiting" : "working")
        : (meta.wake_mode ? "waiting" : "stopped");
    const storedCh = currentSwarmChannels(name, meta.channels, rawMsgs);
    const effChannels = effectiveSwarmChannels(role, storedCh, name);
    const lastReadSeq = Math.max(0, Number(meta.last_read_seq) || 0);
    const unread = killed ? 0 : countVisibleUnreadForMember(name, role, storedCh, rawMsgs, lastReadSeq, registry);
    const pStat = postStats.get(name) || {posts: 0, lastPostSeq: 0, lastPostTimeMs: 0};

    if (!killed && tr.failure) {
      systemAttention.push({
        id: `sys-${tr.failure.kind}-${name}`,
        kind: tr.failure.kind,
        member: name,
        conversationId: convId,
        text: tr.failure.kind === "quota" ? `${name} 模型配额不足，建议切换模型` : `${name} 执行出错`,
        detail: tr.failure.text,
        sinceMs: tr.failure.sinceMs,
      });
    } else if (!killed && status === "working" && tr.mtimeMs > 0 && nowMs - tr.mtimeMs > STUCK_MS) {
      systemAttention.push({
        id: `sys-stuck-${name}`,
        kind: "stuck",
        member: name,
        conversationId: convId,
        text: `${name} 已超过 ${Math.floor((nowMs - tr.mtimeMs) / 60000)} 分钟无新步骤`,
        detail: tr.activity || "可能卡在等待或长任务中",
        sinceMs: tr.mtimeMs,
      });
    }

    members.push({
      name,
      role,
      isRoleWorker: isSwarmRoleWorker(role, name),
      conversationId: convId,
      model: String(meta.model || "").trim(),
      workspace: String(meta.workspace || "inherit").trim() || "inherit",
      status,
      killed,
      wakeMode: String(meta.wake_mode || "").trim(),
      waitSince: Number(meta.wait_since) || 0,
      lastReadSeq,
      unread,
      posts: pStat.posts,
      lastPostSeq: pStat.lastPostSeq,
      lastPostTimeMs: pStat.lastPostTimeMs,
      steps: tr.steps,
      activity: status === "working" ? tr.activity : "",
      activityKind: status === "working" ? tr.activityKind : "",
      failure: tr.failure,
      channels: effChannels,
      transcriptMtimeMs: tr.mtimeMs,
    });
  }

  // Sort members: working -> waiting -> stopped -> killed; coordinator first within tier
  const statusRank = {working: 0, waiting: 1, stopped: 2, killed: 3};
  members.sort((a, b) => {
    const sr = (statusRank[a.status] ?? 9) - (statusRank[b.status] ?? 9);
    if (sr !== 0) return sr;
    if (a.name === "coordinator") return -1;
    if (b.name === "coordinator") return 1;
    if (a.isRoleWorker !== b.isRoleWorker) return a.isRoleWorker ? 1 : -1;
    return a.name.localeCompare(b.name);
  });

  // Resolve narrator member + view.json + plan.json
  const narratorCandidates = members.filter(m => m.role === "narrator");
  const liveNarrator = narratorCandidates.filter(m => !m.killed).sort((a, b) => b.name.localeCompare(a.name))[0] || null;
  const narrator = liveNarrator || narratorCandidates.sort((a, b) => b.name.localeCompare(a.name))[0] || null;

  let viewRes = await readJsonCapped(path.join(swarmDir, "view.json"), MAX_JSON_BYTES);
  if (!viewRes.ok && narrator?.conversationId && isSafeBrainRelativeConvId(narrator.conversationId)) {
    const altPath = resolveContainedPath(brainRoot, narrator.conversationId, "swarm_view", "view.json");
    if (altPath) viewRes = await readJsonCapped(altPath, MAX_JSON_BYTES);
  }
  const view = viewRes.ok ? sanitizeNarratorView(viewRes.data, headSeq, allRosterNames, brainRoot) : null;
  const planRes = await readJsonCapped(path.join(swarmDir, "plan.json"), MAX_JSON_BYTES);
  const plan = planRes.ok ? sanitizePlan(planRes.data) : null;

  const narratorState = !narrator
    ? "absent"
    : narrator.killed
      ? "killed"
      : narrator.failure
        ? "paused"
        : narrator.status === "working"
          ? "working"
          : "waiting";
  const narratorLag = narrator ? Math.max(0, headSeq - Math.max(view?.asOfSeq || 0, narrator.lastReadSeq || 0)) : 0;
  const narratorStale = Boolean(narrator && !narrator.killed && narrator.status !== "working" && (narratorLag >= 10 || (narratorLag > 0 && narrator.transcriptMtimeMs > 0 && nowMs - narrator.transcriptMtimeMs > 60_000)));

  // Task worker counts (excluding narrator/monitor)
  const taskMembers = members.filter(m => !m.isRoleWorker);
  const summary = {
    active: taskMembers.filter(m => m.status === "working").length,
    waiting: taskMembers.filter(m => m.status === "waiting").length,
    stopped: taskMembers.filter(m => m.status === "stopped").length,
    killed: taskMembers.filter(m => m.status === "killed").length,
    totalWorkers: taskMembers.filter(m => m.name !== "coordinator").length,
    totalMessages: enrichedMessages.length,
    unread: members.find(m => m.name === selfMember)?.unread || 0,
    alertCount: systemAttention.length + (view?.attention?.filter(a => a.kind !== "fyi").length || 0),
  };

  // Optional channel filter + tail window
  const filterChannel = String(channel || "").trim();
  const filteredMsgs = filterChannel && filterChannel !== "*"
    ? enrichedMessages.filter(m => m.channel === filterChannel)
    : enrichedMessages;
  const maxTail = Math.max(20, Math.min(500, Number(tail) || 200));
  const messagesOffset = Math.max(0, filteredMsgs.length - maxTail);
  const pagedMessages = filteredMsgs.slice(messagesOffset);

  const etag = createHash("sha1")
    .update(`${coordinatorId}:${headSeq}:${boardRes.size}:${membersMtimeMs}:${viewRes.mtimeMs}:${planRes.mtimeMs}:${members.map(m => `${m.name}:${m.status}:${m.steps}:${m.unread}`).join(",")}`)
    .digest("hex")
    .slice(0, 16);

  const channelList = [
    {name: SWARM_MAIN_CHANNEL, topic: "主频道（全局协调与最终交付）", createdBy: "coordinator", archived: false, count: enrichedMessages.filter(m => m.channel === SWARM_MAIN_CHANNEL && !m.control).length},
    ...registry.map(ch => ({
      ...ch,
      count: enrichedMessages.filter(m => m.channel === ch.name && !m.control).length,
    })),
  ];

  const finalScreenshots = view?.reel?.length ? view.reel : screenshots.slice(-24);

  return {
    hasSwarm: true,
    swarmId: coordinatorId,
    coordinatorId,
    selfMember,
    title: String(membersDoc?.title || plan?.goal?.title || view?.goal?.title || "多代理集群").trim(),
    head: headSeq,
    etag,
    summary,
    channels: channelList,
    members,
    messages: pagedMessages,
    messagesOffset,
    totalChannelMessages: filteredMsgs.length,
    edges: [...edgeMap.values()],
    plan,
    view,
    narrator: narrator ? {
      name: narrator.name,
      conversationId: narrator.conversationId,
      state: narratorState,
      stale: narratorStale,
      lag: narratorLag,
      lastReadSeq: narrator.lastReadSeq,
      failure: narrator.failure,
    } : null,
    systemAttention,
    screenshots: finalScreenshots,
  };
}

export async function listLocalSwarms({
  home = process.env.HOME || os.homedir() || "/home/agent",
  limit = 20,
} = {}) {
  const brainRoot = path.join(home, ".gemini", "antigravity-cli", "brain");
  const all = await scanBrainSwarms(brainRoot);
  const out = [];
  for (const sw of all.slice(0, Math.max(1, Math.min(50, Number(limit) || 20)))) {
    const memberNames = Object.keys(sw.members || {});
    const liveCount = memberNames.filter(n => !sw.members[n]?.killed && !isSwarmRoleWorker(sw.members[n]?.role, n)).length;
    out.push({
      swarmId: sw.coordinatorId,
      coordinatorId: sw.coordinatorId,
      title: sw.title || "多代理集群",
      memberCount: memberNames.length,
      liveWorkerCount: liveCount,
      updatedAtMs: sw.mtimeMs || 0,
    });
  }
  return out;
}

/** 从协调者会话的 `.system_generated/swarm/members.json` 提取集群成员，补充到子代理列表。 */
export async function listSwarmRosterMembersForParent(brainRoot, parentIds) {
  const out = [];
  const seen = new Set();
  for (const pid of (parentIds || [])) {
    if (!isSafeBrainRelativeConvId(pid)) continue;
    const membersPath = resolveContainedPath(brainRoot, pid, ".system_generated", "swarm", "members.json");
    if (!membersPath) continue;
    const res = await readJsonCapped(membersPath, 512 * 1024);
    if (!res.ok || !res.data?.members || typeof res.data.members !== "object") continue;
    for (const [name, meta] of Object.entries(res.data.members)) {
      if (!meta || typeof meta !== "object") continue;
      const cid = String(meta.conversation_id || "").trim();
      if (!cid || cid === pid || seen.has(cid)) continue;
      seen.add(cid);
      const role = resolveSwarmRole(meta.role, name);
      out.push({
        id: cid,
        parentId: pid,
        name,
        role: role === "worker" ? name : `${name} (${role})`,
        agentName: String(meta.model || "swarm").trim(),
        status: meta.killed ? "completed" : "running",
        updatedAt: res.mtimeMs || 0,
      });
    }
  }
  return out;
}
