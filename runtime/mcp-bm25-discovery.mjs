/**
 * Pi CodeMode 启发式 MCP 大工具集 Okapi BM25 懒发现与精简 TypeScript 声明生成器（已加固）：
 * - 按 `sessionId` 隔离持久化 `loadedTools`（不再跨会话互相污染或饿死 `control.addTools`）；
 * - 支持 `unregisterNamespace` / `clearPending` 与 `AbortSignal` 取消等待，彻底杜绝 60s 僵尸挂起与定时器泄漏；
 * - 修复重复精确查询误落入模糊 BM25、单文档语料 `exactName` 被 `score<=0` 误丢、JSDoc 闭合符转义与合法 TS 命名空间声明语法；
 * - 支持 `allOf` Schema 合并、剥离 `mcp__ns__tool` 中的 `mcp` 噪音词、O(N) 命名空间摘要渲染。
 */

const BM25_K1 = 1.2;
const BM25_B = 0.75;
const NAME_WEIGHT = 3.0;
const NAMESPACE_WEIGHT = 0.5;
const WHOLE_NAMESPACE_CHAR_LIMIT = 6_000;
const DECLARATION_CHAR_LIMIT = 16_000;
const MAX_DEFS_DEPTH = 32;
const DEFAULT_PENDING_WAIT_MS = 60_000;

let cachedSegmenter = null;
function getWordSegmenter() {
  if (cachedSegmenter !== null) return cachedSegmenter;
  try {
    if (typeof Intl !== "undefined" && typeof Intl.Segmenter === "function") {
      cachedSegmenter = new Intl.Segmenter("zh", {granularity: "word"});
      return cachedSegmenter;
    }
  } catch {}
  cachedSegmenter = false;
  return false;
}

function naiveStem(token) {
  if (token.length <= 3) return token;
  if (token.endsWith("ies") && token.length > 4) return token.slice(0, -3) + "y";
  if (token.endsWith("ing") && token.length > 5) return token.slice(0, -3);
  if (token.endsWith("ed") && token.length > 4) return token.slice(0, -2);
  if (token.endsWith("es") && token.length > 4 && !token.endsWith("ses")) return token.slice(0, -2);
  if (token.endsWith("s") && !token.endsWith("ss") && token.length > 3) return token.slice(0, -1);
  return token;
}

export function tokenizeSearchText(raw) {
  const text = String(raw || "");
  if (!text.trim()) return [];
  const normalized = text
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
    .replace(/[_\-./:]+/g, " ")
    .toLowerCase();

  const tokens = [];
  if (/^[\x00-\x7f]*$/.test(normalized)) {
    const matches = normalized.match(/[a-z0-9]+/g);
    if (matches) {
      for (const m of matches) {
        const stem = naiveStem(m);
        if (stem) tokens.push(stem);
      }
    }
    return tokens;
  }

  const seg = getWordSegmenter();
  if (seg) {
    for (const part of seg.segment(normalized)) {
      if (!part.isWordLike) continue;
      const w = part.segment.trim();
      if (!w) continue;
      if (/^[a-z0-9]+$/.test(w)) {
        tokens.push(naiveStem(w));
      } else {
        tokens.push(w);
      }
    }
    return tokens;
  }

  for (const part of normalized.split(/\s+/)) {
    if (part) tokens.push(naiveStem(part));
  }
  return tokens;
}

