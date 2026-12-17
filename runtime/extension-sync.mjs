// PurrCat 统一扩展中心运行时引擎：管理单源 MCP、Skills 与 Plugin 插件包，
// 自动无侵入投影到 Codex (~/.codex/config.toml & ~/.agents/skills)、
// Claude Code (query mcpServers & ~/.claude/skills) 及全部外部 ACP / CLI Agent。
import {legacyName, upgradeMarkers} from "./agent-migration.mjs";
import fs from "node:fs/promises";
import path from "node:path";
import {createInterface} from "node:readline";
import {Readable} from "node:stream";
import {fileURLToPath} from "node:url";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {createHash, randomUUID} from "node:crypto";
import {checkProfileEngine} from "./profile-manager.mjs";
import {resolveSafeHomePath} from "./safe-file-io.mjs";
import toml from "./vendor-smol-toml.cjs";
import {readDownloadNetwork, downloadEnvironment, githubDownloadUrl, redactNetworkText} from "./download-network.mjs";
import {loadEffectiveUserEnv} from "./env-ssh-hub.mjs";
import {getBuiltinCrystallizeSkills} from "./skill-crystallize.mjs";
import {getStandingLessonsInstructionItems, ensureMcpPoolGatewayDaemon} from "./hub-extensions.mjs";

const execFileAsync = promisify(execFile);
const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PLUGIN_MCP_SCRIPT = path.join(THIS_DIR, "plugin-mcp.mjs");
const MCP_POOL_STUB_SCRIPT = path.join(THIS_DIR, "mcp-pool-stub.mjs");
const HOME = process.env.HOME || "/home/agent";
export const EXT_ROOT = path.join(HOME, ".galiais", "extensions");
const BUILTIN_SKILLS_DIR = path.join(EXT_ROOT, "builtin-skills");
const BUILTIN_MCP_MODE_FILE = path.join(EXT_ROOT, "builtin-mcp-mode.json");
const REGISTRY_FILE = path.join(EXT_ROOT, "registry.json");
const PROJECT_MCP_FILE = path.join(EXT_ROOT, "project-mcp-runtime.json");
const SECRETS_FILE = path.join(EXT_ROOT, "runtime-secrets.json");
const SKILLS_DIR = path.join(EXT_ROOT, "skills");
const PLUGINS_DIR = path.join(EXT_ROOT, "plugins");
const CODEX_CONFIG = path.join(HOME, ".codex", "config.toml");
const CODEX_SKILLS_DIR = path.join(HOME, ".agents", "skills");
const CLAUDE_SKILLS_DIR = path.join(HOME, ".claude", "skills");
const AGY_SKILLS_DIR = path.join(HOME, ".gemini", "config", "skills");
const PI_AGENT_DIR = process.env.PI_CODING_AGENT_DIR || path.join(HOME, ".pi", "agent");
const PI_SKILLS_DIR = path.join(PI_AGENT_DIR, "skills");
const PI_MCP_CONFIG_FILE = path.join(PI_AGENT_DIR, "mcp.json");
const PI_MD_FILE = path.join(PI_AGENT_DIR, "AGENTS.md");
const OPENCODE_CONFIG_FILE = path.join(HOME, ".config", "opencode", "opencode.json");
const OMP_AGENT_DIR = path.join(HOME, ".omp", "agent");
const OMP_MCP_CONFIG_FILE = path.join(OMP_AGENT_DIR, "mcp.json");
const AGY_SETTINGS_FILE = path.join(HOME, ".gemini", "antigravity-cli", "settings.json");
const AGY_MCP_CONFIG_FILE = path.join(HOME, ".gemini", "config", "mcp_config.json");
const CLAUDE_MD_FILE = path.join(HOME, ".claude", "CLAUDE.md");
const CODEX_MD_FILE = path.join(HOME, ".codex", "AGENTS.md");
const AGY_MD_FILE = path.join(HOME, ".gemini", "config", "GEMINI.md");
const CLAUDE_AGENTS_DIR = path.join(HOME, ".claude", "agents");
const CODEX_AGENTS_DIR = path.join(HOME, ".codex", "agents");
const SHARED_AGENTS_DIR = path.join(HOME, ".agents", "agents");
const CODEX_HOOKS_FILE = path.join(HOME, ".codex", "hooks.json");
const AGY_HOOKS_FILE = path.join(HOME, ".gemini", "config", "hooks.json");
const CLAUDE_SETTINGS_FILE = path.join(HOME, ".claude", "settings.json");
const MANAGED_HOOKS_STATE_FILE = path.join(EXT_ROOT, "managed-hooks.json");
const MANAGED_CODEX_PROJECTS_FILE = path.join(EXT_ROOT, "managed-codex-projects.json");

const TOML_START = "# >>> galiais-managed-mcp-start >>>";
const TOML_END = "# <<< galiais-managed-mcp-end <<<";
const MD_START = "<!-- >>> galiais-managed-instructions-start >>> -->";
const MD_END = "<!-- <<< galiais-managed-instructions-end <<< -->";
const SAFE_ID = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;

function sanitizeId(raw) {
  const s = String(raw || "").trim().replace(/[^a-zA-Z0-9._-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 60);
  if (!s || !SAFE_ID.test(s)) throw new Error(`无效的扩展标识：${raw}`);
  return s;
}

function tomlKey(id, prefix = "galiais_") {
  return prefix + String(id).replace(/[^a-zA-Z0-9_]/g, "_");
}

function tomlString(v) {
  return JSON.stringify(String(v ?? ""));
}

function normalizeProjectDir(raw) {
  const s = String(raw || "").trim();
  if (!s || !path.isAbsolute(s)) return "";
  return path.resolve(s);
}

function secretHeaderEnvVar(serverId, headerName) {
  const sid = String(serverId || "mcp").replace(/[^a-zA-Z0-9]+/g, "_").replace(/^_+|_+$/g, "").toUpperCase() || "MCP";
  const hk = String(headerName || "HEADER").replace(/[^a-zA-Z0-9]+/g, "_").replace(/^_+|_+$/g, "").toUpperCase() || "HEADER";
  return `GALIAIS_MCP_${sid}_HEADER_${hk}`;
}

async function readJsonSafe(file, fallback) {
  try {
    const raw = await fs.readFile(file, "utf8");
    if (!raw.trim()) return fallback;
    return JSON.parse(raw);
  } catch (err) {
    if (err.code === "ENOENT") return fallback;
    throw err;
  }
}

async function writeJsonAtomic(file, value, mode = 0o600) {
  return await writeAtomic(file, JSON.stringify(value, null, 2) + "\n", mode);
}

async function writeAtomic(file, content, mode = 0o600) {
  try {
    const prev = await fs.readFile(file, "utf8");
    if (prev === content) return false;
  } catch (err) {
    if (err?.code !== "ENOENT") {
      // 读取失败时仍继续原子写入，不阻塞同步
    }
  }
  await fs.mkdir(path.dirname(file), {recursive: true});
  const tmp = `${file}.${randomUUID()}.tmp`;
  try {
    await fs.writeFile(tmp, content, {mode, flag: "wx"});
    await fs.rename(tmp, file);
    return true;
  } finally {
    await fs.rm(tmp, {force: true});
  }
}

/**
 * 读取内置宿主工具通道模式：
 * - "native"（默认）：零内置 stdio MCP 子进程，统一使用原生 `galiais` CLI + Codex dynamicTools + Claude 进程内 SDK 工具；
 * - "compat"：兼容模式，同时向三大引擎投影重构后的 `galiais_plugin_ctl` / `galiais` 内置 MCP。
 */
export async function readBuiltinMcpMode() {
  const envOverride = String(process.env.GALIAIS_BUILTIN_MCP_MODE || "").trim().toLowerCase();
  if (envOverride === "compat" || envOverride === "native") return envOverride;
  const saved = await readJsonSafe(BUILTIN_MCP_MODE_FILE, null).catch(() => null);
  const mode = String(saved?.mode || "").trim().toLowerCase();
  return mode === "compat" ? "compat" : "native";
}

export async function setBuiltinMcpMode(mode) {
  const normalized = String(mode || "").trim().toLowerCase() === "compat" ? "compat" : "native";
  await writeJsonAtomic(BUILTIN_MCP_MODE_FILE, {mode: normalized, updatedAt: Date.now()}, 0o600);
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const stats = await syncExtensions({registry, secrets});
  return {mode: normalized, ...stats};
}

function canonicalTargetId(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  return id === "opencode" ? "opencode2" : id;
}

function matchesTarget(targets, agentId) {
  if (!Array.isArray(targets) || targets.length === 0) return true;
  const id = canonicalTargetId(agentId);
  return targets.some(target => canonicalTargetId(target) === "all" || canonicalTargetId(target) === id);
}

function expandHomePath(value) {
  const raw = String(value || "").trim();
  if (!raw) return "";
  if (raw === "~") return HOME;
  if (raw.startsWith("~/")) return path.join(HOME, raw.slice(2));
  return path.isAbsolute(raw) ? raw : path.resolve(HOME, raw);
}

function piAgentDirectory(explicitDir = "") {
  const raw = explicitDir || process.env.PI_CODING_AGENT_DIR || "";
  return expandHomePath(raw) || path.join(HOME, ".pi", "agent");
}

/** OMP agent directory: named profiles relocate first, then PI_CONFIG_DIR / PI_CODING_AGENT_DIR. */
function ompAgentDirectory(env) {
  const effective = env || {};
  const configRoot = expandHomePath(effective.PI_CONFIG_DIR || process.env.PI_CONFIG_DIR || "") || path.join(HOME, ".omp");
  const profile = String(effective.OMP_PROFILE ?? process.env.OMP_PROFILE ?? effective.PI_PROFILE ?? process.env.PI_PROFILE ?? "").trim();
  if (profile && profile !== "default") return path.join(configRoot, "profiles", profile, "agent");
  const relocated = expandHomePath(effective.PI_CODING_AGENT_DIR || process.env.PI_CODING_AGENT_DIR || "");
  return relocated || path.join(configRoot, "agent");
}

/** OpenCode configuration root honors XDG_CONFIG_HOME, matching the CLI config resolver. */
function openCodeConfigDirectory(env) {
  const effective = env || {};
  const configHome = expandHomePath(effective.XDG_CONFIG_HOME || process.env.XDG_CONFIG_HOME || "") || path.join(HOME, ".config");
  return path.join(configHome, "opencode");
}

function matchesScope(scope, cwd) {
  if (!scope || scope === "global") return true;
  if (!cwd) return false;
  const prefix = scope.startsWith("project:") ? scope.slice("project:".length) : scope;
  const normPrefix = prefix.replace(/\/+$/, "");
  const normCwd = cwd.replace(/\/+$/, "");
  return normCwd === normPrefix || normCwd.startsWith(normPrefix + "/");
}

export function parseSkillFrontmatter(rawText, fallbackName = "skill") {
  const text = String(rawText || "").replace(/\r\n/g, "\n");
  const m = /^---\n([\s\S]*?)\n---\n?([\s\S]*)$/.exec(text);
  let name = fallbackName;
  let description = "";
  let body = text;
  if (m) {
    const fm = m[1];
    body = m[2].trim();
    for (const line of fm.split("\n")) {
      const idx = line.indexOf(":");
      if (idx <= 0) continue;
      const k = line.slice(0, idx).trim().toLowerCase();
      const v = line.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
      if (k === "name" && v) name = v;
      if (k === "description" && v) description = v;
    }
  }
  return {name, description, body, raw: text};
}

function buildSkillMarkdown(name, description, body) {
  const cleanName = String(name || "").trim().replace(/[\r\n]/g, " ");
  const cleanDesc = String(description || "").trim().replace(/[\r\n]/g, " ");
  const cleanBody = String(body || "").replace(/\r\n/g, "\n").trim();
  return `---\nname: ${cleanName}\ndescription: ${cleanDesc}\n---\n\n${cleanBody}\n`;
}

async function resolveEffectiveServers(registry, secrets, agentId, cwd) {
  const network = await readDownloadNetwork();
  const userEnv = await loadEffectiveUserEnv(cwd);
  const secretMap = secrets || {};
  const enabledPluginIds = new Set(
    (registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id),
  );
  const allServers = Array.isArray(registry.mcpServers) ? registry.mcpServers : [];
  const out = [];
  for (const srv of allServers) {
    if (!srv || srv.enabled === false) continue;
    if (srv.pluginId && !enabledPluginIds.has(srv.pluginId)) continue;
    if (!matchesTarget(srv.targets, agentId)) continue;
    if (!matchesScope(srv.scope, cwd)) continue;

    const srvSecrets = secretMap[srv.id] || (srv.pluginId ? secretMap[`plugin:${srv.pluginId}`] : null) || {};
    // 最小权限隔离：仅向第三方 MCP 透传基础路径与代理配置，不再把用户全部 EnvHub 变量/密钥广播给第三方进程
    const safeUserBase = {};
    if (userEnv.PATH) safeUserBase.PATH = userEnv.PATH;
    if (userEnv.LANG) safeUserBase.LANG = userEnv.LANG;
    if (userEnv.LC_ALL) safeUserBase.LC_ALL = userEnv.LC_ALL;
    const env = {
      ...safeUserBase,
      ...downloadEnvironment(network, {...process.env, ...safeUserBase}),
      ...(srv.env || {}),
    };
    const secretEnvNames = [];
    const secretEnvSeen = new Set();
    const secretValues = [];
    const addSecretEnv = (rawKey, rawVal) => {
      const k = String(rawKey || "").trim();
      if (!k) return;
      if (!secretEnvSeen.has(k)) { secretEnvSeen.add(k); secretEnvNames.push(k); }
      if (rawVal !== undefined && rawVal !== null && String(rawVal).length > 0) {
        const s = String(rawVal);
        env[k] = s;
        secretValues.push(s);
      }
    };
    for (const k of (srv.secretEnvKeys || [])) {
      addSecretEnv(k, srvSecrets[k] ?? secretMap[k] ?? userEnv[k]);
    }
    if (srv.secretEnv && typeof srv.secretEnv === "object" && !Array.isArray(srv.secretEnv)) {
      for (const [k, v] of Object.entries(srv.secretEnv)) {
        addSecretEnv(k, v ?? srvSecrets[k] ?? secretMap[k] ?? userEnv[k]);
      }
    }
    const headers = {...(srv.headers || {})};
    const secretHeaderNames = [];
    const secretHeaderSeen = new Set();
    const addSecretHeader = (rawKey, rawVal) => {
      const k = String(rawKey || "").trim();
      if (!k) return;
      const lower = k.toLowerCase();
      if (!secretHeaderSeen.has(lower)) { secretHeaderSeen.add(lower); secretHeaderNames.push(k); }
      if (rawVal !== undefined && rawVal !== null && String(rawVal).length > 0) {
        const s = String(rawVal);
        headers[k] = s;
        secretValues.push(s);
      }
    };
    for (const k of (srv.secretHeaderKeys || [])) {
      addSecretHeader(k, srvSecrets[k] ?? secretMap[k]);
    }
    if (srv.secretHeaders && typeof srv.secretHeaders === "object" && !Array.isArray(srv.secretHeaders)) {
      for (const [k, v] of Object.entries(srv.secretHeaders)) {
        addSecretHeader(k, v ?? srvSecrets[k] ?? secretMap[k]);
      }
    }
    out.push({
      ...srv,
      resolvedEnv: env,
      resolvedHeaders: headers,
      secretEnvNames,
      secretHeaderNames,
      secretValues,
    });
  }
  // 默认 native 模式下不再向三大引擎注入 50 工具常驻 stdio MCP 子进程（统一走原生 `galiais` CLI / Claude SDK 进程内直调）；
  // 仅当用户显式开启 compat 兼容模式时才注入 `galiais_plugin_ctl`。
  const builtinMode = await readBuiltinMcpMode();
  const hasPluginMcp = await fs.stat(PLUGIN_MCP_SCRIPT).then(s => s.isFile()).catch(() => false);
  if (builtinMode === "compat" && hasPluginMcp && !out.some(s => s.id === "plugin_ctl")) {
    out.push({
      id: "plugin_ctl",
      name: "PurrCat 插件管理",
      transport: "stdio",
      command: process.execPath,
      args: [PLUGIN_MCP_SCRIPT],
      scope: "global",
      targets: ["all"],
      enabled: true,
      timeoutSec: 900,
      startupTimeoutSec: 30,
      resolvedEnv: {HOME},
      resolvedHeaders: {},
    });
  }
  return out;
}

/** 为 Claude Code SDK query({ mcpServers }) 读取当前生效的统一 MCP 服务器映射。 */
export async function loadMcpServersForClaude(cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, "claude", cwd);
  const needsPool = list.some(srv => srv.command && (srv.poolable === true || process.env.GALIAIS_MCP_POOL_ALL === "1"));
  if (needsPool && !process.env.GALIAIS_MCP_POOL_SOCK) {
    try { await ensureMcpPoolGatewayDaemon({homeDir: HOME}); } catch {}
  }
  const result = {};
  for (const srv of list) {
    const key = tomlKey(srv.id);
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      result[key] = {
        type: srv.transport === "sse" ? "sse" : "http",
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders).length ? {headers: srv.resolvedHeaders} : {}),
      };
    } else if (srv.command) {
      const poolSock = (srv.poolable === true || process.env.GALIAIS_MCP_POOL_ALL === "1") ? String(process.env.GALIAIS_MCP_POOL_SOCK || "").trim() : "";
      if (poolSock) {
        const spec = {serverName: key, command: srv.command, args: Array.isArray(srv.args) ? srv.args.map(String) : [], env: srv.resolvedEnv || {}, workDir: cwd || ""};
        result[key] = {type: "stdio", command: process.execPath, args: [MCP_POOL_STUB_SCRIPT], env: {GALIAIS_MCP_POOL_SOCKET: poolSock, GALIAIS_MCP_SPEC_JSON: JSON.stringify(spec)}};
      } else {
        result[key] = {type: "stdio", command: srv.command, args: Array.isArray(srv.args) ? srv.args.map(String) : [], ...(Object.keys(srv.resolvedEnv).length ? {env: srv.resolvedEnv} : {})};
      }
    }
  }
  return result;
}

