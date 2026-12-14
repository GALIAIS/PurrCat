// Galiais 零信任安全策略模块：
// 对齐 Antigravity appTiers / appPolicyStore（HMAC-SHA256 防篡改）、Claude validateSocketSecurity 四重校验
// 与 Antigravity remoteWindowSecurity localOnly 远端降权边界。
import {legacyName} from "./agent-migration.mjs";
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";

/** 敏感应用分级硬禁单（对齐 Antigravity appTiers 与 Claude app-cu-helper 密码框/敏感窗口护栏）。 */
export const HARD_DENY_DESKTOP_APPS = Object.freeze([
  // 密码管理器与钥匙串
  "1password", "bitwarden", "keepass", "keepassxc", "lastpass", "dashlane", "enpass",
  "nordpass", "proton pass", "roboform", "keychain access", "com.apple.keychainaccess",
  "seahorse", "gnome-keyring", "kwalletmanager", "credential manager",
  // 系统安全与认证弹窗
  "securityagent", "coreautha", "localauthentication", "polkit", "uac", "consent.exe",
  "system preferences", "system settings", "com.apple.systempreferences",
  // 宿主机自保护
  "galiais", legacyName, "purrcat", "com.galiais.agent",
]);

export const CONFIRM_REQUIRED_DESKTOP_APPS = Object.freeze([
  // 终端、IDE 与邮箱/即时通讯（禁止自动静默放行，要求显式确认）
  "terminal", "iterm", "iterm2", "warp", "ghostty", "kitty", "alacritty", "wezterm",
  "powershell", "pwsh", "cmd.exe", "windowsterminal",
  "mail", "messages", "slack", "discord", "telegram", "wechat", "weixin", "signal", "whatsapp",
  "finder", "explorer.exe", "registry editor", "regedit",
]);

export const HARD_DENY_MOBILE_PACKAGES = Object.freeze([
  "com.galiais.agent",
  "com.agilebits.onepassword", "com.onepassword.android",
  "com.x8bit.bitwarden", "keepass2android.keepass2android", "com.kunzisoft.keepass.free",
  "com.lastpass.lpandroid", "com.dashlane", "io.enpass.app", "proton.android.pass",
  "com.google.android.apps.authenticator2", "com.authy.authy", "com.azure.authenticator",
  "com.android.systemui.keyguard", "com.android.settings.biometrics",
  "com.google.android.gms.auth", "com.android.packageinstaller",
]);

export const LOCAL_ONLY_TOOL_PREFIXES = Object.freeze([
  "galiais_mobile_",
  "galiais_pc_",
  "galiais_self_build",
  "galiais_plugin_apply",
  "galiais_plugin_rollback",
  "galiais_studio_override",
]);

export const LOCAL_ONLY_MCP_SERVERS = Object.freeze([
  "galiais_plugin_ctl",
  "galiais-mobile",
  "galiais-pc",
]);

/**
 * 评估目标应用/窗口的安全分级（hard_deny / confirm_required / allow）。
 * 若检测到密码框或安全输入（isPassword / secureInput / FLAG_SECURE），立即硬拦截。
 */
export function evaluateAppTier({appName = "", packageName = "", windowTitle = "", isPassword = false, secureInput = false, platform = "desktop"} = {}) {
  if (isPassword || secureInput) {
    return {
      tier: "hard_deny",
      allowed: false,
      requiresConfirm: false,
      dwellMs: 0,
      reason: "检测到密码输入框或受保护安全输入环境，已自动熔断操作以防凭据泄露",
    };
  }
  const haystack = `${appName} ${packageName} ${windowTitle}`.toLowerCase().trim();
  if (!haystack) return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
  if (platform === "mobile") {
    const pkg = String(packageName || "").trim().toLowerCase();
    for (const denied of HARD_DENY_MOBILE_PACKAGES) {
      if (pkg === denied || pkg.startsWith(`${denied}.`) || haystack.includes(denied)) {
        return {
          tier: "hard_deny",
          allowed: false,
          requiresConfirm: false,
          dwellMs: 0,
          reason: `安全策略禁止自动化操控高敏感应用：${packageName || appName || denied}`,
        };
      }
    }
    return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
  }
  for (const denied of HARD_DENY_DESKTOP_APPS) {
    if (haystack.includes(denied)) {
      return {
        tier: "hard_deny",
        allowed: false,
        requiresConfirm: false,
        dwellMs: 0,
        reason: `安全策略禁止操控受保护系统/凭据应用：${appName || windowTitle || denied}`,
      };
    }
  }
  for (const guarded of CONFIRM_REQUIRED_DESKTOP_APPS) {
    if (haystack.includes(guarded)) {
      return {
        tier: "confirm_required",
        allowed: true,
        requiresConfirm: true,
        dwellMs: 500,
        reason: `${appName || guarded} 涉及敏感操作，需人工确认并停留 500 毫秒`,
      };
    }
  }
  return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
}

