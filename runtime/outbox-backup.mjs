/**
 * Outbox 背压增量备份与密封 `RestoreCarryOvers` 整机迁移剥离器：
 * - 单分片背压队列：有界容量（默认 4096）、计入 Base64 传输开销、`ack(checkpointSeq, chunkId)` 双校验、支持空值安全处理；
 * - 整机恢复先做 POSIX 路径规范化再过滤，严拒 `..` 路径穿越、NUL 字节、Windows 盘符、大小写/尾斜杠绕过与原型污染键，
 *   剥离设备身份、私钥、账号凭据库与令牌，再用当前设备的 `carryOvers` 覆写避免双机冲突。
 */
import crypto from "node:crypto";
import path from "node:path";

const DEFAULT_MAX_PENDING = 4096;
const FORBIDDEN_OBJECT_KEYS = new Set(["__proto__", "constructor", "prototype"]);

const SENSITIVE_RESTORE_KEYS = new Set([
  "token",
  "tokensealed",
  "relaysecret",
  "relaysecretsealed",
  "pairid",
  "hostid",
  "deviceid",
  "deviceprivatekey",
  "vaultkey",
  "keybase64",
  "sshagentsocket",
  "refreshtoken",
  "refresh_token",
  "accesstoken",
  "access_token",
  "idtoken",
  "id_token",
  "apikey",
  "api_key",
  "openai_api_key",
  "anthropic_api_key",
]);

const SENSITIVE_RESTORE_FILES = new Set([
  "stop",
  "config.json",
  "vault.key",
  "server.key",
  "server.crt",
  "tls/server.key",
  "tls/server.crt",
  "ui.url",
  "remote-endpoints.json.key",
  "agent.pid",
  "audit.jsonl",
  "auth.json",
  ".credentials.json",
  "pool.json",
  "pool.json.bak",
  "id_ed25519",
  "id_rsa",
  "id_ecdsa",
]);

export class OutboxBackupQueue {
  constructor({maxChunkBytes = 256 * 1024, maxPending = DEFAULT_MAX_PENDING} = {}) {
    this.maxChunkBytes = Math.max(4096, Math.floor(Number(maxChunkBytes) || 256 * 1024));
    this.maxPending = Math.max(16, Math.floor(Number(maxPending) || DEFAULT_MAX_PENDING));
    this._seq = 0;
    this._ackedSeq = 0;
    this._pendingByKey = new Map();
    this._inFlight = null;
    this.enqueueCount = 0;
    this.foldedCount = 0;
    this.uploadedChunks = 0;
  }

  get pendingCount() { return this._pendingByKey.size; }
  get ackedSeq() { return this._ackedSeq; }
  get latestSeq() { return this._seq; }
  get hasInFlight() { return this._inFlight !== null; }

  enqueue(key, payload, {op = "put"} = {}) {
    const k = String(key || "").trim();
    if (!k) throw new Error("outbox key 不能为空");
    const isExisting = this._pendingByKey.has(k);
    if (!isExisting && this._pendingByKey.size >= this.maxPending) {
      throw new Error(`outbox 待传队列已满 (${this.maxPending})`);
    }
    const isDelete = op === "delete";
    let rawBuf;
    if (isDelete || payload === undefined) {
      rawBuf = Buffer.alloc(0);
    } else if (Buffer.isBuffer(payload)) {
      rawBuf = Buffer.from(payload);
    } else if (typeof payload === "string") {
      rawBuf = Buffer.from(payload, "utf8");
    } else {
      rawBuf = Buffer.from(JSON.stringify(payload), "utf8");
    }
    if (rawBuf.byteLength > this.maxChunkBytes * 4) {
      throw new Error(`outbox 单项体积超出上限 (${this.maxChunkBytes * 4} B)`);
    }
    this.enqueueCount += 1;
    const seq = ++this._seq;
    const sha256 = crypto.createHash("sha256").update(rawBuf).digest("hex");
    if (isExisting) {
      this.foldedCount += 1;
    }
    this._pendingByKey.set(k, {
      key: k,
      seq,
      op: isDelete ? "delete" : "put",
      payload: rawBuf,
      bytes: rawBuf.byteLength,
      sha256,
      updatedAt: Date.now(),
    });
    return seq;
  }

  nextChunk() {
    if (this._inFlight !== null || this._pendingByKey.size === 0) return null;
    const ordered = [...this._pendingByKey.values()].sort((a, b) => a.seq - b.seq);
    const items = [];
    let totalBytes = 0;
    let maxSeq = this._ackedSeq;

    for (const item of ordered) {
      const wireBytes = Math.ceil(item.bytes / 3) * 4 + 128;
      if (items.length > 0 && totalBytes + wireBytes > this.maxChunkBytes) break;
      items.push({
        key: item.key,
        seq: item.seq,
        op: item.op,
        bytes: item.bytes,
        sha256: item.sha256,
        dataBase64: item.payload.toString("base64"),
      });
      totalBytes += wireBytes;
      if (item.seq > maxSeq) maxSeq = item.seq;
    }
    if (!items.length) return null;
    const chunk = {
      chunkId: `chk-${maxSeq}-${crypto.randomBytes(4).toString("hex")}`,
      checkpointSeq: maxSeq,
      totalBytes,
      items,
    };
    this._inFlight = chunk;
    return {
      ...chunk,
      items: chunk.items.map(it => ({...it})),
    };
  }