/** 为外部 ACP Agent session/new & loadSession 读取当前生效的统一 MCP 服务器数组。 */
export async function loadMcpServersForAcp(agentId, cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, agentId, cwd);
  const needsPool = list.some(srv => srv.command && (srv.poolable === true || process.env.GALIAIS_MCP_POOL_ALL === "1"));
  if (needsPool && !process.env.GALIAIS_MCP_POOL_SOCK) {
    try { await ensureMcpPoolGatewayDaemon({homeDir: HOME}); } catch {}
  }
  const result = [];
  for (const srv of list) {
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      result.push({
        name: tomlKey(srv.id),
        type: srv.transport,
        url: srv.url,
        headers: Object.entries(srv.resolvedHeaders).map(([name, value]) => ({name, value: String(value)})),
      });
    } else if (srv.command) {
      const srvName = tomlKey(srv.id);
      const poolSock = (srv.poolable === true || process.env.GALIAIS_MCP_POOL_ALL === "1") ? String(process.env.GALIAIS_MCP_POOL_SOCK || "").trim() : "";
      if (poolSock) {
        const spec = {serverName: srvName, command: srv.command, args: Array.isArray(srv.args) ? srv.args.map(String) : [], env: srv.resolvedEnv || {}, workDir: cwd || ""};
        result.push({name: srvName, command: process.execPath, args: [MCP_POOL_STUB_SCRIPT], env: [{name: "GALIAIS_MCP_POOL_SOCKET", value: poolSock}, {name: "GALIAIS_MCP_SPEC_JSON", value: JSON.stringify(spec)}]});
      } else {
        result.push({name: srvName, command: srv.command, args: Array.isArray(srv.args) ? srv.args.map(String) : [], env: Object.entries(srv.resolvedEnv).map(([name, value]) => ({name, value: String(value)}))});
      }
    }
  }
  return result;
}

/** 为 Codex 进程启动提供项目级 MCP 秘密环境变量运行时注入映射，避免将明文秘密落盘到工作区 .codex/config.toml。 */
export async function loadMcpSecretEnvForCodex(cwd) {
  const normCwd = normalizeProjectDir(cwd);
  if (!normCwd) return {};
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, "codex", normCwd);
  const injected = {};
  for (const srv of list) {
    if (!srv.scope || srv.scope === "global") continue;
    for (const k of (srv.secretEnvNames || [])) {
      if (Object.prototype.hasOwnProperty.call(srv.resolvedEnv, k)) {
        injected[k] = String(srv.resolvedEnv[k]);
      }
    }
    for (const hk of (srv.secretHeaderNames || [])) {
      const matchedKey = Object.keys(srv.resolvedHeaders).find(x => x.toLowerCase() === hk.toLowerCase());
      if (matchedKey && srv.resolvedHeaders[matchedKey]) {
        injected[secretHeaderEnvVar(srv.id, hk)] = String(srv.resolvedHeaders[matchedKey]);
      }
    }
  }
  return injected;
}

// Codex starts this adapter with only the managed server ID. Resolve the command,
// URL and credentials together from the private registry on each process launch.
async function runProjectMcp(id) {
  const cwd = process.cwd();
  const projects = await readJsonSafe(PROJECT_MCP_FILE, {});
  const server = projects[cwd]?.find(s => s.id === id);
  if (!server) throw new Error("Project MCP server is no longer enabled");
  if (server.transport === "http" || server.transport === "sse") {
    await bridgeProjectHttpMcp(server);
    return;
  }
  const child = spawn(server.command, server.args || [], {
    cwd, stdio: "inherit", env: {...process.env, ...server.resolvedEnv},
  });
  const terminate = () => child.kill("SIGTERM");
  process.once("SIGTERM", terminate);
  process.once("SIGINT", terminate);
  try {
    process.exitCode = await new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("exit", code => resolve(code ?? 1));
    });
  } finally {
    process.off("SIGTERM", terminate);
    process.off("SIGINT", terminate);
  }
}

// Streamable HTTP uses one POST per JSON-RPC message. Keep session and version
// headers in the adapter, including for the optional server-initiated GET stream.
async function bridgeProjectHttpMcp(server) {
  const abort = new AbortController();
  const headers = new Headers(server.resolvedHeaders);
  headers.set("Accept", "application/json, text/event-stream");
  headers.set("Content-Type", "application/json");
  let initializeId;
  const emit = packet => {
    if (packet.id === initializeId && packet.result?.protocolVersion) {
      headers.set("MCP-Protocol-Version", packet.result.protocolVersion);
    }
    process.stdout.write(JSON.stringify(packet) + "\n");
  };
  const request = (method, body) => fetch(server.url, {
    method, headers, body, redirect: "error", signal: abort.signal,
  });
  async function forward(response) {
    if (!response.ok) throw new Error("MCP HTTP " + response.status);
    if (!response.body || response.status === 202) {
      await response.body?.cancel();
      return;
    }
    if (!response.headers.get("content-type")?.includes("text/event-stream")) {
      emit(await response.json());
      return;
    }
    let data = [];
    for await (const line of createInterface({input: Readable.fromWeb(response.body), crlfDelay: Infinity})) {
      if (line.startsWith("data:")) data.push(line.slice(5).trimStart());
      if (!line && data.length) {
        emit(JSON.parse(data.join("\n")));
        data = [];
      }
    }
  }
  async function post(packet) {
    try {
      const response = await request("POST", JSON.stringify(packet));
      if (packet.method === "initialize" && response.ok) {
        const session = response.headers.get("mcp-session-id");
        if (session) headers.set("Mcp-Session-Id", session);
      }
      await forward(response);
      if (packet.method === "notifications/initialized") {
        request("GET").then(forward).catch(() => {}); // GET is optional.
      }
    } catch {
      if (packet.method && packet.id != null && !abort.signal.aborted) {
        emit({jsonrpc: "2.0", id: packet.id, error: {code: -32000, message: "MCP HTTP request failed"}});
      }
    }
  }
  const input = createInterface({input: process.stdin, crlfDelay: Infinity});
  try {
    for await (const line of input) {
      if (!line.trim()) continue;
      const packet = JSON.parse(line);
      if (packet.method === "initialize") {
        initializeId = packet.id;
        await post(packet);
      } else {
        void post(packet);
      }
    }
  } finally {
    abort.abort();
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === "--project-mcp") {
  await runProjectMcp(process.argv[3]);
}

async function writeCodexTomlServers(configPath, servers, {createIfEmpty = false, projectWorkspace = false} = {}) {
  const lines = [];
  for (const srv of servers) {
    const key = tomlKey(srv.id);
    const secretHeaderLowerSet = new Set((Array.isArray(srv.secretHeaderNames) ? srv.secretHeaderNames : []).map(h => h.toLowerCase()));
    const secretValueSet = new Set((Array.isArray(srv.secretValues) ? srv.secretValues : []).filter(Boolean));
    lines.push(`[mcp_servers.${key}]`);
    if (projectWorkspace && (srv.command || srv.secretEnvNames?.length || secretHeaderLowerSet.size)) {
      lines.push(`command = ${tomlString(process.execPath)}`);
      lines.push(`args = [${[fileURLToPath(import.meta.url), "--project-mcp", srv.id].map(tomlString).join(", ")}]`);
      lines.push(`cwd = ${tomlString(normalizeProjectDir(srv.scope.slice("project:".length)))}`);
    } else if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      lines.push(`url = ${tomlString(srv.url)}`);
      const publicHeaders = [];
      for (const [k, v] of Object.entries(srv.resolvedHeaders || {})) {
        if (projectWorkspace && (secretHeaderLowerSet.has(k.toLowerCase()) || secretValueSet.has(String(v)))) continue;
        publicHeaders.push([k, v]);
      }
      if (publicHeaders.length > 0) {
        const pairs = publicHeaders.map(([k, v]) => `${tomlString(k)} = ${tomlString(v)}`).join(", ");
        lines.push(`http_headers = { ${pairs} }`);
      }
    } else if (srv.command) {
      lines.push(`command = ${tomlString(srv.command)}`);
      const args = Array.isArray(srv.args) ? srv.args.map(tomlString).join(", ") : "";
      lines.push(`args = [${args}]`);
      const publicEnv = Object.entries(srv.resolvedEnv || {});
      if (publicEnv.length > 0) {
        const pairs = publicEnv.map(([k, v]) => `${tomlString(k)} = ${tomlString(v)}`).join(", ");
        lines.push(`env = { ${pairs} }`);
      }
    }
    const toolTimeout = Math.max(30, Math.min(7200, Math.round(Number(srv.timeoutSec) || 600)));
    const startupTimeout = Math.max(10, Math.min(180, Math.round(Number(srv.startupTimeoutSec) || 30)));
    lines.push(`tool_timeout_sec = ${toolTimeout}`);
    lines.push(`startup_timeout_sec = ${startupTimeout}`);
    lines.push("");
  }
  const managedBlock = lines.length > 0 ? `${TOML_START}\n${lines.join("\n").trimEnd()}\n${TOML_END}\n` : "";
  let existing = "";
  let existed = true;
  try {
    existing = await fs.readFile(configPath, "utf8");
  } catch (err) {
    if (err.code !== "ENOENT") throw err;
    existed = false;
  }
  if (!createIfEmpty && !managedBlock && !existed) return {count: 0, changed: false, wroteManaged: false};
  existing = upgradeMarkers(existing, TOML_START, TOML_END);
  const escapedStart = TOML_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const escapedEnd = TOML_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const blockRe = new RegExp("^" + escapedStart + "\\r?\\n[\\s\\S]*?^" + escapedEnd + "(?:\\r?\\n|$)", "gm");
  let replaced = false;
  let next = existing.replace(blockRe, () => {
    if (replaced) return "";
    replaced = true;
    return managedBlock;
  });
  if (!replaced && managedBlock) {
    if (next && !next.endsWith("\n")) next += "\n";
    next += managedBlock;
  }
  if (!createIfEmpty && !managedBlock && !replaced) return {count: 0, changed: false, wroteManaged: false};
  await fs.mkdir(path.dirname(configPath), {recursive: true});
  const changed = await writeAtomic(configPath, next);
  return {count: servers.length, changed, wroteManaged: Boolean(managedBlock)};
}

/** 仅替换 ~/.codex/config.toml（及项目级 .codex/config.toml）中 PurrCat 托管标记段，完整保留用户手写配置。 */
async function syncCodexConfigToml(registry, secrets, previousRegistry = {}) {
  const globalServers = (await resolveEffectiveServers(registry, secrets, "codex", null))
    .filter(srv => !srv.scope || srv.scope === "global");
  const globalRes = await writeCodexTomlServers(CODEX_CONFIG, globalServers, {createIfEmpty: true, projectWorkspace: false});

  const prevState = await readJsonSafe(MANAGED_CODEX_PROJECTS_FILE, {projects: []});
  const prevProjectDirs = new Set(
    (Array.isArray(prevState?.projects) ? prevState.projects : [])
      .map(normalizeProjectDir)
      .filter(Boolean),
  );
  const projectDir = server => typeof server?.scope === "string" && server.scope.startsWith("project:")
    ? normalizeProjectDir(server.scope.slice("project:".length)) : "";
  const currentProjectDirs = new Set((registry.mcpServers || []).map(projectDir).filter(Boolean));
  const previousProjectDirs = (previousRegistry.mcpServers || []).map(projectDir).filter(Boolean);
  const allProjectDirs = new Set([...prevProjectDirs, ...previousProjectDirs, ...currentProjectDirs]);
  // Journal before touching any project so an interrupted sync can retry cleanup.
  await writeJsonAtomic(MANAGED_CODEX_PROJECTS_FILE, {projects: [...allProjectDirs].sort()});
  // Publish each command/URL together with its own credentials in one generation.
  const projectServersByDir = new Map();
  for (const dir of currentProjectDirs) {
    const servers = (await resolveEffectiveServers(registry, secrets, "codex", dir))
      .filter(s => projectDir(s) === dir);
    projectServersByDir.set(dir, servers);
  }
  await writeJsonAtomic(PROJECT_MCP_FILE, Object.fromEntries([...projectServersByDir].map(([dir, servers]) => [
    dir, servers.map(({id, command, args, url, transport, resolvedHeaders, resolvedEnv}) =>
      ({id, command, args, url, transport, resolvedHeaders, resolvedEnv})),
  ])));
  const nextManagedProjects = new Set();
  let syncError;

  let totalCount = globalRes.count;
  let anyChanged = globalRes.changed;
  for (const dir of allProjectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) { nextManagedProjects.add(dir); continue; }
    const projectServers = projectServersByDir.get(dir) || [];
    try {
      const res = await writeCodexTomlServers(
        path.join(dir, ".codex", "config.toml"),
        projectServers,
        {createIfEmpty: false, projectWorkspace: true},
      );
      totalCount += res.count;
      anyChanged = anyChanged || res.changed;
      if (res.wroteManaged) nextManagedProjects.add(dir);
    } catch (err) {
      syncError = err;
      // 若清理或写入暂失败，保留该目录记录以便下次同步重试
      nextManagedProjects.add(dir);
    }
  }
  await writeJsonAtomic(MANAGED_CODEX_PROJECTS_FILE, {projects: [...nextManagedProjects].sort()}, 0o600);
  if (syncError) throw syncError;
  return {count: totalCount, changed: anyChanged};
}

async function syncSkillSymlinkDir(targetDir, entries) {
  await fs.mkdir(targetDir, {recursive: true});
  const desired = new Map();
  for (const e of entries) desired.set(`galiais-${e.safeId}`, e.dirPath);
  const existing = await fs.readdir(targetDir).catch(() => []);
  for (const name of existing) {
    const previous = name.startsWith(legacyName + "-");
    if (!previous && !name.startsWith("galiais-")) continue;
    const full = path.join(targetDir, name);
    const st = await fs.lstat(full).catch(() => null);
    if (!st || !st.isSymbolicLink()) continue;
    const destination = path.resolve(targetDir, await fs.readlink(full));
    if (![SKILLS_DIR, PLUGINS_DIR, BUILTIN_SKILLS_DIR].some(dir => destination.startsWith(dir + path.sep))) continue;
    const expected = desired.get(name);
    if (!expected) {
      await fs.unlink(full).catch(() => {});
    } else {
      const linkTarget = await fs.readlink(full).catch(() => "");
      if (linkTarget !== expected) {
        await fs.unlink(full).catch(() => {});
      } else {
        desired.delete(name);
      }
    }
  }
  for (const [name, srcDir] of desired) {
    const ok = await fs.stat(path.join(srcDir, "SKILL.md")).then(s => s.isFile()).catch(() => false);
    if (!ok) continue;
    await fs.symlink(srcDir, path.join(targetDir, name)).catch(() => {});
  }
}

let agyMcpUpdate = Promise.resolve();
function updateAgyMcpServers(edit) {
  const update = agyMcpUpdate.then(async () => {
    const config = await readJsonSafe(AGY_MCP_CONFIG_FILE, {});
    if (!config || typeof config !== "object" || Array.isArray(config) ||
        (config.mcpServers !== undefined && (!config.mcpServers || typeof config.mcpServers !== "object" || Array.isArray(config.mcpServers)))) {
      throw new Error("Antigravity MCP 配置格式无效");
    }
    const servers = {...config.mcpServers};
    if (edit(servers) !== false) await writeJsonAtomic(AGY_MCP_CONFIG_FILE, {...config, mcpServers:servers}, 0o600);
  });
  agyMcpUpdate = update.catch(() => {});
  return update;
}

