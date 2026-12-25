/**
 * `host-bridge` v1 闭式协议校验器（Node / Web / Kotlin 共享 conformance.json）：
 * - 真正闭式 Schema：按消息类型严格校验允许字段集合，拒绝任何未知字段；
 * - 严防类型强转（`v === 1` 必须整数、`frames` 必须整数 ≥ 2、`token` 必须非空字符串）；
 * - 严防原型污染键（`__proto__`/`constructor`/`prototype`）与深层嵌套 JSON DoS（限深 32）；
 * - 完整支持 `hello` / `ready` / `theme` / `insets` / `action` / `error` 六类闭式消息。
 */
export const HOST_BRIDGE_PROTOCOL = "purrcat.host-bridge.v1";
export const HOST_BRIDGE_VERSION = 1;
export const REQUIRED_FRAMES_BEFORE_REVEAL = 2;
export const MAX_HOST_BRIDGE_PAYLOAD_BYTES = 65_536;
export const MAX_JSON_DEPTH = 32;

const ALLOWED_TYPES = new Set(["hello", "ready", "theme", "insets", "action", "error"]);
const ALLOWED_THEMES = new Set(["light", "dark"]);
const FORBIDDEN_KEYS = new Set(["__proto__", "constructor", "prototype"]);

const ALLOWED_FIELDS_BY_TYPE = Object.freeze({
  hello: new Set(["v", "type", "token", "theme", "surface", "insetTop", "insetBottom", "titlebarInsetRight"]),
  ready: new Set(["v", "type", "token", "frames", "seq"]),
  theme: new Set(["v", "type", "token", "theme", "bgHex"]),
  insets: new Set(["v", "type", "token", "insetTop", "insetBottom", "titlebarInsetRight"]),
  action: new Set(["v", "type", "token", "action", "payload"]),
  error: new Set(["v", "type", "token", "code", "message"]),
});

function exceedsJsonNesting(rawText, maxDepth = MAX_JSON_DEPTH) {
  let depth = 0;
  let inString = false;
  let escaped = false;
  for (let i = 0; i < rawText.length; i++) {
    const ch = rawText[i];
    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === "\"") {
        inString = false;
      }
      continue;
    }
    if (ch === "\"") {
      inString = true;
    } else if (ch === "{" || ch === "[") {
      depth++;
      if (depth > maxDepth) return true;
    } else if (ch === "}" || ch === "]") {
      depth--;
    }
  }
  return false;
}

function hasForbiddenKeyRecursive(rawText, obj, depth = 0) {
  if (depth > MAX_JSON_DEPTH) return true;
  if (typeof rawText === "string" && /"(?:__proto__|constructor|prototype)"\s*:/.test(rawText)) {
    return true;
  }
  if (!obj || typeof obj !== "object") return false;
  if (Array.isArray(obj)) {
    return obj.some(item => hasForbiddenKeyRecursive(null, item, depth + 1));
  }
  for (const key of Object.keys(obj)) {
    if (FORBIDDEN_KEYS.has(key)) return true;
    if (hasForbiddenKeyRecursive(null, obj[key], depth + 1)) return true;
  }
  return false;
}

function isNonNegativeInt(v) {
  return typeof v === "number" && Number.isInteger(v) && v >= 0;
}

