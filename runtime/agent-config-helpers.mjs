import {createHash} from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";

const execFileAsync = promisify(execFile);

const FALLBACK_CODEX_FEATURES = [
  {name: "web_search", stage: "stable", defaultEnabled: true},
  {name: "browser_use", stage: "stable", defaultEnabled: true},
  {name: "computer_use", stage: "stable", defaultEnabled: true},
  {name: "code_mode", stage: "under development", defaultEnabled: false},
  {name: "code_mode_host", stage: "stable", defaultEnabled: true},
  {name: "apps", stage: "stable", defaultEnabled: true},
  {name: "enable_request_compression", stage: "stable", defaultEnabled: true},
  {name: "concurrent_reasoning_summaries", stage: "stable", defaultEnabled: true},
  {name: "async_compaction", stage: "under development", defaultEnabled: false},
  {name: "context_management", stage: "under development", defaultEnabled: false},
  {name: "credential_masking", stage: "under development", defaultEnabled: false},
  {name: "defer_goal_tools", stage: "stable", defaultEnabled: true},
  {name: "defer_async_user_messaging", stage: "stable", defaultEnabled: true},
  {name: "step_model_switching", stage: "stable", defaultEnabled: true},
  {name: "omit_skill_descriptions", stage: "stable", defaultEnabled: false},
  {name: "skip_host_skill_discovery", stage: "stable", defaultEnabled: false},
  {name: "suppress_model_change_announcements", stage: "stable", defaultEnabled: false},
  {name: "incremental_exec_tools", stage: "stable", defaultEnabled: true},
  {name: "apply_patch_streaming_events", stage: "under development", defaultEnabled: false},
  {name: "artifact", stage: "under development", defaultEnabled: false},
  {name: "agent_message_board", stage: "under development", defaultEnabled: false},
  {name: "multi_agent_v2", stage: "experimental", defaultEnabled: false},
  {name: "memory_tool", stage: "experimental", defaultEnabled: false},
  {name: "fast_mode", stage: "stable", defaultEnabled: true},
];

let codexFeatureCache = {ts: 0, binary: "", items: null};

function findCodexBinary(home) {
  const candidates = [];
  try {
    const active = JSON.parse(fs.readFileSync(path.join(home, ".galiais", "cli", "codex", "active.json"), "utf8"));
    if (active?.release) candidates.push(path.join(home, ".galiais", "cli", "codex", "versions", active.release, "codex"));
  } catch {}
  candidates.push("/opt/galiais-codex/usr/lib/chatgpt/resources/codex", "codex");
  for (const bin of candidates) {
    if (bin === "codex") return bin;
    try {
      const st = fs.statSync(bin);
      if (st.isFile() && (st.mode & 0o111)) return bin;
    } catch {}
  }
  return null;
}

export async function discoverCodexFeatures(home = process.env.HOME || "/home/agent") {
  const bin = findCodexBinary(home);
  const now = Date.now();
  if (codexFeatureCache.items && codexFeatureCache.binary === (bin || "") && now - codexFeatureCache.ts < 300_000) {
    return codexFeatureCache.items;
  }
  if (!bin) return FALLBACK_CODEX_FEATURES;
  try {
    const {stdout} = await execFileAsync(bin, ["features", "list"], {timeout: 3000, maxBuffer: 512 * 1024, env: {...process.env, HOME: home}});
    const parsed = [];
    for (const rawLine of String(stdout || "").split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line) continue;
      const m = /^([a-zA-Z0-9_.-]+)\s{2,}(.+?)\s{2,}(true|false)$/.exec(line);
      if (!m) continue;
      const stage = m[2].trim();
      if (stage === "removed") continue;
      parsed.push({name: m[1], stage, defaultEnabled: m[3] === "true"});
    }
    if (parsed.length > 0) {
      codexFeatureCache = {ts: now, binary: bin, items: parsed};
      return parsed;
    }
  } catch {}
  return FALLBACK_CODEX_FEATURES;
}