/**
 * 四重 Unix Domain Socket 安全校验（对齐 Claude Desktop validateSocketSecurity）：
 * 1) 路径本身不得为符号链接；2) 父目录权限为 0700；3) Socket 权限为 0600；4) 归属当前 UID。
 */
export function validateSocketSecurity(socketPath, {requireExists = true, requireDir0700 = true} = {}) {
  const resolved = path.resolve(String(socketPath || ""));
  if (!resolved) return {ok: false, reason: "Socket 路径为空"};
  if (process.platform === "win32") return {ok: true, path: resolved};
  const myUid = typeof process.getuid === "function" ? process.getuid() : null;
  const dir = path.dirname(resolved);
  try {
    const dirStat = fs.lstatSync(dir);
    if (dirStat.isSymbolicLink()) return {ok: false, reason: `Socket 父目录为符号链接：${dir}`};
    if (!dirStat.isDirectory()) return {ok: false, reason: `Socket 父路径不是目录：${dir}`};
    const isStickyRootTmp = !requireDir0700 && dirStat.uid === 0 && (dirStat.mode & 0o1000) !== 0;
    if (myUid !== null && dirStat.uid !== myUid && !isStickyRootTmp) return {ok: false, reason: `Socket 父目录属主不匹配 · uid=${dirStat.uid}`};
    if (requireDir0700 && (dirStat.mode & 0o077) !== 0) {
      return {ok: false, reason: `Socket 父目录权限过宽 · mode=0${(dirStat.mode & 0o777).toString(8)}，要求 0700`};
    }
  } catch (err) {
    return {ok: false, reason: `无法检查 Socket 父目录：${err?.message || err}`};
  }
  let stat;
  try {
    stat = fs.lstatSync(resolved);
  } catch (err) {
    if (!requireExists && err?.code === "ENOENT") return {ok: true, path: resolved, exists: false};
    return {ok: false, reason: `Socket 不存在或不可访问：${err?.message || err}`};
  }
  if (stat.isSymbolicLink()) return {ok: false, reason: `拒绝通过符号链接连接 Socket：${resolved}`};
  if (!stat.isSocket()) return {ok: false, reason: `目标不是 Unix Socket：${resolved}`};
  if (myUid !== null && stat.uid !== myUid) return {ok: false, reason: `Socket 属主不匹配 · uid=${stat.uid}`};
  if ((stat.mode & 0o077) !== 0) {
    return {ok: false, reason: `Socket 权限过宽 · mode=0${(stat.mode & 0o777).toString(8)}，要求 0600`};
  }
  return {ok: true, path: resolved, exists: true, uid: stat.uid, mode: stat.mode & 0o777};
}

/** 校验命令行参数中不包含明文 Token / Password / Key（对齐 Antigravity 零 argv 秘密规范）。 */
export function assertNoSecretInArgv(args = []) {
  const list = Array.isArray(args) ? args : [];
  const SECRET_FLAG_ONLY_RE = /^--(?:token|api-?key|password|secret|bearer|csrf)$/i;
  for (let i = 0; i < list.length; i++) {
    const s = String(list[i] || "");
    if (/^--(?:token|api-?key|password|secret|bearer|csrf)[=\s]+\S+/i.test(s)) {
      throw new Error("安全策略拒绝通过命令行 argv 传递敏感凭据，请改用 stdin 或 0600 私有文件");
    }
    if (SECRET_FLAG_ONLY_RE.test(s) && i + 1 < list.length && String(list[i + 1] || "").trim().length > 0) {
      throw new Error("安全策略拒绝通过命令行 argv 传递敏感凭据，请改用 stdin 或 0600 私有文件");
    }
  }
  return true;
}

/** 远端 SSH/云端会话降权过滤：移除仅限本机的危险工具与 MCP 服务器（对齐 Antigravity localOnly 隔离）。 */
function currentToolName(value) {
  const name = String(value || "").trim().toLowerCase();
  return name.replace(legacyName + "_", "galiais_").replace(legacyName + "-", "galiais-");
}

export function stripLocalOnlyToolsForRemote(mcpServers = {}) {
  if (!mcpServers || typeof mcpServers !== "object" || Array.isArray(mcpServers)) return {};
  const out = {};
  for (const [name, cfg] of Object.entries(mcpServers)) {
    const low = currentToolName(name);
    if (LOCAL_ONLY_MCP_SERVERS.includes(low)) continue;
    if (LOCAL_ONLY_TOOL_PREFIXES.some(p => low.startsWith(p))) continue;
    out[name] = cfg;
  }
  return out;
}

export function isLocalOnlyToolName(toolName = "") {
  const low = currentToolName(toolName);
  if (!low) return false;
  return LOCAL_ONLY_TOOL_PREFIXES.some(p => low.startsWith(p))
    || LOCAL_ONLY_MCP_SERVERS.some(s => low.startsWith(`mcp__${s}__`));
}

