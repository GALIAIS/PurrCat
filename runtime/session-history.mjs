import {randomUUID} from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";

const SAFE_SESSION_ID_RE = /^[a-zA-Z0-9_-]{8,96}$/;
const MAX_TRANSCRIPT_BYTES = 64 * 1024 * 1024;
const MAX_FIELD_CHARS = 128 * 1024;

export function compactClaudeEditToolUseResult(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const filePath = typeof raw.filePath === "string" ? raw.filePath
    : typeof raw.file_path === "string" ? raw.file_path : null;
  const notebookPath = typeof raw.notebook_path === "string" ? raw.notebook_path : null;
  if (!filePath && !notebookPath) return null;
  const patch = Array.isArray(raw.structuredPatch) ? raw.structuredPatch : null;
  const hasPatch = Boolean(patch && patch.length > 0);
  const isWrite = raw.type === "create" || raw.type === "update";
  const isNotebook = Boolean(notebookPath && (typeof raw.new_source === "string" || typeof raw.old_source === "string" || typeof raw.updated_file === "string"));
  const hasEditDiff = typeof raw.originalFile === "string" && typeof raw.content === "string";
  if (!hasPatch && !isWrite && !isNotebook && !hasEditDiff && raw.staged !== true) return null;
  const out = {};
  if (typeof raw.type === "string") out.type = raw.type;
  if (filePath) out.filePath = filePath;
  if (notebookPath) out.notebook_path = notebookPath;
  if (typeof raw.edit_mode === "string") out.edit_mode = raw.edit_mode;
  if (raw.staged === true) out.staged = true;
  if (raw.userModified === true) out.userModified = true;
  if (raw.replaceAll === true) out.replaceAll = true;
  if (hasPatch) {
    const hunks = [];
    let chars = 0;
    for (const h of patch.slice(0, 64)) {
      if (!h || typeof h !== "object" || !Array.isArray(h.lines)) continue;
      const lines = h.lines.filter(l => typeof l === "string");
      const size = lines.reduce((sum, l) => sum + l.length + 1, 0);
      if (chars + size > 160 * 1024) break;
      chars += size;
      hunks.push({
        oldStart: Number(h.oldStart) || 0,
        oldLines: Number(h.oldLines) || 0,
        newStart: Number(h.newStart) || 0,
        newLines: Number(h.newLines) || 0,
        lines,
      });
    }
    if (hunks.length > 0) out.structuredPatch = hunks;
  }
  if (!out.structuredPatch) {
    if (raw.originalFile === null) out.originalFile = null;
    else if (typeof raw.originalFile === "string" && raw.originalFile.length <= MAX_FIELD_CHARS) out.originalFile = raw.originalFile;
    if (typeof raw.content === "string" && raw.content.length <= MAX_FIELD_CHARS) out.content = raw.content;
    if (typeof raw.old_source === "string" && raw.old_source.length <= MAX_FIELD_CHARS) out.old_source = raw.old_source;
    if (typeof raw.new_source === "string" && raw.new_source.length <= MAX_FIELD_CHARS) out.new_source = raw.new_source;
    if (out.old_source === undefined && out.new_source === undefined) {
      if (typeof raw.original_file === "string" && raw.original_file.length <= MAX_FIELD_CHARS) out.original_file = raw.original_file;
      if (typeof raw.updated_file === "string" && raw.updated_file.length <= MAX_FIELD_CHARS) out.updated_file = raw.updated_file;
    }
  }
  return out;
}

async function locateClaudeTranscriptFile(sessionId, dir, claudeConfigDir) {
  if (!SAFE_SESSION_ID_RE.test(String(sessionId || ""))) return null;
  const base = claudeConfigDir || process.env.CLAUDE_CONFIG_DIR || path.join(os.homedir(), ".claude");
  const projectsDir = path.join(base, "projects");
  const fileName = `${sessionId}.jsonl`;
  const checkRegular = async candidate => {
    const stat = await fsp.lstat(candidate).catch(() => null);
    if (!stat || !stat.isFile() || stat.size <= 0 || stat.size > MAX_TRANSCRIPT_BYTES) return null;
    return candidate;
  };
  if (typeof dir === "string" && dir.trim()) {
    const sanitized = dir.trim().replace(/[^a-zA-Z0-9]/g, "-");
    const direct = await checkRegular(path.join(projectsDir, sanitized, fileName));
    if (direct) return direct;
  }
  const entries = await fsp.readdir(projectsDir, {withFileTypes: true}).catch(() => []);
  for (const entry of entries.slice(0, 128)) {
    if (!entry.isDirectory()) continue;
    const found = await checkRegular(path.join(projectsDir, entry.name, fileName));
    if (found) return found;
  }
  return null;
}

