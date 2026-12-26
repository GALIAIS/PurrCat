// Galiais Computer Use 手机端控制中枢（100% 兼容 Root chroot 与免 Root PRoot 双模式，零第三方依赖）。
// 支持多台电脑管理（Windows / macOS / Linux）、多传输模式（LAN直连 / USB adb reverse / SSH 端口转发隧道 / 公网中继）、
// HMAC-SHA256 挑战认证 + 重放防护、三档权限与高危操作拦截、双端急停、Wake-on-LAN 唤醒与完整审计日志。
import fs from "node:fs/promises";
import {constants as fsConstants} from "node:fs";
import path from "node:path";
import http from "node:http";
import https from "node:https";
import tls from "node:tls";
import net from "node:net";
import {redeemComputerQr, saveVerifiedRoute} from "./computer-pairing.mjs";
import dgram from "node:dgram";
import {spawn} from "node:child_process";
import {createHash, createHmac, randomBytes, randomUUID, timingSafeEqual} from "node:crypto";
import {resolveSafeHomePath} from "./safe-file-io.mjs";
import {writeJsonAtomicFsync} from "./fs-atomic.mjs";
import {AxBaselineStore} from "./ui-tree-diff.mjs";
import {MultiCursorSwarmStore} from "./multicursor-swarm.mjs";
import {evaluateAppTier, HmacPolicyStore, HOME_SENSITIVE_PATHS, PathDisposition, classifyPathDisposition} from "./security-policy.mjs";
import {redactAndClip, redactDeep} from "./credential-redactor.mjs";
import {SecurityEventLog} from "./security-event-log.mjs";
import {
  defaultGuardPolicy,
  getBuiltinGuardianRuleCatalog,
  normalizeGuardPolicy,
  reviewToolAction,
  validateCustomGuardRule,
} from "./ai-reviewer.mjs";
import {
  buildNativeAgent,
  deployNativeOverSsh,
  discoverLanDesktops,
  getBuildStatus,
  installGoToolchain,
} from "./computer-use-builder.mjs";

const VALID_PERMISSIONS = new Set(["observe", "operate", "admin"]);
const VALID_TRANSPORTS = new Set(["lan", "usb", "ssh", "public", "relay"]);
const SAFE_SSH_TARGET_RE = /^[A-Za-z0-9][A-Za-z0-9._@:-]{0,127}$/;
const MCP_FORBIDDEN_HOST_ACTIONS = new Set([
  "add", "update", "remove", "set_default", "set_permission",
  "install_toolchain", "build_native", "deploy_ssh",
  "usb_fetch_token", "usb_auto_pair", "discover_usb", "qr_pair",
  "set_guard_policy", "upsert_guard_rule", "remove_guard_rule", "reset_guard_policy",
]);
const HIGH_RISK_SHELL_RE = /\b(rm\s+-rf|rmdir\s+\/s|del\s+\/[fq]|format\s+[a-z]:|diskpart|shutdown|reboot|poweroff|halt|mkfs|dd\s+if=|reg\s+delete|bcdedit|Remove-Item\s+.*-Recurse\s+.*-Force|Stop-Computer|Restart-Computer|Clear-Disk)\b/i;

function safeId(raw) {
  return String(raw || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9._-]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, 48);
}

async function readJsonSafe(file, fallback) {
  try {
    return JSON.parse(await fs.readFile(file, "utf8"));
  } catch (err) {
    if (err?.code === "ENOENT") return fallback;
    throw err;
  }
}

const writeJsonAtomic = (file, data, mode = 0o600) => writeJsonAtomicFsync(file, data, mode, {dirMode: 0o700});

function redactHost(h) {
  if (!h) return null;
  const {token, relaySecret, ...rest} = h;
  return {
    ...rest,
    hasToken: Boolean(token),
    tokenPreview: token ? `${token.slice(0, 4)}…${token.slice(-4)}` : "",
    hasRelaySecret: Boolean(relaySecret),
  };
}

function redactParamsForAudit(params) {
  if (!params || typeof params !== "object") return {};
  const out = {};
  for (const [k, v] of Object.entries(params)) {
    if (/text|clipboard|token|ticket|password|secret|key|base64|content/i.test(k)) {
      out[k] = typeof v === "string" ? {type: "string", chars: v.length, bytes: Buffer.byteLength(v)} : "[redacted]";
    } else if (v && typeof v === "object") {
      out[k] = Array.isArray(v) ? {type: "array", length: v.length} : {type: "object"};
    } else if (typeof v === "string") {
      out[k] = redactAndClip(v, 240);
    } else {
      out[k] = v;
    }
  }
  return redactDeep(out);
}

/** 根据动作和参数计算所需最低权限档位与是否属于高危操作。 */
export function classifyPcActionPolicy(toolAction, params = {}) {
  const act = String(params?.action || "").trim().toLowerCase();
  switch (toolAction) {
    case "screenshot":
    case "observe":
    case "ui_tree":
      return {
        tier: params?.clickNodeId || params?.clickName ? "operate" : "observe",
        highRisk: false,
      };
    case "window":
      if (!act || act === "list" || act === "active") return {tier: "observe", highRisk: false};
      if (act === "close") return {tier: "operate", highRisk: false};
      return {tier: "operate", highRisk: false};
    case "mouse":
      if (act === "cursor_pos") return {tier: "observe", highRisk: false};
      return {tier: "operate", highRisk: false};
    case "keyboard":
      return {tier: "operate", highRisk: false};
    case "overlay": {
      const op = String(params?.operation || act || "status").trim().toLowerCase();
      if (!op || ["status", "clear", "clear_annotations", "hide_cursor"].includes(op)) return {tier: "observe", highRisk: false};
      return {tier: "operate", highRisk: false};
    }
    case "input_guard": {
      const op = String(params?.operation || act || "status").trim().toLowerCase();
      if (!op || op === "status") return {tier: "observe", highRisk: false};
      return {tier: "operate", highRisk: false};
    }
    case "multicursor": {
      const op = String(params?.action || params?.operation || "status").trim().toLowerCase();
      if (!op || ["status", "list", "swarm_status"].includes(op)) return {tier: "observe", highRisk: false};
      return {tier: "operate", highRisk: false};
    }
    case "clipboard":
      return {tier: act === "set" ? "operate" : "observe", highRisk: false};
    case "process":
      if (!act || act === "list" || act === "top") return {tier: "observe", highRisk: false};
      if (act === "kill") return {tier: "admin", highRisk: true, reason: "强制结束电脑进程可能导致未保存数据丢失"};
      return {tier: "operate", highRisk: false};
    case "system":
      if (!act || act === "info" || act === "monitors" || act === "battery") return {tier: "observe", highRisk: false};
      if (act === "volume" || act === "mute") return {tier: "operate", highRisk: false};
      if (["lock", "sleep", "restart", "shutdown"].includes(act)) {
        return {tier: "admin", highRisk: true, reason: `执行 ${act} 会中断电脑当前会话`};
      }
      return {tier: "operate", highRisk: false};
    case "files":
      if (!act || ["list", "read", "stat", "search", "pull"].includes(act)) return {tier: "observe", highRisk: false};
      if (act === "delete") return {tier: "admin", highRisk: true, reason: "删除电脑端文件/目录不可逆"};
      return {tier: "operate", highRisk: false};
    case "shell": {
      const cmd = String(params?.command || "");
      const elevated = params?.elevated === true;
      if (elevated || HIGH_RISK_SHELL_RE.test(cmd)) {
        return {tier: "admin", highRisk: true, reason: "检测到高危或提权 Shell 命令"};
      }
      return {tier: "operate", highRisk: false};
    }
    case "browser":
      if (!act || ["tabs", "read", "screenshot"].includes(act)) return {tier: "observe", highRisk: false};
      return {tier: "operate", highRisk: false};
    case "debug":
      if (!act || ["os_info", "logs", "ports", "services", "containers", "network"].includes(act)) {
        return {tier: "observe", highRisk: false};
      }
      return {tier: "admin", highRisk: true, reason: `调试操作 ${act} 需要管理员确认`};
    default:
      return {tier: "operate", highRisk: false};
  }
}

function tierRank(tier) {
  return tier === "admin" ? 3 : tier === "operate" ? 2 : 1;
}

/** 生成 HMAC-SHA256 请求认证头（防未授权调用与重放攻击）。 */
export function signPcRequest(token, bodyStr, nowMs = Date.now(), nonce = randomBytes(16).toString("hex")) {
  const ts = String(nowMs);
  const bodyHash = createHash("sha256").update(bodyStr, "utf8").digest("hex");
  const sig = createHmac("sha256", String(token || ""))
    .update(`${ts}.${nonce}.${bodyHash}`)
    .digest("hex");
  return {
    "x-galiais-timestamp": ts,
    "x-galiais-nonce": nonce,
    "x-galiais-signature": sig,
  };
}

/** 构造标准 Wake-on-LAN 魔术包（6 字节 0xFF + 16 遍 6 字节 MAC 地址）。 */
export function buildWolPacket(macAddress) {
  const hex = String(macAddress || "").replace(/[^0-9a-fA-F]/g, "");
  if (hex.length !== 12) throw new Error("MAC 地址应为 12 个十六进制数字，例如 AA:BB:CC:DD:EE:FF");
  const macBytes = Buffer.from(hex, "hex");
  const packet = Buffer.alloc(6 + 16 * 6, 0xff);
  for (let i = 0; i < 16; i++) {
    macBytes.copy(packet, 6 + i * 6);
  }
  return packet;
}

/** 发送局域网 Wake-on-LAN UDP 广播魔术包。 */
export async function sendWakeOnLan({mac, broadcast = "255.255.255.255", port = 9, repeat = 3}) {
  const packet = buildWolPacket(mac);
  const dstPort = Math.max(1, Math.min(65535, Number(port) || 9));
  const count = Math.max(1, Math.min(5, Number(repeat) || 3));
  const sock = dgram.createSocket("udp4");
  try {
    await new Promise((resolve, reject) => {
      sock.once("error", reject);
      sock.bind(0, () => {
        try { sock.setBroadcast(true); resolve(); } catch (e) { reject(e); }
      });
    });
    for (let i = 0; i < count; i++) {
      await new Promise((resolve, reject) => {
        sock.send(packet, 0, packet.length, dstPort, broadcast, err => (err ? reject(err) : resolve()));
      });
    }
    return {ok: true, mac: String(mac).toUpperCase(), broadcast, port: dstPort, packetsSent: count};
  } finally {
    try { sock.close(); } catch {}
  }
}

function findFreeLocalPort() {
  return new Promise((resolve, reject) => {
    const srv = net.createServer();
    srv.unref();
    srv.on("error", reject);
    srv.listen(0, "127.0.0.1", () => {
      const addr = srv.address();
      const port = typeof addr === "object" && addr ? addr.port : 0;
      srv.close(() => resolve(port));
    });
  });
}

function waitTcpReady(host, port, timeoutMs = 8000) {
  const deadline = Date.now() + timeoutMs;
  return new Promise((resolve, reject) => {
    const attempt = () => {
      const sock = net.createConnection({host, port});
      const timer = setTimeout(() => { sock.destroy(); retry(); }, 600);
      sock.once("connect", () => { clearTimeout(timer); sock.destroy(); resolve(); });
      sock.once("error", () => { clearTimeout(timer); sock.destroy(); retry(); });
    };
    const retry = () => {
      if (Date.now() >= deadline) return reject(new Error(`等待 SSH 隧道本地端口 ${host}:${port} 就绪超时`));
      setTimeout(attempt, 200);
    };
    attempt();
  });
}

const PC_HTTP_AGENT = new http.Agent({keepAlive: true, keepAliveMsecs: 30_000, maxSockets: 16, maxFreeSockets: 8, noDelay: true});
const PC_HTTPS_AGENT_STRICT = new https.Agent({keepAlive: true, keepAliveMsecs: 30_000, maxSockets: 16, maxFreeSockets: 8, noDelay: true, rejectUnauthorized: true});
const PC_HTTPS_AGENT_INSECURE = new https.Agent({keepAlive: true, keepAliveMsecs: 30_000, maxSockets: 16, maxFreeSockets: 8, maxCachedSessions: 0, noDelay: true, rejectUnauthorized: false});
const PC_PINNED_TLS_AGENTS = new Map();
const MAX_STREAM_TRANSFER_BYTES = 256 * 1024 * 1024;
const FILE_CHUNK_BYTES = 512 * 1024;