/**
 * HMAC-SHA256 完整性防篡改策略存储（对齐 Antigravity appPolicyStore）：
 * 32 字节随机密钥单独存于 0600 密钥文件（或外部注入环境变量密钥），写入封包带 SHA-256 HMAC，
 * 读取验签失败时按 fail-closed 返回默认值并标记 tampered=true。
 */
export class HmacPolicyStore {
  constructor(filePath, {keyPath = null, secretHex = null} = {}) {
    this.filePath = path.resolve(filePath);
    this.keyPath = keyPath ? path.resolve(keyPath) : `${this.filePath}.key`;
    this.secretHex = secretHex || process.env.GALIAIS_POLICY_HMAC_KEY || null;
    this._writeQueue = Promise.resolve();
  }

  async _readKeyIfExists() {
    if (this.secretHex && /^[0-9a-f]{32,}$/i.test(this.secretHex)) {
      return Buffer.from(this.secretHex, "hex");
    }
    const stat = await fsp.lstat(this.keyPath);
    if (stat.isSymbolicLink()) throw new Error("策略密钥文件不可为符号链接");
    const raw = (await fsp.readFile(this.keyPath, "utf8")).trim();
    if (/^[0-9a-f]{64}$/i.test(raw)) return Buffer.from(raw, "hex");
    throw new Error("策略密钥文件格式损坏");
  }

  async _ensureKey() {
    try {
      return await this._readKeyIfExists();
    } catch (err) {
      if (err?.code !== "ENOENT") throw err;
    }
    const dir = path.dirname(this.keyPath);
    await fsp.mkdir(dir, {recursive: true, mode: 0o700});
    const key = crypto.randomBytes(32);
    try {
      // 独占原子创建（O_CREAT | O_EXCL），避免并发进程互覆密钥导致验签失败
      await fsp.writeFile(this.keyPath, key.toString("hex") + "\n", {mode: 0o600, flag: "wx"});
      try { await fsp.chmod(this.keyPath, 0o600); } catch {}
      return key;
    } catch (err) {
      if (err?.code === "EEXIST") {
        return await this._readKeyIfExists();
      }
      throw err;
    }
  }

  _sign(key, payloadStr) {
    return crypto.createHmac("sha256", key).update(payloadStr, "utf8").digest("hex");
  }

  async read(fallback = {}) {
    let raw;
    try {
      const stat = await fsp.lstat(this.filePath);
      if (stat.isSymbolicLink()) return {data: fallback, verified: false, tampered: true, reason: "策略文件为符号链接"};
      raw = await fsp.readFile(this.filePath, "utf8");
    } catch (err) {
      if (err?.code === "ENOENT") return {data: fallback, verified: true, tampered: false, missing: true};
      return {data: fallback, verified: false, tampered: true, reason: err?.message || String(err)};
    }
    let parsed;
    try { parsed = JSON.parse(raw); } catch {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件 JSON 损坏"};
    }
    if (!parsed || typeof parsed !== "object" || !["galiais-hmac-v1", legacyName + "-hmac-v1"].includes(parsed.format) || typeof parsed.payload !== "string" || typeof parsed.hmac !== "string") {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件缺少 HMAC 封装头"};
    }
    let key;
    try {
      // 读取阶段绝不自动生成新密钥，密钥缺失直接按 fail-closed 判篡改
      key = await this._readKeyIfExists();
    } catch (err) {
      return {data: fallback, verified: false, tampered: true, reason: `策略密钥不可用：${err?.message || err}`};
    }
    const expected = this._sign(key, parsed.payload);
    const a = Buffer.from(parsed.hmac, "hex");
    const b = Buffer.from(expected, "hex");
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件 HMAC-SHA256 验签失败，疑似遭到篡改"};
    }
    try {
      return {data: JSON.parse(parsed.payload), verified: true, tampered: false, updatedAt: parsed.updatedAt || 0};
    } catch {
      return {data: fallback, verified: false, tampered: true, reason: "策略载荷 JSON 损坏"};
    }
  }

  async write(data) {
    const run = this._writeQueue.then(async () => {
      const key = await this._ensureKey();
      const payload = JSON.stringify(data);
      const envelope = {
        format: "galiais-hmac-v1",
        updatedAt: Date.now(),
        hmac: this._sign(key, payload),
        payload,
      };
      const dir = path.dirname(this.filePath);
      await fsp.mkdir(dir, {recursive: true, mode: 0o700});
      const tmp = `${this.filePath}.${process.pid}.${crypto.randomUUID()}.tmp`;
      await fsp.writeFile(tmp, JSON.stringify(envelope, null, 2), {mode: 0o600});
      await fsp.rename(tmp, this.filePath);
      try { await fsp.chmod(this.filePath, 0o600); } catch {}
      return {ok: true, updatedAt: envelope.updatedAt};
    });
    this._writeQueue = run.then(() => {}, () => {});
    return await run;
  }
}
