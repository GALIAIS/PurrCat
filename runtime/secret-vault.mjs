/**
 * AAD AES-256-GCM 凭据保险库：
 * - 强制 `authTagLength: 16` + `iv.length === 12` + `tag.length === 16`，杜绝截断标签伪造；
 * - 密文绑定上下文 AAD：`["v1", tokenType, thingId, vaultId]`；
 * - `openJson()` 严格只读主密钥，绝不在读路径新建随机密钥导致脑裂丢数；
 * - 首次创建主密钥使用 `linkSync` 原子防覆盖竞争，打开使用 `O_NOFOLLOW | O_NONBLOCK` + 父目录链检查 + TOCTOU 复检；
 * - 52 位 Crockford Base32 恢复码支持免 `vaultId` 恢复（通过 GCM AAD 密码学校验密文自声明 vaultId）及密钥轮换。
 */
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const VAULT_ENVELOPE_TAG = 1;
const VAULT_VERSION = 1;
const KEY_BYTES = 32;
const IV_BYTES = 12;
const AUTH_TAG_BYTES = 16;
const CROCKFORD_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
const CROCKFORD_MAP = (() => {
  const m = new Map();
  for (let i = 0; i < CROCKFORD_ALPHABET.length; i++) m.set(CROCKFORD_ALPHABET[i], i);
  m.set("O", 0);
  m.set("I", 1);
  m.set("L", 1);
  return m;
})();

export function zeroizeBuffer(buf) {
  if (Buffer.isBuffer(buf) || ArrayBuffer.isView(buf)) {
    try {
      new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength).fill(0);
    } catch {}
  }
}

export function encodeRecoveryKey(keyBuf, {grouped = true} = {}) {
  const bytes = Buffer.isBuffer(keyBuf) ? keyBuf : Buffer.from(keyBuf);
  if (bytes.length !== KEY_BYTES) {
    throw new Error(`恢复码密钥长度必须为 ${KEY_BYTES} 字节，当前为 ${bytes.length}`);
  }
  let bits = 0;
  let value = 0;
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    value = (value << 8) | bytes[i];
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += CROCKFORD_ALPHABET[(value >>> bits) & 31];
    }
  }
  if (bits > 0) {
    out += CROCKFORD_ALPHABET[(value << (5 - bits)) & 31];
  }
  if (out.length !== 52) throw new Error("Crockford Base32 编码长度异常");
  if (!grouped) return out;
  return out.match(/.{1,4}/g).join("-");
}

export function decodeRecoveryKey(rawCode) {
  const cleaned = String(rawCode || "").trim().toUpperCase().replace(/[\s-]+/g, "");
  if (cleaned.length !== 52) {
    throw new Error(`无效恢复码长度：期望 52 位 Crockford Base32，当前为 ${cleaned.length}`);
  }
  const out = Buffer.alloc(KEY_BYTES);
  let bits = 0;
  let value = 0;
  let offset = 0;
  for (let i = 0; i < cleaned.length; i++) {
    const ch = cleaned[i];
    const v = CROCKFORD_MAP.get(ch);
    if (v === undefined) {
      zeroizeBuffer(out);
      throw new Error(`恢复码包含非法字符: ${ch}`);
    }
    value = (value << 5) | v;
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      if (offset < KEY_BYTES) {
        out[offset++] = (value >>> bits) & 0xff;
      }
    }
  }
  if (offset !== KEY_BYTES) {
    zeroizeBuffer(out);
    throw new Error("恢复码解码字节不足");
  }
  if (bits > 0 && (value & ((1 << bits) - 1)) !== 0) {
    zeroizeBuffer(out);
    throw new Error("恢复码尾部校验位无效");
  }
  return out;
}

function buildCanonicalAad(tokenType, thingId, vaultId) {
  return Buffer.from(JSON.stringify(["v1", String(tokenType || ""), String(thingId || ""), String(vaultId || "")]), "utf8");
}