export class PinnedTlsAgent extends https.Agent {
  constructor(pinnedFp, opts) {
    // 禁用 TLS 会话缓存：Node.js 复用 TLS 会话时 getPeerCertificate() 返回 {}，会导致后续连接指纹校验为空
    super({...opts, rejectUnauthorized: false, maxCachedSessions: 0});
    this.pinnedFp = pinnedFp;
  }

  createConnection(options, callback) {
    const sock = super.createConnection({...options, rejectUnauthorized: false, session: undefined});
    let finished = false;
    const onError = err => {
      if (finished) return;
      finished = true;
      sock.removeListener("secureConnect", onSecure);
      if (typeof callback === "function") callback(err);
    };
    const onSecure = () => {
      if (finished) return;
      finished = true;
      sock.removeListener("error", onError);
      const cert = sock.getPeerCertificate();
      const actualFp = String(cert?.fingerprint256 || "").replace(/:/g, "").toUpperCase();
      if (!actualFp || actualFp !== this.pinnedFp) {
        const err = new Error(`TLS 证书指纹校验失败，预期 ${this.pinnedFp.slice(0, 16)}…，实际 ${actualFp.slice(0, 16) || "空"}`);
        if (typeof callback === "function") {
          // 尚未交接给 http.Agent，静默销毁 TLS socket 并把错误交给 callback，避免触发未捕获的 TLSSocket 'error' 事件崩溃进程
          sock.on("error", () => {});
          sock.destroy();
          callback(err);
        } else {
          sock.destroy(err);
        }
        return;
      }
      if (typeof callback === "function") callback(null, sock);
    };
    sock.once("error", onError);
    sock.once("secureConnect", onSecure);
    if (typeof callback !== "function") return sock;
  }
}

function getPinnedTlsAgent(pinnedFp, timeoutMs) {
  let agent = PC_PINNED_TLS_AGENTS.get(pinnedFp);
  if (agent) return agent;
  agent = new PinnedTlsAgent(pinnedFp, {
    keepAlive: true,
    keepAliveMsecs: 30_000,
    maxSockets: 8,
    maxFreeSockets: 4,
    maxCachedSessions: 0,
    noDelay: true,
    timeout: timeoutMs,
  });
  if (PC_PINNED_TLS_AGENTS.size >= 16) {
    const oldestKey = PC_PINNED_TLS_AGENTS.keys().next().value;
    const oldAgent = PC_PINNED_TLS_AGENTS.get(oldestKey);
    PC_PINNED_TLS_AGENTS.delete(oldestKey);
    try { oldAgent?.destroy?.(); } catch {}
  }
  PC_PINNED_TLS_AGENTS.set(pinnedFp, agent);
  return agent;
}

function httpJsonRequest(urlStr, {method = "POST", headers = {}, body = "", timeoutMs = 30_000, tlsFingerprint = "", rejectUnauthorized = true, beforeSend} = {}) {
  return new Promise((resolve, reject) => {
    let parsed;
    try { parsed = new URL(urlStr); } catch { return reject(new Error(`无效的电脑代理地址：${urlStr}`)); }
    const isHttps = parsed.protocol === "https:";
    const mod = isHttps ? https : http;
    const pinnedFp = String(tlsFingerprint || "").replace(/:/g, "").toUpperCase();
    if (pinnedFp && (!isHttps || !/^[A-F0-9]{64}$/.test(pinnedFp))) {
      return reject(new Error("固定证书需要 HTTPS 地址和有效的 SHA-256 指纹"));
    }
    const agent = !isHttps
      ? PC_HTTP_AGENT
      : pinnedFp
        ? getPinnedTlsAgent(pinnedFp, timeoutMs)
        : (rejectUnauthorized ? PC_HTTPS_AGENT_STRICT : PC_HTTPS_AGENT_INSECURE);
    const reqOpts = {
      protocol: parsed.protocol,
      hostname: parsed.hostname,
      port: parsed.port || (isHttps ? 443 : 80),
      path: `${parsed.pathname}${parsed.search}`,
      method,
      agent,
      headers: {
        connection: "keep-alive",
        ...headers,
        ...(body ? {"content-type": "application/json; charset=utf-8", "content-length": Buffer.byteLength(body, "utf8")} : {}),
      },
      timeout: timeoutMs,
      ...(isHttps && !pinnedFp ? {rejectUnauthorized} : {}),
    };
    const req = mod.request(reqOpts, res => {
      res.once("error", reject);
      if (isHttps && pinnedFp) {
        const cert = res.socket?.getPeerCertificate?.();
        const actualFp = String(cert?.fingerprint256 || "").replace(/:/g, "").toUpperCase();
        if (!actualFp || actualFp !== pinnedFp) {
          req.destroy();
          return reject(new Error(`TLS 证书指纹校验失败，预期 ${pinnedFp.slice(0, 16)}…，实际 ${actualFp.slice(0, 16) || "空"}`));
        }
      }
      const chunks = [];
      let total = 0;
      res.on("data", c => {
        total += c.length;
        if (total > 24 * 1024 * 1024) { req.destroy(new Error("电脑代理响应超过 24MB 上限")); return; }
        chunks.push(c);
      });
      res.on("end", () => {
        const raw = Buffer.concat(chunks).toString("utf8");
        let json = null;
        try { json = raw ? JSON.parse(raw) : {}; } catch {}
        resolve({status: res.statusCode || 0, raw, json});
      });
    });
    let abortedByPolicy = false;
    req.on("timeout", () => req.destroy(new Error(`请求电脑代理超时 · ${Math.round(timeoutMs / 1000)}s`)));
    req.on("error", err => {
      if (abortedByPolicy) return;
      reject(new Error(`无法连接电脑代理 · ${parsed.host}：${err.message}`));
    });
    const send = () => {
      try {
        beforeSend?.();
      } catch (err) {
        abortedByPolicy = true;
        const policyErr = err instanceof Error ? err : new Error(String(err));
        Object.assign(policyErr, {rpcPolicyError: true});
        req.destroy();
        reject(policyErr);
        return;
      }
      try {
        req.end(body || undefined);
      } catch (err) { req.destroy(err); }
    };
    req.once("socket", socket => {
      socket.setNoDelay?.(true);
      if (isHttps && socket.secureConnecting) socket.once("secureConnect", send);
      else if (socket.connecting) socket.once("connect", send);
      else send();
    });
  });
}

function probeLoopbackGet(scheme, port, pathname, timeoutMs = 1200) {
  return new Promise(resolve => {
    const isHttps = scheme === "https";
    const mod = isHttps ? https : http;
    let settled = false;
    const done = val => {
      if (settled) return;
      settled = true;
      resolve(val);
    };
    const req = mod.request({
      protocol: `${scheme}:`,
      hostname: "127.0.0.1",
      port,
      path: pathname,
      method: "GET",
      agent: isHttps ? PC_HTTPS_AGENT_INSECURE : PC_HTTP_AGENT,
      headers: {connection: "keep-alive"},
      timeout: timeoutMs,
      ...(isHttps ? {rejectUnauthorized: false} : {}),
    }, res => {
      const cert = isHttps ? res.socket?.getPeerCertificate?.() : null;
      const peerFp = String(cert?.fingerprint256 || "").replace(/:/g, "").toUpperCase();
      const chunks = [];
      let total = 0;
      res.on("data", c => {
        total += c.length;
        if (total > 262_144) { req.destroy(); done(null); return; }
        chunks.push(c);
      });
      res.on("end", () => {
        const raw = Buffer.concat(chunks).toString("utf8");
        let json = null;
        try { json = raw ? JSON.parse(raw) : null; } catch {}
        done({status: res.statusCode || 0, json, peerFp});
      });
      res.on("error", () => done(null));
    });
    req.once("socket", socket => { socket.setNoDelay?.(true); });
    req.on("timeout", () => { req.destroy(); done(null); });
    req.on("error", () => done(null));
    req.end();
  });
}

function probeLoopbackPost(scheme, port, pathname, payload = {}, extraHeaders = {}, timeoutMs = 1500) {
  return new Promise(resolve => {
    const isHttps = scheme === "https";
    const mod = isHttps ? https : http;
    const bodyStr = JSON.stringify(payload || {});
    let settled = false;
    const done = val => {
      if (settled) return;
      settled = true;
      resolve(val);
    };
    const req = mod.request({
      protocol: `${scheme}:`,
      hostname: "127.0.0.1",
      port,
      path: pathname,
      method: "POST",
      agent: isHttps ? PC_HTTPS_AGENT_INSECURE : PC_HTTP_AGENT,
      headers: {
        connection: "keep-alive",
        "content-type": "application/json; charset=utf-8",
        "content-length": Buffer.byteLength(bodyStr, "utf8"),
        ...extraHeaders,
      },
      timeout: timeoutMs,
      ...(isHttps ? {rejectUnauthorized: false} : {}),
    }, res => {
      const cert = isHttps ? res.socket?.getPeerCertificate?.() : null;
      const peerFp = String(cert?.fingerprint256 || "").replace(/:/g, "").toUpperCase();
      const chunks = [];
      let total = 0;
      res.on("data", c => {
        total += c.length;
        if (total > 262_144) { req.destroy(); done(null); return; }
        chunks.push(c);
      });
      res.on("end", () => {
        const raw = Buffer.concat(chunks).toString("utf8");
        let json = null;
        try { json = raw ? JSON.parse(raw) : null; } catch {}
        done({status: res.statusCode || 0, json, peerFp});
      });
      res.on("error", () => done(null));
    });
    req.once("socket", socket => { socket.setNoDelay?.(true); });
    req.on("timeout", () => { req.destroy(); done(null); });
    req.on("error", () => done(null));
    req.write(bodyStr, "utf8");
    req.end();
  });
}

async function probeUsbLocalPort(port, timeoutMs = 1200) {
  const attempts = [
    ["http", "/usb-hello"],
    ["https", "/usb-hello"],
    ["http", "/health"],
    ["https", "/health"],
  ];
  for (const [scheme, pathname] of attempts) {
    const res = await probeLoopbackGet(scheme, port, pathname, timeoutMs);
    if (!res || res.status !== 200 || !res.json || res.json.ok !== true) continue;
    const j = res.json;
    const looksLikeGaliais = j.magic === "GALIAIS_USB_V1" || Boolean(j.hostname && (j.engine || j.permissionLevel));
    if (!looksLikeGaliais) continue;
    const tls = scheme === "https" || Boolean(j.tls);
    const tlsFingerprint = String(j.tlsFingerprint || res.peerFp || "").replace(/:/g, "").toUpperCase();
    const hostname = String(j.hostname || j.name || "desktop");
    return {
      address: "127.0.0.1",
      port,
      id: String(j.id || hostname.toLowerCase().replace(/[^a-z0-9-]+/g, "-").replace(/^-+|-+$/g, "") || "desktop"),
      name: String(j.name || hostname),
      hostname,
      os: String(j.os || j.platform || "auto"),
      arch: String(j.arch || ""),
      lanAddress: String(j.lanAddress || ""),
      mac: String(j.mac || ""),
      tls,
      tlsFingerprint,
      pairId: String(j.pairId || ""),
      permissionLevel: String(j.permissionLevel || "operate"),
      engine: String(j.engine || "native-go"),
      version: String(j.version || ""),
      emergencyStopActive: Boolean(j.emergencyStopActive),
      usbAutoPair: j.usbAutoPair === true,
      usbDevices: Array.isArray(j.usbDevices) ? j.usbDevices : [],
    };
  }
  return null;
}

function normFp(fp) {
  return String(fp || "").replace(/:/g, "").trim().toUpperCase();
}

function newHostId(hosts) {
  let id;
  do { id = `pc-${randomUUID()}`; } while (hosts.some(h => h.id === id));
  return id;
}