export function agyPluginSummary(plugin) {
  const needsReview = plugin.needsReview === true || plugin.needs_review === true;
  const hasHooks = Array.isArray(plugin.hooks) ? plugin.hooks.length > 0 : !!plugin.hooks;
  return {
    name: String(plugin.name), enabled: !needsReview && plugin.enabled !== false, needsReview, hasHooks,
    description: String(plugin.description || ""), version: String(plugin.version || "")
  };
}

// Only called on enable, with metadata from the CLI. Never accept a client-provided path.
export function reviewAgyPlugin(plugin, home, approvedId) {
  const {hasHooks, needsReview} = agyPluginSummary(plugin);
  if (!hasHooks && !needsReview) return null;
  try {
    const root = fs.realpathSync(home);
    const dir = path.resolve(plugin.path);
    const file = path.join(dir, "hooks.json");
    const allowed = ["config", "antigravity-cli"].some(parent =>
      dir.startsWith(path.join(root, ".gemini", parent, "plugins") + path.sep));
    if (!allowed || fs.realpathSync(file) !== file) throw new Error();
    const fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
    let raw;
    try {
      const stat = fs.fstatSync(fd);
      if (!stat.isFile() || stat.size > 65536 || fs.realpathSync("/proc/self/fd/" + fd) !== file) throw new Error();
      raw = fs.readFileSync(fd, "utf8");
    } finally {
      fs.closeSync(fd);
    }
    const groups = JSON.parse(raw);
    if (!Array.isArray(plugin.hooks) || !plugin.hooks.length ||
        plugin.hooks.some(name => !Object.hasOwn(groups, name))) throw new Error();
    const lines = [];
    for (const [group, events] of Object.entries(groups)) {
      for (const [event, rules] of Object.entries(events)) {
        if (!Array.isArray(rules)) throw new Error();
        for (const rule of rules) {
          if (!Array.isArray(rule.hooks)) throw new Error();
          for (const hook of rule.hooks) {
            if (hook.type !== "command" || typeof hook.command !== "string" || !hook.command.trim()) throw new Error();
            lines.push(group + " · " + event + " (" + (rule.matcher || "*") + ")\n" + hook.command);
          }
        }
      }
    }
    const commands = lines.join("\n\n");
    if (!commands || commands.length > 12000 || /[\u0000-\u0008\u000b-\u001f\u202a-\u202e\u2066-\u2069]/u.test(commands)) throw new Error();
    const id = createHash("sha256").update(JSON.stringify([plugin.name, plugin.version, dir, raw])).digest("hex");
    return id === approvedId ? null : {id, commands};
  } catch {
    throw new Error("无法完整读取插件钩子，请在 Antigravity 的 /plugin 中审查后启用");
  }
}

function stripYamlInlineComment(raw) {
  let quote = null;
  let escaped = false;
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (quote) {
      if (escaped) escaped = false;
      else if (quote === "\"" && ch === "\\") escaped = true;
      else if (ch === quote) quote = null;
      continue;
    }
    if (ch === "\"" || ch === "'") quote = ch;
    else if (ch === "#" && (i === 0 || /\s/.test(raw[i - 1]))) return raw.slice(0, i).trimEnd();
  }
  return raw.trimEnd();
}

function parseYamlScalar(raw) {
  const s = stripYamlInlineComment(String(raw ?? "")).trim();
  if (!s || s === "~" || s === "null" || s === "Null" || s === "NULL") return null;
  if (s === "true" || s === "True" || s === "TRUE") return true;
  if (s === "false" || s === "False" || s === "FALSE") return false;
  if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(s)) return Number(s);
  if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("[") && s.endsWith("]")) || (s.startsWith("{") && s.endsWith("}"))) {
    try { return JSON.parse(s); } catch {}
  }
  if (s.startsWith("'") && s.endsWith("'") && s.length >= 2) return s.slice(1, -1).replace(/''/g, "'");
  if (s.startsWith("[") && s.endsWith("]")) {
    const inner = s.slice(1, -1).trim();
    return inner ? inner.split(",").map(item => parseYamlScalar(item)) : [];
  }
  return s;
}