function assertSafeDir(dirPath, {create = true} = {}) {
  const existing = fs.lstatSync(dirPath, {throwIfNoEntry: false});
  if (existing) {
    if (existing.isSymbolicLink() || !existing.isDirectory()) {
      const err = new Error(`密钥目录拒绝符号链接或非目录路径: ${dirPath}`);
      err.code = "VAULT_SYMLINK_REJECTED";
      throw err;
    }
    return {dev: existing.dev, ino: existing.ino};
  }
  if (!create) return null;
  fs.mkdirSync(dirPath, {recursive: true, mode: 0o700});
  const st = fs.lstatSync(dirPath);
  if (st.isSymbolicLink() || !st.isDirectory()) {
    const err = new Error(`密钥目录拒绝符号链接或非目录路径: ${dirPath}`);
    err.code = "VAULT_SYMLINK_REJECTED";
    throw err;
  }
  return {dev: st.dev, ino: st.ino};
}

function readKeyFileNoFollow(keyFilePath) {
  const dir = path.dirname(keyFilePath);
  const parentBefore = assertSafeDir(dir, {create: false});
  if (!parentBefore) return null;
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0) | (fs.constants.O_NONBLOCK || 0);
  let fd;
  try {
    fd = fs.openSync(keyFilePath, flags);
  } catch (err) {
    if (err?.code === "ENOENT") return null;
    if (err?.code === "ELOOP") {
      const secErr = new Error(`拒绝通过符号链接读取主密钥文件: ${keyFilePath}`);
      secErr.code = "VAULT_SYMLINK_REJECTED";
      throw secErr;
    }
    throw err;
  }
  try {
    const st = fs.fstatSync(fd);
    if (!st.isFile()) {
      throw new Error(`主密钥路径不是常规文件: ${keyFilePath}`);
    }
    if (process.platform !== "win32" && (st.mode & 0o077) !== 0) {
      try { fs.fchmodSync(fd, 0o600); } catch {}
    }
    const parentAfter = fs.lstatSync(dir);
    if (parentAfter.isSymbolicLink() || parentAfter.dev !== parentBefore.dev || parentAfter.ino !== parentBefore.ino) {
      const err = new Error(`检测到密钥目录 TOCTOU 竞争变更: ${dir}`);
      err.code = "VAULT_TOCTOU_DETECTED";
      throw err;
    }
    const raw = fs.readFileSync(fd, "utf8").trim();
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    const keyBuf = Buffer.from(String(parsed.keyBase64 || ""), "base64");
    if (keyBuf.length !== KEY_BYTES) {
      zeroizeBuffer(keyBuf);
      throw new Error("主密钥文件损坏：密钥长度无效");
    }
    return {
      vaultId: String(parsed.vaultId || "default"),
      key: keyBuf,
    };
  } finally {
    fs.closeSync(fd);
  }
}