function matchSavedHostForUsb(device, hosts) {
  // 发现只筛选候选，随后必须用已保存令牌验证签名。自动配对还须证明持有同一令牌。
  const matches = hosts.filter(host => {
    if (host.transport !== "relay" && host.tls && !device.tls) return false;
    const pin = host.transport === "relay" ? "" : normFp(host.tlsFingerprint);
    if (pin && (!device.tls || pin !== normFp(device.tlsFingerprint))) return false;
    if (host.pairId && device.pairId && host.pairId !== device.pairId) return false;
    if (device.token) return host.token === device.token;
    if (pin || (host.pairId && host.pairId === device.pairId)) return true;
    return !host.pairId && host.transport === "usb" && host.port === device.port;
  });
  if (device.token && matches.length > 1) throw new Error("已保存多个相同凭据的连接，请按主机 ID 编辑");
  return matches.length === 1 ? matches[0] : null;
}

/** 创建手机端 Computer Use 中枢（Root chroot 与免 Root PRoot 通用）。 */
export function createComputerUseHub({home = process.env.HOME || "/home/agent", onNotify = () => {}, onApproveHighRisk = null, deploySsh = deployNativeOverSsh} = {}) {
  const rootDir = path.join(home, ".galiais", "computer-use");
  const trustDir = path.join(home, ".galiais", "trust");
  const hostsFile = path.join(rootDir, "hosts.json");
  const guardPolicyFile = path.join(rootDir, "guard-policy.json");
  const auditFile = path.join(rootDir, "audit.jsonl");
  const guardPolicyStore = new HmacPolicyStore(guardPolicyFile, {
    keyDir: trustDir,
    keyName: "computer-use.key",
  });
  const auditLog = new SecurityEventLog({
    logDir: rootDir,
    logFile: auditFile,
    trustDir,
  });
  const sshTunnels = new Map(); // hostId -> { child, localPort, remotePort, sshAlias, startedAt }
  const sshTunnelStarting = new Map(); // hostId -> Promise<number>
  const usbFastPath = new Map(); // hostId -> { port, tls, tlsFingerprint, verifiedAt }
  const axBaselines = new AxBaselineStore();
  const swarmStore = new MultiCursorSwarmStore({filePath: path.join(rootDir, "swarm-config.json")});
  let stateCache = null;
  let stateLoading = null;
  let stopGeneration = 0;
  let stateWrite = Promise.resolve();

  async function loadSignedGuardPolicy(legacyHostsGuardPolicy) {
    const keyExists = await fs.lstat(guardPolicyStore.keyPath).then(() => true, () => false);
    const res = await guardPolicyStore.read(null);
    if (res.verified && !res.missing) {
      return normalizeGuardPolicy(res.data);
    }
    if (res.missing) {
      if (keyExists) {
        await appendAudit({
          action: "guard_policy_tamper",
          blocked: "hmac_missing_file",
          reason: "guard-policy.json missing while trust key exists; failing closed to default policy",
          ok: false,
        });
        return defaultGuardPolicy();
      }
      return normalizeGuardPolicy(legacyHostsGuardPolicy);
    }
    // 仅在尚未建立 HMAC 信任密钥且文件为无封装头历史明文 JSON 时平滑纳管升级
    if (!keyExists && res.reason === "策略文件缺少 HMAC 封装头") {
      let fh;
      try {
        fh = await fs.open(guardPolicyFile, fsConstants.O_RDONLY | (fsConstants.O_NOFOLLOW || 0));
        const st = await fh.stat();
        if (st.isFile() && st.nlink === 1) {
          const parsed = JSON.parse(await fh.readFile("utf8"));
          if (parsed && typeof parsed === "object" && !Array.isArray(parsed) && !/-hmac-v1$/i.test(String(parsed.format || ""))) {
            const adopted = normalizeGuardPolicy(parsed);
            await guardPolicyStore.write(adopted);
            return adopted;
          }
        }
      } catch {} finally {
        await fh?.close().catch(() => {});
      }
    }
    await appendAudit({
      action: "guard_policy_tamper",
      blocked: "hmac_tamper",
      reason: res.reason || "guard-policy.json HMAC verification failed",
      ok: false,
    });
    return defaultGuardPolicy();
  }

  function loadState() {
    if (stateCache) return stateCache;
    stateLoading ||= readState().finally(() => { stateLoading = null; });
    return stateLoading;
  }

  async function readState() {
    const raw = await readJsonSafe(hostsFile, {hosts: [], defaultHostId: "", emergencyStop: false, guardPolicy: defaultGuardPolicy()});
    const guardPolicy = await loadSignedGuardPolicy(raw.guardPolicy);
    stateCache = {
      hosts: Array.isArray(raw.hosts) ? raw.hosts : [],
      defaultHostId: typeof raw.defaultHostId === "string" ? raw.defaultHostId : "",
      emergencyStop: Boolean(raw.emergencyStop),
      guardPolicy,
    };
    return stateCache;
  }

  function serializeGuardPolicy(policy) {
    const clean = normalizeGuardPolicy(policy);
    return {
      ...clean,
      builtinCatalog: getBuiltinGuardianRuleCatalog(),
    };
  }

  async function saveState(st) {
    st.guardPolicy = normalizeGuardPolicy(st.guardPolicy);
    stateCache = st;
    // 按操作顺序落盘，避免较早的主机设置覆盖较新的急停状态，并将 guard-policy 独立以 HMAC 签名落盘。
    const normalizedPolicy = normalizeGuardPolicy(st.guardPolicy);
    const snapshot = {
      ...st,
      hosts: st.hosts.map(h => ({...h})),
      guardPolicy: normalizedPolicy,
    };
    const write = async () => {
      await guardPolicyStore.write(normalizedPolicy);
      await writeJsonAtomic(hostsFile, snapshot, 0o600);
    };
    stateWrite = stateWrite.then(write, write);
    await stateWrite;
  }

  async function appendAudit(entry) {
    try {
      const sanitized = {...entry};
      // Guardian rationales and remote errors may echo keyboard or clipboard contents.
      if (sanitized.action === "keyboard" || sanitized.action === "clipboard") {
        for (const key of ["summary", "reason", "error"]) {
          if (typeof sanitized[key] === "string") sanitized[key] = {chars: sanitized[key].length};
        }
      } else {
        if (typeof sanitized.error === "string") sanitized.error = redactAndClip(sanitized.error, 500);
        if (typeof sanitized.reason === "string") sanitized.reason = redactAndClip(sanitized.reason, 500);
        if (typeof sanitized.summary === "string") sanitized.summary = redactAndClip(sanitized.summary, 240);
      }
      await auditLog.append({
        event_type: `pc_${sanitized.action || "audit"}`,
        ts: Date.now(),
        ...sanitized,
      });
    } catch {}
  }

  async function readAudit(limit = 50) {
    try {
      return await auditLog.recent({limit: Math.max(1, Math.min(200, Number(limit) || 50))});
    } catch {
      return [];
    }
  }

  function stopSshTunnel(hostId) {
    sshTunnelStarting.delete(hostId);
    const existing = sshTunnels.get(hostId);
    if (!existing) return false;
    sshTunnels.delete(hostId);
    try { existing.child.kill("SIGTERM"); } catch {}
    return true;
  }

  async function ensureSshTunnel(host) {
    const existing = sshTunnels.get(host.id);
    if (existing && existing.child && existing.child.exitCode === null && !existing.child.killed) {
      return existing.localPort;
    }
    const inflight = sshTunnelStarting.get(host.id);
    if (inflight) return await inflight;
    const work = (async () => {
      const recheck = sshTunnels.get(host.id);
      if (recheck && recheck.child && recheck.child.exitCode === null && !recheck.child.killed) {
        return recheck.localPort;
      }
      const sshTarget = String(host.sshAlias || host.sshHost || "").trim();
      if (!sshTarget) throw new Error(`主机 ${host.name} 使用 ssh 传输模式但未配置 sshAlias / sshHost`);
      if (!SAFE_SSH_TARGET_RE.test(sshTarget)) {
        throw new Error(`SSH 主机名包含非法字符或以连字符开头：${sshTarget}`);
      }
      const remotePort = Number(host.port) || 29840;
      if (!Number.isInteger(remotePort) || remotePort < 1 || remotePort > 65535) {
        throw new Error(`无效的目标端口：${host.port}`);
      }
      const localPort = await findFreeLocalPort();
      const sshArgs = [
        "-N",
        "-o", "ExitOnForwardFailure=yes",
        "-o", "ServerAliveInterval=20",
        "-o", "ServerAliveCountMax=3",
        "-o", "BatchMode=yes",
        "-o", "StrictHostKeyChecking=accept-new",
        "-L", `127.0.0.1:${localPort}:127.0.0.1:${remotePort}`,
      ];
      if (host.sshPort && Number(host.sshPort) !== 22) {
        const sp = Number(host.sshPort);
        if (!Number.isInteger(sp) || sp < 1 || sp > 65535) {
          throw new Error(`无效的 SSH 端口：${host.sshPort}`);
        }
        sshArgs.push("-p", String(sp));
      }
      if (host.sshKeyPath) {
        const safeKeyPath = await resolveSafeHomePath(String(host.sshKeyPath), {cwd: home, allowedRoot: home, allowMissing: false});
        sshArgs.push("-i", safeKeyPath);
      }
      sshArgs.push("--", sshTarget);

      let stderr = "";
      let spawnError = null;
      if (sshTunnelStarting.get(host.id) !== work || stateCache?.emergencyStop || !stateCache?.hosts.includes(host)) {
        throw new Error("连接已取消或主机配置已变更");
      }
      const child = spawn("ssh", sshArgs, {stdio: ["ignore", "ignore", "pipe"]});
      child.stderr?.on("data", d => { if (stderr.length < 2048) stderr += d.toString("utf8"); });
      const entry = {child, localPort, remotePort, sshAlias: sshTarget, startedAt: Date.now()};
      sshTunnels.set(host.id, entry);
      child.once("error", err => {
        spawnError = err;
        if (sshTunnels.get(host.id) === entry) sshTunnels.delete(host.id);
      });
      child.once("exit", () => {
        if (sshTunnels.get(host.id) === entry) sshTunnels.delete(host.id);
      });
      try {
        await waitTcpReady("127.0.0.1", localPort, 8000);
        if (spawnError) throw spawnError;
        if (sshTunnels.get(host.id) !== entry) throw new Error("隧道已停止");
        if (child.exitCode !== null) throw new Error(stderr.trim() || `ssh 进程提前退出 · ${child.exitCode}`);
        return localPort;
      } catch (err) {
        if (sshTunnels.get(host.id) === entry) stopSshTunnel(host.id);
        throw new Error(`建立 SSH 隧道到 ${sshTarget} 失败：${stderr.trim() || spawnError?.message || err.message}`);
      }
    })();
    sshTunnelStarting.set(host.id, work);
    try {
      return await work;
    } finally {
      if (sshTunnelStarting.get(host.id) === work) sshTunnelStarting.delete(host.id);
    }
  }

  async function resolveEndpoint(host) {
    const transport = host.transport || "lan";
    const port = Number(host.port) || 29840;
    const scheme = host.tls ? "https" : "http";
    if (transport === "relay") {
      const relayUrl = String(host.relayUrl || "").trim().replace(/\/+$/, "");
      if (!relayUrl) throw new Error(`请为主机「${host.name}」填写中继地址`);
      if (!host.relaySecret) throw new Error("请在主机配置中填写中继密钥");
      const pairId = encodeURIComponent(String(host.pairId || host.id));
      return {rpcUrl: `${relayUrl}/relay/${pairId}/rpc`, healthUrl: `${relayUrl}/relay/${pairId}/health`, via: "relay"};
    }
    if (transport === "usb") {
      const base = `${scheme}://127.0.0.1:${port}`;
      return {rpcUrl: `${base}/rpc`, healthUrl: `${base}/health`, via: "usb(adb-reverse)"};
    }
    if (transport === "ssh") {
      const localPort = await ensureSshTunnel(host);
      const base = `${scheme}://127.0.0.1:${localPort}`;
      return {rpcUrl: `${base}/rpc`, healthUrl: `${base}/health`, via: `ssh(${host.sshAlias || host.sshHost})`};
    }
    if (host.url && /^https?:\/\//i.test(host.url)) {
      const base = host.url.replace(/\/+$/, "");
      return {rpcUrl: `${base}/rpc`, healthUrl: `${base}/health`, via: transport};
    }
    const addr = String(host.address || "127.0.0.1").trim();
    const base = `${scheme}://${addr}:${port}`;
    return {rpcUrl: `${base}/rpc`, healthUrl: `${base}/health`, via: transport};
  }

  function resolveHost(st, hostId) {
    const id = String(hostId || "").trim();
    let found = st.hosts.find(h => h.id === (id || st.defaultHostId));
    if (!id) found ||= st.hosts[0];
    else if (!found) {
      const named = st.hosts.filter(h => h.name === id);
      if (named.length > 1) throw new Error("存在同名电脑，请指定主机 ID");
      found = named[0];
    }
    if (!found) {
      throw new Error(
        st.hosts.length === 0
          ? "尚未添加电脑。请启动电脑代理，并在手机的「电脑操控」中配对。"
          : `未找到电脑主机：${id}`,
      );
    }
    return found;
  }

  async function callPcRpcDirect(host, ep, method, params = {}, timeoutMs = 35_000, beforeSend = () => {}, overrideTlsFp = undefined, operation = {}) {
    const requestId = operation.opId || randomUUID();
    const bodyStr = JSON.stringify({id: requestId, method, params, ...operation, responseAuth: 1});
    const authHeaders = signPcRequest(host.token, bodyStr);
    if (ep.via === "relay" && host.relaySecret) {
      const rts = String(Date.now());
      const rnonce = randomBytes(12).toString("hex");
      const pid = String(host.pairId || host.id);
      authHeaders["x-galiais-relay-ts"] = rts;
      authHeaders["x-galiais-relay-nonce"] = rnonce;
      authHeaders["x-galiais-relay-auth"] = createHmac("sha256", host.relaySecret).update(`${rts}.${rnonce}.${pid}.rpc`).digest("hex");
    }
    const res = await httpJsonRequest(ep.rpcUrl, {
      method: "POST",
      headers: authHeaders,
      body: bodyStr,
      beforeSend,
      timeoutMs,
      tlsFingerprint: overrideTlsFp !== undefined ? overrideTlsFp : (host.tlsFingerprint || ""),
      rejectUnauthorized: host.tlsInsecure === true ? false : true,
    });
    if (!res.json?.signature && (res.status === 401 || res.status === 403)) {
      throw Object.assign(new Error("认证失败，请检查配对令牌、中继密钥和设备时间"), {rpcPolicyError: true});
    }
    const envelope = res.json;
    if (typeof envelope?.payload !== "string" || typeof envelope.signature !== "string") {
      throw Object.assign(new Error("电脑代理未返回签名响应，请更新电脑代理并检查中继配置"), {rpcPolicyError: true});
    }
    const expected = createHmac("sha256", host.token)
      .update(`response.${authHeaders["x-galiais-nonce"]}.${res.status}.${envelope.payload}`, "utf8").digest("hex");
    const actual = Buffer.from(envelope.signature, "utf8");
    const signature = Buffer.from(expected, "utf8");
    if (actual.length !== signature.length || !timingSafeEqual(actual, signature)) {
      throw Object.assign(new Error("电脑代理响应签名无效，已拒绝该结果"), {rpcPolicyError: true});
    }
    try { res.json = JSON.parse(envelope.payload); }
    catch { throw Object.assign(new Error("电脑代理响应格式无效"), {rpcPolicyError: true}); }
    if (res.json?.id !== requestId) throw Object.assign(new Error("电脑代理响应与请求不匹配"), {rpcPolicyError: true});
    if (res.status === 401 || res.status === 403) {
      throw Object.assign(new Error(`电脑代理鉴权被拒绝 · HTTP ${res.status}：${res.json?.error || "请检查配对令牌或电脑端权限档位"}`), {rpcPolicyError: true, cachedOperationError: res.json?.cachedOperationError === true});
    }
    if (res.status < 200 || res.status >= 300 || !res.json) {
      throw Object.assign(new Error(`电脑代理返回异常 · HTTP ${res.status}：${res.json?.error || res.raw.slice(0, 300)}`), {rpcPolicyError: true, cachedOperationError: res.json?.cachedOperationError === true});
    }
    if (res.json.ok !== true) {
      throw Object.assign(new Error(res.json.error || "电脑端执行失败"), {rpcPolicyError: true});
    }
    return {via: ep.via, data: res.json.data};
  }

  async function callPcRpc(host, method, params = {}, timeoutMs = 35_000, beforeSend = () => {}) {
    // 若非 USB 配置的已配对电脑当前已通过 USB 插线建立可信直连隧道，则优先走零延迟 USB 通道并在拔线后自动回退。
    const usbLink = host.transport !== "usb" ? usbFastPath.get(host.id) : null;
    let operation = {};
    let recoverResult = false;
    if (usbLink) {
      let sent = false;
      const readOnly = ["agent/ping", "agent/capabilities"].includes(method) ||
        classifyPcActionPolicy(method.replace(/^pc\//, ""), params).tier === "observe" ||
        (method === "pc/files" && ["read_base64", "read_chunk"].includes(params.action));
      if (!readOnly) operation = {opId: randomUUID(), instanceId: usbLink.opIdInstance};
      const scheme = usbLink.tls ? "https" : "http";
      const usbEp = {
        rpcUrl: `${scheme}://127.0.0.1:${usbLink.port}/rpc`,
        healthUrl: `${scheme}://127.0.0.1:${usbLink.port}/health`,
        via: "usb(auto)",
      };
      try {
        const usbFp = usbLink.tls
          ? (host.transport === "relay" ? (usbLink.tlsFingerprint || "") : (host.tlsFingerprint || usbLink.tlsFingerprint || ""))
          : "";
        return await callPcRpcDirect(host, usbEp, method, params, timeoutMs, () => { beforeSend(); sent = true; }, usbFp, operation);
      } catch (err) {
        if (err?.rpcPolicyError) throw err;
        if (usbFastPath.get(host.id) === usbLink) usbFastPath.delete(host.id);
        if (!sent) delete operation.instanceId;
        recoverResult = sent && !readOnly;
        if (recoverResult && !usbLink.opIdInstance) throw new Error("连接中断，执行结果未知", {cause: err});
      }
    }
    if (recoverResult) {
      try {
        const ep = await resolveEndpoint(host);
        return await callPcRpcDirect(host, ep, "agent/operationResult", {}, timeoutMs, beforeSend, undefined, operation);
      } catch (cause) {
        if (cause.cachedOperationError) throw cause;
        throw new Error("连接中断，执行结果未知", {cause});
      }
    }
    const ep = await resolveEndpoint(host);
    return await callPcRpcDirect(host, ep, method, params, timeoutMs, beforeSend, undefined, operation);
  }

  async function resolveSafeTransferPath(rawLocalPath, {allowMissing, allowSensitiveConfigDirs = false, accessMode = "read"}) {
    const resolved = await resolveSafeHomePath(String(rawLocalPath || ""), {
      cwd: home,
      allowedRoot: home,
      allowMissing,
      enforcePolicyLeaves: !allowSensitiveConfigDirs,
      accessMode,
    });
    const realHome = await fs.realpath(home).catch(() => path.resolve(home));
    const rel = path.relative(realHome, resolved);
    if (!rel || rel === "." || rel.startsWith("..")) {
      throw new Error(`安全限制：手机端传输路径必须指向 ${home} 内的具体文件`);
    }
    const firstSeg = rel.split(path.sep)[0];
    const disp = classifyPathDisposition(resolved, {homeDir: realHome});
    if (disp === PathDisposition.HIDDEN || (!allowSensitiveConfigDirs && (firstSeg === ".galiais" || HOME_SENSITIVE_PATHS.includes(firstSeg)))) {
      throw new Error(`电脑操控通道禁止读写敏感配置目录 ~/${firstSeg}`);
    }
    return resolved;
  }

  async function hostsAction(params = {}, {origin = "ui", sshDeployment = false} = {}) {
    const st = await loadState();
    if (sshDeployment) {
      // 仅重用同一部署目标，避免别名归一化、改端口、手工设置隧道导致凭据串写。
      const legacyId = safeId(params.id);
      const same = st.hosts.filter(h =>
        (h.sshDeployment || h.id === legacyId) && h.engine === "native-go" &&
        h.sshAlias === params.sshAlias && h.transport === params.transport && h.port === params.port &&
        h.address === params.address && h.permissionLevel === params.permissionLevel && !h.url && !h.sshKeyPath && !h.sshHost && h.sshPort === 22 &&
        h.tls === Boolean(params.tls) && (!h.tlsFingerprint || normFp(h.tlsFingerprint) === normFp(params.tlsFingerprint)) &&
        (!h.pairId || h.pairId === h.id || h.pairId === params.pairId));
      const target = same.length === 1 ? same[0] : null;
      params = {...params, action: target ? "update" : "add", id: target?.id || ""};
    }
    const act = String(params.action || "list").trim().toLowerCase();

    if (origin === "mcp") {
      if (MCP_FORBIDDEN_HOST_ACTIONS.has(act)) {
        await appendAudit({action: `host_${act}`, origin, blocked: "mcp_forbidden", ok: false});
        throw new Error(`主机配置、部署和权限变更只能由用户在应用内操作。已拒绝 ${act}`);
      }
      if (act === "emergency_stop" && params.enabled === false) {
        await appendAudit({action: "emergency_stop", origin, enabled: false, blocked: "mcp_forbidden", ok: false});
        throw new Error("安全拦截：AI 工具调用无权解除急停，请由用户在 App 界面手动关闭急停开关");
      }
    }

    if (st.emergencyStop && ["ping", "ssh_tunnel_start", "deploy_ssh", "discover_lan", "discover_usb"].includes(act)) {
      await appendAudit({action: `host_${act}`, origin, blocked: "emergency_stop", ok: false});
      throw new Error("Computer Use 急停开关处于激活状态，已拦截远程连接操作。确认安全后请在 App 界面关闭急停开关。");
    }

    if (act === "list") {
      return {
        defaultHostId: st.defaultHostId,
        emergencyStop: st.emergencyStop,
        guardPolicy: serializeGuardPolicy(st.guardPolicy),
        hosts: st.hosts.map(h => ({
          ...redactHost(h),
          isDefault: h.id === st.defaultHostId,
          sshTunnelActive: sshTunnels.has(h.id),
        })),
      };
    }

    if (act === "get_guard_policy") {
      return {ok: true, guardPolicy: serializeGuardPolicy(st.guardPolicy)};
    }

    if (act === "set_guard_policy") {
      const current = normalizeGuardPolicy(st.guardPolicy);
      const nextBuiltin = {...current.builtinActions};
      if (params.allCriticalConfirm === true) {
        for (const meta of getBuiltinGuardianRuleCatalog()) {
          if (meta.defaultAction === "deny") nextBuiltin[meta.id] = "confirm";
        }
      }
      if (params.builtinActions && typeof params.builtinActions === "object") {
        for (const [id, v] of Object.entries(params.builtinActions)) {
          const norm = String(v || "").trim().toLowerCase();
          if (id in nextBuiltin && ["deny", "confirm", "allow"].includes(norm)) {
            nextBuiltin[id] = norm;
          }
        }
      }
      st.guardPolicy = normalizeGuardPolicy({
        enabled: typeof params.enabled === "boolean" ? params.enabled : current.enabled,
        sensitiveAppGuard: typeof params.sensitiveAppGuard === "boolean" ? params.sensitiveAppGuard : current.sensitiveAppGuard,
        builtinActions: nextBuiltin,
        customRules: current.customRules,
      });
      await saveState(st);
      await appendAudit({
        action: "guard_policy_update",
        origin,
        enabled: st.guardPolicy.enabled,
        sensitiveAppGuard: st.guardPolicy.sensitiveAppGuard,
        ok: true,
      });
      onNotify("computerUse/changed", {reason: "guard_policy"});
      return {ok: true, guardPolicy: serializeGuardPolicy(st.guardPolicy)};
    }

    if (act === "upsert_guard_rule") {
      const current = normalizeGuardPolicy(st.guardPolicy);
      const rawRule = params.rule && typeof params.rule === "object" ? params.rule : params;
      const cleanRule = validateCustomGuardRule(rawRule);
      const nextRules = [...current.customRules];
      const idx = nextRules.findIndex(r => r.id === cleanRule.id);
      if (idx >= 0) {
        nextRules[idx] = {...cleanRule, createdAt: nextRules[idx].createdAt || cleanRule.createdAt};
      } else {
        if (nextRules.length >= 64) throw new Error("自定义命令规则最多保留 64 条，请先清理无用规则");
        nextRules.unshift(cleanRule);
      }
      st.guardPolicy = normalizeGuardPolicy({...current, customRules: nextRules});
      await saveState(st);
      await appendAudit({action: "guard_rule_upsert", origin, ruleId: cleanRule.id, ruleAction: cleanRule.action, ok: true});
      onNotify("computerUse/changed", {reason: "guard_policy"});
      return {ok: true, rule: cleanRule, guardPolicy: serializeGuardPolicy(st.guardPolicy)};
    }

    if (act === "remove_guard_rule") {
      const ruleId = String(params.id || params.ruleId || "").trim();
      if (!ruleId) throw new Error("请提供要删除的规则 ID");
      const current = normalizeGuardPolicy(st.guardPolicy);
      const nextRules = current.customRules.filter(r => r.id !== ruleId);
      st.guardPolicy = normalizeGuardPolicy({...current, customRules: nextRules});
      await saveState(st);
      await appendAudit({action: "guard_rule_remove", origin, ruleId, ok: true});
      onNotify("computerUse/changed", {reason: "guard_policy"});
      return {ok: true, guardPolicy: serializeGuardPolicy(st.guardPolicy)};
    }

    if (act === "reset_guard_policy") {
      const keepCustom = params.keepCustomRules === true;
      const current = normalizeGuardPolicy(st.guardPolicy);
      const base = defaultGuardPolicy();
      st.guardPolicy = normalizeGuardPolicy({
        ...base,
        customRules: keepCustom ? current.customRules : [],
      });
      await saveState(st);
      await appendAudit({action: "guard_policy_reset", origin, keepCustomRules: keepCustom, ok: true});
      onNotify("computerUse/changed", {reason: "guard_policy"});
      return {ok: true, guardPolicy: serializeGuardPolicy(st.guardPolicy)};
    }

    if (act === "test_guard_command") {
      const command = String(params.command || "").trim();
      const elevated = params.elevated === true;
      const guardPolicy = normalizeGuardPolicy(st.guardPolicy);
      const shellPolicy = classifyPcActionPolicy("shell", {command, elevated});
      const guardian = await reviewToolAction("pc/shell", {command, elevated}, {policy: guardPolicy});
      const explicitlyAllowed = !guardPolicy.enabled || guardian.explicitlyAllowedByPolicy === true;
      const requiresConfirm = guardian.verdict !== "denied" && !explicitlyAllowed && (shellPolicy.highRisk || guardian.verdict === "require_confirm");
      const effectiveVerdict = guardian.verdict === "denied"
        ? "denied"
        : requiresConfirm
          ? "require_confirm"
          : "allow";
      return {
        ok: true,
        command,
        verdict: effectiveVerdict,
        riskLevel: guardian.riskLevel,
        rationale: guardian.verdict === "denied" || guardian.findings?.length || explicitlyAllowed
          ? guardian.rationale
          : (shellPolicy.reason || guardian.rationale),
        matchedRuleId: guardian.matchedRuleId || "",
        matchedRuleTitle: guardian.matchedRuleTitle || "",
        explicitlyAllowed,
        bypassedByPolicy: guardian.bypassedByPolicy === true,
        requiresConfirm,
        requiredTier: shellPolicy.tier,
      };
    }

    if (act === "emergency_stop") {
      const enabled = params.enabled !== false;
      if (enabled) {
        stopGeneration++;
        usbFastPath.clear();
        for (const id of new Set([...sshTunnels.keys(), ...sshTunnelStarting.keys()])) stopSshTunnel(id);
      }
      st.emergencyStop = enabled;
      await saveState(st);
      await appendAudit({action: "emergency_stop", enabled, ok: true});
      onNotify("computerUse/emergencyStop", {enabled});
      return {ok: true, emergencyStop: st.emergencyStop};
    }

    if (act === "audit") {
      const [entries, integrity] = await Promise.all([
        readAudit(params.limit || 50),
        auditLog.verifyIntegrity().catch(err => ({
          verified: false,
          total: 0,
          valid: 0,
          tampered: 0,
          chainBreaks: 0,
          hmacMismatches: 0,
          errors: [{line: 0, reason: err?.message || String(err)}],
        })),
      ]);
      return {ok: true, entries, integrity};
    }

    if (act === "verify_audit") {
      const integrity = await auditLog.verifyIntegrity();
      return {ok: true, integrity};
    }

    if (act === "add" || act === "update") {
      const requestedId = String(params.id || "").trim();
      if (act === "update" && !requestedId) throw new Error("修改主机必须指定原主机 ID");
      const id = act === "update" ? requestedId : requestedId ? safeId(requestedId) : newHostId(st.hosts);
      if (!id) throw new Error("主机 ID 无效");
      const existingIdx = st.hosts.findIndex(h => h.id === id);
      const prev = existingIdx >= 0 ? st.hosts[existingIdx] : null;
      if (act === "add" && prev) throw new Error("主机 ID 已存在，请编辑原主机或更换 ID");
      if (act === "update" && !prev) throw new Error("主机不存在，请刷新后重试");
      const transport = String(params.transport || prev?.transport || "lan").toLowerCase();
      if (!VALID_TRANSPORTS.has(transport)) throw new Error(`不支持的传输模式：${transport}，可选 lan / usb / ssh / public / relay`);
      const permissionLevel = String(params.permissionLevel || prev?.permissionLevel || "operate").toLowerCase();
      if (!VALID_PERMISSIONS.has(permissionLevel)) throw new Error(`不支持的权限档位：${permissionLevel}，可选 observe / operate / admin`);
      const token = String(params.token || prev?.token || "").trim();
      if (!token) throw new Error("请提供电脑端生成的配对令牌。运行 galiais-pc-agent.mjs 可查看令牌");

      const hostObj = {
        id,
        name: String(params.name || prev?.name || id).trim(),
        os: String(params.os || prev?.os || "auto").trim().toLowerCase(),
        transport,
        address: String(params.address ?? prev?.address ?? (transport === "usb" ? "127.0.0.1" : "")).trim(),
        port: params.port !== undefined && params.port !== null && params.port !== "" ? Number(params.port) : (prev?.port ?? 29840),
        url: String(params.url ?? prev?.url ?? "").trim(),
        relayUrl: String(params.relayUrl ?? prev?.relayUrl ?? "").trim(),
        relaySecret: String(params.relaySecret ?? prev?.relaySecret ?? "").trim(),
        pairId: String(params.pairId ?? prev?.pairId ?? (transport === "relay" ? id : "")).trim(),
        engine: String(params.engine ?? prev?.engine ?? "").trim(),
        sshAlias: String(params.sshAlias ?? prev?.sshAlias ?? "").trim(),
        sshHost: String(params.sshHost ?? prev?.sshHost ?? "").trim(),
        sshPort: params.sshPort !== undefined && params.sshPort !== null && params.sshPort !== "" ? Number(params.sshPort) : (prev?.sshPort ?? 22),
        sshKeyPath: String(params.sshKeyPath ?? prev?.sshKeyPath ?? "").trim(),
        tls: params.tls !== undefined ? Boolean(params.tls) : Boolean(prev?.tls),
        tlsFingerprint: String(params.tlsFingerprint ?? prev?.tlsFingerprint ?? "").trim(),
        tlsInsecure: params.tlsInsecure !== undefined ? Boolean(params.tlsInsecure) : Boolean(prev?.tlsInsecure),
        mac: String(params.mac ?? prev?.mac ?? "").trim(),
        broadcast: String(params.broadcast ?? prev?.broadcast ?? "255.255.255.255").trim(),
        permissionLevel,
        allowForeground: params.allowForeground === undefined ? prev?.allowForeground === true : params.allowForeground === true,
        token,
        updatedAt: Date.now(),
      };
      if (sshDeployment || (prev?.sshDeployment && ["sshAlias", "transport", "address", "port", "token", "tlsFingerprint"]
        .every(key => hostObj[key] === prev[key]))) hostObj.sshDeployment = true;
      if (transport === "relay" && !hostObj.relaySecret) throw new Error("请填写中继密钥，并确保手机、电脑和中继服务器使用相同密钥");
      if (!Number.isInteger(hostObj.port) || hostObj.port < 1 || hostObj.port > 65535) throw new Error("电脑代理端口无效");
      if (!Number.isInteger(hostObj.sshPort) || hostObj.sshPort < 1 || hostObj.sshPort > 65535) throw new Error("SSH 端口无效");
      if (prev) {
        usbFastPath.delete(id);
        stopSshTunnel(id);
      }
      if (existingIdx >= 0) st.hosts[existingIdx] = hostObj;
      else st.hosts.push(hostObj);
      if (!st.defaultHostId || params.setDefault === true) st.defaultHostId = hostObj.id;
      await saveState(st);
      await appendAudit({action: `host_${act}`, hostId: hostObj.id, transport, permissionLevel, ok: true});
      onNotify("computerUse/changed", {reason: `host_${act}`, hostId: hostObj.id});
      return {ok: true, host: redactHost(hostObj), defaultHostId: st.defaultHostId};
    }

    if (act === "remove") {
      const host = resolveHost(st, params.hostId || params.id);
      stopSshTunnel(host.id);
      usbFastPath.delete(host.id);
      st.hosts = st.hosts.filter(h => h.id !== host.id);
      if (st.defaultHostId === host.id) st.defaultHostId = st.hosts[0]?.id || "";
      await saveState(st);
      await appendAudit({action: "host_remove", hostId: host.id, ok: true});
      onNotify("computerUse/changed", {reason: "host_remove", hostId: host.id});
      return {ok: true, removedId: host.id, defaultHostId: st.defaultHostId};
    }

    if (act === "set_default") {
      const host = resolveHost(st, params.hostId || params.id);
      st.defaultHostId = host.id;
      await saveState(st);
      onNotify("computerUse/changed", {reason: "set_default", hostId: host.id});
      return {ok: true, defaultHostId: st.defaultHostId};
    }

    if (act === "set_permission") {
      const host = resolveHost(st, params.hostId || params.id);
      const lvl = String(params.permissionLevel || "").trim().toLowerCase();
      if (!VALID_PERMISSIONS.has(lvl)) throw new Error("权限档位必须是 observe / operate / admin");
      host.permissionLevel = lvl;
      host.updatedAt = Date.now();
      await saveState(st);
      await appendAudit({action: "host_set_permission", hostId: host.id, permissionLevel: lvl, ok: true});
      onNotify("computerUse/changed", {reason: "set_permission", hostId: host.id});
      return {ok: true, host: redactHost(host)};
    }

    if (act === "ssh_tunnel_start") {
      const host = resolveHost(st, params.hostId || params.id);
      const localPort = await ensureSshTunnel(host);
      return {ok: true, hostId: host.id, localPort};
    }

    if (act === "ssh_tunnel_stop") {
      const host = resolveHost(st, params.hostId || params.id);
      return {ok: true, hostId: host.id, stopped: stopSshTunnel(host.id)};
    }

    if (act === "ping") {
      const host = resolveHost(st, params.hostId || params.id);
      const started = Date.now();
      const generation = stopGeneration;
      const checkCurrent = () => {
        if (generation !== stopGeneration || st.emergencyStop || !st.hosts.includes(host)) throw new Error("连接已停止或配置已变更");
      };
      const {via, data} = await callPcRpc(host, "agent/ping", {}, 10_000, checkCurrent);
      checkCurrent();
      let dirty = false;
      if (data?.platform && host.os === "auto") {
        host.os = data.platform;
        dirty = true;
      }
      if (data?.engine && host.engine !== data.engine) {
        host.engine = data.engine;
        dirty = true;
      }
      if (dirty) await saveState(st);
      return {ok: true, hostId: host.id, via, latencyMs: Date.now() - started, remote: data};
    }

    if (act === "discover_lan") {
      const discovered = await discoverLanDesktops({timeoutMs: params.timeoutMs || 1600, port: params.discoveryPort || 29841});
      return {ok: true, hosts: discovered};
    }

    if (act === "discover_usb") {
      const timeoutMs = Math.max(400, Math.min(5000, Number(params.timeoutMs) || 1200));
      const portSet = new Set();
      if (Array.isArray(params.ports)) {
        for (const p of params.ports) {
          const n = Number(p);
          if (Number.isInteger(n) && n >= 1 && n <= 65535) portSet.add(n);
        }
      }
      if (!portSet.size) {
        portSet.add(29840);
        for (const h of st.hosts) {
          const n = Number(h.port);
          if (Number.isInteger(n) && n >= 1 && n <= 65535) portSet.add(n);
        }
      }
      const generation = stopGeneration;
      const oldLinks = new Map(usbFastPath);
      const probes = await Promise.all([...portSet].map(p => probeUsbLocalPort(p, timeoutMs)));
      const found = probes.filter(Boolean);
      const activeMatchedIds = new Set();
      const results = [];

      for (const item of found) {
        if (generation !== stopGeneration || st.emergencyStop) break;
        const matched = matchSavedHostForUsb(item, st.hosts);
        let verified = false;
        let latencyMs = 0;
        if (matched) {
          const started = Date.now();
          const scheme = item.tls ? "https" : "http";
          const usbEp = {
            rpcUrl: `${scheme}://127.0.0.1:${item.port}/rpc`,
            healthUrl: `${scheme}://127.0.0.1:${item.port}/health`,
            via: "usb(auto)",
          };
          try {
            const usbFp = item.tls
              ? (matched.transport === "relay" ? (item.tlsFingerprint || "") : (matched.tlsFingerprint || item.tlsFingerprint || ""))
              : "";
            const ping = await callPcRpcDirect(
              matched,
              usbEp,
              "agent/ping",
              {},
              Math.max(timeoutMs, 2500),
              () => {},
              usbFp,
            );
            if (generation !== stopGeneration || st.emergencyStop || !st.hosts.includes(matched)) continue;
            const expectedPair = item.pairId || matched.pairId;
            if (expectedPair && ping.data?.pairId && ping.data.pairId !== expectedPair) throw new Error("USB 配对标识不一致");
            item.emergencyStopActive = ping.data?.emergencyStopActive === true;
            item.permissionLevel = ping.data?.permissionLevel || item.permissionLevel;
            verified = true;
            latencyMs = Date.now() - started;
            activeMatchedIds.add(matched.id);
            if (usbFastPath.get(matched.id) === oldLinks.get(matched.id)) {
              usbFastPath.set(matched.id, {
                port: item.port,
                tls: item.tls,
                tlsFingerprint: usbFp,
                opIdInstance: ping.data?.opIdInstance,
                verifiedAt: Date.now(),
              });
            }
          } catch {}
        }
        results.push({
          ...item,
          matchedHostId: verified && matched ? matched.id : "",
          matchedHostName: verified && matched ? matched.name : "",
          verified,
          latencyMs,
        });
      }
      for (const [hid, link] of oldLinks) {
        if (portSet.has(link.port) && usbFastPath.get(hid) === link) usbFastPath.delete(hid);
      }
      if (results.length > 0) {
        onNotify("computerUse/usbDetected", {hosts: results, matchedHostIds: [...activeMatchedIds]});
      }
      return {ok: true, hosts: results, matchedHostIds: [...activeMatchedIds]};
    }

    if (act === "qr_pair") {
      if (origin !== "ui") throw new Error("请在应用内扫码连接");
      const generation = stopGeneration;
      const active = () => {
        if (generation !== stopGeneration || st.emergencyStop) throw new Error("已急停，扫码连接已取消");
      };
      active();
      const start = Date.now();
      const verified = await redeemComputerQr(params, {httpJsonRequest, callPcRpcDirect, active});
      active();
      const saved = saveVerifiedRoute(st.hosts, verified, newHostId);
      if (!st.defaultHostId) st.defaultHostId = saved.id;
      usbFastPath.delete(saved.id);
      await saveState(st);
      const latencyMs = Date.now() - start;
      await appendAudit({action: "qr_pair", hostId: saved.id, via: saved.transport, ok: true, ms: latencyMs});
      onNotify("computerUse/changed", {reason: "qr_pair", hostId: saved.id});
      return {ok: true, verified: true, latencyMs, host: redactHost(saved)};
    }

    if (act === "usb_fetch_token" || act === "usb_auto_pair") {
      if (st.emergencyStop) throw new Error("已开启急停，请先解除急停后再配对");
      const port = Number(params.port ?? 29840);
      if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("USB 端口无效");
      const timeoutMs = Math.max(600, Math.min(5000, Number(params.timeoutMs) || 1800));
      const generation = stopGeneration;
      const checkPairing = () => {
        if (generation !== stopGeneration || st.emergencyStop) throw new Error("已急停，USB 配对已取消");
      };
      const detected = await probeUsbLocalPort(port, timeoutMs);
      checkPairing();
      if (!detected) {
        throw new Error(`未在 USB 通道 127.0.0.1:${port} 检测到电脑代理，请确认数据线已连接、已开启 USB 调试且电脑代理正在运行`);
      }
      if (detected.emergencyStopActive) throw new Error("电脑端已开启急停保护，请先解除急停");
      const scheme = detected.tls ? "https" : "http";
      const reqPairId = String(params.pairId || detected.pairId || "").trim();
      if (reqPairId && detected.pairId && reqPairId !== detected.pairId) throw new Error("USB 配对标识已变更，请重新发现");
      const claim = await probeLoopbackPost(
        scheme,
        port,
        "/usb-pair-token",
        reqPairId ? {pairId: reqPairId} : {},
        {"x-galiais-usb-pair": "1"},
        timeoutMs,
      );
      checkPairing();
      if (!claim || claim.status !== 200 || !claim.json || claim.json.ok !== true || !String(claim.json.token || "").trim()) {
        const reason = claim?.json?.error || (claim?.status === 404
          ? "当前电脑代理版本暂不支持 USB 自动获取配对令牌，请更新电脑代理或手动粘贴配对 JSON"
          : claim?.status === 403
            ? "电脑代理拒绝了 USB 自动配对（可能启用了 --no-usb-autopair 或急停）"
            : "通过 USB 获取配对令牌失败");
        throw new Error(reason);
      }
      const cj = claim.json;
      if (reqPairId && reqPairId !== (cj.pairId || detected.pairId)) throw new Error("USB 配对标识已变更，请重新发现");
      const token = String(cj.token).trim();
      const tls = detected.tls || Boolean(cj.tls);
      const tlsFingerprint = normFp(cj.tlsFingerprint || claim.peerFp || detected.tlsFingerprint);
      const tempHost = {
        name: String(params.name || cj.name || detected.name || cj.hostname || "USB 电脑").trim(),
        os: String(params.os || cj.os || detected.os || "auto").trim().toLowerCase(),
        transport: "usb",
        address: "127.0.0.1",
        port,
        url: "",
        relayUrl: "",
        relaySecret: "",
        pairId: String(cj.pairId || detected.pairId || "").trim(),
        engine: String(cj.engine || detected.engine || "").trim(),
        sshAlias: "",
        sshHost: "",
        sshPort: 22,
        sshKeyPath: "",
        tls,
        tlsFingerprint,
        tlsInsecure: false,
        mac: String(cj.mac || detected.mac || "").trim(),
        broadcast: "255.255.255.255",
        permissionLevel: VALID_PERMISSIONS.has(String(params.permissionLevel || cj.permissionLevel || detected.permissionLevel).toLowerCase())
          ? String(params.permissionLevel || cj.permissionLevel || detected.permissionLevel).toLowerCase()
          : "operate",
        allowForeground: params.allowForeground === true,
        token,
        updatedAt: Date.now(),
      };
      const started = Date.now();
      const usbEp = {
        rpcUrl: `${scheme}://127.0.0.1:${port}/rpc`,
        healthUrl: `${scheme}://127.0.0.1:${port}/health`,
        via: "usb(auto)",
      };
      const ping = await callPcRpcDirect(tempHost, usbEp, "agent/ping", {}, Math.max(timeoutMs, 2500), checkPairing, tls ? tlsFingerprint : "");
      checkPairing();
      if (ping.data?.pairId && tempHost.pairId && ping.data.pairId !== tempHost.pairId) throw new Error("USB 配对标识已变更，请重新发现");
      if (ping.data?.emergencyStopActive) throw new Error("电脑端已开启急停保护，请先解除急停");
      tempHost.pairId ||= ping.data?.pairId || "";
      const latencyMs = Date.now() - started;

      if (act === "usb_fetch_token") {
        tempHost.id = newHostId(st.hosts);
        await appendAudit({action: "usb_fetch_token", hostId: tempHost.id, via: "usb(auto)", ok: true, ms: latencyMs});
        return {
          ok: true,
          verified: true,
          latencyMs,
          host: {
            id: tempHost.id,
            name: tempHost.name,
            os: ping.data?.platform || tempHost.os,
            transport: "usb",
            address: "127.0.0.1",
            port: tempHost.port,
            pairId: tempHost.pairId,
            tls: tempHost.tls,
            tlsFingerprint: tempHost.tlsFingerprint,
            mac: tempHost.mac,
            permissionLevel: ping.data?.permissionLevel || tempHost.permissionLevel,
            engine: ping.data?.engine || tempHost.engine,
            token,
          },
        };
      }

      // 从查重到写入保持同步，避免并发配对为同一设备分配两条记录。
      const matched = matchSavedHostForUsb(tempHost, st.hosts);
      const savedHost = matched ? {...matched} : {...tempHost, id: newHostId(st.hosts)};
      if (savedHost.transport === "usb") Object.assign(savedHost, {port, tls, tlsFingerprint});
      savedHost.pairId ||= tempHost.pairId;
      savedHost.mac ||= tempHost.mac;
      if (ping.data?.platform && savedHost.os === "auto") savedHost.os = ping.data.platform;
      if (ping.data?.engine) savedHost.engine = ping.data.engine;
      savedHost.updatedAt = Date.now();
      if (matched) st.hosts[st.hosts.indexOf(matched)] = savedHost;
      else st.hosts.push(savedHost);
      if (!st.defaultHostId || params.setDefault !== false) st.defaultHostId = savedHost.id;
      usbFastPath.set(savedHost.id, {
        port,
        tls: tempHost.tls,
        tlsFingerprint: tempHost.tls ? tempHost.tlsFingerprint : "",
        opIdInstance: ping.data?.opIdInstance,
        verifiedAt: Date.now(),
      });
      await saveState(st);
      await appendAudit({action: "usb_auto_pair", hostId: savedHost.id, via: "usb(auto)", ok: true, ms: latencyMs});
      onNotify("computerUse/changed", {reason: "usb_auto_pair", hostId: savedHost.id});
      return {ok: true, verified: true, latencyMs, host: redactHost(savedHost), defaultHostId: st.defaultHostId};
    }

    if (act === "build_status") {
      return await getBuildStatus(home);
    }

    if (act === "install_toolchain") {
      return await installGoToolchain({
        home,
        onProgress: evt => onNotify("computerUse/buildProgress", evt),
      });
    }

    if (act === "build_native") {
      const res = await buildNativeAgent({
        home,
        os: params.os,
        arch: params.arch,
        all: params.all === true,
        force: params.force === true,
        onProgress: evt => onNotify("computerUse/buildProgress", evt),
      });
      await appendAudit({action: "build_native", targets: res.results.map(r => `${r.os}/${r.arch}`), ok: true});
      return res;
    }

    if (act === "deploy_ssh") {
      const res = await deploySsh({
        home,
        sshAlias: params.sshAlias,
        name: params.name,
        port: params.port || 29840,
        permissionLevel: params.permissionLevel || "operate",
        transport: params.transport || "ssh",
        autoTls: params.autoTls === true,
        installService: params.installService !== false,
        forceRebuild: params.force === true,
        autoInstallToolchain: params.autoInstallToolchain !== false,
        onProgress: evt => onNotify("computerUse/buildProgress", evt),
        registerHost: spec => hostsAction(spec, {sshDeployment: true}),
        pingHost: hid => hostsAction({action: "ping", hostId: hid}),
      });
      await appendAudit({action: "deploy_ssh", sshAlias: params.sshAlias, remoteOs: res.remoteOs, remoteArch: res.remoteArch, ok: true});
      return res;
    }

    throw new Error(`未知 hosts 动作：${act}`);
  }

  async function execute(toolAction, params = {}, {origin = "ui"} = {}) {
    if (toolAction === "hosts") return await hostsAction(params, {origin});
    if (toolAction === "wake") {
      const st = await loadState();
      if (st.emergencyStop) throw new Error("电脑操控已暂停，请在手机上恢复后重试");
      let mac = String(params.mac || "").trim();
      let broadcast = String(params.broadcast || "255.255.255.255").trim();
      let port = Number(params.port) || 9;
      if (origin === "mcp") {
        const host = resolveHost(st, params.hostId);
        if ((host.permissionLevel || host.permission) === "observe") throw new Error("主机处于只读观察模式，已拦截网络唤醒操作");
        mac = String(host.mac || "").trim();
        broadcast = String(host.broadcast || "255.255.255.255").trim();
        port = port === 7 ? 7 : 9;
      } else if (!mac && (params.hostId || st.defaultHostId)) {
        const host = resolveHost(st, params.hostId);
        mac = host.mac;
        if (host.broadcast) broadcast = host.broadcast;
      }
      if (!mac) throw new Error("请提供电脑网卡 MAC 地址，或在主机配置中填写 mac");
      const res = await sendWakeOnLan({mac, broadcast, port, repeat: Math.min(5, Math.max(1, Number(params.repeat) || 3))});
      await appendAudit({action: "wake", mac, broadcast, origin, ok: true});
      return res;
    }

    const st = await loadState();
    if (st.emergencyStop) throw new Error("电脑操控已暂停，请在手机上恢复后重试");
    const generation = stopGeneration;

    const host = resolveHost(st, params.hostId);
    // Android pins remote control to the saved record, even if its ID is also a different PC's name.
    if (params.expectedHostUpdatedAt != null &&
        (params.hostId !== host.id || params.expectedHostUpdatedAt !== (host.updatedAt ?? 0))) {
      throw new Error("主机配置已更换，请重新选择电脑");
    }
    const background = origin === "mcp" && host.allowForeground !== true;
    const dedicated = background && ["screenshot", "ui_tree", "window", "mouse", "keyboard", "observe"].includes(toolAction);
    if (background && !dedicated && !["browser", "files", "shell", "system", "process", "clipboard", "multicursor"].includes(toolAction)) {
      throw new Error("此主机仅允许后台操作。请使用后台浏览器、命令或文件通道，或在主机设置中开启「允许 Agent 控制当前桌面」。");
    }
    const policy = classifyPcActionPolicy(toolAction, params);
    const guardPolicy = normalizeGuardPolicy(st.guardPolicy);
    const tierCheck = (guardPolicy.enabled && guardPolicy.sensitiveAppGuard)
      ? evaluateAppTier({
        appName: params?.appName || params?.app || "",
        windowTitle: params?.windowTitle || params?.title || "",
        isPassword: params?.isPassword === true,
        secureInput: params?.secureInput === true,
        platform: "desktop",
      })
      : {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
    if (!tierCheck.allowed) {
      await appendAudit({action: toolAction, hostId: host.id, origin, blocked: "app_tier_hard_deny", reason: tierCheck.reason, params: redactParamsForAudit(params)});
      throw new Error(`${tierCheck.reason}。如需调整，请在「电脑操控 → 安全审计」中修改敏感窗口防护开关。`);
    }
    const guardian = await reviewToolAction(`pc/${toolAction}`, params || {}, {policy: guardPolicy}).catch(err => ({
      verdict: "denied",
      matchedRuleId: "guardian_fail_closed",
      reason: `安全守护评估异常，已按 Fail-Closed 拦截：${err?.message || err}`,
    }));
    if (guardian?.verdict === "denied") {
      await appendAudit({
        action: toolAction,
        hostId: host.id,
        origin,
        blocked: "guardian_denied",
        ruleId: guardian.matchedRuleId || "",
        reason: guardian.rationale,
        params: redactParamsForAudit(params),
      });
      const ruleTag = guardian.matchedRuleTitle ? `（${guardian.matchedRuleTitle}）` : "";
      throw new Error(`电脑操控安全护栏已拦截${ruleTag}：${guardian.rationale}。如需改为弹窗确认或放行，请在「电脑操控 → 安全审计」中调整命令护栏规则或关闭对应开关。`);
    }
    const explicitlyAllowed = !guardPolicy.enabled || guardian?.explicitlyAllowedByPolicy === true;
    const effectiveHighRisk = explicitlyAllowed
      ? false
      : (policy.highRisk || tierCheck.requiresConfirm || guardian?.verdict === "require_confirm");
    const effectiveReason = guardian?.rationale && guardian?.findings?.length
      ? guardian.rationale
      : (policy.reason || tierCheck.reason || guardian?.rationale || "高危电脑操作");
    const assertControlActive = () => {
      if (stateCache?.emergencyStop || generation !== stopGeneration) throw new Error("电脑操控已停止，请重新发起操作");
      const currentHost = stateCache?.hosts.find(item => item.id === host.id);
      if (currentHost !== host || tierRank(currentHost.permissionLevel || "operate") < tierRank(policy.tier)) {
        throw new Error("主机配置或权限已变更，请重新发起操作");
      }
    };
    if (tierRank(host.permissionLevel || "operate") < tierRank(policy.tier)) {
      await appendAudit({action: toolAction, hostId: host.id, origin, blocked: "permission", required: policy.tier, current: host.permissionLevel, params: redactParamsForAudit(params)});
      throw new Error(`权限不足：主机「${host.name}」当前档位为 ${host.permissionLevel}，此操作需要 ${policy.tier} 权限。`);
    }
    let effectiveParams = params && typeof params === "object" ? {...params} : {};
    delete effectiveParams.expectedHostUpdatedAt;
    if (origin === "mcp") {
      delete effectiveParams.confirmHighRisk;
      delete effectiveParams.bypassSensitiveAppGuard;
    }
    if (!guardPolicy.enabled || !guardPolicy.sensitiveAppGuard) {
      effectiveParams = {...effectiveParams, bypassSensitiveAppGuard: true};
    }
    if (explicitlyAllowed && policy.highRisk) {
      // 用户已在应用内安全护栏显式放行或关闭护栏，同步向电脑代理声明已确认，避免电脑端二次 403 拦截
      effectiveParams = {...effectiveParams, confirmHighRisk: true};
    }
    if (effectiveHighRisk && effectiveParams.confirmHighRisk !== true) {
      if (typeof onApproveHighRisk === "function") {
        const summary = toolAction === "shell"
          ? String(effectiveParams.command || "").slice(0, 200)
          : toolAction === "files"
            ? `${effectiveParams.action}: ${effectiveParams.path || ""}`
            : toolAction === "process"
              ? `kill pid=${effectiveParams.pid || ""} name=${effectiveParams.name || ""}`
              : `${toolAction}.${effectiveParams.action || ""}`;
        const decision = await onApproveHighRisk({
          hostId: host.id,
          hostName: host.name,
          action: toolAction,
          subAction: String(effectiveParams.action || ""),
          reason: effectiveReason,
          summary,
          ruleTitle: guardian?.matchedRuleTitle || "",
          riskLevel: guardian?.riskLevel || (policy.highRisk ? "high" : "medium"),
          requiresDwellMs: Math.max(tierCheck.dwellMs || 0, guardian?.requiresDwellMs || 0, policy.highRisk ? 500 : 0),
        }).catch(err => ({approved: false, error: err?.message || "审批已取消"}));
        if (decision?.approved === true) {
          effectiveParams = {...effectiveParams, confirmHighRisk: true};
          await appendAudit({action: toolAction, hostId: host.id, origin, approvedByUser: true, summary});
        } else {
          await appendAudit({action: toolAction, hostId: host.id, origin, blocked: "high_risk_denied", reason: effectiveReason, params: redactParamsForAudit(effectiveParams)});
          throw new Error(`用户拒绝高危电脑操作：${effectiveReason || toolAction}`);
        }
      } else {
        await appendAudit({action: toolAction, hostId: host.id, origin, blocked: "high_risk_unconfirmed", reason: effectiveReason, params: redactParamsForAudit(effectiveParams)});
        throw new Error(`高危操作已拦截：${effectiveReason || "该操作具有高风险"}。请由用户在 App 界面审批确认后再执行。`);
      }
    }

    const started = Date.now();
    // 手机工作区 <-> 电脑文件双向流式分片同步（优先 512KB 低内存分片流，最高支持 256MB；老版本代理自动回退单次 base64）
    if (toolAction === "files" && String(effectiveParams.action || "").toLowerCase() === "pull") {
      const localPath = await resolveSafeTransferPath(effectiveParams.localPath, {
        allowMissing: true,
        allowSensitiveConfigDirs: false,
        accessMode: "write",
      });
      await fs.mkdir(path.dirname(localPath), {recursive: true});
      const tmpLocal = `${localPath}.part-${randomBytes(4).toString("hex")}`;
      let totalBytes = 0;
      let via = "";
      let remotePath = effectiveParams.path || "";
      let usedChunked = false;
      try {
        const first = await callPcRpc(host, "pc/files", {...effectiveParams, action: "read_chunk", offset: 0, length: FILE_CHUNK_BYTES}, 60_000, assertControlActive);
        usedChunked = true;
        via = first.via;
        remotePath = first.data.path || remotePath;
        const totalSize = Number(first.data.totalSize ?? first.data.size ?? 0);
        if (totalSize > MAX_STREAM_TRANSFER_BYTES) throw new Error(`远端文件超过 256 MB，无法流式下载`);
        const fh = await fs.open(tmpLocal, "w", 0o644);
        try {
          let curData = first.data;
          let offset = 0;
          while (true) {
            assertControlActive();
            const chunkBuf = Buffer.from(String(curData.base64 || ""), "base64");
            if (chunkBuf.length > 0) {
              await fh.write(chunkBuf, 0, chunkBuf.length, offset);
              offset += chunkBuf.length;
              totalBytes = offset;
            }
            if (curData.eof === true || chunkBuf.length === 0 || (totalSize > 0 && offset >= totalSize)) break;
            if (offset >= MAX_STREAM_TRANSFER_BYTES) throw new Error("拉取字节数超过 256MB 安全上限");
            const next = await callPcRpc(host, "pc/files", {...effectiveParams, action: "read_chunk", offset, length: FILE_CHUNK_BYTES}, 60_000, assertControlActive);
            curData = next.data;
          }
        } finally {
          await fh.close();
        }
        assertControlActive();
        await fs.rename(tmpLocal, localPath);
      } catch (chunkErr) {
        await fs.rm(tmpLocal, {force: true}).catch(() => {});
        const msg = String(chunkErr?.message || "");
        if (usedChunked || !/未知|unsupported|unknown/i.test(msg)) throw chunkErr;
        // 兼容旧版电脑代理回退
        const fallback = await callPcRpc(host, "pc/files", {...effectiveParams, action: "read_base64"}, 60_000, assertControlActive);
        via = fallback.via;
        remotePath = fallback.data.path || remotePath;
        const buf = Buffer.from(String(fallback.data.base64 || ""), "base64");
        assertControlActive();
        await fs.writeFile(localPath, buf);
        totalBytes = buf.length;
      }
      await appendAudit({action: "files.pull", hostId: host.id, via, bytes: totalBytes, chunked: usedChunked, ms: Date.now() - started, ok: true});
      return {ok: true, hostId: host.id, via, remotePath, localPath, bytes: totalBytes, chunked: usedChunked};
    }
    if (toolAction === "files" && String(effectiveParams.action || "").toLowerCase() === "push") {
      const localPath = await resolveSafeTransferPath(effectiveParams.localPath, {
        allowMissing: false,
        allowSensitiveConfigDirs: false,
        accessMode: "read",
      });
      const stat = await fs.stat(localPath);
      if (!stat.isFile()) throw new Error("仅支持推送普通文件，不支持直接推送目录或特殊文件");
      if (stat.size > MAX_STREAM_TRANSFER_BYTES) throw new Error("单次流式推送文件上限 256MB");
      let via = "";
      let remotePath = effectiveParams.path || "";
      const transferId = randomUUID();
      const fh = await fs.open(localPath, "r");
      try {
        const buf = Buffer.allocUnsafe(Math.min(FILE_CHUNK_BYTES, Math.max(1, stat.size)));
        let offset = 0;
        let chunkIndex = 0;
        while (offset < stat.size || (stat.size === 0 && chunkIndex === 0)) {
          assertControlActive();
          const toRead = stat.size === 0 ? 0 : Math.min(buf.length, stat.size - offset);
          const {bytesRead} = toRead > 0 ? await fh.read(buf, 0, toRead, offset) : {bytesRead: 0};
          if (toRead && !bytesRead) throw new Error("上传期间本地文件长度发生变化");
          const sliceB64 = bytesRead > 0 ? buf.subarray(0, bytesRead).toString("base64") : "";
          const res = await callPcRpc(host, "pc/files", {
            ...effectiveParams,
            action: "write_chunk_atomic", transferId, totalSize: stat.size,
            offset, truncate: chunkIndex === 0, eof: offset + bytesRead >= stat.size, base64: sliceB64,
          }, 60_000, assertControlActive);
          if (res.data.bytes !== bytesRead || res.data.offset !== offset) throw new Error("电脑端分片确认长度不匹配");
          via = res.via;
          remotePath = res.data.path || remotePath;
          offset += bytesRead;
          chunkIndex++;
          if (stat.size === 0) break;
        }
      } catch (error) {
        await callPcRpc(host, "pc/files", {path: effectiveParams.path, action: "write_chunk_atomic", transferId, cancel: true}, 3000, assertControlActive).catch(() => {});
        throw error;
      } finally {
        await fh.close();
      }
      await appendAudit({action: "files.push", hostId: host.id, via, bytes: stat.size, chunked: true, ms: Date.now() - started, ok: true});
      return {ok: true, hostId: host.id, via, localPath, remotePath, bytes: stat.size, chunked: true};
    }

    if (toolAction === "multicursor") {
      const mcOp = String(effectiveParams.action || effectiveParams.operation || "status").trim().toLowerCase();
      const syncDesktopBestEffort = async (rpcParams, timeoutMs = 3500) => {
        try {
          const res = await callPcRpc(host, "pc/multicursor", rpcParams, timeoutMs, assertControlActive);
          return {synced: true, via: res.via, data: res.data};
        } catch (err) {
          return {synced: false, via: "hub", error: err?.message || String(err), data: null};
        }
      };
      if (mcOp === "swarm_status") {
        const synced = await syncDesktopBestEffort({action: "status"}, 3000);
        return {...swarmStore.snapshot(host.id, synced.data), desktopSynced: synced.synced, via: synced.via};
      }
      if (mcOp === "configure") {
        const snap = swarmStore.configure(host.id, {
          totalCursors: effectiveParams.totalCursors,
          concurrencyLimit: effectiveParams.concurrencyLimit,
        });
        const synced = await syncDesktopBestEffort({action: "configure", maxAgents: 0, concurrencyLimit: snap.concurrencyLimit});
        await appendAudit({action: "multicursor.configure", hostId: host.id, totalCursors: snap.totalCursors, concurrencyLimit: snap.concurrencyLimit, ok: true});
        return {...snap, desktopSynced: synced.synced, via: synced.via};
      }
      if (mcOp === "allocate") {
        const snap = swarmStore.allocate(host.id, effectiveParams.allocations || [], {strategy: effectiveParams.strategy || "exact"});
        await appendAudit({action: "multicursor.allocate", hostId: host.id, count: snap.allocations.length, ok: true});
        return {...snap, desktopSynced: false, via: "hub"};
      }
      if (mcOp === "rebalance" || mcOp === "group_rebalance") {
        const snap = swarmStore.rebalance(host.id, {strategy: effectiveParams.strategy || "proportional"});
        await appendAudit({action: `multicursor.${mcOp}`, hostId: host.id, ok: true});
        return {...snap, desktopSynced: false, via: "hub"};
      }
      if (mcOp === "group_create" || mcOp === "group_update") {
        const rawGrp = effectiveParams.group && typeof effectiveParams.group === "object" ? effectiveParams.group : effectiveParams;
        const res = swarmStore.upsertGroup(host.id, rawGrp);
        await appendAudit({action: `multicursor.${mcOp}`, hostId: host.id, groupId: res.group.groupId, ok: true});
        return {ok: true, ...res, via: "hub"};
      }
      if (mcOp === "group_delete") {
        const snap = swarmStore.deleteGroup(host.id, effectiveParams.groupId);
        await appendAudit({action: "multicursor.group_delete", hostId: host.id, groupId: effectiveParams.groupId, ok: true});
        return {...snap, via: "hub"};
      }
      if (mcOp === "group_pause" || mcOp === "group_resume") {
        const res = swarmStore.setGroupPaused(host.id, effectiveParams.groupId, mcOp === "group_pause");
        const synced = await syncDesktopBestEffort({action: mcOp, groupId: effectiveParams.groupId || ""});
        await appendAudit({action: `multicursor.${mcOp}`, hostId: host.id, groupId: effectiveParams.groupId || "", ok: true});
        return {ok: true, ...res, desktopSynced: synced.synced, via: synced.via};
      }
      if (mcOp === "group_clear") {
        const synced = await syncDesktopBestEffort({action: "group_clear", groupId: effectiveParams.groupId || ""});
        const confirmed = synced.synced && synced.data?.ok === true;
        await appendAudit({action: "multicursor.group_clear", hostId: host.id, groupId: effectiveParams.groupId || "", ok: confirmed});
        if (!confirmed) throw new Error("桌面未确认清空结果，请刷新核对");
        return {ok: true, ...(synced.data || {}), swarm: swarmStore.snapshot(host.id), desktopSynced: synced.synced, via: synced.via};
      }
      if (mcOp === "assign") {
        const res = swarmStore.assignCursors(host.id, effectiveParams);
        await appendAudit({action: "multicursor.assign", hostId: host.id, updated: res.updated, ok: true});
        return {ok: true, ...res, via: "hub"};
      }
      if (mcOp === "cursor_update" || mcOp === "cursor_pause" || mcOp === "cursor_resume") {
        const patch = {...effectiveParams};
        if (mcOp === "cursor_pause") patch.paused = true;
        if (mcOp === "cursor_resume") patch.paused = false;
        const res = swarmStore.updateCursor(host.id, effectiveParams.agentId, patch);
        const synced = await syncDesktopBestEffort({
          action: mcOp,
          agentId: res.cursor.agentId,
          label: res.cursor.label,
          color: res.cursor.color,
          groupId: res.cursor.groupId,
          providerId: res.cursor.providerId,
          engine: res.cursor.engine,
          model: res.cursor.model,
          role: res.cursor.role,
          priority: res.cursor.priority,
          paused: res.cursor.paused,
          speed: res.cursor.speed,
          badgeStyle: res.cursor.badgeStyle,
        });
        await appendAudit({action: `multicursor.${mcOp}`, hostId: host.id, agentId: res.cursor.agentId, ok: true});
        return {ok: true, ...res, desktopSynced: synced.synced, via: synced.via};
      }
      if (mcOp === "batch" && Array.isArray(effectiveParams.steps)) {
        const enrichedSteps = [];
        for (const step of effectiveParams.steps) {
          if (step && typeof step === "object" && step.agentId) {
            const chk = swarmStore.checkExecutionAllowed(host.id, step.agentId);
            if (!chk.allowed) throw new Error(chk.reason);
            enrichedSteps.push(swarmStore.enrichParamsForCursor(host.id, step));
          } else {
            enrichedSteps.push(step);
          }
        }
        effectiveParams = {...effectiveParams, steps: enrichedSteps};
      } else if (effectiveParams.agentId && !["status", "list", "clear", "remove", "release"].includes(mcOp)) {
        const chk = swarmStore.checkExecutionAllowed(host.id, effectiveParams.agentId);
        if (!chk.allowed) throw new Error(chk.reason);
        effectiveParams = swarmStore.enrichParamsForCursor(host.id, effectiveParams);
      }
    }

    const rpcTimeout = toolAction === "shell"
      ? Math.max(15_000, Math.min(180, Number(effectiveParams.timeoutSec) || 30) * 1000 + 5_000)
      : 45_000;
    try {
      const {hostId: _hid, ...forwardParams} = effectiveParams || {};
      const rpc = dedicated ? `workspace/${toolAction}` : background && toolAction === "browser" ? "pc/background_browser" : `pc/${toolAction}`;
      let via = "";
      let data = null;
      try {
        const res = await callPcRpc(host, rpc, forwardParams, rpcTimeout, assertControlActive);
        via = res.via;
        data = res.data;
      } catch (rpcErr) {
        // Legacy PC agent fallback: synthesize `observe` using core screenshot + ui_tree + monitors RPCs
        const isNotFound = /404|未知电脑代理方法/.test(String(rpcErr?.message || ""));
        if (dedicated || !isNotFound || toolAction !== "observe") throw rpcErr;
        const shot = forwardParams.includeScreenshot !== false
          ? await callPcRpc(host, "pc/screenshot", {maxWidth: forwardParams.maxWidth || 1080, quality: forwardParams.quality || 68, monitor: forwardParams.monitor ?? 0}, rpcTimeout, assertControlActive)
          : {via: "fallback", data: {}};
        const tree = forwardParams.includeUiTree !== false
          ? await callPcRpc(host, "pc/ui_tree", {maxNodes: 100}, rpcTimeout, assertControlActive).catch(() => ({data: {nodes: []}}))
          : {data: null};
        const mons = await callPcRpc(host, "pc/system", {action: "monitors"}, 10_000, assertControlActive).catch(() => ({data: {monitors: []}}));
        via = shot.via || "legacy";
        data = {
          ok: true,
          target: "pc",
          legacyFallback: true,
          observationRevision: Date.now(),
          monitors: mons.data?.monitors || [],
          uiTree: tree.data,
          ...(shot.data || {}),
        };
      }
      const ok = data?.nacked !== true && data?.ok !== false;
      await appendAudit({
        action: toolAction, hostId: host.id, via, params: redactParamsForAudit(forwardParams), ms: Date.now() - started, ok,
        ...(!ok && {blocked: data?.nacked === true ? "input_nack" : "remote_refused"}),
      });
      const rawImg = data && typeof data === "object" ? (data.imageBase64 || data.base64) : "";
      if (data && typeof data === "object" && typeof rawImg === "string" && rawImg.length > 0) {
        const {imageBase64: _ib, base64: _b64, mimeType, mime, ...rest} = data;
        return {
          ...rest,
          hostId: host.id,
          via,
          _mcpImageBase64: rawImg,
          _mcpMimeType: mimeType || mime || "image/jpeg",
        };
      }
      if (toolAction === "ui_tree" && effectiveParams.diff === true && data && typeof data === "object") {
        const rawTree = Array.isArray(data.nodes) ? data.nodes : (data.tree || data.elements || null);
        if (rawTree) {
          const appCtx = String(data.activeWindow || data.windowTitle || data.appName || "");
          const diffed = axBaselines.diffOrFull(`${host.id}:${appCtx}`, rawTree, {
            appContext: appCtx,
            forceFull: effectiveParams.forceFull === true,
          });
          return {...data, hostId: host.id, via, uiTreeDiff: diffed, nodes: diffed.mode === "full" ? diffed.nodes : undefined};
        }
      }
      return {...(data && typeof data === "object" ? data : {result: data}), hostId: host.id, via};
    } catch (err) {
      await appendAudit({action: toolAction, hostId: host.id, params: redactParamsForAudit(params), ms: Date.now() - started, ok: false, error: redactAndClip(err?.message || String(err), 500)});
      throw err;
    }
  }

  return {
    hosts: hostsAction,
    execute,
    swarm: swarmStore,
    getGuardPolicy: async () => serializeGuardPolicy((await loadState()).guardPolicy),
    wake: params => execute("wake", params),
    dispose: () => {
      for (const hid of [...sshTunnels.keys()]) stopSshTunnel(hid);
    },
  };
}