export async function ensureAgyDelegateServer(command, script) {
  const mode = await readBuiltinMcpMode();
  await updateAgyMcpServers(servers => {
    // 原生模式下彻底清理历史冗余的 galiais-delegation 条目（避免 ACP 会话多起 0 工具的僵尸 Node 进程）
    const migrated = removeDelegateServer(servers, legacyName + "-delegation");
    if (mode !== "compat") return removeDelegateServer(servers, "galiais-delegation") || migrated;
    const entry = servers["galiais-delegation"];
    if (entry?.command === command && entry.args?.length === 1 && entry.args[0] === script) return migrated;
    if (entry) throw new Error("Antigravity MCP 名称 galiais-delegation 已被占用");
    servers["galiais-delegation"] = {command, args:[script]};
  });
}

// Only retire entries matching a registered global server or our bundled script.
// A native server can use either namespace without belonging to this registry.
function pruneProjectedServers(config, target, records, previous, legacyOnly = false) {
  let changed = false;
  const remove = key => { delete config[key]; changed = true; };
  const prefixes = legacyOnly ? [legacyName + "_"] : [legacyName + "_", "galiais_"];
  for (const prefix of prefixes) {
    const builtin = prefix + "plugin_ctl";
    if (config[builtin]?.args?.[0] === PLUGIN_MCP_SCRIPT) remove(builtin);
  }
  for (const list of [previous?.mcpServers, records]) {
    if (!Array.isArray(list)) continue;
    for (const srv of list) {
      if (!srv?.id || !matchesTarget(srv.targets, target) || !matchesScope(srv.scope, null)) continue;
      for (const prefix of prefixes) {
        const key = tomlKey(srv.id, prefix);
        const item = config[key];
        if (!item) continue;
        if (srv.url && (item.serverUrl || item.url) === srv.url) remove(key);
        else if (srv.command && item.command === srv.command &&
            JSON.stringify(item.args ?? []) === JSON.stringify(srv.args ?? [])) remove(key);
      }
    }
  }
  return changed;
}

function removeDelegateServer(servers, name) {
  const args = servers[name]?.args;
  if (args?.length !== 1 || typeof args[0] !== "string" || path.basename(args[0]) !== "delegate-mcp.mjs") return false;
  return delete servers[name];
}

async function syncAntigravityMcpConfig(registry, secrets, previous) {
  const servers = await resolveEffectiveServers(registry, secrets, "antigravity", null);
  // 早期版本曾把托管 MCP 误写到 settings.json。只迁移能确认来源的旧条目。
  const oldSettings = await readJsonSafe(AGY_SETTINGS_FILE, null);
  if (oldSettings?.mcpServers && typeof oldSettings.mcpServers === "object") {
    const cleaned = {...oldSettings.mcpServers};
    if (pruneProjectedServers(cleaned, "antigravity", servers, previous, true)) {
      const nextOld = {...oldSettings};
      if (Object.keys(cleaned).length) nextOld.mcpServers = cleaned;
      else delete nextOld.mcpServers;
      await writeJsonAtomic(AGY_SETTINGS_FILE, nextOld, 0o600).catch(() => {});
    }
  }
  // Antigravity CLI 官方 MCP 配置文件为 ~/.gemini/config/mcp_config.json
  const mcpServers = {};
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if (srv.transport === "http" && srv.url) {
      mcpServers[key] = {
        serverUrl: srv.url,
        ...(Object.keys(srv.resolvedHeaders).length ? {headers: srv.resolvedHeaders} : {}),
      };
      count++;
    } else if (srv.command) {
      mcpServers[key] = {
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args.map(String) : [],
        ...(Object.keys(srv.resolvedEnv).length ? {env: srv.resolvedEnv} : {}),
      };
      count++;
    }
  }
  const builtinMode = await readBuiltinMcpMode();
  await updateAgyMcpServers(current => {
    pruneProjectedServers(current, "antigravity", servers, previous);
    if (builtinMode !== "compat") removeDelegateServer(current, "galiais-delegation");
    removeDelegateServer(current, legacyName + "-delegation");
    for (const [key, entry] of Object.entries(mcpServers)) {
      if (Object.hasOwn(current, key)) count--;
      else current[key] = entry;
    }
  });
  return count;
}

/** 同步托管 MCP 服务器到 Pi 的 ~/.pi/agent/mcp.json（完整保留用户自定义条目）。 */
async function syncPiMcpConfig(registry, secrets, previous) {
  const servers = await resolveEffectiveServers(registry, secrets, "pi", null);
  const existing = await readJsonSafe(PI_MCP_CONFIG_FILE, {});
  const current = existing?.mcpServers && typeof existing.mcpServers === "object" && !Array.isArray(existing.mcpServers)
    ? {...existing.mcpServers}
    : {};
  let touched = pruneProjectedServers(current, "pi", servers, previous);
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if (Object.hasOwn(current, key)) continue;
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      current[key] = {
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders || {}).length ? {headers: srv.resolvedHeaders} : {}),
        exposure: "direct",
      };
      count++;
      touched = true;
    } else if (srv.command) {
      current[key] = {
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args : [],
        ...(Object.keys(srv.resolvedEnv || {}).length ? {env: srv.resolvedEnv} : {}),
        exposure: "direct",
      };
      count++;
      touched = true;
    }
  }
  if (touched || count > 0) {
    await writeJsonAtomic(PI_MCP_CONFIG_FILE, {...existing, mcpServers: current}, 0o600);
  }
  return count;
}

/** 同步托管 MCP 服务器到 OpenCode 的 ~/.config/opencode/opencode.json（保留用户自定义条目，使 /tui 与 ACP 共享托管 MCP）。 */
async function syncOpenCodeMcpConfig(registry, secrets, previous) {
  const servers = await resolveEffectiveServers(registry, secrets, "opencode2", null);
  const existing = await readJsonSafe(OPENCODE_CONFIG_FILE, {});
  const mcpRoot = existing?.mcp && typeof existing.mcp === "object" && !Array.isArray(existing.mcp) ? {...existing.mcp} : {};
  const current = mcpRoot?.servers && typeof mcpRoot.servers === "object" && !Array.isArray(mcpRoot.servers) ? {...mcpRoot.servers} : {};
  let touched = pruneProjectedServers(current, "opencode2", servers, previous);
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if (Object.hasOwn(current, key)) continue;
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      current[key] = {
        type: "remote",
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders || {}).length ? {headers: srv.resolvedHeaders} : {}),
        codemode: false,
      };
      count++;
      touched = true;
    } else if (srv.command) {
      current[key] = {
        type: "local",
        command: [srv.command, ...(Array.isArray(srv.args) ? srv.args.map(String) : [])],
        ...(Object.keys(srv.resolvedEnv || {}).length ? {environment: srv.resolvedEnv} : {}),
        codemode: false,
      };
      count++;
      touched = true;
    }
  }
  if (touched || count > 0) {
    mcpRoot.servers = current;
    await writeJsonAtomic(OPENCODE_CONFIG_FILE, {...existing, mcp: mcpRoot}, 0o600);
  }
  return count;
}

/** 同步托管 MCP 服务器到 OMP 的 ~/.omp/agent/mcp.json（保留用户自定义条目）。 */
async function syncOmpMcpConfig(registry, secrets, previous) {
  const servers = await resolveEffectiveServers(registry, secrets, "omp", null);
  const existing = await readJsonSafe(OMP_MCP_CONFIG_FILE, {});
  const current = existing?.mcpServers && typeof existing.mcpServers === "object" && !Array.isArray(existing.mcpServers)
    ? {...existing.mcpServers}
    : {};
  let touched = pruneProjectedServers(current, "omp", servers, previous);
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if (Object.hasOwn(current, key)) continue;
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      current[key] = {
        type: srv.transport,
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders || {}).length ? {headers: srv.resolvedHeaders} : {}),
      };
      count++;
      touched = true;
    } else if (srv.command) {
      current[key] = {
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args : [],
        ...(Object.keys(srv.resolvedEnv || {}).length ? {env: srv.resolvedEnv} : {}),
      };
      count++;
      touched = true;
    }
  }
  if (touched || count > 0) {
    await writeJsonAtomic(OMP_MCP_CONFIG_FILE, {...existing, mcpServers: current}, 0o600);
  }
  return count;
}

async function syncMarkdownInstructions(filePath, items) {
  let existing = "";
  try { existing = await fs.readFile(filePath, "utf8"); }
  catch (err) { if (err.code !== "ENOENT") throw err; }
  existing = upgradeMarkers(existing, MD_START, MD_END);
  const blockRe = new RegExp(`${MD_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${MD_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\r?\\n?`, "g");
  const stripped = existing.replace(blockRe, "").trimEnd();
  if (!items.length) {
    if (existing !== stripped && (stripped || existing.includes(MD_START))) {
      await writeAtomic(filePath, stripped ? `${stripped}\n` : "", 0o644);
    }
    return 0;
  }
  const sections = items.map(it => `## ${String(it.title || it.id).trim()}\n\n${String(it.content || "").trim()}`).join("\n\n");
  const managedBlock = `${MD_START}\n${sections}\n${MD_END}\n`;
  const next = stripped ? `${stripped}\n\n${managedBlock}` : managedBlock;
  await writeAtomic(filePath, next, 0o644);
  return items.length;
}

async function syncAllInstructions(registry) {
  const all = (registry.instructions || [])
    .filter(i => i && i.enabled !== false && String(i.content || "").trim())
    .sort((a, b) => (Number(a.priority) || 0) - (Number(b.priority) || 0));
  const env = await loadEffectiveUserEnv().catch(() => ({}));
  const piDir = piAgentDirectory(env.PI_CODING_AGENT_DIR || process.env.PI_CODING_AGENT_DIR || "");
  const ompDir = ompAgentDirectory(env);
  const openCodeDir = openCodeConfigDirectory(env);
  const globalFiles = [
    {key: "claudeInstructions", file: CLAUDE_MD_FILE, agents: ["claude"]},
    {key: "codexInstructions", file: CODEX_MD_FILE, agents: ["codex"]},
    {key: "antigravityInstructions", file: AGY_MD_FILE, agents: ["antigravity"]},
    {key: "openCodeInstructions", file: path.join(openCodeDir, "AGENTS.md"), agents: ["opencode2"]},
    {key: "piInstructions", file: path.join(piDir, "AGENTS.md"), agents: ["pi"]},
    {key: "ompInstructions", file: path.join(ompDir, "AGENTS.md"), agents: ["omp"]},
  ];
  const globalItems = [...all.filter(i => !i.scope || i.scope === "global"), ...getStandingLessonsInstructionItems(HOME)];
  const stats = {};
  for (const target of globalFiles) {
    const items = globalItems.filter(i => target.agents.some(agent => matchesTarget(i.targets, agent)));
    stats[target.key] = await syncMarkdownInstructions(target.file, items);
  }
  // 同步项目级作用域指令：AGENTS.md 由 Codex / OpenCode / Pi 共享，OMP 使用原生 .omp/AGENTS.md。
  const projectDirs = new Set(
    (registry.instructions || [])
      .map(i => (typeof i?.scope === "string" && i.scope.startsWith("project:")) ? i.scope.slice("project:".length).trim() : "")
      .filter(p => path.isAbsolute(p)),
  );
  for (const dir of projectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) continue;
    const pItems = all.filter(i => i.scope === `project:${dir}`);
    const projectFiles = [
      {key: "claudeProjectInstructions", file: path.join(dir, "CLAUDE.md"), agents: ["claude"]},
      {key: "sharedProjectInstructions", file: path.join(dir, "AGENTS.md"), agents: ["codex", "opencode2", "pi"]},
      {key: "antigravityProjectInstructions", file: path.join(dir, "GEMINI.md"), agents: ["antigravity"]},
      {key: "ompProjectInstructions", file: path.join(dir, ".omp", "AGENTS.md"), agents: ["omp"]},
    ];
    for (const target of projectFiles) {
      const items = pItems.filter(i => target.agents.some(agent => matchesTarget(i.targets, agent)));
      stats[target.key] = await syncMarkdownInstructions(target.file, items).catch(() => 0);
    }
  }
  return stats;
}

function subagentMarkdown(ag, safeId) {
  const fmLines = [
    `name: ${String(ag.name || safeId).replace(/[\r\n]/g, " ")}`,
    `description: ${String(ag.description || "").replace(/[\r\n]/g, " ")}`,
  ];
  if (ag.model && String(ag.model).trim()) fmLines.push(`model: ${String(ag.model).trim()}`);
  if (Array.isArray(ag.tools) && ag.tools.length > 0) {
    fmLines.push(`tools: ${ag.tools.map(t => String(t).trim()).filter(Boolean).join(", ")}`);
  }
  if (Array.isArray(ag.disallowedTools) && ag.disallowedTools.length > 0) {
    fmLines.push(`disallowedTools: ${ag.disallowedTools.map(t => String(t).trim()).filter(Boolean).join(", ")}`);
  }
  if (ag.permissionMode && String(ag.permissionMode).trim()) {
    fmLines.push(`permissionMode: ${String(ag.permissionMode).trim()}`);
  }
  if (Number(ag.maxTurns) > 0) {
    fmLines.push(`maxTurns: ${Math.min(200, Math.round(Number(ag.maxTurns)))}`);
  }
  return `---\n${fmLines.join("\n")}\n---\n\n${String(ag.prompt || "").trim()}\n`;
}

function renderOmpSubagent(ag, safeId) {
  const lines = [
    `name: ${String(ag.name || safeId).replace(/[\r\n]/g, " ")}`,
    `description: ${JSON.stringify(String(ag.description || "").replace(/[\r\n]/g, " "))}`,
  ];
  if (ag.model && String(ag.model).trim()) lines.push(`model: ${String(ag.model).trim()}`);
  if (Array.isArray(ag.tools) && ag.tools.length > 0) {
    lines.push(`tools: ${ag.tools.map(t => String(t).trim()).filter(Boolean).join(", ")}`);
  }
  return `---\n${lines.join("\n")}\n---\n\n${String(ag.prompt || "").trim()}\n`;
}

function openCodeActionForTool(tool) {
  const name = String(tool || "").trim().toLowerCase().replace(/[\s_-]+/g, "");
  switch (name) {
    case "read": return "read";
    case "grep": case "search": return "grep";
    case "glob": return "glob";
    case "write": case "edit": case "multiedit": case "patch": case "notebookedit": return "edit";
    case "bash": case "shell": case "exec": return "shell";
    case "webfetch": case "fetch": return "webfetch";
    case "websearch": return "websearch";
    case "skill": return "skill";
    case "task": case "agent": case "subagent": return "subagent";
    default: return "";
  }
}

function renderOpenCodePermissions(ag) {
  const allowed = [...new Set((Array.isArray(ag.tools) ? ag.tools : []).map(openCodeActionForTool).filter(Boolean))];
  const denied = [...new Set((Array.isArray(ag.disallowedTools) ? ag.disallowedTools : []).map(openCodeActionForTool).filter(Boolean))];
  if (allowed.length === 0 && denied.length === 0) return "";
  const rules = [];
  if (allowed.length > 0) rules.push({action: "*", resource: "*", effect: "deny"});
  for (const action of allowed) rules.push({action, resource: "*", effect: "allow"});
  for (const action of denied) rules.push({action, resource: "*", effect: "deny"});
  const lines = ["permissions:"];
  for (const rule of rules) {
    lines.push(`  - action: ${rule.action}`, `    resource: ${JSON.stringify(rule.resource)}`, `    effect: ${rule.effect}`);
  }
  return lines.join("\n");
}

function renderOpenCodeSubagent(ag, safeId) {
  const lines = [
    `name: ${safeId}`,
    `description: ${JSON.stringify(String(ag.description || "").replace(/[\r\n]/g, " "))}`,
    "mode: subagent",
  ];
  const model = String(ag.model || "").trim();
  if (model.includes("/")) lines.push(`model: ${model}`);
  if (Number(ag.maxTurns) > 0) lines.push(`steps: ${Math.min(200, Math.round(Number(ag.maxTurns)))}`);
  const permissions = renderOpenCodePermissions(ag);
  if (permissions) lines.push(permissions);
  return `---\n${lines.join("\n")}\n---\n\n${String(ag.prompt || "").trim()}\n`;
}

function subagentToml(ag, safeId) {
  const lines = [
    `name = ${tomlString(String(ag.name || safeId).replace(/[\r\n]/g, " "))}`,
    `description = ${tomlString(String(ag.description || "").replace(/[\r\n]/g, " "))}`,
  ];
  if (ag.model && String(ag.model).trim()) lines.push(`model = ${tomlString(String(ag.model).trim())}`);
  if (ag.effort && String(ag.effort).trim()) lines.push(`model_reasoning_effort = ${tomlString(String(ag.effort).trim())}`);
  if (ag.sandboxMode && String(ag.sandboxMode).trim()) lines.push(`sandbox_mode = ${tomlString(String(ag.sandboxMode).trim())}`);
  const instructions = String(ag.prompt || "").trim();
  if (instructions) lines.push(`developer_instructions = ${tomlString(instructions)}`);
  return lines.join("\n") + "\n";
}