function writeKeyFileNoFollow(keyFilePath, vaultId, keyBuf, {allowOverwrite = false} = {}) {
  const dir = path.dirname(keyFilePath);
  const parentBefore = assertSafeDir(dir, {create: true});
  const existingLstat = fs.lstatSync(keyFilePath, {throwIfNoEntry: false});
  if (existingLstat) {
    if (existingLstat.isSymbolicLink() || !existingLstat.isFile()) {
      const err = new Error(`拒绝覆盖符号链接或非文件密钥路径: ${keyFilePath}`);
      err.code = "VAULT_SYMLINK_REJECTED";
      throw err;
    }
    if (!allowOverwrite) return false;
  }
  const tmp = `${keyFilePath}.tmp.${process.pid}.${crypto.randomBytes(6).toString("hex")}`;
  const flags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | (fs.constants.O_NOFOLLOW || 0);
  const payload = Buffer.from(JSON.stringify({
    v: VAULT_VERSION,
    vaultId,
    keyBase64: keyBuf.toString("base64"),
    createdAt: new Date().toISOString(),
  }, null, 2) + "\n", "utf8");
  const fd = fs.openSync(tmp, flags, 0o600);
  try {
    fs.writeSync(fd, payload);
    try { fs.fsyncSync(fd); } catch {}
  } finally {
    zeroizeBuffer(payload);
    fs.closeSync(fd);
  }
  try {
    const parentAfter = fs.lstatSync(dir);
    if (parentAfter.isSymbolicLink() || parentAfter.dev !== parentBefore.dev || parentAfter.ino !== parentBefore.ino) {
      const err = new Error(`检测到密钥目录 TOCTOU 竞争变更: ${dir}`);
      err.code = "VAULT_TOCTOU_DETECTED";
      throw err;
    }
    if (!allowOverwrite) {
      try {
        fs.linkSync(tmp, keyFilePath);
        return true;
      } catch (linkErr) {
        if (linkErr?.code === "EEXIST") return false;
        throw linkErr;
      } finally {
        try { fs.unlinkSync(tmp); } catch {}
      }
    }
    fs.renameSync(tmp, keyFilePath);
    return true;
  } catch (err) {
    try { fs.unlinkSync(tmp); } catch {}
    throw err;
  }
}

export function isVaultEnvelope(obj) {
  return Boolean(
    obj &&
    typeof obj === "object" &&
    obj.$galiaisVault === VAULT_ENVELOPE_TAG &&
    obj.alg === "aes-256-gcm" &&
    typeof obj.iv === "string" &&
    typeof obj.tag === "string" &&
    typeof obj.ct === "string",
  );
}

export class SecretVault {
  constructor({keyFilePath, vaultId = null} = {}) {
    if (!keyFilePath) throw new Error("SecretVault 需要指定 keyFilePath");
    this.keyFilePath = path.resolve(keyFilePath);
    this._requestedVaultId = vaultId ? String(vaultId) : null;
  }

  _loadMasterReadOnly() {
    const existing = readKeyFileNoFollow(this.keyFilePath);
    if (!existing) {
      const err = new Error(`Vault 主密钥文件缺失或为空: ${this.keyFilePath}`);
      err.code = "VAULT_KEY_MISSING";
      throw err;
    }
    return existing;
  }

  _loadOrCreateMaster() {
    const existing = readKeyFileNoFollow(this.keyFilePath);
    if (existing) return existing;
    const vaultId = this._requestedVaultId || `vault-${crypto.randomBytes(6).toString("hex")}`;
    const key = crypto.randomBytes(KEY_BYTES);
    const created = writeKeyFileNoFollow(this.keyFilePath, vaultId, key, {allowOverwrite: false});
    if (!created) {
      zeroizeBuffer(key);
      return this._loadMasterReadOnly();
    }
    return {vaultId, key};
  }

  hasMasterKey() {
    const m = readKeyFileNoFollow(this.keyFilePath);
    if (!m) return false;
    zeroizeBuffer(m.key);
    return true;
  }

  getVaultId() {
    const master = this._loadOrCreateMaster();
    try {
      return master.vaultId;
    } finally {
      zeroizeBuffer(master.key);
    }
  }

  exportRecoveryKey({grouped = true} = {}) {
    const master = this._loadOrCreateMaster();
    try {
      return {
        vaultId: master.vaultId,
        recoveryKey: encodeRecoveryKey(master.key, {grouped}),
      };
    } finally {
      zeroizeBuffer(master.key);
    }
  }

  restoreFromRecoveryKey(recoveryKey, {vaultId = null} = {}) {
    const key = decodeRecoveryKey(recoveryKey);
    try {
      const resolvedVaultId = String(vaultId || "recovered").trim() || "recovered";
      writeKeyFileNoFollow(this.keyFilePath, resolvedVaultId, key, {allowOverwrite: true});
      return {vaultId: resolvedVaultId};
    } finally {
      zeroizeBuffer(key);
    }
  }