export function validateHostBridgeMessage(rawOrObj) {
  let rawText = null;
  let msg = rawOrObj;
  if (typeof rawOrObj === "string") {
    if (Buffer.byteLength(rawOrObj, "utf8") > MAX_HOST_BRIDGE_PAYLOAD_BYTES) {
      return {ok: false, code: "PAYLOAD_TOO_LARGE"};
    }
    if (exceedsJsonNesting(rawOrObj)) {
      return {ok: false, code: "INVALID_JSON"};
    }
    rawText = rawOrObj;
    try {
      msg = JSON.parse(rawOrObj);
    } catch {
      return {ok: false, code: "INVALID_JSON"};
    }
  }
  if (!msg || typeof msg !== "object" || Array.isArray(msg)) {
    return {ok: false, code: "INVALID_JSON"};
  }
  if (hasForbiddenKeyRecursive(rawText, msg)) {
    return {ok: false, code: "UNSAFE_KEY"};
  }
  if (typeof msg.v !== "number" || !Number.isInteger(msg.v) || msg.v !== HOST_BRIDGE_VERSION) {
    return {ok: false, code: "UNSUPPORTED_VERSION"};
  }
  if (typeof msg.type !== "string" || !ALLOWED_TYPES.has(msg.type)) {
    return {ok: false, code: "UNKNOWN_TYPE"};
  }
  // Closed schema: reject unknown keys not declared for this message type
  const allowedFields = ALLOWED_FIELDS_BY_TYPE[msg.type];
  for (const key of Object.keys(msg)) {
    if (!allowedFields.has(key)) {
      return {ok: false, code: "UNKNOWN_FIELD"};
    }
  }
  if (typeof msg.token !== "string" || !msg.token.trim()) {
    return {ok: false, code: "MISSING_TOKEN"};
  }
  if (msg.type === "hello") {
    if (msg.theme !== undefined && (typeof msg.theme !== "string" || !ALLOWED_THEMES.has(msg.theme))) {
      return {ok: false, code: "INVALID_FIELD"};
    }
    if (msg.surface !== undefined && typeof msg.surface !== "string") {
      return {ok: false, code: "INVALID_FIELD"};
    }
    for (const k of ["insetTop", "insetBottom", "titlebarInsetRight"]) {
      if (msg[k] !== undefined && !isNonNegativeInt(msg[k])) return {ok: false, code: "INVALID_FIELD"};
    }
  }
  if (msg.type === "theme") {
    if (typeof msg.theme !== "string" || !ALLOWED_THEMES.has(msg.theme)) {
      return {ok: false, code: "INVALID_FIELD"};
    }
    if (msg.bgHex !== undefined && (typeof msg.bgHex !== "string" || !/^#[0-9a-fA-F]{3,8}$/.test(msg.bgHex))) {
      return {ok: false, code: "INVALID_FIELD"};
    }
  }
  if (msg.type === "insets") {
    for (const k of ["insetTop", "insetBottom", "titlebarInsetRight"]) {
      if (msg[k] !== undefined && !isNonNegativeInt(msg[k])) return {ok: false, code: "INVALID_FIELD"};
    }
  }
  if (msg.type === "ready") {
    if (typeof msg.frames !== "number" || !Number.isInteger(msg.frames) || msg.frames < REQUIRED_FRAMES_BEFORE_REVEAL) {
      return {ok: false, code: "INSUFFICIENT_FRAMES"};
    }
    if (msg.seq !== undefined && !isNonNegativeInt(msg.seq)) {
      return {ok: false, code: "INVALID_FIELD"};
    }
  }
  if (msg.type === "action") {
    if (typeof msg.action !== "string" || !msg.action.trim()) {
      return {ok: false, code: "INVALID_FIELD"};
    }
    if (msg.payload !== undefined && typeof msg.payload !== "string") {
      return {ok: false, code: "INVALID_FIELD"};
    }
  }
  if (msg.type === "error") {
    if (typeof msg.message !== "string" || !msg.message.trim()) {
      return {ok: false, code: "INVALID_FIELD"};
    }
    if (msg.code !== undefined && typeof msg.code !== "string") {
      return {ok: false, code: "INVALID_FIELD"};
    }
  }
  return {ok: true, message: msg};
}

export function buildHelloMessage({token, theme = "dark", surface = "artifact", insetTop = 0, insetBottom = 0, titlebarInsetRight = 0} = {}) {
  return {
    v: HOST_BRIDGE_VERSION,
    type: "hello",
    token: String(token || ""),
    theme: theme === "light" ? "light" : "dark",
    surface: String(surface || "artifact"),
    insetTop: Math.max(0, Math.trunc(Number(insetTop) || 0)),
    insetBottom: Math.max(0, Math.trunc(Number(insetBottom) || 0)),
    titlebarInsetRight: Math.max(0, Math.trunc(Number(titlebarInsetRight) || 0)),
  };
}