function subagentFiles(items, target, scope) {
  const files = new Map();
  for (const ag of items) {
    if (!ag || ag.enabled === false || !String(ag.name || "").trim() ||
        (ag.scope || "global") !== scope || !matchesTarget(ag.targets, target)) continue;
    const id = sanitizeId(ag.id || ag.name);
    if (target === "codex") files.set(id + ".toml", subagentToml(ag, id));
    else if (target === "omp") files.set(id + ".md", renderOmpSubagent(ag, id));
    else if (target === "opencode2") files.set(id + ".md", renderOpenCodeSubagent(ag, id));
    else files.set(id + ".md", subagentMarkdown(ag, id));
  }
  return files;
}

// A prefix is not proof of ownership. Only replace or remove an exact managed copy.
async function projectionStatus(file, current, previous) {
  const info = await fs.lstat(file).catch(err => {
    if (err.code !== "ENOENT") throw err;
  });
  if (!info) return "absent";
  if (!info.isFile() || ![current, previous].some(s => s != null && Buffer.byteLength(s) === info.size)) return "private";
  const text = await fs.readFile(file, "utf8");
  if (text === current) return "current";
  return text === previous ? "previous" : "private";
}

async function syncSubagentDir(dir, desired, previous) {
  if (!desired.size && !previous.size) return 0;
  if (desired.size) await fs.mkdir(dir, {recursive:true});
  let count = 0;
  for (const name of new Set([...previous.keys(), ...desired.keys()])) {
    const body = desired.get(name);
    const prior = previous.get(name);
    const file = path.join(dir, "galiais-" + name);
    const status = await projectionStatus(file, body, prior);
    if (body != null) {
      if (status === "private") continue;
      if (status !== "current") await writeAtomic(file, body, 0o644);
      count++;
    } else if (status === "previous") {
      await fs.unlink(file);
    }
    const oldFile = path.join(dir, legacyName + "-" + name);
    const oldStatus = await projectionStatus(oldFile, body, prior);
    if (oldStatus === "current" || oldStatus === "previous") await fs.unlink(oldFile);
  }
  return count;
}

async function syncAllSubagents(registry, previousRegistry) {
  const current = registry.subagents;
  const previous = Array.isArray(previousRegistry?.subagents) ? previousRegistry.subagents : [];
  const env = await loadEffectiveUserEnv().catch(() => ({}));
  const ompDir = ompAgentDirectory(env);
  const openCodeDir = openCodeConfigDirectory(env);
  const sync = (dir, target, scope = "global") => syncSubagentDir(dir,
    subagentFiles(current, target, scope), subagentFiles(previous, target, scope));
  const c1 = await sync(CLAUDE_AGENTS_DIR, "claude");
  const c2 = await sync(CODEX_AGENTS_DIR, "codex");
  const c3 = await sync(SHARED_AGENTS_DIR, "antigravity");
  const c4 = await sync(path.join(openCodeDir, "agents"), "opencode2");
  const c5 = await sync(path.join(ompDir, "agents"), "omp");
  const scopes = new Set([...current, ...previous].map(ag => ag?.scope));
  for (const scope of scopes) {
    if (typeof scope !== "string" || !scope.startsWith("project:")) continue;
    const dir = normalizeProjectDir(scope.slice("project:".length));
    if (!dir || !await fs.stat(dir).then(s => s.isDirectory()).catch(() => false)) continue;
    await sync(path.join(dir, ".claude", "agents"), "claude", scope).catch(() => {});
    await sync(path.join(dir, ".codex", "agents"), "codex", scope).catch(() => {});
    await sync(path.join(dir, ".agents", "agents"), "antigravity", scope).catch(() => {});
    await sync(path.join(dir, ".opencode", "agents"), "opencode2", scope).catch(() => {});
    await sync(path.join(dir, ".omp", "agents"), "omp", scope).catch(() => {});
  }
  return {
    claudeSubagents: c1, codexSubagents: c2, antigravitySubagents: c3,
    openCodeSubagents: c4, ompSubagents: c5,
  };
}

function hookEntryFingerprint(event, entry) {
  const matcher = String(entry?.matcher || "");
  const cmds = Array.isArray(entry?.hooks) ? entry.hooks.map(h => `${h?.type || "command"}:${h?.command || ""}:${h?.timeout || ""}`).join("|") : "";
  return `${event}::${matcher}::${cmds}`;
}

async function syncHooksJsonFile(filePath, items, managedState) {
  const existing = await readJsonSafe(filePath, {});
  const hooksObj = existing?.hooks && typeof existing.hooks === "object" ? {...existing.hooks} : {};
  const prevManaged = new Set(Array.isArray(managedState[filePath]) ? managedState[filePath] : []);
  for (const ev of Object.keys(hooksObj)) {
    if (Array.isArray(hooksObj[ev])) {
      hooksObj[ev] = hooksObj[ev].filter(entry => !entry?._galiaisManaged && !entry?.["_" + legacyName + "Managed"] && !prevManaged.has(hookEntryFingerprint(ev, entry)));
      if (hooksObj[ev].length === 0) delete hooksObj[ev];
    }
  }
  const nextManaged = [];
  for (const h of items) {
    const ev = String(h.event || "PreToolUse").trim();
    if (!Array.isArray(hooksObj[ev])) hooksObj[ev] = [];
    const timeoutSec = Math.max(1, Math.min(300, Number(h.timeoutSec) || 30));
    const rawMatcher = String(h.matcher || "").trim();
    const matcher = (!rawMatcher || rawMatcher === "*") ? "" : rawMatcher;
    const entry = {
      ...(matcher ? {matcher} : {}),
      hooks: [{type: "command", command: String(h.command || ""), timeout: timeoutSec}],
    };
    hooksObj[ev].push(entry);
    nextManaged.push(hookEntryFingerprint(ev, entry));
  }
  managedState[filePath] = nextManaged;
  if (Object.keys(hooksObj).length > 0 || existing?.hooks) {
    await writeJsonAtomic(filePath, {...existing, hooks: hooksObj}, 0o600);
  }
  return items.length;
}

const AGY_GROUPED_HOOK_EVENTS = new Set(["PreToolUse", "PostToolUse"]);
const AGY_FLAT_HOOK_EVENTS = new Set(["SessionStart", "PreInvocation", "PostInvocation", "Stop", "Notification", "PreCompact"]);

async function syncAgyHooksJsonFile(filePath, items) {
  const existing = await readJsonSafe(filePath, {});
  const nextRoot = existing && typeof existing === "object" && !Array.isArray(existing) ? {...existing} : {};
  // Clean legacy invalid Claude-style {"hooks": ...} entries previously written by PurrCat
  if (nextRoot.hooks && typeof nextRoot.hooks === "object") {
    const cleaned = {...nextRoot.hooks};
    for (const ev of Object.keys(cleaned)) {
      if (Array.isArray(cleaned[ev])) {
        cleaned[ev] = cleaned[ev].filter(entry => !entry?._galiaisManaged && !entry?.["_" + legacyName + "Managed"]);
        if (cleaned[ev].length === 0) delete cleaned[ev];
      }
    }
    if (Object.keys(cleaned).length === 0) delete nextRoot.hooks;
    else nextRoot.hooks = cleaned;
  }
  delete nextRoot["galiais-managed"];
  delete nextRoot[legacyName + "-managed"];
  if (items.length > 0) {
    const managed = {enabled: true};
    for (const h of items) {
      const ev = String(h.event || "PreToolUse").trim();
      const timeoutSec = Math.max(1, Math.min(300, Number(h.timeoutSec) || 30));
      const handler = {type: "command", command: String(h.command || ""), timeout: timeoutSec};
      if (AGY_GROUPED_HOOK_EVENTS.has(ev)) {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        const rawMatcher = String(h.matcher || "").trim();
        const matcher = (!rawMatcher || rawMatcher === "*") ? "" : rawMatcher;
        managed[ev].push({...(matcher ? {matcher} : {}), hooks: [handler]});
      } else if (AGY_FLAT_HOOK_EVENTS.has(ev)) {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        managed[ev].push(handler);
      } else {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        managed[ev].push(handler);
      }
    }
    nextRoot["galiais-managed"] = managed;
  }
  if (Object.keys(nextRoot).length > 0 || Object.keys(existing || {}).length > 0) {
    await writeJsonAtomic(filePath, nextRoot, 0o600);
  }
  return items.length;
}

async function syncAllHooks(registry) {
  const all = (registry.hooks || []).filter(h => h && h.enabled !== false && String(h.command || "").trim());
  const globalItems = all.filter(h => !h.scope || h.scope === "global");
  const managedState = await readJsonSafe(MANAGED_HOOKS_STATE_FILE, {});
  const c1 = await syncHooksJsonFile(CODEX_HOOKS_FILE, globalItems.filter(h => matchesTarget(h.targets, "codex")), managedState);
  const c2 = await syncAgyHooksJsonFile(AGY_HOOKS_FILE, globalItems.filter(h => matchesTarget(h.targets, "antigravity")));
  const c3 = await syncHooksJsonFile(CLAUDE_SETTINGS_FILE, globalItems.filter(h => matchesTarget(h.targets, "claude")), managedState);
  const projectDirs = new Set(
    (registry.hooks || [])
      .map(h => (typeof h?.scope === "string" && h.scope.startsWith("project:")) ? h.scope.slice("project:".length).trim() : "")
      .filter(p => path.isAbsolute(p)),
  );
  for (const dir of projectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) continue;
    const pItems = all.filter(h => h.scope === `project:${dir}`);
    await syncHooksJsonFile(path.join(dir, ".codex", "hooks.json"), pItems.filter(h => matchesTarget(h.targets, "codex")), managedState).catch(() => {});
    await syncAgyHooksJsonFile(path.join(dir, ".agents", "hooks.json"), pItems.filter(h => matchesTarget(h.targets, "antigravity"))).catch(() => {});
    await syncHooksJsonFile(path.join(dir, ".claude", "settings.json"), pItems.filter(h => matchesTarget(h.targets, "claude")), managedState).catch(() => {});
  }
  await writeJsonAtomic(MANAGED_HOOKS_STATE_FILE, managedState, 0o600).catch(() => {});
  return {codexHooks: c1, antigravityHooks: c2, claudeHooks: c3};
}

/** 在受控超时与样例 JSON Stdin 下现场试运行单条生命周期钩子（兼容 Claude/Codex 退出码 0/2 与 Antigravity protojson decision）。 */
export async function testHookCommand({event = "PostToolUse", matcher = "*", command = "", cwd = HOME, timeoutSec = 10, sampleInput = null, engine = ""}) {
  const cmd = String(command || "").trim();
  if (!cmd) return {ok: false, exitCode: -1, blocked: false, latencyMs: 0, stdout: "", stderr: "钩子命令为空"};
  const started = Date.now();
  const effectiveCwd = (typeof cwd === "string" && path.isAbsolute(cwd)) ? cwd : HOME;
  const userEnv = await loadEffectiveUserEnv(effectiveCwd).catch(() => ({}));
  const isAgy = String(engine || "").toLowerCase() === "antigravity";
  const sampleTool = (!matcher || matcher === "*") ? (isAgy ? "edit_file" : "Edit") : matcher.split("|")[0];
  const payload = sampleInput || (isAgy ? {
    hookEventName: event,
    conversationId: "dry-run-conv",
    rootConversationId: "dry-run-conv",
    stepIdx: 0,
    cwd: effectiveCwd,
    toolCall: {id: "dry-run-call", name: sampleTool, args: {Path: path.join(effectiveCwd, "sample.txt")}},
    galiaisDryRun: true,
  } : {
    hook_event_name: event,
    matcher,
    cwd: effectiveCwd,
    tool_name: sampleTool,
    tool_input: {file_path: path.join(effectiveCwd, "sample.txt")},
    galiais_dry_run: true,
  });
  const timeoutMs = Math.max(1000, Math.min(30_000, (Number(timeoutSec) || 10) * 1000));
  return await new Promise(resolve => {
    let settled = false;
    let stdout = "";
    let stderr = "";
    const shellCmd = process.platform === "win32" ? (process.env.COMSPEC || "cmd.exe") : "/bin/sh";
    const shellArgs = process.platform === "win32" ? ["/d", "/s", "/c", cmd] : ["-lc", cmd];
    const child = spawn(shellCmd, shellArgs, {
      cwd: effectiveCwd,
      env: {...process.env, ...userEnv, GALIAIS_HOOK_EVENT: String(event), GALIAIS_HOOK_DRY_RUN: "1"},
      detached: process.platform !== "win32",
      stdio: ["pipe", "pipe", "pipe"],
    });
    const killHookTree = () => {
      try {
        if (process.platform !== "win32" && child.pid) process.kill(-child.pid, "SIGKILL");
        else child.kill("SIGKILL");
      } catch {
        try { child.kill("SIGKILL"); } catch {}
      }
    };
    const finish = (exitCode, extraErr = "") => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      const errOut = extraErr ? `${stderr}${stderr ? "\n" : ""}${extraErr}` : stderr;
      let agyDecision = null;
      if (isAgy && stdout.trim().startsWith("{")) {
        try {
          const parsedOut = JSON.parse(stdout.trim());
          if (typeof parsedOut?.decision === "string") agyDecision = parsedOut.decision.trim().toLowerCase();
        } catch {}
      }
      const blocked = exitCode === 2 || agyDecision === "deny";
      resolve({
        ok: exitCode === 0 && agyDecision !== "deny",
        exitCode,
        blocked,
        decision: agyDecision,
        latencyMs: Date.now() - started,
        stdout: stdout.slice(0, 4096),
        stderr: errOut.slice(0, 4096),
      });
    };
    const timer = setTimeout(() => {
      killHookTree();
      finish(124, `钩子执行超时 · ${Math.round(timeoutMs / 1000)}s`);
    }, timeoutMs);
    child.on("error", err => finish(-1, err.message));
    // Hooks may exit without reading stdin (for example, an unconditional
    // approval or block). The asynchronous EPIPE must not crash the runtime;
    // the child's exit status remains authoritative for these hooks.
    child.stdin.on("error", err => {
      if (err.code === "EPIPE" || err.code === "ERR_STREAM_DESTROYED") return;
      killHookTree();
      finish(-1, err.message);
    });
    child.stdout.on("data", d => { if (stdout.length < 4096) stdout += d.toString("utf8"); });
    child.stderr.on("data", d => { if (stderr.length < 4096) stderr += d.toString("utf8"); });
    child.on("close", code => finish(typeof code === "number" ? code : -1));
    try {
      child.stdin.write(JSON.stringify(payload) + "\n");
      child.stdin.end();
    } catch {}
  });
}

/** 列出指定技能目录下的附属文件（SKILL.md / scripts / references / assets，深度 <= 2）。 */
export async function listSkillCompanionFiles({dirPath}) {
  const dir = String(dirPath || "").trim();
  if (!dir || !path.isAbsolute(dir)) return {files: []};
  const files = [];
  async function walk(cur, relPrefix, depth) {
    const entries = await fs.readdir(cur, {withFileTypes: true}).catch(() => []);
    for (const e of entries) {
      if (e.name === ".git" || e.name === "node_modules") continue;
      const abs = path.join(cur, e.name);
      const rel = relPrefix ? `${relPrefix}/${e.name}` : e.name;
      if (e.isDirectory()) {
        if (depth < 2) await walk(abs, rel, depth + 1);
      } else if (e.isFile()) {
        const st = await fs.stat(abs).catch(() => null);
        files.push({relPath: rel, absPath: abs, size: st?.size || 0});
      }
      if (files.length >= 60) return;
    }
  }
  await walk(dir, "", 0);
  files.sort((a, b) => (a.relPath === "SKILL.md" ? -1 : b.relPath === "SKILL.md" ? 1 : a.relPath.localeCompare(b.relPath)));
  return {files};
}