  rotateMasterKey({grouped = true} = {}) {
    const key = crypto.randomBytes(KEY_BYTES);
    const vaultId = `vault-${crypto.randomBytes(6).toString("hex")}`;
    try {
      writeKeyFileNoFollow(this.keyFilePath, vaultId, key, {allowOverwrite: true});
      return {vaultId, recoveryKey: encodeRecoveryKey(key, {grouped})};
    } finally {
      zeroizeBuffer(key);
    }
  }

  sealJson(plaintextObj, {tokenType = "secret", thingId = "default"} = {}) {
    const master = this._loadOrCreateMaster();
    const plaintextBuf = Buffer.from(JSON.stringify(plaintextObj), "utf8");
    const iv = crypto.randomBytes(IV_BYTES);
    const aad = buildCanonicalAad(tokenType, thingId, master.vaultId);
    try {
      const cipher = crypto.createCipheriv("aes-256-gcm", master.key, iv, {authTagLength: AUTH_TAG_BYTES});
      cipher.setAAD(aad);
      const ct = Buffer.concat([cipher.update(plaintextBuf), cipher.final()]);
      const tag = cipher.getAuthTag();
      return {
        $galiaisVault: VAULT_ENVELOPE_TAG,
        v: VAULT_VERSION,
        alg: "aes-256-gcm",
        vaultId: master.vaultId,
        token: String(tokenType),
        thing: String(thingId),
        iv: iv.toString("base64"),
        tag: tag.toString("base64"),
        ct: ct.toString("base64"),
      };
    } finally {
      zeroizeBuffer(plaintextBuf);
      zeroizeBuffer(master.key);
    }
  }

  openJson(envelope, {tokenType = "secret", thingId = "default"} = {}) {
    if (!isVaultEnvelope(envelope)) {
      const err = new Error("无效的 Vault 密文信封");
      err.code = "VAULT_DECRYPT_FAILED";
      throw err;
    }
    // Never create a new random vault.key during decryption!
    const master = this._loadMasterReadOnly();
    let plainBuf = null;
    try {
      const envVaultId = String(envelope.vaultId || "");
      let aadVaultId = master.vaultId;
      if (master.vaultId === "recovered" && envVaultId) {
        aadVaultId = envVaultId;
      } else if (envVaultId && envVaultId !== master.vaultId) {
        const err = new Error(`Vault ID 不匹配：期望 ${master.vaultId}，密文绑定 ${envVaultId}`);
        err.code = "VAULT_AAD_MISMATCH";
        throw err;
      }
      const iv = Buffer.from(envelope.iv, "base64");
      const tag = Buffer.from(envelope.tag, "base64");
      const ct = Buffer.from(envelope.ct, "base64");
      if (iv.length !== IV_BYTES || tag.length !== AUTH_TAG_BYTES) {
        const err = new Error(`Vault IV/AuthTag 长度无效（iv=${iv.length}, tag=${tag.length}）`);
        err.code = "VAULT_DECRYPT_FAILED";
        throw err;
      }
      const aad = buildCanonicalAad(tokenType, thingId, aadVaultId);
      const decipher = crypto.createDecipheriv("aes-256-gcm", master.key, iv, {authTagLength: AUTH_TAG_BYTES});
      decipher.setAAD(aad);
      decipher.setAuthTag(tag);
      plainBuf = Buffer.concat([decipher.update(ct), decipher.final()]);
      return JSON.parse(plainBuf.toString("utf8"));
    } catch (err) {
      if (err?.code === "VAULT_AAD_MISMATCH" || err?.code === "VAULT_KEY_MISSING") throw err;
      const wrapped = new Error(`Vault 密文校验或解密失败（AAD 上下文不匹配或数据被篡改）: ${err?.message || err}`);
      wrapped.code = "VAULT_DECRYPT_FAILED";
      throw wrapped;
    } finally {
      if (plainBuf) zeroizeBuffer(plainBuf);
      zeroizeBuffer(master.key);
    }
  }
}
