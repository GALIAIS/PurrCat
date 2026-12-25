// Read Antigravity artifacts and transcript fields. The caller selects the profile directory.
import fs from "node:fs/promises";
import path from "node:path";

export function parseIsoOrNumMs(val) {
  if (typeof val === "number") return Number.isFinite(val) && val > 0 ? val : 0;
  const s = String(val ?? "").trim();
  if (!s) return 0;
  if (/^\d+(?:\.\d+)?$/.test(s)) {
    const n = Number(s);
    return Number.isFinite(n) && n > 0 ? n : 0;
  }
  const normalized = s.replace(" ", "T").replace(/(\.\d{3})\d+/, "$1");
  const parsed = Date.parse(normalized);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
}

export function decodeTranscriptArg(val) {
  if (val == null) return "";
  if (typeof val !== "string") return val;
  let cur = val.trim();
  for (let i = 0; i < 2; i++) {
    const looksJson =
      (cur.startsWith("\"") && cur.endsWith("\"")) ||
      (cur.startsWith("{") && cur.endsWith("}")) ||
      (cur.startsWith("[") && cur.endsWith("]"));
    if (!looksJson) break;
    try {
      const parsed = JSON.parse(cur);
      if (typeof parsed === "string") {
        cur = parsed;
        continue;
      }
      return parsed;
    } catch {
      break;
    }
  }
  return cur;
}

export async function listAgyArtifacts(home) {
  const dirs = [
    path.join(home, ".gemini", "antigravity-cli", "brain"),
    path.join(home, ".gemini", "antigravity", "brain"),
  ];
  const out = [];
  const seen = new Set();
  for (const brainDir of dirs) {
    const convDirs = await fs.readdir(brainDir, {withFileTypes: true}).catch(() => []);
    for (const d of convDirs) {
      if (!d.isDirectory()) continue;
      const fullConv = path.join(brainDir, d.name);
      const files = await fs.readdir(fullConv, {withFileTypes: true}).catch(() => []);
      for (const f of files) {
        if (!f.isFile() || f.name.startsWith(".")) continue;
        if (!/\.(md|html|svg|tex|txt|json|csv|png|jpg|webp|pdf)$/i.test(f.name)) continue;
        const fullPath = path.join(fullConv, f.name);
        if (seen.has(fullPath)) continue;
        seen.add(fullPath);
        const st = await fs.stat(fullPath).catch(() => null);
        if (!st) continue;
        out.push({
          id: `${d.name}/${f.name}`,
          name: f.name,
          path: fullPath,
          size: st.size,
          updatedAt: st.mtimeMs,
          sessionDir: d.name,
        });
      }
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt);
  return {artifacts: out.slice(0, 60)};
}

const BRAIN_MD_EXT_RE = /\.(md|markdown)$/i;
const BRAIN_IGNORE_FILE_RE = /(?:^|\.)metadata\.json$|\.resolved(?:\.\d+)?$/i;

export function extractHubPlanTitle(markdown, fallbackPath = "") {
  const lines = String(markdown || "").split(/\r?\n/);
  for (const raw of lines) {
    const t = raw.trim();
    if (t.startsWith("#")) {
      const cleaned = t.replace(/^#+/, "").trim().slice(0, 48);
      if (cleaned) return cleaned;
    }
  }
  const base = path.basename(String(fallbackPath || "")).replace(/\.(md|markdown)$/i, "").toLowerCase();
  if (base === "implementation_plan") return "实施计划";
  if (base === "walkthrough") return "实施总结";
  if (base === "task") return "任务清单";
  return base ? base.slice(0, 40) : "执行计划";
}

function getBrainDirsForSession(remoteSessionId, geminiDir) {
  const sid = String(remoteSessionId || "").trim();
  if (!sid || !/^[a-zA-Z0-9._-]{4,120}$/.test(sid)) return [];
  return [
    path.join(geminiDir, "antigravity-cli", "brain", sid),
    path.join(geminiDir, "antigravity", "brain", sid),
  ];
}

function inferBrainArtifactMeta(fileName, content, companionMeta = null) {
  const lower = String(fileName || "").toLowerCase();
  const metaType = String(companionMeta?.artifactType || companionMeta?.ArtifactType || "").toLowerCase();
  let artifactType = "artifact";
  if (lower === "implementation_plan.md" || lower === "plan.md" || metaType.includes("implementation_plan")) {
    artifactType = "implementation_plan";
  } else if (lower === "walkthrough.md" || metaType.includes("walkthrough")) {
    artifactType = "walkthrough";
  } else if (lower === "task.md" || metaType.includes("task")) {
    artifactType = "task";
  }
  const explicitFeedback = companionMeta?.requestFeedback ?? companionMeta?.RequestFeedback;
  const requestFeedback = typeof explicitFeedback === "boolean"
    ? explicitFeedback
    : artifactType === "implementation_plan";
  const summary = String(companionMeta?.summary || companionMeta?.Summary || "").trim();
  return {
    artifactType,
    requestFeedback,
    summary,
    title: extractHubPlanTitle(content, fileName),
  };
}

export async function snapshotBrainArtifacts(remoteSessionId, geminiDir) {
  const mtimes = new Map();
  for (const dir of getBrainDirsForSession(remoteSessionId, geminiDir)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      const st = await fs.stat(fullPath).catch(() => null);
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      if (st) mtimes.set(fullPath, Math.max(st.mtimeMs, metaSt?.mtimeMs || 0));
    }
  }
  return mtimes;
}

export async function collectSessionBrainPlans(remoteSessionId, geminiDir, baselineMtimes = null) {
  const results = [];
  const seen = new Set();
  for (const dir of getBrainDirsForSession(remoteSessionId, geminiDir)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      if (seen.has(fullPath)) continue;
      seen.add(fullPath);
      const st = await fs.stat(fullPath).catch(() => null);
      if (!st || st.size === 0 || st.size > 262_144) continue;
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      const effectiveMtime = Math.max(st.mtimeMs, metaSt?.mtimeMs || 0);
      if (baselineMtimes && effectiveMtime <= (baselineMtimes.get(fullPath) || 0)) continue;
      const content = await fs.readFile(fullPath, "utf8").catch(() => "");
      if (!content.trim()) continue;
      if (baselineMtimes) baselineMtimes.set(fullPath, effectiveMtime);
      let companionMeta = null;
      const metaRaw = await fs.readFile(`${fullPath}.metadata.json`, "utf8").catch(() => "");
      if (metaRaw) {
        try { companionMeta = JSON.parse(metaRaw); } catch {}
      }
      const meta = inferBrainArtifactMeta(ent.name, content, companionMeta);
      results.push({
        id: `brain-${ent.name.replace(/[^a-zA-Z0-9._-]/g, "_")}`,
        path: fullPath,
        title: meta.title,
        markdown: content.slice(0, 160_000),
        requestFeedback: meta.requestFeedback,
        summary: meta.summary,
        artifactType: meta.artifactType,
        updatedAt: effectiveMtime,
      });
    }
  }
  results.sort((a, b) => a.updatedAt - b.updatedAt);
  return results;
}