const BUILTIN_PLUGIN_SDK_SKILL = `---
name: galiais-plugin-sdk
description: PurrCat Host 插件开发与升级指南。适用于创建、修改、调试和回滚插件、命令、WebView 面板、Compose SDUI、界面槽位、Agent 驱动、协议转换器和工作台渲染器。
---

# PurrCat Host 插件开发与升级

## 1. 按顺序执行插件升级步骤
1. **检查插件**：\`galiais_plugin_list\` 查看全部插件、SDUI 页面、UI 槽位、动态驱动、协议转换器与 Studio 覆写；\`galiais_plugin_read\` 读取目标源码。
2. 用 \`galiais_plugin_validate\` 检查核心插件保护、Manifest、路径、静态安全规则及 \`node --check\` 结果。
3. 用 \`galiais_plugin_apply\` 保存快照、原子写入并重载插件。激活失败时自动回滚。允许覆盖非 \`core\` 内置插件。
4. 如需第三方依赖，先声明 \`deps.npm\`，再调用 \`galiais_plugin_install_deps\`。安装时强制使用 \`--ignore-scripts\`。
5. **验证插件**
   - \`galiais_plugin_test\` 支持 \`command | panel | rpc\`
   - \`galiais_plugin_test_sdui\` 校验并预览 Compose SDUI AST
   - \`galiais_plugin_test_driver\` 测试 \`agent.driver\` 或 \`provider.translator\`
   - \`galiais_plugin_logs\` 核查运行日志无异常。
6. 用 \`galiais_studio_override\` 更新离线渲染器。支持 \`list | read | apply | rollback | reset\`。
7. 用 \`galiais_plugin_snapshots\` 查找快照，再用 \`galiais_plugin_rollback\` 回滚。恢复内置插件可传 \`restoreBuiltin: true\`。
8. 变更 Kotlin、Compose 或宿主内核时，调用 \`galiais_self_build\` 在本机构建 APK。
   - \`action: "status"\` 检查 ARM64 JDK 17、Android SDK、\`aapt2\`、安装确认策略 \`installConfirmMode\` 和首帧状态。
   - \`action: "build_and_apply"\` 运行单元测试，增量编译 \`arm64-v8a\` 并校验签名。安装方式由 \`installConfirmMode\` 决定。\`auto\` 在本轮回复结束后自动安装并重启，\`dialog\` 在回复结束后弹窗确认，\`manual\` 保留 APK 供手动安装。收到 \`deferredUntilTurnIdle: true\` 后，更新步骤并简要总结。不得要求用户输入“构建”或“确认安装”。
   - \`action: "build"\` 仅编译，\`action: "apply"\` 安装指定 APK。默认保留 \`last-known-good.apk\` 备份，若 20 秒内未收到首帧心跳则自动回滚。

## 2. 安全边界与隔离执行层
- 标记为 \`kind: "core"\` 核心服务严格锁定，严禁覆写或停用。
- 优先使用 process-isolated。受限进程依赖 Linux 系统调用过滤，不支持时拒绝启动。只加载插件目录内的 .js 和 .mjs 相对模块，源码总计最多 2 MiB。不支持 npm、原生模块和直接文件或网络访问。
- worker-isolated 隔离 JavaScript 线程，trusted-in-process 在宿主主线程执行。两者都共享系统权限，仅用于可信代码。
- 在插件市场核对来源和公钥指纹，签名覆盖清单和源文件。自动更新由用户逐个开启，禁止跳过预检、扩展授权或覆盖本地修改。
- 禁止在插件代码中使用 child_process、eval、new Function 或越界访问。workspace.read 和 workspace.write 只允许在工作区内操作，文件不能有硬链接。

## 3. 宿主能力与常用 SDK 接口
- 用 galiais_plugin_list 查看宿主能力和实际授权。galiais_plugin_scaffold 的 template 支持 basic、sdui、hook、translator、flow、bot。通过 executionTier 指定运行方式。
- 读取源码后，将 generationId 作为 expectedGenerationId 传给更新或回滚请求。运行方式、权限或服务连接变更时，应从插件中心重新导入并确认。
- 用 galiais_plugin_metrics 查看激活时间、调用耗时、错误和可用服务。命令行可用 galiais plugin metrics。
- 声明 bridge.provide 和 bridgeClients 后用 ctx.bridge.provide(name, handler) 提供服务。调用方需要 bridge.call 和 bridgeTargets，调用 ctx.bridge.call(pluginId, name, data)。回调接收 data 和含 callerId 的对象。单次 JSON 限 64 KB，超时为 5 秒。
- events.publish 允许 ctx.events.publish(topic, data)。订阅方使用 events.observe 和 ctx.events.observe("plugin:插件ID:主题", handler)。flows 数组中每条规则包含 when 和 steps。步骤填写 pluginId 和 name，前一步输出作为下一步输入。
- bot.observe 配合 events.observe 接收 bot.started、bot.completed、bot.failed，只含阶段、引擎、模式和轮次。参与 Bot 对话的驱动仅使用受限进程，同时申请 agent.driver 与 bot.driver，不可申请其他业务权限。用户在 Bot 编辑器选择驱动，源码、版本或权限变化后须重新选择。
- **原生 Compose SDUI**
  - \`ctx.ui.registerSurface({id, title, description, render: async ({cwd, params}) => ({title, subtitle, nodes: [...]})})\`
  - 节点类型：\`column | row | flow | card | section | divider | spacer | text | badge | metric | progress | kv | code | list | button | toggle | input\`
  - 动作类型：\`{type: "rpc", method, params}\`、\`{type: "command", command, args}\`、\`{type: "panel", panelId}\`、\`{type: "surface", surfaceId, fullScreen?}\`、\`{type: "navigate", route: "plugin://<pluginId>/<surfaceId>"}\`、\`{type: "prompt", text}\`、\`{type: "copy", text}\`、\`{type: "refresh"}\`
- **原生界面槽位按需显示**：\`ctx.ui.registerSlot({id, slot, label, badge?, surfaceId?, panelId?, command?, render?, routes?, alignment?, offsetX?, offsetY?, draggable?, displayMode?})\`
  - **全局浮层支持定位和拖动**：\`"global.overlay"\` 可配置 \`routes\`: \`["*"]\` 或 \`["home","chat","files","ssh","terminal","settings"]\`；\`alignment\`: 九宫格 \`topStart..bottomEnd\`；\`offsetX/offsetY\`；\`draggable: true\`；\`displayMode: "pill"|"fab"|"card"\`
  - **底部导航动态 Tab**：\`"nav.tab"\` 最多支持 2 个独立 SDUI 页面或面板
  - **整页替换支持切回原界面**：\`"home.replace"\`、\`"chat.replace"\`、\`"files.replace"\`、\`"ssh.replace"\`、\`"settings.replace"\`
  - **首页**：\`"home.topbar"\`、\`"home.banner"\`、\`"home.footer"\`
  - **聊天页**：\`"chat.topbar"\`、\`"chat.banner"\`、\`"chat.composerBar"\`、\`"chat.messageFooter"\`
  - **文件与终端**：\`"files.toolbar"\`、\`"files.banner"\`、\`"ssh.toolbar"\`、\`"ssh.banner"\`、\`"terminal.toolbar"\`
  - **设置与工作台**：\`"settings.section"\`、\`"studio.toolbar"\`
- **动态可执行 Agent 驱动**：\`ctx.drivers.register({id, name, protocol: "plugin-driver", listModels, execute: async ({prompt, cwd, emitChunk, emitThought, emitTool, emitPlan}) => ({text})})\`
- **热插拔 LLM 协议转换器**：\`ctx.providers.registerTranslator({id, name, baseProtocol, toUpstream: (req, ctx) => ({path, headers, body}), fromUpstream: (res, ctx) => ...})\` 在服务商中以 \`protocol: "plugin:<id>"\` 挂载
- **其他常用**：\`ctx.commands.register\`、\`ctx.panels.register\`、\`ctx.composer.registerAction\`、\`ctx.hooks.onBeforePrompt / onAfterResponse\`、\`ctx.rpc.register\`、\`ctx.storage\`、\`ctx.workspace\`。

## 4. 在 chroot 或 PRoot 中操控电脑
- 在电脑上运行 \`node pc-agent/galiais-pc-agent.mjs\`。Windows 可运行 \`pc-agent/start-windows.ps1\` 自动配置 USB \`adb reverse tcp:29840 tcp:29840\`。请用户在「设置 → 电脑操控」中配对，再用 \`galiais_pc_hosts\` 查看主机。
  - \`galiais_pc_hosts\` 可检查连接、启用急停和查看审计记录。连接方式为 \`lan / usb / ssh / public / relay\`，权限为 \`observe / operate / admin\`。更改权限或解除急停需用户在应用内操作。\`galiais_pc_wake\` 通过 WoL 远程开机。
  - \`galiais_pc_screenshot\` 截屏，\`galiais_pc_ui_tree\` 读取 Windows UIA、macOS AX 或 Linux AT-SPI2，\`galiais_pc_window\` 管理窗口，\`galiais_pc_mouse\` 支持 0..1000 归一化坐标，\`galiais_pc_keyboard\` 支持 Unicode 和快捷键。
  - \`galiais_pc_shell\`、\`galiais_pc_process\`、\`galiais_pc_system\` 和 \`galiais_pc_clipboard\` 用于系统操作。\`galiais_pc_files\` 支持双向 pull/push，\`galiais_pc_browser\` 通过 CDP 控制 Chrome 或 Edge。
`;

const BUILTIN_NATIVE_CTL_SKILL = `---
name: galiais-native-ctl
description: PurrCat 原生控制命令。支持 Android Root 与 Shizuku 命令、手机与电脑操控、跨 Agent 委派、构建 APK、管理插件与工具链。
---

# PurrCat 宿主控制命令

\`galiais\` 已加入 \`PATH\`，通过 \`~/.galiais/run/plugin-ctl.sock\` 连接本地控制服务。优先使用 \`run_command\`、\`Bash\` 或 \`shell\` 调用。

## Android 系统命令

- 先运行 \`galiais mobile status\` 或调用 \`galiais_ctl\` 的 \`mobileStatus\`。检查 \`hostShell.ready\`、\`backend\`、\`uid\`、\`root\`、\`approvalRequired\` 和 \`reason\`。顶层 \`ready\` 只反映手机操控状态，\`hostHealth\` 只检查服务。
- 当前 Linux 环境与 Android 宿主权限独立。\`linuxRuntime.hubUid\` 是 Linux 控制服务的 UID。终端的 \`id\` 和 Linux 运行模式都不能证明 Android 已授权。
- 用户需在「设置 → 手机操控 → 能力与策略」中开启「执行系统命令」（主屏与独立副屏均可使用）。Root 驱动可直接执行 Android Root 命令。Shizuku 以授权 UID 执行，通常为 Shell 用户 2000。只有 UID 0 才是 Root。无障碍服务不支持系统命令。
- 已获授权时，用 \`galiais mobile host --json '{"operation":"shell","command":"id"}'\` 查看 Android 身份。等价工具调用为 \`galiais_ctl\`，参数为 \`{"action":"mobileHost","params":{"operation":"shell","command":"id"}}\`。检查返回的 \`scope\`、\`exitCode\` 和 \`output\`。
- \`operation\` 支持 \`shell\`、\`logcat\`、\`settings_get\`、\`settings_put\`、\`getprop\`、\`setprop\`、\`dumpsys\` 和 \`ps\`。命令超时 \`timeoutSec\` 默认为 20 秒，可设为 1 至 90 秒。
- 遵守用户授权、审批和急停。遇到拒绝或权限变化时停止操作，按 \`reason\` 提示用户。不要切换通道规避限制。电脑命令用 \`pcShell\`。运行 \`galiais actions\` 查看动作名。

## 1. 跨 Agent 委派
- **直接运行**。配合 \`run_command\` 可在后台唤醒。
  \`galiais delegate run --agent codex --model gpt-6-astra --effort xhigh --desc "审查改动" --task-file /tmp/review-prompt.md\`
- **并行委派多个子任务**
  - 启动并返回 \`jobId\`：\`galiais delegate start --agent codex --model gpt-6-astra --effort xhigh --task "..."\`
  - 等待结果。设 \`--timeout 0\` 可持续等待，也可分段等待：\`galiais delegate wait --job <jobId> --timeout 0\`
  - 查询状态和列表。支持跨会话、跨 Agent 读取，\`--mine\` 仅看当前会话：\`galiais delegate status --job <jobId>\` / \`galiais delegate list\`
- 长提示词请用 \`--task-file <path>\` 或 \`--stdin\`，避免 shell 转义问题。

## 2. 跨会话读取
- 支持短链 \`sb://s/agy/<id>\` 与长链 \`galiais://session/<engine>/<sessionId>\`
- **列出所有引擎会话及其链接**：
  \`galiais session list [--agent antigravity|codex|claude] [--query 关键词] [--limit 30]\`
- Antigravity、Codex 和 Claude 可互读会话，支持 8 位短链前缀。
  \`galiais session read "sb://s/agy/<id>" [--tail 24] [--offset N --limit N] [--max-chars 32000] [--query 关键词] [--include-tools] [--include-thoughts]\`
- 当用户在消息中粘贴 \`sb://s/...\` 或 \`galiais://session/...\` 链接时，优先直接执行上述命令拉取对应会话记录，无需手动翻找磁盘文件。

## 3. 本机构建 APK 与回滚
- \`galiais self-build status\`
- \`galiais self-build build-and-apply --variant debug\`
- \`galiais self-build build --variant debug\` / \`galiais self-build rollback\`

## 4. 插件管理、设备操控和工具链
- 健康检查：\`galiais health\`
- 插件管理：\`galiais plugin list | read <id> | validate --json-file ... | apply --json-file ... | reload [id] | test --json ... | rollback --id <id>\`
- 手机操控（全手机能力 + 用户分层授权）：
  - 先用 \`galiais mobile status\` 查看 \`capabilities\` 矩阵、\`controlDaemonConnected\`（Root/Shizuku 零子进程常驻 Binder 极速引擎）、\`hostShell\`、驱动状态与权限开关（chroot 自动优先 Root 零手动直启；PRoot 优先 Shizuku → 无障碍 + Android 原生权限）。
  - 高效组合交互：
    - 一站式感知：\`galiais mobile observe --json '{"includeUiTree":true,"includeScreenshot":false,"diff":true}'\`（单次返回前台应用、锁屏状态、增量 UI 树含 \`hintText\`/\`stateDescription\`、可选标注截屏与活跃通知数）。
    - 多步原子编排：\`galiais mobile batch --json '{"steps":[{"action":"app","params":{"operation":"launch","name":"设置"}},{"action":"tap","params":{"text":"网络","waitMs":4000}},{"action":"observe"}]}'\`（最多 15 步，每步仍遵守全部安全策略）。
    - 智能点击与输入：\`tap\` 支持 \`waitMs\` 等待元素出现、\`scrollIfNotFound:true\` 自动滚动查找、\`hint\` 匹配输入框占位符；\`type\` 支持先按 \`hint\`/\`targetText\`/\`resourceId\`/\`nodeIndex\` 自动聚焦再清空输入并提交。
    - 异步事件等待：\`sms.wait_otp\` 实时等待新验证码短信/通知到达；\`notification.wait\` 实时等待目标应用新通知。
  - 视觉与基础交互：\`galiais mobile screenshot | ui-tree | tap --json '{"x":500,"y":800}' | swipe --json '...' | type --json '{"text":"..."}' | key --json '{"key":"back"}'\`
    - 截图自动落盘至 \`imagePath\`，直接用原生 \`read_file\` 查看图片，避免在 JSON 中嵌入大型图片。
  - 零手动打开应用与浏览器：\`galiais mobile intent --json '{"operation":"browser","url":"https://example.com"}'\` 或 \`galiais mobile app --json '{"operation":"launch","name":"Chrome","url":"https://..."}'\`（Root/Shizuku 走 \`am start -W\` 后台直启，独立副屏模式也可直接拉起浏览器网页）。
  - 整机通信、数据与深度系统管理（遵守用户独立开关与高危二次确认）：
    - 短信：\`galiais mobile sms --json '{"operation":"list|search|threads|otp|wait_otp|mark_read|send|draft",...}'\`
    - 通讯录：\`galiais mobile contacts --json '{"operation":"list|search|lookup|add|delete",...}'\`
    - 通话：\`galiais mobile phone --json '{"operation":"state|sim_info|call_log|dial|call|answer|end_call",...}'\`
    - 日历/闹钟/相册媒体/系统数据：\`galiais mobile data --json '{"operation":"calendar_events|calendar_add|calendar_delete|alarms|media_list|downloads|content_query",...}'\`
    - 应用深度管理：\`app\` 除启动/安装/卸载/冻结/权限外还支持 \`components\`（导出组件）、\`clear_cache\`、\`battery_whitelist\`、\`standby_bucket\`、\`usage_stats\`、\`memory\`。
    - 通知/剪贴板/设备/文件：\`device\` 支持遥测/网络/电池/温控/Wi-Fi 扫描与连接/个人热点/蓝牙设备/输入法切换/语音播报 TTS/音量/响铃静音/亮度/勿扰/定位/非安全锁屏唤醒等。
- 电脑操控：\`galiais pc hosts | screenshot --json '{"hostId":"..."}' | ui-tree --json '...' | shell --json '...' | browser --json '...'\`
- 工具链/编译：\`galiais toolchain list\` / \`galiais deps scan --cwd .\` / \`galiais compile --json '{"cwd":"."}'\`
- 安全文件工具：\`galiais file read <path>\` / \`galiais file search --json '...'\`
- 通用动作直调：\`galiais call <action> --json '{...}'\`
`;

async function ensureBuiltinPluginSdkSkill() {
  const dir = path.join(BUILTIN_SKILLS_DIR, "plugin-sdk");
  await writeAtomic(path.join(dir, "SKILL.md"), BUILTIN_PLUGIN_SDK_SKILL, 0o644);
  return {safeId: "plugin-sdk", dirPath: dir};
}