/**
 * Claude Agent SDK's `getSessionMessages()` strips `toolUseResult` (including `structuredPatch`,
 * `originalFile`, and `NotebookEdit` payloads). Hydrate only compact file-edit result metadata
 * for `tool_result` messages on the requested page directly from the local session JSONL.
 */
export async function enrichClaudeHistoryToolUseResults({sessionId, dir, messages, claudeConfigDir} = {}) {
  if (!Array.isArray(messages) || messages.length === 0) return messages;
  const needed = new Set();
  for (const m of messages) {
    if (!m || m.type !== "user" || typeof m.uuid !== "string" || !m.uuid) continue;
    if (m.tool_use_result != null || m.toolUseResult != null) continue;
    const content = m.message?.content;
    if (Array.isArray(content) && content.some(b => b?.type === "tool_result")) {
      needed.add(m.uuid);
    }
  }
  if (needed.size === 0) return messages;
  const filePath = await locateClaudeTranscriptFile(sessionId, dir, claudeConfigDir);
  if (!filePath) return messages;
  const byUuid = new Map();
  const stream = fs.createReadStream(filePath, {encoding: "utf8"});
  const rl = createInterface({input: stream, crlfDelay: Infinity});
  try {
    for await (const line of rl) {
      if (!line || (!line.includes('"toolUseResult"') && !line.includes('"tool_use_result"'))) continue;
      let obj;
      try { obj = JSON.parse(line); } catch { continue; }
      const u = typeof obj?.uuid === "string" ? obj.uuid : "";
      if (!u || !needed.has(u)) continue;
      const compact = compactClaudeEditToolUseResult(obj.toolUseResult ?? obj.tool_use_result);
      if (compact) byUuid.set(u, compact);
      if (byUuid.size >= needed.size) break;
    }
  } catch {
    // Best-effort enrichment only; never fail history load if transcript scan errors.
  } finally {
    rl.close();
    stream.destroy();
  }
  if (byUuid.size === 0) return messages;
  return messages.map(m => (m?.uuid && byUuid.has(m.uuid)) ? {...m, tool_use_result: byUuid.get(m.uuid)} : m);
}

export function historyWindow(messages, cursor, limit, isPrompt, messageId) {
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 100) throw new Error("历史分页大小无效");
  let end = messages.length;
  if (cursor != null) {
    const separator = typeof cursor === "string" ? cursor.indexOf(":") : -1;
    end = separator > 0 ? Number(cursor.slice(0, separator)) : -1;
    if (!Number.isSafeInteger(end) || end < 1 || end >= messages.length ||
        String(messageId(messages[end]) ?? "") !== cursor.slice(separator + 1)) {
      throw new Error("会话历史已变更，请重新打开会话");
    }
  }
  let start = end;
  let prompts = 0;
  while (start > 0) {
    start--;
    if (isPrompt(messages[start]) && ++prompts === limit) break;
  }
  return {start, end, nextCursor: start > 0 ? `${start}:${messageId(messages[start]) ?? ""}` : null};
}

// 单轮可能包含很长的工具输出。分块传输同一份快照，保留文本及工具调用和结果的对应关系。
const chunkChars = 256 * 1024;
const transfers = new Map();

export function historyResponse(owner, value) {
  const json = JSON.stringify(value);
  if (json.length <= chunkChars) return value;
  if (transfers.size >= 8) throw new Error("正在读取多个历史页面，请稍后重试");
  const transfer = randomUUID();
  const timer = setTimeout(() => transfers.delete(transfer), 120_000);
  timer.unref();
  transfers.set(transfer, {owner, json, timer});
  return readHistoryChunk(owner, transfer, 0);
}

export function readHistoryChunk(owner, transfer, offset) {
  const entry = transfers.get(transfer);
  if (!entry || entry.owner !== owner) throw new Error("历史分页已过期，请重试");
  if (!Number.isSafeInteger(offset) || offset < 0 || offset >= entry.json.length) throw new Error("历史分块位置无效");
  let end = Math.min(offset + chunkChars, entry.json.length);
  const last = entry.json.charCodeAt(end - 1);
  if (end < entry.json.length && last >= 0xd800 && last <= 0xdbff) end--;
  const chunk = entry.json.slice(offset, end);
  const done = end === entry.json.length;
  if (done) {
    clearTimeout(entry.timer);
    transfers.delete(transfer);
  } else {
    entry.timer.refresh();
  }
  return {transfer, offset, chunk, done};
}