export function parseSimpleYaml(text) {
  const rawLines = String(text || "").replace(/\r\n/g, "\n").split("\n");
  const lines = [];
  for (let idx = 0; idx < rawLines.length; idx++) {
    const raw = rawLines[idx];
    const trimmed = raw.trim();
    if (!trimmed || trimmed.startsWith("#") || trimmed === "---" || trimmed === "...") continue;
    const indent = raw.length - raw.trimStart().length;
    lines.push({indent, content: stripYamlInlineComment(trimmed), lineNo: idx + 1});
  }
  if (!lines.length) return {};
  let pos = 0;
  function parseNode(minIndent) {
    if (pos >= lines.length) return {};
    if (lines[pos].content.startsWith("- ") || lines[pos].content === "-") {
      const arr = [];
      const listIndent = lines[pos].indent;
      while (pos < lines.length && lines[pos].indent === listIndent && (lines[pos].content.startsWith("- ") || lines[pos].content === "-")) {
        const rest = lines[pos].content.slice(1).trim();
        pos++;
        if (!rest) {
          arr.push(pos < lines.length && lines[pos].indent > listIndent ? parseNode(lines[pos].indent) : null);
        } else if (/^[A-Za-z0-9_.-]+\s*:/.test(rest)) {
          const colon = rest.indexOf(":");
          const k = rest.slice(0, colon).trim();
          const v = rest.slice(colon + 1).trim();
          const obj = {[k]: v ? parseYamlScalar(v) : (pos < lines.length && lines[pos].indent > listIndent ? parseNode(lines[pos].indent) : null)};
          while (pos < lines.length && lines[pos].indent > listIndent && !lines[pos].content.startsWith("- ")) {
            const sub = lines[pos];
            const c = sub.content.indexOf(":");
            if (c <= 0) break;
            const sk = sub.content.slice(0, c).trim().replace(/^["']|["']$/g, "");
            const sv = sub.content.slice(c + 1).trim();
            pos++;
            obj[sk] = sv ? parseYamlScalar(sv) : (pos < lines.length && lines[pos].indent > sub.indent ? parseNode(lines[pos].indent) : null);
          }
          arr.push(obj);
        } else {
          arr.push(parseYamlScalar(rest));
        }
      }
      return arr;
    }
    const obj = {};
    const mapIndent = lines[pos].indent;
    while (pos < lines.length && lines[pos].indent === mapIndent) {
      const cur = lines[pos];
      if (cur.content.startsWith("- ")) break;
      const colon = cur.content.indexOf(":");
      if (colon <= 0) throw new Error(`YAML 第 ${cur.lineNo} 行缺少键值分隔符 ":"`);
      const key = cur.content.slice(0, colon).trim().replace(/^["']|["']$/g, "");
      if (["__proto__", "constructor", "prototype"].includes(key)) { pos++; continue; }
      const rest = cur.content.slice(colon + 1).trim();
      pos++;
      if (rest === "|" || rest === ">") {
        const block = [];
        const base = pos < lines.length ? lines[pos].indent : mapIndent + 2;
        while (pos < lines.length && lines[pos].indent >= base) {
          block.push(lines[pos].content);
          pos++;
        }
        obj[key] = block.join(rest === "|" ? "\n" : " ");
      } else if (rest) {
        obj[key] = parseYamlScalar(rest);
      } else if (pos < lines.length && lines[pos].indent > mapIndent) {
        obj[key] = parseNode(lines[pos].indent);
      } else {
        obj[key] = {};
      }
    }
    return obj;
  }
  const root = parseNode(lines[0].indent);
  if (!root || typeof root !== "object" || Array.isArray(root)) throw new Error("YAML 配置根节点必须为对象");
  return root;
}

function yamlScalarOut(v) {
  if (v === null || v === undefined) return "null";
  if (typeof v === "boolean" || typeof v === "number") return String(v);
  const s = String(v);
  if (!s || /[:#\[\]{}&*!|>'"%@`\n\r]/.test(s) || /^\s|\s$/.test(s) || /^(?:true|false|null|~|-?\d+(\.\d+)?)$/i.test(s)) {
    return JSON.stringify(s);
  }
  return s;
}

export function stringifySimpleYaml(obj, indent = 0) {
  const pad = " ".repeat(indent);
  const lines = [];
  for (const [k, v] of Object.entries(obj || {})) {
    const keyOut = /^[A-Za-z0-9_.-]+$/.test(k) ? k : JSON.stringify(k);
    if (Array.isArray(v)) {
      if (!v.length) lines.push(`${pad}${keyOut}: []`);
      else {
        lines.push(`${pad}${keyOut}:`);
        for (const item of v) {
          if (item && typeof item === "object" && !Array.isArray(item)) {
            const entries = Object.entries(item);
            if (!entries.length) lines.push(`${pad}  - {}`);
            else {
              entries.forEach(([ek, ev], idx) => {
                const prefix = idx === 0 ? `${pad}  - ` : `${pad}    `;
                if (ev && typeof ev === "object") lines.push(`${prefix}${ek}: ${JSON.stringify(ev)}`);
                else lines.push(`${prefix}${ek}: ${yamlScalarOut(ev)}`);
              });
            }
          } else {
            lines.push(`${pad}  - ${yamlScalarOut(item)}`);
          }
        }
      }
    } else if (v && typeof v === "object") {
      if (!Object.keys(v).length) lines.push(`${pad}${keyOut}: {}`);
      else {
        lines.push(`${pad}${keyOut}:`);
        lines.push(stringifySimpleYaml(v, indent + 2).trimEnd());
      }
    } else {
      lines.push(`${pad}${keyOut}: ${yamlScalarOut(v)}`);
    }
  }
  return lines.join("\n") + "\n";
}

export function configTemplatesFor(specId, relative) {
  const rel = String(relative || "");
  if (rel.endsWith("SYSTEM.md") || rel.endsWith("APPEND_SYSTEM.md")) {
    return [
      {label: "简洁工程规范", content: "# System Instructions\n\n- 优先直接定位根因并给出最小必要改动。\n- 修改代码后运行对应测试并汇报真实输出。\n- 回答简洁清晰，避免冗余客套。\n"},
      {label: "中文架构师角色", content: "# System Role\n\n你是一名严谨的资深全栈工程师。\n- 先查源码实证，再做修改，禁止臆测。\n- 保持向后兼容，改动附带自动化回归验证。\n"},
    ];
  }
  if (/(?:AGENTS|CLAUDE|GEMINI|RULES)(?:\.(?:override|local))?\.md$/i.test(rel)) {
    return [
      {label: "项目协作规范", content: "# Project Guidelines\n\n## Build & Test\n- 修改后运行单元测试与静态检查。\n\n## Conventions\n- 保持小步原子修改，严禁提交密钥或临时文件。\n"},
    ];
  }
  if (rel.endsWith(".rules")) {
    return [
      {label: "Codex ExecPolicy 规则模板", content: "# Codex ExecPolicy Rules\n# allow / prompt / forbid 规则示例\nprefix_rule(pattern=[\"git\", \"status\"], decision=\"allow\")\nprefix_rule(pattern=[\"rm\", \"-rf\"], decision=\"prompt\")\n"},
    ];
  }
  if (rel.endsWith("hooks.json")) {
    return [
      {label: "Hooks 基础模板", content: JSON.stringify({hooks: {PreToolUse: [], PostToolUse: []}}, null, 2) + "\n"},
    ];
  }
  if (rel.endsWith("mcp.json") || rel.endsWith("mcp_config.json")) {
    return [
      {label: "Stdio MCP 模板", content: JSON.stringify({mcpServers: {"example-server": {command: "npx", args: ["-y", "@modelcontextprotocol/server-filesystem", "."]}}}, null, 2) + "\n"},
    ];
  }
  return [];
}