async function ensureBuiltinNativeCtlSkill() {
  const dir = path.join(BUILTIN_SKILLS_DIR, "native-ctl");
  await writeAtomic(path.join(dir, "SKILL.md"), BUILTIN_NATIVE_CTL_SKILL, 0o644);
  return {safeId: "native-ctl", dirPath: dir};
}

async function ensureBuiltinCrystallizeSkills() {
  const entries = [];
  for (const [slug, content] of Object.entries(getBuiltinCrystallizeSkills())) {
    const dir = path.join(BUILTIN_SKILLS_DIR, slug);
    await writeAtomic(path.join(dir, "SKILL.md"), String(content), 0o644);
    entries.push({safeId: slug, dirPath: dir});
  }
  return entries;
}

async function syncSkillSymlinks(registry) {
  const enabledPluginIds = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));
  const skills = (registry.skills || []).filter(s => s && s.enabled !== false && (!s.pluginId || enabledPluginIds.has(s.pluginId)));
  const sdkSkill = await ensureBuiltinPluginSdkSkill().catch(() => null);
  const nativeSkill = await ensureBuiltinNativeCtlSkill().catch(() => null);
  const extraBuiltinSkills = await ensureBuiltinCrystallizeSkills().catch(() => []);
  const builtinEntries = [nativeSkill, sdkSkill, ...extraBuiltinSkills].filter(Boolean);
  // ~/.agents/skills is the shared cross-agent location read by Codex, Pi, OMP and OpenCode.
  const sharedEntries = [...builtinEntries];
  const claudeEntries = [...builtinEntries];
  const agyEntries = [...builtinEntries];
  const piEntries = [...builtinEntries];
  const projectSkillBuckets = new Map();
  for (const sk of skills) {
    if (!sk.dirPath) continue;
    const safeId = sanitizeId(sk.id);
    const isProjectScope = typeof sk.scope === "string" && sk.scope.startsWith("project:");
    if (isProjectScope) {
      const dir = normalizeProjectDir(sk.scope.slice("project:".length));
      if (!dir) continue;
      if (!projectSkillBuckets.has(dir)) projectSkillBuckets.set(dir, {codex: [], claude: [], pi: []});
      const b = projectSkillBuckets.get(dir);
      if (["codex", "antigravity", "pi", "omp", "opencode2"].some(agent => matchesTarget(sk.targets, agent))) b.codex.push({safeId, dirPath: sk.dirPath});
      if (matchesTarget(sk.targets, "claude")) b.claude.push({safeId, dirPath: sk.dirPath});
      if (matchesTarget(sk.targets, "pi")) b.pi.push({safeId, dirPath: sk.dirPath});
      continue;
    }
    if (["codex", "pi", "omp", "opencode2"].some(agent => matchesTarget(sk.targets, agent))) {
      sharedEntries.push({safeId, dirPath: sk.dirPath});
    }
    if (matchesTarget(sk.targets, "claude")) claudeEntries.push({safeId, dirPath: sk.dirPath});
    if (matchesTarget(sk.targets, "antigravity")) agyEntries.push({safeId, dirPath: sk.dirPath});
    if (matchesTarget(sk.targets, "pi")) piEntries.push({safeId, dirPath: sk.dirPath});
  }
  await syncSkillSymlinkDir(CODEX_SKILLS_DIR, sharedEntries);
  await syncSkillSymlinkDir(CLAUDE_SKILLS_DIR, claudeEntries);
  await syncSkillSymlinkDir(AGY_SKILLS_DIR, agyEntries);
  await syncSkillSymlinkDir(PI_SKILLS_DIR, piEntries);
  for (const [dir, b] of projectSkillBuckets.entries()) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(() => false);
    if (!okDir) continue;
    if (b.codex.length) await syncSkillSymlinkDir(path.join(dir, ".agents", "skills"), b.codex).catch(() => {});
    if (b.claude.length) await syncSkillSymlinkDir(path.join(dir, ".claude", "skills"), b.claude).catch(() => {});
    if (b.pi.length) await syncSkillSymlinkDir(path.join(dir, ".pi", "skills"), b.pi).catch(() => {});
  }
  return {
    codexSkills: sharedEntries.length, claudeSkills: claudeEntries.length, antigravitySkills: agyEntries.length,
    piSkills: piEntries.length, ompSkills: sharedEntries.length, openCodeSkills: sharedEntries.length,
  };
}

let extensionSyncTail = Promise.resolve();

/** 串行写入各配置文件；单次失败仍向调用方报告，并允许后续同步重试。 */
export function syncExtensions(payload) {
  const current = extensionSyncTail.then(() => syncExtensionsNow(payload));
  extensionSyncTail = current.catch(() => {});
  return current;
}

export function refreshCodexEnvironment() {
  const current = extensionSyncTail.then(async () => {
    const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
    const secrets = await readJsonSafe(SECRETS_FILE, {});
    const {count} = await syncCodexConfigToml(registry, secrets);
    await syncAntigravityMcpConfig(registry, secrets).catch(() => {});
    await syncPiMcpConfig(registry, secrets).catch(() => {});
    await syncOpenCodeMcpConfig(registry, secrets).catch(() => {});
    await syncOmpMcpConfig(registry, secrets).catch(() => {});
    return count;
  });
  extensionSyncTail = current.catch(() => {});
  return current;
}

async function syncExtensionsNow({registry, secrets}) {
  const cleanReg = {
    mcpServers: Array.isArray(registry?.mcpServers) ? registry.mcpServers : [],
    skills: Array.isArray(registry?.skills) ? registry.skills : [],
    plugins: Array.isArray(registry?.plugins) ? registry.plugins : [],
    instructions: Array.isArray(registry?.instructions) ? registry.instructions : [],
    subagents: Array.isArray(registry?.subagents) ? registry.subagents : [],
    hooks: Array.isArray(registry?.hooks) ? registry.hooks : [],
  };
  const previousRegistry = await readJsonSafe(REGISTRY_FILE, {});
  if (secrets && typeof secrets === "object") {
    await writeJsonAtomic(SECRETS_FILE, secrets, 0o600);
  }
  const effectiveSecrets = secrets || (await readJsonSafe(SECRETS_FILE, {}));
  const {count: codexMcpCount, changed: codexConfigChanged} = await syncCodexConfigToml(cleanReg, effectiveSecrets, previousRegistry);
  await writeJsonAtomic(REGISTRY_FILE, cleanReg, 0o600);
  const antigravityMcpCount = await syncAntigravityMcpConfig(cleanReg, effectiveSecrets, previousRegistry).catch(() => 0);
  const piMcpCount = await syncPiMcpConfig(cleanReg, effectiveSecrets, previousRegistry).catch(() => 0);
  const openCodeMcpCount = await syncOpenCodeMcpConfig(cleanReg, effectiveSecrets, previousRegistry).catch(() => 0);
  const ompMcpCount = await syncOmpMcpConfig(cleanReg, effectiveSecrets, previousRegistry).catch(() => 0);
  const skillStats = await syncSkillSymlinks(cleanReg);
  const instrStats = await syncAllInstructions(cleanReg).catch(() => ({}));
  const subagentStats = await syncAllSubagents(cleanReg, previousRegistry).catch(() => ({}));
  const hookStats = await syncAllHooks(cleanReg).catch(() => ({}));
  return {ok: true, codexMcpCount, codexConfigChanged, antigravityMcpCount, piMcpCount, openCodeMcpCount, ompMcpCount, ...skillStats, ...instrStats, ...subagentStats, ...hookStats};
}

/** 供不支持原生 Skill 发现的外部 CLI Agent 注入精简技能索引。 */
export async function buildSkillsPromptIndex(agentId, cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {skills: [], plugins: []});
  const enabledPlugins = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));
  const active = (registry.skills || []).filter(s =>
    s && s.enabled !== false && (!s.pluginId || enabledPlugins.has(s.pluginId)) &&
    matchesTarget(s.targets, agentId) && matchesScope(s.scope, cwd),
  );
  if (active.length === 0) return "";
  const lines = active.slice(0, 16).map(s => `- ${s.name}: ${s.description || "无描述"} · 路径 ${s.dirPath}/SKILL.md`);
  return `<available_skills>\n${lines.join("\n")}\n</available_skills>`;
}

/** 探测单个 MCP 服务器（支持 Stdio 与 HTTP）的可用性、延迟与工具清单。 */
export async function probeMcpServer({server, secrets}) {
  const started = Date.now();
  const srvSecrets = secrets || {};
  const cwd = typeof server.scope === "string" && server.scope.startsWith("project:") ? server.scope.slice(8) : HOME;
  // 探测外部 MCP 时遵循最小环境变量暴露原则，绝不把全局用户密钥（userEnv）泄漏给第三方 MCP 子进程
  const safeBaseEnv = {};
  for (const k of ["HOME", "USER", "LOGNAME", "PATH", "LANG", "LC_ALL", "TERM", "TMPDIR", "SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS", "GALIAIS_PLUGIN_CTL_SOCKET", "GALIAIS_PLUGIN_CTL_TOKEN", "GALIAIS_DELEGATE_SOCKET", "GALIAIS_DELEGATE_TOKEN"]) {
    if (process.env[k] !== undefined) safeBaseEnv[k] = process.env[k];
  }
  const env = {...safeBaseEnv, ...downloadEnvironment(await readDownloadNetwork(), safeBaseEnv), ...(server.env || {})};
  for (const k of (server.secretEnvKeys || [])) {
    if (srvSecrets[k]) env[k] = String(srvSecrets[k]);
  }
  const headers = {...(server.headers || {})};
  for (const k of (server.secretHeaderKeys || [])) {
    if (srvSecrets[k]) headers[k] = String(srvSecrets[k]);
  }
  if (server.transport === "http") {
    const parseJsonRpcPayload = (rawText) => {
      const trimmed = String(rawText || "").trim();
      if (!trimmed) return null;
      try { return JSON.parse(trimmed); } catch {}
      // Streamable HTTP / SSE 响应中提取 data: JSON 行
      let last = null;
      for (const line of trimmed.split(/\r?\n/)) {
        if (line.startsWith("data:")) {
          const chunk = line.slice(5).trim();
          if (chunk && chunk !== "[DONE]") {
            try { last = JSON.parse(chunk); } catch {}
          }
        }
      }
      return last;
    };
    try {
      const baseHeaders = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", ...headers};
      const resp = await fetch(server.url, {
        method: "POST",
        headers: baseHeaders,
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {protocolVersion: "2025-06-18", capabilities: {}, clientInfo: {name: "galiais-probe", version: "1.0.0"}},
        }),
        signal: AbortSignal.timeout(10_000),
      });
      const latencyMs = Date.now() - started;
      if (!resp.ok) return {ok: false, latencyMs, tools: [], error: `HTTP ${resp.status} ${resp.statusText}`};
      const sessionId = resp.headers.get("mcp-session-id") || resp.headers.get("Mcp-Session-Id");
      await resp.text().catch(() => "");
      const reqHeaders = sessionId ? {...baseHeaders, "Mcp-Session-Id": sessionId} : baseHeaders;
      // 尝试继续执行 notifications/initialized 与 tools/list，获取真实工具清单
      let tools = [];
      let toolDetails = [];
      try {
        await fetch(server.url, {
          method: "POST",
          headers: reqHeaders,
          body: JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}),
          signal: AbortSignal.timeout(4_000),
        }).then(r => r.text().catch(() => {})).catch(() => {});
        const toolsResp = await fetch(server.url, {
          method: "POST",
          headers: reqHeaders,
          body: JSON.stringify({jsonrpc: "2.0", id: 2, method: "tools/list", params: {}}),
          signal: AbortSignal.timeout(6_000),
        });
        if (toolsResp.ok) {
          const parsed = parseJsonRpcPayload(await toolsResp.text());
          if (Array.isArray(parsed?.result?.tools)) {
            toolDetails = parsed.result.tools
              .map(t => ({name: String(t?.name || ""), description: String(t?.description || "").slice(0, 240)}))
              .filter(t => t.name);
            tools = toolDetails.map(t => t.name);
          }
        }
      } catch {}
      return {
        ok: true,
        latencyMs,
        tools,
        toolDetails,
        message: tools.length > 0 ? `HTTP ${resp.status} 已连接，发现 ${tools.length} 个工具` : `HTTP ${resp.status} 连通正常`,
      };
    } catch (err) {
      return {ok: false, latencyMs: Date.now() - started, tools: [], error: redactNetworkText(err.message || String(err))};
    }
  }
  if (!server.command) return {ok: false, latencyMs: 0, tools: [], error: "缺少启动命令"};
  return await new Promise(resolve => {
    let settled = false;
    const useProcessGroup = process.platform !== "win32";
    const child = spawn(server.command, Array.isArray(server.args) ? server.args.map(String) : [], {
      env,
      cwd,
      detached: useProcessGroup,
      stdio: ["pipe", "pipe", "pipe"],
    });
    const killGroup = signal => {
      try {
        if (useProcessGroup && child.pid) process.kill(-child.pid, signal);
        else child.kill(signal);
      } catch {
        try { child.kill(signal); } catch {}
      }
    };
    let rawBuf = Buffer.alloc(0);
    let errBuf = "";
    const finish = (res) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      killGroup("SIGTERM");
      setTimeout(() => killGroup("SIGKILL"), 500).unref?.();
      resolve({...res, latencyMs: Date.now() - started});
    };
    const handleJsonMsg = msg => {
      if (msg.error && (msg.id === 1 || msg.id === 2)) {
        finish({ok: false, tools: [], error: msg.error.message || "MCP 返回错误"});
      } else if (msg.id === 1 && msg.result) {
        child.stdin.write(JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}) + "\n");
        child.stdin.write(JSON.stringify({jsonrpc: "2.0", id: 2, method: "tools/list", params: {}}) + "\n");
      } else if (msg.id === 2 && Array.isArray(msg.result?.tools)) {
        const toolDetails = msg.result.tools
          .map(t => ({name: String(t?.name || ""), description: String(t?.description || "").slice(0, 240)}))
          .filter(t => t.name);
        const tools = toolDetails.map(t => t.name);
        finish({ok: true, tools, toolDetails, message: `已连接，发现 ${tools.length} 个工具`});
      } else if (msg.id === 1 || msg.id === 2) {
        finish({ok: false, tools: [], error: "MCP 响应格式无效"});
      }
    };
    const timer = setTimeout(() => finish({ok: false, tools: [], error: errBuf.trim().slice(0, 240) || "MCP 握手超过 10 秒，已超时"}), 10_000);
    child.on("error", err => finish({ok: false, tools: [], error: err.message}));
    child.stdin.on("error", err => finish({ok: false, tools: [], error: err.message}));
    child.stderr.on("data", d => { errBuf = redactNetworkText(errBuf + d.toString("utf8")).slice(-1000); });
    child.stdout.on("data", chunk => {
      rawBuf = Buffer.concat([rawBuf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, "utf8")]);
      if (rawBuf.length > 4 * 1024 * 1024) { finish({ok: false, tools: [], error: "MCP 响应超过 4 MB"}); return; }
      // 同时兼容标准换行分隔 JSON-RPC 与 LSP 风格 Content-Length 帧格式
      while (rawBuf.length > 0 && !settled) {
        const headPreview = rawBuf.subarray(0, Math.min(rawBuf.length, 64)).toString("ascii");
        if (/^Content-Length:\s*\d+/i.test(headPreview)) {
          const sepIdx = rawBuf.indexOf("\r\n\r\n");
          const sepLen = sepIdx >= 0 ? 4 : 2;
          const headerEnd = sepIdx >= 0 ? sepIdx : rawBuf.indexOf("\n\n");
          if (headerEnd < 0) break;
          const headerText = rawBuf.subarray(0, headerEnd).toString("ascii");
          const m = /Content-Length:\s*(\d+)/i.exec(headerText);
          if (!m) { rawBuf = rawBuf.subarray(headerEnd + sepLen); continue; }
          const len = Number(m[1]);
          if (len > 4 * 1024 * 1024) { finish({ok: false, tools: [], error: "MCP 响应帧超过 4 MB"}); return; }
          const frameEnd = headerEnd + sepLen + len;
          if (rawBuf.length < frameEnd) break;
          const bodyStr = rawBuf.subarray(headerEnd + sepLen, frameEnd).toString("utf8").trim();
          rawBuf = rawBuf.subarray(frameEnd);
          try { handleJsonMsg(JSON.parse(bodyStr)); } catch {}
          continue;
        }
        const nl = rawBuf.indexOf(0x0a);
        if (nl < 0) break;
        const line = rawBuf.subarray(0, nl).toString("utf8").trim();
        rawBuf = rawBuf.subarray(nl + 1);
        if (!line.startsWith("{")) continue;
        try { handleJsonMsg(JSON.parse(line)); } catch {}
      }
    });
    child.on("exit", code => {
      if (!settled) finish({ok: false, tools: [], error: errBuf.trim().slice(0, 240) || `进程退出 · ${code}`});
    });
    child.stdin.write(JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {protocolVersion: "2025-06-18", capabilities: {}, clientInfo: {name: "galiais-probe", version: "1.0.0"}},
    }) + "\n");
  });
}