  ack(checkpointSeq, chunkId = null) {
    if (!this._inFlight || checkpointSeq !== this._inFlight.checkpointSeq) {
      return false;
    }
    if (chunkId !== null && chunkId !== undefined && chunkId !== this._inFlight.chunkId) {
      return false;
    }
    for (const item of this._inFlight.items) {
      const cur = this._pendingByKey.get(item.key);
      if (cur && cur.seq <= item.seq) {
        this._pendingByKey.delete(item.key);
      }
    }
    this._ackedSeq = Math.max(this._ackedSeq, checkpointSeq);
    this._inFlight = null;
    this.uploadedChunks += 1;
    return true;
  }

  nack() {
    this._inFlight = null;
  }

  async flushStreamed(uploadFn) {
    if (typeof uploadFn !== "function") throw new Error("uploadFn 必须是函数");
    let chunks = 0;
    while (true) {
      const chunk = this.nextChunk();
      if (!chunk) break;
      try {
        const res = await uploadFn(chunk);
        if (res === false) {
          this.nack();
          break;
        }
        this.ack(chunk.checkpointSeq, chunk.chunkId);
        chunks += 1;
      } catch (err) {
        this.nack();
        throw err;
      }
    }
    return {chunks, ackedSeq: this._ackedSeq, remaining: this._pendingByKey.size};
  }
}

function stripSensitiveObject(value, strippedFields, prefix = "", seen = new WeakSet()) {
  if (!value || typeof value !== "object") return value;
  if (seen.has(value)) return null;
  seen.add(value);
  if (Array.isArray(value)) {
    return value.map((v, i) => stripSensitiveObject(v, strippedFields, `${prefix}[${i}]`, seen));
  }
  const out = Object.create(null);
  for (const [k, v] of Object.entries(value)) {
    if (FORBIDDEN_OBJECT_KEYS.has(k)) {
      strippedFields.push(prefix ? `${prefix}.${k}` : k);
      continue;
    }
    const fieldPath = prefix ? `${prefix}.${k}` : k;
    if (SENSITIVE_RESTORE_KEYS.has(k.toLowerCase())) {
      strippedFields.push(fieldPath);
      continue;
    }
    out[k] = stripSensitiveObject(v, strippedFields, fieldPath, seen);
  }
  return out;
}

function normalizeRestoreFilePath(raw) {
  if (typeof raw !== "string" || !raw.trim() || raw.includes("\0")) return {ok: false, sensitive: true, cleaned: ""};
  const slash = raw.trim().replace(/\\/g, "/");
  if (/^[a-zA-Z]:/.test(slash) || slash.startsWith("/")) return {ok: false, sensitive: true, cleaned: ""};
  const cleaned = path.posix.normalize(slash).replace(/\/+$/, "");
  if (!cleaned || cleaned === "." || cleaned === ".." || cleaned.startsWith("../") || cleaned.startsWith("/")) {
    return {ok: false, sensitive: true, cleaned: ""};
  }
  const lower = cleaned.toLowerCase();
  const base = path.posix.basename(lower);
  const sensitive =
    SENSITIVE_RESTORE_FILES.has(lower) ||
    SENSITIVE_RESTORE_FILES.has(base) ||
    lower.startsWith("accounts/vault/") ||
    base.startsWith(".vault.key.tmp.") ||
    base.endsWith(".key") ||
    base.endsWith(".pem");
  return {ok: true, sensitive, cleaned};
}

export function sanitizeForRestoreCarryOvers(bundle, {carryOvers = {}} = {}) {
  const src = bundle && typeof bundle === "object" ? bundle : {};
  const strippedFiles = [];
  const strippedFields = [];
  const restoredFiles = Object.create(null);

  if (src.files && typeof src.files === "object") {
    for (const [relPath, content] of Object.entries(src.files)) {
      if (FORBIDDEN_OBJECT_KEYS.has(relPath)) {
        strippedFiles.push(relPath);
        continue;
      }
      const checked = normalizeRestoreFilePath(relPath);
      if (!checked.ok || checked.sensitive || FORBIDDEN_OBJECT_KEYS.has(checked.cleaned)) {
        strippedFiles.push(relPath);
        continue;
      }
      restoredFiles[checked.cleaned] = content;
    }
  }

  const sanitizedConfig = stripSensitiveObject(src.config || {}, strippedFields);
  const finalConfig = Object.assign(Object.create(null), sanitizedConfig);
  const appliedKeys = [];
  if (carryOvers && typeof carryOvers === "object") {
    for (const [k, v] of Object.entries(carryOvers)) {
      if (FORBIDDEN_OBJECT_KEYS.has(k)) continue;
      finalConfig[k] = v;
      appliedKeys.push(k);
    }
  }

  return {
    config: {...finalConfig},
    files: {...restoredFiles},
    carryOversApplied: appliedKeys,
    strippedFiles,
    strippedFields,
  };
}