function escapeJsDoc(text) {
  return String(text || "").replace(/\*\//g, "*\\/").replace(/\s+/g, " ").trim();
}

function resolveLocalRef(rootSchema, ref, depth) {
  if (depth > MAX_DEFS_DEPTH || typeof ref !== "string" || !ref.startsWith("#/")) return null;
  const parts = ref.slice(2).split("/").map(p => p.replace(/~1/g, "/").replace(/~0/g, "~"));
  let cur = rootSchema;
  for (const p of parts) {
    if (!cur || typeof cur !== "object" || !Object.hasOwn(cur, p)) return null;
    cur = cur[p];
  }
  return cur;
}

export function schemaToType(schema, {root = schema, depth = 0, seen = new Set(), includeJsDoc = true} = {}) {
  if (!schema || typeof schema !== "object") return "unknown";
  if (depth > MAX_DEFS_DEPTH) return "unknown";
  if (typeof schema.$ref === "string") {
    if (seen.has(schema.$ref)) return "unknown";
    const resolved = resolveLocalRef(root, schema.$ref, depth + 1);
    if (!resolved) return "unknown";
    const nextSeen = new Set(seen);
    nextSeen.add(schema.$ref);
    return schemaToType(resolved, {root, depth: depth + 1, seen: nextSeen, includeJsDoc});
  }
  if (Array.isArray(schema.allOf) && schema.allOf.length > 0) {
    const parts = schema.allOf
      .map(sub => schemaToType(sub, {root, depth: depth + 1, seen, includeJsDoc}))
      .filter(s => s && s !== "unknown");
    return parts.length ? [...new Set(parts)].join(" & ") : "unknown";
  }
  if (Array.isArray(schema.enum) && schema.enum.length > 0) {
    return schema.enum.map(v => JSON.stringify(v)).join(" | ");
  }
  if (Object.hasOwn(schema, "const")) {
    return JSON.stringify(schema.const);
  }
  if (Array.isArray(schema.oneOf) || Array.isArray(schema.anyOf)) {
    const alts = (schema.oneOf || schema.anyOf)
      .map(sub => schemaToType(sub, {root, depth: depth + 1, seen, includeJsDoc}));
    return [...new Set(alts)].join(" | ") || "unknown";
  }
  const t = Array.isArray(schema.type) ? schema.type : (schema.type ? [schema.type] : []);
  if (t.length > 1) {
    return t.map(subType => schemaToType({...schema, type: subType}, {root, depth: depth + 1, seen, includeJsDoc})).join(" | ");
  }
  const primary = t[0] || (schema.properties ? "object" : (schema.items ? "array" : "unknown"));
  switch (primary) {
    case "string": return "string";
    case "number":
    case "integer": return "number";
    case "boolean": return "boolean";
    case "null": return "null";
    case "array": {
      const itemType = schema.items ? schemaToType(schema.items, {root, depth: depth + 1, seen, includeJsDoc}) : "unknown";
      return itemType.includes("|") || itemType.includes("&") ? `(${itemType})[]` : `${itemType}[]`;
    }
    case "object": {
      const props = schema.properties && typeof schema.properties === "object" ? schema.properties : null;
      if (!props || Object.keys(props).length === 0) {
        if (schema.additionalProperties && typeof schema.additionalProperties === "object") {
          const valType = schemaToType(schema.additionalProperties, {root, depth: depth + 1, seen, includeJsDoc});
          return `Record<string, ${valType}>`;
        }
        return "Record<string, unknown>";
      }
      const reqSet = new Set(Array.isArray(schema.required) ? schema.required : []);
      const fields = [];
      for (const [k, propSchema] of Object.entries(props)) {
        const safeKey = /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(k) ? k : JSON.stringify(k);
        const opt = reqSet.has(k) ? "" : "?";
        const tags = [];
        if (includeJsDoc && propSchema && typeof propSchema === "object") {
          if (propSchema.type === "integer") tags.push("@integer");
          if (propSchema.minimum !== undefined) tags.push(`@minimum ${escapeJsDoc(propSchema.minimum)}`);
          if (propSchema.maximum !== undefined) tags.push(`@maximum ${escapeJsDoc(propSchema.maximum)}`);
          if (propSchema.default !== undefined) tags.push(`@default ${escapeJsDoc(JSON.stringify(propSchema.default))}`);
        }
        const prefix = tags.length ? `/** ${tags.join(" ")} */ ` : "";
        const valT = schemaToType(propSchema, {root, depth: depth + 1, seen, includeJsDoc});
        fields.push(`${prefix}${safeKey}${opt}: ${valT}`);
      }
      return `{ ${fields.join("; ")} }`;
    }
    default:
      return "unknown";
  }
}

function safeTsMemberKey(name) {
  return /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(name) ? name : JSON.stringify(name);
}

export function renderDeclarations(tools, {maxChars = DECLARATION_CHAR_LIMIT} = {}) {
  const renderPass = (includeJsDoc, fallbackUnknown) => {
    const byNs = new Map();
    for (const tool of tools) {
      const ns = String(tool.namespace || (tool.fullName?.includes(".") ? tool.fullName.split(".")[0] : "tools"));
      const fn = String(tool.name || (tool.fullName?.includes(".") ? tool.fullName.slice(ns.length + 1) : tool.fullName || "call"));
      if (!byNs.has(ns)) byNs.set(ns, []);
      byNs.get(ns).push({tool, fn});
    }
    const blocks = [];
    for (const [ns, entries] of byNs.entries()) {
      const nsKey = safeTsMemberKey(ns);
      const members = entries.map(({tool, fn}) => {
        const desc = escapeJsDoc(tool.description || "").slice(0, 140);
        const paramType = fallbackUnknown
          ? "Record<string, unknown>"
          : schemaToType(tool.inputSchema || {type: "object"}, {includeJsDoc});
        const head = includeJsDoc && desc ? `  /** ${desc} */\n` : "";
        return `${head}  ${safeTsMemberKey(fn)}(args: ${paramType}): Promise<unknown>;`;
      });
      blocks.push(`declare const ${nsKey}: {\n${members.join("\n")}\n};`);
    }
    return blocks.join("\n");
  };

  let out = renderPass(true, false);
  if (out.length <= maxChars) return out;
  out = renderPass(false, false);
  if (out.length <= maxChars) return out;
  out = renderPass(false, true);
  if (out.length <= maxChars) return out;
  return out.slice(0, Math.max(0, maxChars - 24)) + "\n// ...[truncated]";
}

function normalizeLooseToolRef(raw) {
  const s = String(raw || "").trim();
  if (!s) return {namespace: "", localName: "", fullName: "", searchPhrase: ""};
  const mcpMatch = s.match(/^mcp__([^_]+(?:_[^_]+)*)__(.+)$/);
  if (mcpMatch) {
    return {
      namespace: mcpMatch[1],
      localName: mcpMatch[2],
      fullName: `${mcpMatch[1]}.${mcpMatch[2]}`,
      searchPhrase: `${mcpMatch[1]} ${mcpMatch[2]}`,
    };
  }
  if (s.includes(".")) {
    const idx = s.indexOf(".");
    const ns = s.slice(0, idx);
    const local = s.slice(idx + 1);
    return {namespace: ns, localName: local, fullName: `${ns}.${local}`, searchPhrase: `${ns} ${local}`};
  }
  return {namespace: "", localName: s, fullName: s, searchPhrase: s};
}

export class McpToolCatalog {
  constructor() {
    this._namespaces = new Map();
    this._loadedToolsBySession = new Map(); // sessionId -> Set<fullName>
    this.searchCount = 0;
  }

  _sessionLoadedSet(sessionId = "default") {
    const sid = String(sessionId || "default");
    let set = this._loadedToolsBySession.get(sid);
    if (!set) {
      set = new Set();
      this._loadedToolsBySession.set(sid, set);
    }
    return set;
  }

  clearSession(sessionId = "default") {
    this._loadedToolsBySession.delete(String(sessionId || "default"));
  }

  markNamespacePending(namespace) {
    const ns = String(namespace || "").trim();
    if (!ns) return;
    let entry = this._namespaces.get(ns);
    if (!entry) {
      entry = {pending: true, tools: new Map(), waiters: new Set()};
      this._namespaces.set(ns, entry);
    } else {
      entry.pending = true;
    }
  }

  clearPending(namespace) {
    const ns = String(namespace || "").trim();
    const entry = this._namespaces.get(ns);
    if (!entry) return;
    entry.pending = false;
    for (const wake of [...entry.waiters]) {
      entry.waiters.delete(wake);
      try { wake(false); } catch {}
    }
  }

  unregisterNamespace(namespace) {
    const ns = String(namespace || "").trim();
    const entry = this._namespaces.get(ns);
    if (!entry) return false;
    entry.pending = false;
    for (const wake of [...entry.waiters]) {
      entry.waiters.delete(wake);
      try { wake(false); } catch {}
    }
    this._namespaces.delete(ns);
    return true;
  }

  registerNamespaceTools(namespace, tools = []) {
    const ns = String(namespace || "").trim();
    if (!ns) return;
    let entry = this._namespaces.get(ns);
    if (!entry) {
      entry = {pending: false, tools: new Map(), waiters: new Set()};
      this._namespaces.set(ns, entry);
    }
    entry.tools.clear();
    for (const t of tools) {
      if (!t || !t.name) continue;
      const localName = String(t.name).trim();
      const fullName = `${ns}.${localName}`;
      entry.tools.set(localName, {
        namespace: ns,
        name: localName,
        fullName,
        mcpAlias: `mcp__${ns}__${localName}`,
        description: String(t.description || ""),
        inputSchema: t.inputSchema || t.parameters || {type: "object"},
        _nameTokens: tokenizeSearchText(localName),
        _nsTokens: tokenizeSearchText(ns),
        _descTokens: tokenizeSearchText(t.description || ""),
      });
    }
    entry.pending = false;
    for (const wake of [...entry.waiters]) {
      entry.waiters.delete(wake);
      try { wake(true); } catch {}
    }
  }

  async waitForNamespace(namespace, {timeoutMs = DEFAULT_PENDING_WAIT_MS, signal = null} = {}) {
    const ns = String(namespace || "").trim();
    const entry = this._namespaces.get(ns);
    if (!entry || !entry.pending) return true;
    if (signal?.aborted) return false;
    const waitLimit = Math.max(10, Math.min(DEFAULT_PENDING_WAIT_MS, Number(timeoutMs) || DEFAULT_PENDING_WAIT_MS));
    return await new Promise(resolve => {
      let settled = false;
      const onAbort = () => done(false);
      const done = ok => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        signal?.removeEventListener?.("abort", onAbort);
        entry.waiters.delete(done);
        resolve(ok);
      };
      const timer = setTimeout(() => done(false), waitLimit);
      timer.unref?.();
      signal?.addEventListener?.("abort", onAbort, {once: true});
      entry.waiters.add(done);
    });
  }

  allTools() {
    const list = [];
    for (const entry of this._namespaces.values()) {
      for (const tool of entry.tools.values()) list.push(tool);
    }
    return list;
  }

  loadedModelTools(sessionId = "default") {
    return [...this._sessionLoadedSet(sessionId)].sort();
  }

  renderNamespaceSummary({maxChars = 4096} = {}) {
    const lines = [];
    let totalLen = 0;
    for (const [ns, entry] of [...this._namespaces.entries()].sort((a, b) => a[0].localeCompare(b[0]))) {
      const status = entry.pending ? "pending" : `${entry.tools.size} tools`;
      const sample = [...entry.tools.keys()].slice(0, 6).join(", ");
      const line = `- ${ns} (${status})${sample ? `: ${sample}` : ""}`;
      const added = (lines.length ? 1 : 0) + line.length;
      if (totalLen + added > maxChars) break;
      lines.push(line);
      totalLen += added;
    }
    return lines.join("\n");
  }

  searchCatalog(query, {limit = 10} = {}) {
    this.searchCount += 1;
    const qRaw = String(query || "").trim();
    if (!qRaw) return [];
    const qNorm = normalizeLooseToolRef(qRaw);
    const qTokens = [...new Set(tokenizeSearchText(qNorm.searchPhrase || qRaw))];
    const docs = this.allTools();
    if (!docs.length || !qTokens.length) return [];

    const N = docs.length;
    const df = new Map();
    const docLens = new Array(N);
    let totalLen = 0;

    for (let i = 0; i < N; i++) {
      const d = docs[i];
      const weightedLen = d._nameTokens.length * NAME_WEIGHT + d._nsTokens.length * NAMESPACE_WEIGHT + d._descTokens.length;
      docLens[i] = Math.max(1, weightedLen);
      totalLen += docLens[i];
      const uniq = new Set([...d._nameTokens, ...d._nsTokens, ...d._descTokens]);
      for (const tok of uniq) {
        df.set(tok, (df.get(tok) || 0) + 1);
      }
    }
    const avgdl = totalLen / N;
    const qLocalLower = qNorm.localName.toLowerCase();

    const scored = [];
    for (let i = 0; i < N; i++) {
      const d = docs[i];
      const tf = new Map();
      for (const tok of d._nameTokens) tf.set(tok, (tf.get(tok) || 0) + NAME_WEIGHT);
      for (const tok of d._nsTokens) tf.set(tok, (tf.get(tok) || 0) + NAMESPACE_WEIGHT);
      for (const tok of d._descTokens) tf.set(tok, (tf.get(tok) || 0) + 1);

      let score = 0;
      let matchedTerms = 0;
      for (const qt of qTokens) {
        const freq = tf.get(qt) || 0;
        if (freq <= 0) continue;
        matchedTerms += 1;
        const docFreq = df.get(qt) || 0;
        const idf = Math.log(1 + (N - docFreq + 0.5) / (docFreq + 0.5));
        score += idf * ((freq * (BM25_K1 + 1)) / (freq + BM25_K1 * (1 - BM25_B + BM25_B * (docLens[i] / avgdl))));
      }
      const exactName = (
        d.fullName.toLowerCase() === qNorm.fullName.toLowerCase() ||
        d.mcpAlias.toLowerCase() === qRaw.toLowerCase() ||
        (qLocalLower && d.name.toLowerCase() === qLocalLower)
      ) ? 1 : 0;
      if (score <= 0 && !exactName) continue;

      const coverage = matchedTerms / qTokens.length;
      const fullLocalBonus = (qLocalLower.length > 0 && d.name.toLowerCase().includes(qLocalLower)) ? 1 : 0;
      scored.push({tool: d, score, exactName, coverage, fullLocalBonus});
    }

    scored.sort((a, b) =>
      (b.exactName - a.exactName) ||
      (b.coverage - a.coverage) ||
      (b.fullLocalBonus - a.fullLocalBonus) ||
      (b.score - a.score) ||
      a.tool.fullName.localeCompare(b.tool.fullName),
    );
    return scored.slice(0, Math.max(1, limit));
  }

  async api(queries, {limit = 8, pendingTimeoutMs = DEFAULT_PENDING_WAIT_MS, sessionId = "default", signal = null} = {}) {
    const list = Array.isArray(queries) ? queries : [queries];
    const resolvedTools = [];
    const seen = new Set();
    const pendingWaited = [];
    const namespaceIndexes = [];

    for (const rawQ of list) {
      const q = String(rawQ || "").trim();
      if (!q) continue;
      const norm = normalizeLooseToolRef(q);

      const targetNs = norm.namespace || (this._namespaces.has(q) ? q : "");
      if (targetNs && this._namespaces.get(targetNs)?.pending) {
        const ready = await this.waitForNamespace(targetNs, {timeoutMs: pendingTimeoutMs, signal});
        pendingWaited.push({namespace: targetNs, ready});
      }

      if (!norm.namespace && this._namespaces.has(q)) {
        const entry = this._namespaces.get(q);
        const nsTools = [...entry.tools.values()];
        const fullDecl = renderDeclarations(nsTools);
        if (fullDecl.length <= WHOLE_NAMESPACE_CHAR_LIMIT) {
          for (const t of nsTools) {
            if (!seen.has(t.fullName)) {
              seen.add(t.fullName);
              resolvedTools.push(t);
            }
          }
        } else {
          namespaceIndexes.push({
            namespace: q,
            toolNames: nsTools.map(t => t.fullName),
          });
        }
        continue;
      }

      if (norm.namespace && this._namespaces.has(norm.namespace)) {
        const exact = this._namespaces.get(norm.namespace).tools.get(norm.localName);
        if (exact) {
          if (!seen.has(exact.fullName)) {
            seen.add(exact.fullName);
            resolvedTools.push(exact);
          }
          // Duplicate exact lookup must NOT fall through to fuzzy BM25 search!
          continue;
        }
      }

      const hits = this.searchCatalog(q, {limit});
      for (const h of hits) {
        if (!seen.has(h.tool.fullName)) {
          seen.add(h.tool.fullName);
          resolvedTools.push(h.tool);
        }
      }
    }

    const sessionSet = this._sessionLoadedSet(sessionId);
    const addedTools = [];
    for (const t of resolvedTools) {
      if (!sessionSet.has(t.fullName)) {
        sessionSet.add(t.fullName);
        addedTools.push(t.fullName);
      }
    }

    return {
      tools: resolvedTools.map(t => ({namespace: t.namespace, name: t.name, fullName: t.fullName, description: t.description})),
      declarations: renderDeclarations(resolvedTools),
      namespaceIndexes,
      pendingWaited,
      control: {addTools: addedTools},
      loadedModelTools: this.loadedModelTools(sessionId),
    };
  }
}