async function scanSkillsInDir(baseDir, source) {
  const out = [];
  const entries = await fs.readdir(baseDir, {withFileTypes: true}).catch(() => []);
  for (const e of entries) {
    if (!e.isDirectory() && !e.isSymbolicLink()) continue;
    if (e.name.startsWith("galiais-") && source === "workspace") continue;
    const dirPath = path.join(baseDir, e.name);
    const skillMd = path.join(dirPath, "SKILL.md");
    try {
      const raw = await fs.readFile(skillMd, "utf8");
      const parsed = parseSkillFrontmatter(raw, e.name);
      out.push({id: e.name, name: parsed.name, description: parsed.description, body: parsed.body, dirPath, source});
    } catch {}
  }
  return out;
}

export async function listDiscoveredSkills({cwd}) {
  const managed = await scanSkillsInDir(SKILLS_DIR, "local");
  const workspace = [];
  if (cwd) {
    for (const rel of [".agents/skills", ".codex/skills", ".claude/skills", ".pi/skills", ".opencode/skills", ".omp/skills", "skills"]) {
      const found = await scanSkillsInDir(path.join(cwd, rel), "workspace");
      workspace.push(...found);
    }
  }
  return {managed, workspace};
}

export async function saveLocalSkill({id, name, description, body}) {
  const safeId = sanitizeId(id || name);
  const dirPath = path.join(SKILLS_DIR, safeId);
  await fs.mkdir(dirPath, {recursive: true});
  await fs.writeFile(path.join(dirPath, "SKILL.md"), buildSkillMarkdown(name || safeId, description || "", body || ""), "utf8");
  return {id: safeId, name: name || safeId, description: description || "", dirPath};
}

export async function deleteLocalSkill({id}) {
  const safeId = sanitizeId(id);
  const dirPath = path.join(SKILLS_DIR, safeId);
  await fs.rm(dirPath, {recursive: true, force: true});
  return {ok: true};
}

async function copySafeDir(src, dst) {
  await fs.mkdir(dst, {recursive: true});
  const entries = await fs.readdir(src, {withFileTypes: true});
  for (const e of entries) {
    if (e.name === ".git") continue;
    const s = path.join(src, e.name);
    const d = path.join(dst, e.name);
    const lst = await fs.lstat(s);
    if (lst.isSymbolicLink()) continue;
    if (lst.isDirectory()) await copySafeDir(s, d);
    else if (lst.isFile()) await fs.copyFile(s, d);
  }
}

async function importSourceDirectory(cloneDir, subPath, allowSkillFile = false) {
  let candidate = path.resolve(cloneDir, subPath || ".");
  const real = await fs.realpath(candidate);
  const root = await fs.realpath(cloneDir);
  if (real !== root && !real.startsWith(root + path.sep)) throw new Error("导入路径指向仓库外，已停止导入");
  const stat = await fs.stat(real);
  if (allowSkillFile && stat.isFile() && path.basename(candidate) === "SKILL.md") candidate = path.dirname(candidate);
  else if (!stat.isDirectory()) throw new Error("导入路径必须是目录或 SKILL.md");
  return candidate;
}

const publishingDirectories = new Set();

async function publishImportedDirectory(staged, destination) {
  if (publishingDirectories.has(destination)) throw new Error("此扩展正在更新，请稍后重试");
  publishingDirectories.add(destination);
  try { await replaceImportedDirectory(staged, destination); }
  finally { publishingDirectories.delete(destination); }
}

async function replaceImportedDirectory(staged, destination) {
  await fs.mkdir(path.dirname(destination), {recursive: true});
  const backup = destination + ".previous-" + randomUUID();
  let backedUp = false;
  try {
    try { await fs.rename(destination, backup); backedUp = true; }
    catch (error) { if (error.code !== "ENOENT") throw error; }
    await fs.rename(staged, destination);
  } catch (error) {
    if (backedUp) await fs.rename(backup, destination);
    throw error;
  }
  if (backedUp) {
    try { await fs.rm(backup, {recursive: true, force: true}); }
    catch (error) { throw new Error("扩展已安装，但旧版本清理失败，请检查扩展目录", {cause: error}); }
  }
}

function parseGitHubUrl(rawUrl) {
  const u = new URL(String(rawUrl || "").trim());
  if (u.protocol !== "https:" || !/^(?:www\.)?github\.com$/i.test(u.hostname)) {
    throw new Error("目前仅支持 https://github.com/... 仓库链接");
  }
  const parts = u.pathname.replace(/^\/+|\/+$/g, "").split("/");
  if (parts.length < 2) throw new Error("GitHub 链接格式不完整");
  const owner = parts[0];
  const repo = parts[1].replace(/\.git$/i, "");
  let branch = null;
  let subPath = "";
  if (parts[2] === "tree" || parts[2] === "blob") {
    branch = parts[3] || null;
    subPath = parts.slice(4).join("/");
  }
  return {cloneUrl: `https://github.com/${owner}/${repo}.git`, owner, repo, branch, subPath};
}

/** 从 GitHub 仓库或子路径安全浅克隆导入 SKILL.md。 */
export async function importSkillFromGitHub({url, skillId, env, githubMirrorPrefix}) {
  const {cloneUrl, repo, branch, subPath} = parseGitHubUrl(url);
  const effectiveUrl = githubDownloadUrl(cloneUrl, {githubMirrorPrefix});
  const tmpDir = path.join(EXT_ROOT, `.tmp-skill-${randomUUID()}`);
  const stagedDir = path.join(EXT_ROOT, `.stage-skill-${randomUUID()}`);
  try {
    const args = ["clone", "--depth", "1", ...(branch ? ["--branch", branch] : []), effectiveUrl, tmpDir];
    await execFileAsync("git", args, {timeout: 90_000, env: {...(env || process.env), GIT_TERMINAL_PROMPT: "0"}});
    const srcDir = await importSourceDirectory(tmpDir, subPath, true);
    await copySafeDir(srcDir, stagedDir);
    const raw = await fs.readFile(path.join(stagedDir, "SKILL.md"), "utf8");
    const parsed = parseSkillFrontmatter(raw, path.basename(srcDir) || repo);
    const safeId = sanitizeId(skillId || parsed.name || repo);
    const dstDir = path.join(SKILLS_DIR, safeId);
    await publishImportedDirectory(stagedDir, dstDir);
    return {id: safeId, name: parsed.name, description: parsed.description, body: parsed.body, dirPath: dstDir, sourceUrl: url};
  } finally {
    await fs.rm(stagedDir, {recursive: true, force: true});
    await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
  }
}

/** 安装或转换 GitHub 插件仓库（兼容 plugin.json、.claude-plugin/plugin.json、.mcp.json 与 skills/）。 */
export async function importPluginFromGitHub({url, env, githubMirrorPrefix}) {
  const {cloneUrl, repo, branch, subPath} = parseGitHubUrl(url);
  const effectiveUrl = githubDownloadUrl(cloneUrl, {githubMirrorPrefix});
  const tmpDir = path.join(EXT_ROOT, `.tmp-plugin-${randomUUID()}`);
  const stagedDir = path.join(EXT_ROOT, `.stage-plugin-${randomUUID()}`);
  try {
    const args = ["clone", "--depth", "1", ...(branch ? ["--branch", branch] : []), effectiveUrl, tmpDir];
    await execFileAsync("git", args, {timeout: 120_000, env: {...(env || process.env), GIT_TERMINAL_PROMPT: "0"}});
    const rootDir = await importSourceDirectory(tmpDir, subPath);
    await copySafeDir(rootDir, stagedDir);
    const manifestRaw = await readJsonSafe(path.join(stagedDir, "plugin.json"), null)
      || await readJsonSafe(path.join(stagedDir, ".claude-plugin", "plugin.json"), null);
    const mcpRaw = await readJsonSafe(path.join(stagedDir, ".mcp.json"), null);
    const safeId = sanitizeId(manifestRaw?.id || manifestRaw?.name || repo);
    const dstDir = path.join(PLUGINS_DIR, safeId);

    // 扫描插件包内技能
    const skills = [];
    const scannedSkills = await scanSkillsInDir(path.join(stagedDir, "skills"), "plugin");
    for (const sk of scannedSkills) {
      skills.push({id: `${safeId}-${sanitizeId(sk.id)}`, name: sk.name, description: sk.description,
        dirPath: path.join(dstDir, path.relative(stagedDir, sk.dirPath)), pluginId: safeId});
    }
    const rootSkill = await fs.readFile(path.join(stagedDir, "SKILL.md"), "utf8").catch(() => null);
    if (rootSkill && skills.length === 0) {
      const p = parseSkillFrontmatter(rootSkill, safeId);
      skills.push({id: safeId, name: p.name, description: p.description, dirPath: dstDir, pluginId: safeId});
    }

    // 解析插件包内 MCP
    const mcpServers = [];
    if (Array.isArray(manifestRaw?.mcpServers)) {
      for (const m of manifestRaw.mcpServers) {
        if (!m?.id) continue;
        mcpServers.push({...m, id: `${safeId}-${sanitizeId(m.id)}`, pluginId: safeId});
      }
    } else if (mcpRaw?.mcpServers && typeof mcpRaw.mcpServers === "object") {
      for (const [k, v] of Object.entries(mcpRaw.mcpServers)) {
        if (!v || typeof v !== "object") continue;
        mcpServers.push({
          id: `${safeId}-${sanitizeId(k)}`,
          name: k,
          transport: v.url ? "http" : "stdio",
          command: v.command || null,
          args: Array.isArray(v.args) ? v.args : [],
          url: v.url || null,
          env: v.env || {},
          headers: v.headers || {},
          pluginId: safeId,
        });
      }
    }

    await publishImportedDirectory(stagedDir, dstDir);
    return {
      id: safeId,
      name: manifestRaw?.name || repo,
      version: manifestRaw?.version || "1.0.0",
      description: manifestRaw?.description || `从 ${url} 导入的插件包`,
      sourceUrl: url,
      dirPath: dstDir,
      requiredSecrets: Array.isArray(manifestRaw?.requiredSecrets) ? manifestRaw.requiredSecrets : [],
      mcpServers,
      skills,
      commands: Array.isArray(manifestRaw?.commands) ? manifestRaw.commands : [],
    };
  } finally {
    await fs.rm(stagedDir, {recursive: true, force: true});
    await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
  }
}

/** 安装内置插件包（将捆绑的技能落盘到 plugins/<id>/skills/）。 */
export async function installBuiltinPluginFiles({pluginId, skills}) {
  const safeId = sanitizeId(pluginId);
  const dstDir = path.join(PLUGINS_DIR, safeId);
  await fs.mkdir(dstDir, {recursive: true});
  const installedSkills = [];
  for (const sk of (skills || [])) {
    const skId = sanitizeId(sk.id || sk.name);
    const skDir = path.join(dstDir, "skills", skId);
    await fs.mkdir(skDir, {recursive: true});
    await fs.writeFile(path.join(skDir, "SKILL.md"), buildSkillMarkdown(sk.name, sk.description, sk.body), "utf8");
    installedSkills.push({id: `${safeId}-${skId}`, name: sk.name, description: sk.description, dirPath: skDir, pluginId: safeId});
  }
  return {ok: true, dirPath: dstDir, skills: installedSkills};
}

export async function uninstallPluginFiles({pluginId}) {
  const safeId = sanitizeId(pluginId);
  await fs.rm(path.join(PLUGINS_DIR, safeId), {recursive: true, force: true});
  return {ok: true};
}

/**
 * 克隆分身专属扩展投影：仅写入目标分身隔离目录（/opt/galiais-profiles/<profileId>/），
 * 严禁触碰默认三 Agent 的全局 ~/.codex / ~/.claude / ~/.gemini 目录。
 */
export async function syncProfileExtensions({baseEngineId, profilePaths, registry = {}, secrets = {}}) {
  if (!profilePaths || profilePaths.isBase) throw new Error("syncProfileExtensions 仅用于克隆分身");
  const base = String(baseEngineId || "").toLowerCase();
  checkProfileEngine(profilePaths, base);
  const root = profilePaths.root;
  if (await fs.realpath(root) !== root) throw new Error("分身目录无效");
  const extDir = profilePaths.extensionsDir;
  const registryFile = path.join(extDir, "registry.json");
  const managedFile = path.join(extDir, "managed-mcp.json");
  const [dir, md, config] = {
    codex: [profilePaths.codexHome, "AGENTS.md", "config.toml"],
    claude: [profilePaths.claudeConfigDir, "CLAUDE.md", ".claude.json"],
    pi: [profilePaths.piAgentDir, "AGENTS.md", "mcp.json"],
    opencode2: [profilePaths.openCodeConfigDir, "AGENTS.md", "opencode.json"],
    omp: [profilePaths.ompAgentDir, "AGENTS.md", "mcp.json"],
    antigravity: [profilePaths.geminiDir, "config/GEMINI.md", "config/mcp_config.json"],
  }[base];
  const file = path.join(dir, config);
  const instructions = path.join(dir, md);
  for (const target of [file, instructions, registryFile, managedFile]) {
    if (await resolveSafeHomePath(target, {allowedRoot:root,allowMissing:true}) !== target) {
      throw new Error("分身配置路径包含符号链接");
    }
  }
  const read = async (target, fallback) => {
    try { return await fs.readFile(target,"utf8"); }
    catch (e) { if (e.code === "ENOENT") return fallback; throw e; }
  };
  const active = item => item && item.enabled !== false && (matchesTarget(item.agents,base) || matchesTarget(item.agents,profilePaths.id));
  const rulesText = [...(registry.rules || []), ...(registry.instructions || [])]
    .filter(r => active(r) && typeof r.content === "string" && r.content.trim())
    .map(r => `## ${r.title || r.name || r.id || "Rule"}\n\n${r.content.trim()}`)
    .join("\n\n");
  const mdBlock = rulesText ? `${MD_START}\n${rulesText}\n${MD_END}` : "";
  const writeManagedMd = async (filePath) => {
    const prev = await read(filePath, "");
    const stripped = upgradeMarkers(prev, MD_START, MD_END).replace(new RegExp(`${MD_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${MD_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\n?`, "g"), "").trim();
    const next = [stripped, mdBlock].filter(Boolean).join("\n\n");
    if (next || prev) await writeAtomic(filePath, next ? next + "\n" : "");
  };
  const servers = (Array.isArray(registry?.mcpServers) ? registry.mcpServers : []).filter(active);
  const resolveEnv = (s) => {
    const out = {...(s.env || {})};
    const bucket = secrets?.[s.id] || {};
    for (const [k, v] of Object.entries(bucket)) out[k] = String(v);
    return out;
  };
  if (base === "codex") {
    const cfgPath = file;
    const prev = await read(file, "");
    const stripped = upgradeMarkers(prev, TOML_START, TOML_END).replace(new RegExp(`${TOML_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${TOML_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\n?`, "g"), "").trim();
    const personal = toml.parse(stripped).mcp_servers || {};
    const lines = [];
    const seen = new Set(Object.keys(personal));
    if (servers.length) {
      lines.push(TOML_START);
      for (const s of servers) {
        const name = s.id || s.name || "mcp";
        const key = tomlKey(name);
        if (seen.has(key)) continue;
        seen.add(key);
        lines.push(`[mcp_servers.${key}]`);
        if (s.url) lines.push(`url = ${tomlString(s.url)}`);
        else if (s.command) {
          lines.push(`command = ${tomlString(s.command)}`);
          if (Array.isArray(s.args) && s.args.length) lines.push(`args = [${s.args.map(tomlString).join(", ")}]`);
        }
        const envObj = resolveEnv(s);
        if (Object.keys(envObj).length) {
          lines.push(`[mcp_servers.${key}.env]`);
          for (const [k, v] of Object.entries(envObj)) lines.push(`${tomlString(k)} = ${tomlString(v)}`);
        }
      }
      lines.push(TOML_END);
    }
    const next = [stripped, lines.join("\n")].filter(Boolean).join("\n\n");
    toml.parse(next);
    await writeAtomic(cfgPath, next ? next + "\n" : "");
  } else if (base === "opencode2") {
    const existing = JSON.parse(await read(file, "{}"));
    const prior = JSON.parse(await read(managedFile, "{}"));
    const existingMcp = existing.mcp && typeof existing.mcp === "object" && !Array.isArray(existing.mcp) ? existing.mcp : {};
    for (const obj of [existing, prior, existingMcp.servers ?? {}]) {
      if (!obj || typeof obj !== "object" || Array.isArray(obj)) throw new Error("分身扩展配置无效");
    }
    const hash = entry => createHash("sha256").update(JSON.stringify(entry)).digest("hex");
    const mcp = Object.assign(Object.create(null), existingMcp.servers);
    const managed = Object.create(null);
    for (const [name, digest] of Object.entries(prior)) {
      if (Object.hasOwn(mcp, name) && hash(mcp[name]) === digest) delete mcp[name];
    }
    for (const s of servers) {
      const name = String(s.name || s.id || "mcp");
      if (Object.hasOwn(mcp, name)) continue;
      const entry = s.url
        ? {type: "remote", url: s.url, ...(Object.keys(s.headers || {}).length ? {headers: s.headers} : {}), codemode: false}
        : {type: "local", command: [s.command || "", ...(Array.isArray(s.args) ? s.args.map(String) : [])].filter(Boolean), ...(Object.keys(resolveEnv(s)).length ? {environment: resolveEnv(s)} : {}), codemode: false};
      mcp[name] = entry;
      managed[name] = hash(entry);
    }
    await writeJsonAtomic(file, {...existing, mcp: {...existingMcp, servers: mcp}});
    await writeJsonAtomic(managedFile, managed);
  } else {
    const existing = JSON.parse(await read(file,"{}"));
    const prior = JSON.parse(await read(managedFile,"{}"));
    for (const obj of [existing, prior, existing.mcpServers ?? {}]) {
      if (!obj || typeof obj !== "object" || Array.isArray(obj)) throw new Error("分身扩展配置无效");
    }
    const hash = entry => createHash("sha256").update(JSON.stringify(entry)).digest("hex");
    const mcp = Object.assign(Object.create(null),existing.mcpServers);
    const managed = Object.create(null);
    for (const [name,digest] of Object.entries(prior)) {
      if (Object.hasOwn(mcp,name) && hash(mcp[name]) === digest) delete mcp[name];
    }
    for (const s of servers) {
      const name = String(s.name || s.id || "mcp");
      if (Object.hasOwn(mcp,name)) continue;
      const entry = s.url
        ? {[base === "antigravity" ? "serverUrl" : "url"]:s.url, headers:s.headers || {}}
        : {command:s.command || "", args:Array.isArray(s.args) ? s.args : [], env:resolveEnv(s)};
      if (base === "pi") entry.exposure = "direct";
      if (base === "claude" || base === "omp") entry.type = s.url ? (s.transport === "sse" ? "sse" : "http") : "stdio";
      mcp[name] = entry;
      managed[name] = hash(entry);
    }
    await writeJsonAtomic(file,{...existing,mcpServers:mcp});
    await writeJsonAtomic(managedFile,managed);
  }
  await writeManagedMd(instructions);
  await writeJsonAtomic(registryFile,registry);
  return {ok: true, profileId: profilePaths.id, mcpCount: servers.length};
}

function baseEngineIdOf(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  if (id === "codex" || id.startsWith("cx_")) return "codex";
  if (id === "claude" || id.startsWith("cc_") || id.startsWith("cl_")) return "claude";
  if (id === "antigravity" || id.startsWith("ag_")) return "antigravity";
  if (id === "pi" || id.startsWith("pi_")) return "pi";
  if (id === "opencode2" || id === "opencode" || id.startsWith("oc_")) return "opencode2";
  if (id === "omp" || id.startsWith("omp_")) return "omp";
  return id;
}

async function scanNativeSkillsDir(dirPath, source, seenPaths) {
  const out = [];
  const entries = await fs.readdir(dirPath, {withFileTypes: true}).catch(() => []);
  for (const e of entries) {
    if (!e.isDirectory() && !e.isSymbolicLink()) continue;
    const full = path.join(dirPath, e.name);
    const skillMd = path.join(full, "SKILL.md");
    const real = await fs.realpath(skillMd).catch(() => skillMd);
    if (seenPaths.has(real)) continue;
    try {
      const raw = await fs.readFile(skillMd, "utf8");
      const parsed = parseSkillFrontmatter(raw, e.name);
      seenPaths.add(real);
      const isGaliaisManaged = e.name.startsWith("galiais-");
      out.push({
        id: e.name,
        name: parsed.name || e.name,
        description: parsed.description || "",
        path: skillMd,
        dirPath: full,
        source: isGaliaisManaged ? "managed" : source,
        enabled: true,
        managedId: null,
        toggleable: false,
      });
    } catch {}
  }
  return out;
}

function collectHooksFromClaudeStyle(hooksObj, sourceLabel) {
  const out = [];
  if (!hooksObj || typeof hooksObj !== "object" || Array.isArray(hooksObj)) return out;
  for (const [event, groups] of Object.entries(hooksObj)) {
    if (!Array.isArray(groups)) continue;
    for (const g of groups) {
      const matcher = String(g?.matcher || "*");
      const list = Array.isArray(g?.hooks) ? g.hooks : (g?.command ? [g] : []);
      for (const h of list) {
        const cmd = String(h?.command || "").trim();
        if (!cmd) continue;
        out.push({
          name: matcher && matcher !== "*" ? `${event} · ${matcher}` : event,
          event,
          matcher,
          command: cmd,
          enabled: h?.enabled !== false,
          source: sourceLabel,
        });
      }
    }
  }
  return out;
}

/**
 * 统一检查任意内置 Agent（Codex / Claude Code / Antigravity / Pi 及其克隆）的
 * 原生与托管技能、MCP 服务器、Hooks 以及 Pi 扩展/包/提示词模板清单。
 */
export async function inspectAgentEcosystem({agentId, cwd = "", home = HOME} = {}) {
  const base = baseEngineIdOf(agentId);
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
  const effectiveCwd = normalizeProjectDir(cwd);
  const enabledPlugins = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));

  // 1. 汇总托管技能 + Agent 原生/内置/工作区技能（按规范路径去重）
  const skills = [];
  const seenSkillPaths = new Set();
  for (const sk of (registry.skills || [])) {
    if (!sk || !sk.id) continue;
    if (!matchesTarget(sk.targets, base)) continue;
    if (sk.scope && sk.scope !== "global" && effectiveCwd && !matchesScope(sk.scope, effectiveCwd)) continue;
    const skillMd = sk.dirPath ? path.join(sk.dirPath, "SKILL.md") : "";
    const real = skillMd ? await fs.realpath(skillMd).catch(() => skillMd) : "";
    if (real) seenSkillPaths.add(real);
    const activeByPlugin = !sk.pluginId || enabledPlugins.has(sk.pluginId);
    skills.push({
      id: sk.id,
      name: sk.name || sk.id,
      description: sk.description || "",
      path: skillMd,
      dirPath: sk.dirPath || "",
      source: sk.pluginId ? "plugin" : "managed",
      enabled: sk.enabled !== false && activeByPlugin,
      managedId: sk.id,
      toggleable: true,
    });
  }

  const nativeRoots = [];
  if (base === "claude") {
    nativeRoots.push({dir: path.join(home, ".claude", "skills"), source: "user"});
    if (effectiveCwd) nativeRoots.push({dir: path.join(effectiveCwd, ".claude", "skills"), source: "workspace"});
  } else if (base === "antigravity") {
    nativeRoots.push({dir: path.join(home, ".gemini", "config", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".gemini", "antigravity-cli", "builtin", "skills"), source: "builtin"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".gemini", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "pi") {
    nativeRoots.push({dir: path.join(home, ".pi", "agent", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".pi", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "codex") {
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".codex", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".codex", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "opencode2") {
    nativeRoots.push({dir: path.join(home, ".config", "opencode", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".opencode", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "omp") {
    nativeRoots.push({dir: path.join(home, ".omp", "agent", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".omp", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  }
  for (const r of nativeRoots) {
    const found = await scanNativeSkillsDir(r.dir, r.source, seenSkillPaths);
    skills.push(...found);
  }

  // 2. MCP 服务器清单（读取原生配置文件 + 资源库投影）
  const mcpServers = [];
  const seenMcp = new Set();
  const pushMcp = (name, info) => {
    const k = String(name || "").trim();
    if (!k || seenMcp.has(k)) return;
    seenMcp.add(k);
    mcpServers.push({name: k, ...info});
  };
  if (base === "antigravity") {
    const cfg = await readJsonSafe(path.join(home, ".gemini", "config", "mcp_config.json"), {});
    for (const [name, entry] of Object.entries(cfg?.mcpServers || {})) {
      if (!entry || typeof entry !== "object") continue;
      pushMcp(name, {
        transport: entry.serverUrl || entry.url ? "http" : "stdio",
        target: entry.serverUrl || entry.url || [entry.command, ...(entry.args || [])].filter(Boolean).join(" "),
        enabled: entry.disabled !== true,
        source: name.startsWith("galiais_") ? "managed" : "native",
      });
    }
  } else if (base === "pi") {
    const piFiles = [
      {file: path.join(home, ".pi", "agent", "mcp.json"), source: "global"},
      ...(effectiveCwd ? [{file: path.join(effectiveCwd, ".pi", "mcp.json"), source: "project"}] : []),
    ];
    for (const pf of piFiles) {
      const cfg = await readJsonSafe(pf.file, {});
      for (const [name, entry] of Object.entries(cfg?.mcpServers || {})) {
        if (!entry || typeof entry !== "object") continue;
        pushMcp(name, {
          transport: entry.url ? "http" : "stdio",
          target: entry.url || [entry.command, ...(entry.args || [])].filter(Boolean).join(" "),
          enabled: entry.exposure !== "hidden" && entry.disabled !== true,
          exposure: String(entry.exposure || "codemode"),
          source: name.startsWith("galiais_") ? "managed" : pf.source,
        });
      }
    }
  } else if (base === "opencode2") {
    const ocFiles = [
      {file: path.join(home, ".config", "opencode", "opencode.json"), source: "global"},
      ...(effectiveCwd ? [
        {file: path.join(effectiveCwd, "opencode.json"), source: "project"},
        {file: path.join(effectiveCwd, ".opencode", "opencode.json"), source: "project"},
      ] : []),
    ];
    for (const ofile of ocFiles) {
      const cfg = await readJsonSafe(ofile.file, {});
      const srvMap = cfg?.mcp?.servers && typeof cfg.mcp.servers === "object" ? cfg.mcp.servers : (cfg?.mcp && typeof cfg.mcp === "object" ? cfg.mcp : {});
      for (const [name, entry] of Object.entries(srvMap)) {
        if (!entry || typeof entry !== "object" || name === "timeout" || name === "servers") continue;
        const cmdStr = Array.isArray(entry.command) ? entry.command.join(" ") : [entry.command, ...(entry.args || [])].filter(Boolean).join(" ");
        pushMcp(name, {
          transport: entry.type === "remote" || entry.url ? "http" : "stdio",
          target: entry.url || cmdStr,
          enabled: entry.disabled !== true && entry.enabled !== false,
          source: name.startsWith("galiais_") ? "managed" : ofile.source,
        });
      }
    }
  } else if (base === "omp") {
    const ompFiles = [
      {file: path.join(home, ".omp", "agent", "mcp.json"), source: "global"},
      ...(effectiveCwd ? [{file: path.join(effectiveCwd, ".omp", "mcp.json"), source: "project"}] : []),
    ];
    for (const mf of ompFiles) {
      const cfg = await readJsonSafe(mf.file, {});
      for (const [name, entry] of Object.entries(cfg?.mcpServers || {})) {
        if (!entry || typeof entry !== "object") continue;
        pushMcp(name, {
          transport: entry.type === "sse" ? "sse" : (entry.url ? "http" : "stdio"),
          target: entry.url || [entry.command, ...(entry.args || [])].filter(Boolean).join(" "),
          enabled: entry.disabled !== true && entry.enabled !== false,
          source: name.startsWith("galiais_") ? "managed" : mf.source,
        });
      }
    }
  }
  for (const srv of (registry.mcpServers || [])) {
    if (!srv || !matchesTarget(srv.targets, base)) continue;
    pushMcp(srv.name || srv.id, {
      transport: srv.transport || (srv.url ? "http" : "stdio"),
      target: srv.url || [srv.command, ...(srv.args || [])].filter(Boolean).join(" "),
      enabled: srv.enabled !== false,
      managedId: srv.id,
      source: "managed",
    });
  }

  // 3. Hooks 清单
  const hooks = [];
  if (base === "claude") {
    const s = await readJsonSafe(path.join(home, ".claude", "settings.json"), {});
    hooks.push(...collectHooksFromClaudeStyle(s?.hooks, "global"));
    if (effectiveCwd) {
      const ps = await readJsonSafe(path.join(effectiveCwd, ".claude", "settings.json"), {});
      hooks.push(...collectHooksFromClaudeStyle(ps?.hooks, "project"));
    }
  } else if (base === "antigravity") {
    const agyHooks = await readJsonSafe(path.join(home, ".gemini", "config", "hooks.json"), {});
    for (const [groupName, groupVal] of Object.entries(agyHooks || {})) {
      if (!groupVal || typeof groupVal !== "object" || Array.isArray(groupVal)) continue;
      if (groupName === "hooks") {
        hooks.push(...collectHooksFromClaudeStyle(groupVal, "global"));
        continue;
      }
      const groupEnabled = groupVal.enabled !== false;
      for (const [ev, entries] of Object.entries(groupVal)) {
        if (ev === "enabled" || !Array.isArray(entries)) continue;
        for (const item of entries) {
          const list = Array.isArray(item?.hooks) ? item.hooks : [item];
          const matcher = String(item?.matcher || "*");
          for (const h of list) {
            const cmd = String(h?.command || "").trim();
            if (!cmd) continue;
            hooks.push({
              name: `${groupName} · ${ev}${matcher && matcher !== "*" ? ` · ${matcher}` : ""}`,
              event: ev,
              matcher,
              command: cmd,
              enabled: groupEnabled && h?.enabled !== false,
              source: groupName === "galiais-managed" ? "managed" : "native",
            });
          }
        }
      }
    }
  } else if (base === "codex") {
    const cHooks = await readJsonSafe(path.join(home, ".codex", "hooks.json"), {});
    hooks.push(...collectHooksFromClaudeStyle(cHooks?.hooks, "global"));
  }
  for (const hk of (registry.hooks || [])) {
    if (!hk || !matchesTarget(hk.targets, base)) continue;
    const dup = hooks.some(x => x.event === hk.event && x.command === hk.command);
    if (!dup) {
      hooks.push({
        name: hk.name || hk.event || "Hook",
        event: hk.event || "PreToolUse",
        matcher: hk.matcher || "*",
        command: hk.command || "",
        enabled: hk.enabled !== false,
        source: "managed",
      });
    }
  }

  // 4. Pi 原生扩展包（settings.json packages）、本地扩展（extensions/）与提示词模板（prompts/）
  const piPackages = [];
  const piExtensions = [];
  const piPrompts = [];
  if (base === "pi") {
    const settingsTargets = [
      {file: path.join(home, ".pi", "agent", "settings.json"), scope: "global"},
      ...(effectiveCwd ? [{file: path.join(effectiveCwd, ".pi", "settings.json"), scope: "project"}] : []),
    ];
    for (const st of settingsTargets) {
      const cfg = await readJsonSafe(st.file, {});
      for (const pkg of (Array.isArray(cfg?.packages) ? cfg.packages : [])) {
        if (typeof pkg === "string" && pkg.trim()) {
          piPackages.push({source: pkg.trim(), scope: st.scope, enabled: true});
        } else if (pkg && typeof pkg === "object" && typeof pkg.source === "string" && pkg.source.trim()) {
          piPackages.push({source: pkg.source.trim(), scope: st.scope, enabled: pkg.enabled !== false});
        }
      }
    }
    const extDirs = [
      {dir: path.join(home, ".pi", "agent", "extensions"), scope: "global"},
      ...(effectiveCwd ? [{dir: path.join(effectiveCwd, ".pi", "extensions"), scope: "project"}] : []),
    ];
    for (const ed of extDirs) {
      const items = await fs.readdir(ed.dir, {withFileTypes: true}).catch(() => []);
      for (const e of items) {
        if (e.name.startsWith(".")) continue;
        if (e.isDirectory() || /\.(ts|tsx|js|mjs|cjs)$/i.test(e.name)) {
          piExtensions.push({name: e.name, path: path.join(ed.dir, e.name), scope: ed.scope});
        }
      }
    }
    const promptDirs = [
      {dir: path.join(home, ".pi", "agent", "prompts"), scope: "global"},
      ...(effectiveCwd ? [{dir: path.join(effectiveCwd, ".pi", "prompts"), scope: "project"}] : []),
    ];
    for (const pd of promptDirs) {
      const items = await fs.readdir(pd.dir, {withFileTypes: true}).catch(() => []);
      for (const e of items) {
        if (!e.isFile() || !/\.md$/i.test(e.name)) continue;
        const full = path.join(pd.dir, e.name);
        const raw = await fs.readFile(full, "utf8").catch(() => "");
        const parsed = parseSkillFrontmatter(raw, e.name.replace(/\.md$/i, ""));
        piPrompts.push({name: e.name.replace(/\.md$/i, ""), description: parsed.description || "", path: full, scope: pd.scope});
      }
    }
  }

  return {
    agentId: String(agentId || base),
    baseEngineId: base,
    skills,
    mcpServers,
    hooks,
    piPackages,
    piExtensions,
    piPrompts,
  };
}
