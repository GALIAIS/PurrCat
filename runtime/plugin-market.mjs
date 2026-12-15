// PurrCat signed catalogs. Trust is granted to a reviewed key and source together.
// Nobody gets install rights, extra capabilities or unattended updates by signing a file.
import {
  createHash, createHmac, createPublicKey, randomBytes, randomUUID, sign, verify,
} from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import {MANIFEST_FILENAME, negotiateCapabilities, validatePluginManifest} from "./plugin-kernel.mjs";

const MAX_BYTES = 7 * 1024 * 1024;
const MAX_CATALOGS = 12;
const MAX_PACKAGES = 128;
const FORMAT = "purrcat-market-v1";
const ID = /^[a-z0-9][a-z0-9._-]{1,63}$/;
const HASH = /^[0-9a-f]{64}$/;
const object = value => value !== null && typeof value === "object" && !Array.isArray(value);
const sha256 = data => createHash("sha256").update(data).digest("hex");
const digest = value => sha256(canonical(value));
const problem = error => String(error?.message || "操作失败").slice(0, 500);

function check(ok, message) {
  if (!ok) throw new Error(message);
}

function checkId(id) {
  check(typeof id === "string" && ID.test(id), "插件或来源 ID 无效");
  return id;
}

// UTF-8 JSON with recursively sorted object keys. Never sign a lossy representation.
function canonical(value, depth = 0) {
  check(depth < 48, "插件数据嵌套过深");
  if (Array.isArray(value)) return "[" + value.map(v => canonical(v, depth + 1)).join(",") + "]";
  if (object(value)) {
    return "{" + Object.keys(value).sort().map(key =>
      JSON.stringify(key) + ":" + canonical(value[key], depth + 1)).join(",") + "}";
  }
  check(value === null || typeof value === "string" || typeof value === "boolean" ||
    (typeof value === "number" && Number.isFinite(value)), "仅支持标准 JSON 数据");
  return JSON.stringify(value);
}

function parse(raw) {
  const text = typeof raw === "string" ? raw : canonical(raw);
  check(Buffer.byteLength(text) <= MAX_BYTES, "插件包或目录不能超过 7 MB");
  let data;
  try { data = JSON.parse(text); } catch { throw new Error("插件 JSON 格式错误"); }
  check(object(data), "插件数据必须为 JSON 对象");
  return data;
}

function message(purpose, data) {
  return Buffer.from("PurrCat/" + purpose + "/v1\n" + canonical(data));
}

export function publisherFingerprint(key) {
  const publicKey = key.type === "public" ? key : createPublicKey(key);
  check(publicKey.asymmetricKeyType === "ed25519", "仅支持 Ed25519 密钥");
  return sha256(publicKey.export({type: "spki", format: "der"}));
}

function signed(key, purpose, data) {
  const publicKey = createPublicKey(key);
  publisherFingerprint(publicKey);
  return {...data, signature: {
    algorithm: "Ed25519",
    publicKey: publicKey.export({type: "spki", format: "der"}).toString("base64"),
    value: sign(null, message(purpose, data), key).toString("base64"),
  }};
}

function checkSignature(purpose, record) {
  const {signature, ...data} = record;
  check(object(signature) && signature.algorithm === "Ed25519" && Object.keys(signature).length === 3 &&
    typeof signature.publicKey === "string" && signature.publicKey.length === 60 &&
    typeof signature.value === "string" && signature.value.length === 88, "需要有效的 Ed25519 签名");
  const keyDer = Buffer.from(signature.publicKey, "base64");
  const bytes = Buffer.from(signature.value, "base64");
  let key;
  try { key = createPublicKey({key: keyDer, format: "der", type: "spki"}); }
  catch { throw new Error("签名公钥无效"); }
  check(key.asymmetricKeyType === "ed25519" &&
    key.export({type: "spki", format: "der"}).toString("base64") === signature.publicKey &&
    bytes.length === 64 && bytes.toString("base64") === signature.value &&
    verify(null, message(purpose, data), key, bytes), "签名验证失败");
  return publisherFingerprint(key);
}

function semver(input) {
  check(typeof input === "string" && input.length <= 96, "版本号格式错误");
  const match = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9a-zA-Z-]+(?:\.[0-9a-zA-Z-]+)*))?$/.exec(input);
  check(match, "版本号格式错误 " + input);
  const parts = match.slice(1, 4).map(Number);
  const pre = match[4]?.split(".") || [];
  check(parts.every(Number.isSafeInteger) && !pre.some(p => /^0\d+$/.test(p)), "版本号格式错误 " + input);
  return {parts, pre};
}

function compare(a, b) {
  for (let i = 0; i < 3; i++) {
    if (a.parts[i] !== b.parts[i]) return a.parts[i] - b.parts[i];
  }
  if (!a.pre.length || !b.pre.length) return b.pre.length - a.pre.length;
  for (let i = 0; i < Math.min(a.pre.length, b.pre.length); i++) {
    const x = a.pre[i], y = b.pre[i];
    if (x === y) continue;
    const nx = /^\d+$/.test(x), ny = /^\d+$/.test(y);
    if (nx !== ny) return nx ? -1 : 1;
    if (nx && x.length !== y.length) return x.length - y.length;
    return x < y ? -1 : 1;
  }
  return a.pre.length - b.pre.length;
}

const compareVersions = (a, b) => compare(semver(a), semver(b));

function parseRange(range) {
  check(typeof range === "string" && range.length <= 160 && range.trim(), "依赖版本范围无效");
  if (range === "*") return [];
  return range.trim().split(/\s+/).map(term => {
    const [, op = "=", version] = /^(>=|<=|>|<|=|\^|~)?(.+)$/.exec(term);
    return {op, limit: semver(version)};
  });
}

export function satisfiesPluginVersion(version, range) {
  const terms = parseRange(range);
  let value;
  try { value = semver(version); } catch { return false; }
  // As in SemVer ranges, a prerelease needs an explicit comparator on the same base version.
  if (value.pre.length && !terms.some(({limit}) =>
    limit.pre.length && limit.parts.every((p, i) => p === value.parts[i]))) return false;
  return terms.every(({op, limit}) => {
    const diff = compare(value, limit);
    switch (op) {
      case "=": return diff === 0;
      case ">": return diff > 0;
      case "<": return diff < 0;
      case ">=": return diff >= 0;
      case "<=": return diff <= 0;
      case "^":
      case "~": {
        const lastFixed = op === "~" ? 1 : limit.parts[0] ? 0 : limit.parts[1] ? 1 : 2;
        return diff >= 0 && limit.parts.slice(0, lastFixed + 1).every((p, i) => p === value.parts[i]);
      }
    }
  });
}

function dependencies(manifest, installed) {
  const deps = manifest.dependencies === undefined ? {} : manifest.dependencies;
  check(object(deps) && Object.keys(deps).length <= 32, "依赖必须为最多 32 项的版本映射");
  return Object.entries(deps).map(([id, range]) => {
    check(checkId(id) !== manifest.id, "插件不能依赖自身");
    const installedVersion = installed?.get(id)?.version || "";
    const satisfied = satisfiesPluginVersion(installedVersion, range);
    return {id, range, installedVersion, satisfied};
  });
}

function validateBundle(bundle) {
  const {manifest, files} = bundle;
  check(Object.keys(bundle).every(k => ["manifest", "files", "signature"].includes(k)), "签名插件包存在未知字段");
  const checked = validatePluginManifest(manifest);
  check(checked.ok, checked.errors.join("，"));
  check(manifest.id === checked.manifest.id && manifest.kind === "community", "签名插件清单必须使用规范 ID 和 community 类型");
  semver(manifest.version);
  dependencies(manifest);
  check(object(files) && Object.keys(files).length <= 32, "插件最多包含 32 个文本文件");
  for (const [name, content] of Object.entries(files)) {
    check(name && path.posix.normalize(name) === name && !name.includes("\\") && !name.includes("\0") &&
      !name.endsWith("/") && !path.win32.isAbsolute(name) && name !== "." && name !== "__proto__" &&
      name.toLowerCase() !== MANIFEST_FILENAME && name !== "package-lock.json" &&
      !name.split("/").some(p => ["..", "node_modules", ".git"].includes(p)), "插件文件路径无效");
    check(typeof content === "string" && Buffer.byteLength(content) <= 256 * 1024 &&
      Buffer.from(content).toString() === content, "仅支持不超过 256 KB 的 UTF-8 文本文件");
  }
  const entry = checked.manifest.entrypoint;
  check(!entry || Object.hasOwn(files, path.posix.normalize(entry)), "缺少入口文件");
  return checked.manifest;
}

export function signPluginBundle(key, raw) {
  const input = parse(raw);
  const {manifest, files = {}} = input.payload ?? input;
  check(object(manifest) && !["builtin", "core"].includes(manifest.kind), "需要本地插件清单");
  const bundle = {manifest: {...manifest, kind: "community"}, files};
  validateBundle(bundle);
  return parse(signed(key, "plugin", bundle));
}

export function signPluginCatalog(key, {id, name, sequence, packages}) {
  const catalog = signed(key, "catalog", {format: FORMAT, id, name, sequence, packages});
  readCatalog(catalog, "");
  return catalog;
}

function sourceURL(value) {
  check(typeof value === "string" && value.length <= 2048 && URL.canParse(value), "来源地址无效");
  const url = new URL(value);
  check(url.protocol === "https:" && !url.username && !url.password && !url.hash, "来源必须为无凭据的 HTTPS 地址");
  return url.href;
}

function readCatalog(raw, url) {
  const input = parse(raw);
  const catalog = input.payload ?? input;
  check(object(catalog), "目录格式错误");
  const single = Object.hasOwn(catalog, "manifest");
  if (!single) {
    check(catalog.format === FORMAT && Array.isArray(catalog.packages) && catalog.packages.length > 0 &&
      catalog.packages.length <= MAX_PACKAGES && Object.keys(catalog).length === 6, "签名目录格式错误");
    check(Number.isSafeInteger(catalog.sequence) && catalog.sequence >= 1, "目录序号必须为正整数");
  }
  const fingerprint = checkSignature(single ? "plugin" : "catalog", catalog);
  const {id, name} = single ? catalog.manifest : catalog;
  checkId(id);
  check(typeof name === "string" && name.trim() && name.length <= 80, "来源名称无效");
  const groups = new Map(), releases = {};
  for (const bundle of single ? [catalog] : catalog.packages) {
    check(object(bundle), "目录中的插件包无效");
    if (!single) check(checkSignature("plugin", bundle) === fingerprint, "目录和插件的签名公钥不一致");
    const manifest = validateBundle(bundle);
    const key = manifest.id + "@" + manifest.version;
    check(!Object.hasOwn(releases, key), "目录包含重复版本 " + key);
    releases[key] = digest(bundle);
    if (!groups.has(manifest.id)) groups.set(manifest.id, []);
    groups.get(manifest.id).push({bundle, manifest, hash: releases[key]});
  }
  for (const versions of groups.values()) versions.sort((a, b) => compareVersions(b.manifest.version, a.manifest.version));
  const sourceFingerprint = digest({id, fingerprint, url});
  const info = {id, name, url, fingerprint, sourceFingerprint, sequence: single ? 0 : catalog.sequence, count: groups.size};
  return {info, catalog, groups, releases, hash: digest(catalog)};
}

export function inspectPluginCatalog(catalog, url = "") {
  return readCatalog(catalog, url ? sourceURL(url) : "").info;
}

async function download(url) {
  let response;
  try {
    response = await fetch(url, {
      redirect: "error", signal: AbortSignal.timeout(12_000), credentials: "omit",
      headers: {accept: "application/json"},
    });
  } catch { throw new Error("目录下载失败，请检查 HTTPS 地址和网络"); }
  if (!response.ok || Number(response.headers.get("content-length")) > MAX_BYTES) {
    await response.body?.cancel();
    throw new Error(response.ok ? "目录不能超过 7 MB" : "目录下载失败 HTTP " + response.status);
  }
  const chunks = [];
  let length = 0;
  for await (const chunk of response.body) {
    length += chunk.length;
    check(length <= MAX_BYTES, "目录不能超过 7 MB");
    chunks.push(chunk);
  }
  return new TextDecoder("utf-8", {fatal: true}).decode(Buffer.concat(chunks));
}

async function getCatalog({url, catalog}) {
  check(Boolean(url) !== (catalog !== undefined && catalog !== null), "请提供 HTTPS 地址或手动目录");
  const address = url ? sourceURL(url) : "";
  return readCatalog(address ? await download(address) : catalog, address);
}

async function atomicJson(file, value) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const tmp = file + "." + randomUUID() + ".tmp";
  try {
    await fs.writeFile(tmp, JSON.stringify(value), {mode: 0o600, flag: "wx"});
    await fs.rename(tmp, file);
  } finally {
    await fs.rm(tmp, {force: true});
  }
}

function selectSource(state, id) {
  checkId(id);
  const source = state.sources.find(s => s.id === id);
  check(source, "未订阅该来源");
  return source;
}

function matchSource(current, next) {
  check(current.sourceFingerprint === next.sourceFingerprint && current.fingerprint === next.fingerprint &&
    current.id === next.id && current.url === next.url, "来源地址或公钥已变更，请重新核对指纹");
}

function remember(state, record) {
  const {info, hash, releases} = record;
  const old = state.history.find(entry => entry.sourceFingerprint === info.sourceFingerprint);
  if (old) {
    check((info.sequence === 0) === (old.sequence === 0), "不能更换签名目录类型");
    check(info.sequence >= old.sequence, "禁止回退目录序号");
    if (info.sequence && info.sequence === old.sequence) check(old.hash === hash, "同一目录序号的内容不可变更");
    if (!info.sequence) check(compareVersions(record.catalog.manifest.version, old.version) >= 0, "禁止回退单包来源版本");
    for (const [version, content] of Object.entries(releases)) {
      check(!old.releases[version] || old.releases[version] === content, "已发布的插件版本不可变更 " + version);
    }
  }
  const entry = {
    sourceFingerprint: info.sourceFingerprint, sequence: info.sequence, hash,
    version: info.sequence ? "" : record.catalog.manifest.version,
    releases: {...old?.releases, ...releases},
  };
  if (old) Object.assign(old, entry);
  else state.history.push(entry);
}

function autoBlock(snapshot, current, receipt, source, next, local, deps) {
  if (!current) return "请先手动安装";
  if (!receipt || receipt.sourceFingerprint !== source.sourceFingerprint) return "当前插件不属于此来源";
  if (!local || digest(local) !== receipt.hash) return "本地源码已变化，请手动确认";
  try {
    if (checkSignature("plugin", {...local, signature: receipt.signature}) !== source.fingerprint) return "发布者已变化";
  } catch { return "本地签名校验失败"; }
  if (snapshot.safeMode || snapshot.stateError) return "安全模式暂停自动更新";
  if (!current.enabled || current.status !== "active") return "插件未运行";
  if (!next) return "目录中没有此插件";
  if (next.manifest.executionTier !== current.executionTier) return "运行方式已变化，请手动确认";
  if (Object.hasOwn(local.files, "package.json") && !Object.hasOwn(next.bundle.files, "package.json")) {
    return "受管依赖清单已变化，请手动确认";
  }
  for (const field of ["bridgeClients", "bridgeTargets", "flows"]) {
    if (canonical(local.manifest[field] ?? []) !== canonical(next.bundle.manifest[field] ?? [])) {
      return "跨插件调用或流程已变化，请手动确认";
    }
  }
  const existing = new Set([...current.capabilities.required, ...current.capabilities.optional]);
  const {required, optional} = next.manifest.capabilities;
  if ([...required, ...optional].some(cap => !existing.has(cap)) ||
      required.some(cap => !current.capabilities.required.includes(cap)) ||
      !negotiateCapabilities(next.manifest, new Set(current.configuredCapabilities)).compatible) {
    return "权限已变化，请手动确认";
  }
  if (deps.some(dep => !dep.satisfied)) return "请先安装兼容的依赖版本";
  return "";
}

function dependencyProblem(id, version, deps, state, installed) {
  const missing = deps.filter(d => !d.satisfied).map(d => d.id + " " + d.range);
  if (missing.length) return "依赖未满足 " + missing.join("、");
  const graph = new Map();
  for (const rec of state.receipts) {
    if (rec.id === id || installed.get(rec.id)?.version !== rec.version) continue;
    const reverse = rec.dependencies.find(d => d.id === id);
    if (reverse && !satisfiesPluginVersion(version, reverse.range)) {
      return rec.id + " 需要 " + id + " " + reverse.range;
    }
    graph.set(rec.id, rec.dependencies);
  }
  const seen = new Set();
  function cycle(dep) {
    if (dep.id === id) return true;
    if (seen.has(dep.id)) return false;
    seen.add(dep.id);
    return graph.get(dep.id)?.some(cycle);
  }
  return deps.some(cycle) ? "检测到循环依赖" : "";
}

export function createPluginMarket({home, kernel, canAutoUpdate = () => true}) {
  const root = path.join(home, ".galiais", "plugin-market");
  const indexFile = path.join(root, "index.json");
  const reviewKey = randomBytes(32);
  let queue = Promise.resolve();

  function cacheFile(hash) {
    check(typeof hash === "string" && HASH.test(hash), "目录摘要无效");
    return path.join(root, hash + ".json");
  }

  const save = state => atomicJson(indexFile, state);
  const installedMap = snapshot => new Map(snapshot.plugins.map(p => [p.id, p]));
  const receiptFor = (state, id) => state.receipts.find(r => r.id === id);
  const disk = async id => (await kernel.exportPluginBundle(id)).payload;

  async function load() {
    let state;
    try { state = JSON.parse(await fs.readFile(indexFile, "utf8")); }
    catch (error) {
      if (error.code === "ENOENT") return {format: 1, sources: [], history: [], receipts: []};
      throw new Error("插件来源记录读取失败，请检查本地文件");
    }
    check(state?.format === 1 && Array.isArray(state.sources) && Array.isArray(state.receipts) &&
      Array.isArray(state.history), "插件来源记录损坏");
    // Resolve a crash between the kernel's staged swap and our receipt commit from the actual files.
    if (state.pending) {
      const {id, receipt} = state.pending;
      const installed = installedMap(kernel.snapshot()).has(id);
      const local = installed ? await disk(id).catch(() => null) : null;
      const current = local ? digest(local) : "";
      if (!installed) {
        setReceipt(state, id, null);
      } else if (!local) {
        const existing = receiptFor(state, id) || receipt;
        if (existing) setReceipt(state, id, {...existing, autoUpdate: false});
      } else if (current === state.pending.hash) {
        setReceipt(state, id, receipt);
      } else if (current !== state.pending.beforeHash && !receiptFor(state, id) && receipt) {
        // Uncertain whether this was a locally edited successful install. Keep the signer pinned.
        setReceipt(state, id, {...receipt, autoUpdate: false});
      }
      delete state.pending;
      await save(state);
    }
    return state;
  }

  function serialized(fn) {
    return (params = {}) => {
      const task = queue.then(async () => fn(await load(), params));
      queue = task.catch(() => {});
      return task;
    };
  }

  async function cached(source) {
    const file = cacheFile(source.hash);
    check((await fs.stat(file)).size <= MAX_BYTES, "缓存目录过大");
    const record = readCatalog(await fs.readFile(file, "utf8"), source.url);
    matchSource(source, record.info);
    check(record.hash === source.hash && source.sequence === record.info.sequence, "目录缓存校验失败");
    return record;
  }

  async function store(state, record, current) {
    const {info, catalog, hash} = record;
    if (current) matchSource(current, info);
    else check(state.sources.length < MAX_CATALOGS, "订阅来源已达上限");
    const oldHash = current?.hash;
    // Keep the old index and high-water marks intact if either cache or index persistence fails.
    const draft = {...state, history: state.history.map(item => ({...item}))};
    remember(draft, record);
    const source = {...info, hash, updatedAt: Date.now(), error: ""};
    draft.sources = current ? state.sources.map(s => s === current ? source : s) : [...state.sources, source];
    check(draft.sources.reduce((count, s) => count + s.count, 0) <= 256, "订阅插件数量超过 256");
    await atomicJson(cacheFile(hash), catalog);
    await save(draft);
    state.history = draft.history;
    if (current) Object.assign(current, source);
    else state.sources.push(source);
    if (oldHash && !state.sources.some(s => s.hash === oldHash)) await fs.rm(cacheFile(oldHash), {force: true}).catch(() => {});
  }

  async function refreshSources(state, sources, {catalog, strict = false} = {}) {
    // Bound both memory use and latency. Only the downloads overlap, never index commits.
    const remote = sources.filter(s => s.url || catalog != null);
    for (let offset = 0; offset < remote.length; offset += 2) {
      const batch = remote.slice(offset, offset + 2);
      const downloads = await Promise.allSettled(batch.map(s => getCatalog({url: s.url, catalog})));
      for (const [index, result] of downloads.entries()) {
        const source = batch[index];
        try {
          if (result.status === "rejected") throw result.reason;
          await store(state, result.value, source);
        } catch (error) {
          source.error = problem(error);
          await save(state);
          if (strict) throw error;
        }
      }
    }
  }

  async function list(state) {
    const snapshot = kernel.snapshot();
    const installed = installedMap(snapshot);
    const sources = [], plugins = [];
    for (const source of state.sources) {
      const {hash, ...info} = source;
      sources.push(info);
      let record;
      try { record = await cached(source); }
      catch { info.error = "目录缓存校验失败，请刷新来源"; continue; }
      for (const [id, candidates] of record.groups) {
        const next = candidates[0];
        const {name, version, description, author, executionTier} = next.manifest;
        const deps = dependencies(next.bundle.manifest, installed);
        const current = installed.get(id);
        const rec = receiptFor(state, id);
        const owns = current && rec?.sourceFingerprint === source.sourceFingerprint;
        const local = owns ? await disk(id).catch(() => null) : null;
        let blockedReason = autoBlock(snapshot, current, rec, source, next, local, deps) ||
          dependencyProblem(id, version, deps, state, installed);
        let updateAvailable = false;
        if (current) {
          try { updateAvailable = compareVersions(version, current.version) > 0; }
          catch { blockedReason = "已安装版本格式异常，请手动确认"; }
        }
        plugins.push({
          id, sourceId: source.id, name, version, versions: candidates.map(c => c.manifest.version),
          description, author, executionTier, installedVersion: current?.version || "",
          updateAvailable, autoUpdate: Boolean(owns && rec.autoUpdate), canAutoUpdate: !blockedReason,
          blockedReason, dependencies: deps, fingerprint: source.fingerprint,
        });
      }
    }
    return {sources, plugins};
  }

  async function subscribe(state, params) {
    const record = await getCatalog(params);
    check(params.fingerprint === record.info.fingerprint && params.sourceFingerprint === record.info.sourceFingerprint,
      "请先核对来源和公钥指纹");
    const current = state.sources.find(s => s.id === record.info.id);
    await store(state, record, current);
    return list(state);
  }

  async function refresh(state, {sourceId, catalog}) {
    if (sourceId) {
      const source = selectSource(state, sourceId);
      check(!source.url || catalog == null, "HTTPS 来源只允许从原地址刷新");
      await refreshSources(state, [source], {catalog, strict: true});
    } else {
      check(catalog == null, "刷新手动目录须指定来源");
      await refreshSources(state, state.sources);
    }
    return list(state);
  }

  async function remove(state, {sourceId}) {
    const source = selectSource(state, sourceId);
    state.sources = state.sources.filter(s => s !== source);
    for (const rec of state.receipts) if (rec.sourceFingerprint === source.sourceFingerprint) rec.autoUpdate = false;
    await save(state);
    if (!state.sources.some(s => s.hash === source.hash)) await fs.rm(cacheFile(source.hash), {force: true});
    return list(state);
  }

  async function removeInstalled(state, {pluginId}) {
    checkId(pluginId);
    const rec = receiptFor(state, pluginId);
    if (rec) {
      // Crash recovery distinguishes a completed uninstall from an interrupted attempt.
      state.pending = {id: pluginId, receipt: null, hash: ""};
      await save(state);
    }
    try {
      const snapshot = await kernel.removeLocalPlugin(pluginId);
      setReceipt(state, pluginId, null);
      return snapshot;
    } finally {
      if (rec) {
        delete state.pending;
        await save(state);
      }
    }
  }

  async function updatePolicy(state, {pluginId, enabled, sourceId}) {
    const rec = receiptFor(state, checkId(pluginId));
    check(typeof enabled === "boolean" && rec?.signature, "请先安装受信来源的签名插件");
    check(!sourceId || rec.sourceId === sourceId, "当前插件不属于此来源");
    if (enabled) {
      const item = (await list(state)).plugins.find(p => p.id === pluginId && p.sourceId === rec.sourceId);
      check(item?.canAutoUpdate, item?.blockedReason || "来源尚未受信或已移除");
    }
    rec.autoUpdate = enabled;
    await save(state);
    return list(state);
  }

  function setReceipt(state, id, receipt) {
    state.receipts = state.receipts.filter(r => r.id !== id);
    if (receipt) state.receipts.push(receipt);
  }

  async function resolveBundle(state, params) {
    if (params.sourceId && !params.manifest && !params.payload) {
      const source = selectSource(state, params.sourceId);
      const record = await cached(source);
      const choices = record.groups.get(checkId(params.pluginId));
      const chosen = params.version ? choices?.find(v => v.manifest.version === params.version) : choices?.[0];
      check(chosen, "来源未提供此插件版本");
      return {bundle: chosen.bundle, source, fingerprint: source.fingerprint};
    }
    check(!Object.hasOwn(params, "payload") || !Object.hasOwn(params, "signature"), "签名必须放在插件包内");
    const input = params.payload ?? params;
    const {manifest, files = {}} = input;
    const bundle = parse({manifest, files, ...(Object.hasOwn(input, "signature") ? {signature: input.signature} : {})});
    if (!Object.hasOwn(bundle, "signature")) return {bundle, source: null, fingerprint: ""};
    const fingerprint = checkSignature("plugin", bundle);
    validateBundle(bundle);
    const hash = digest(bundle);
    // Trust is scoped to an exact published release. A shared key alone cannot widen the subscription.
    for (const source of state.sources) {
      if (source.fingerprint !== fingerprint) continue;
      const record = await cached(source).catch(() => null);
      if (record?.groups.get(manifest.id)?.some(item => item.hash === hash)) return {bundle, source, fingerprint};
    }
    return {bundle, source: null, fingerprint};
  }

  async function prepare(state, params) {
    const {bundle, source, fingerprint} = await resolveBundle(state, params);
    const review = await kernel.previewPluginBundle(bundle);
    const {id, version} = review.manifest;
    const rec = review.previous && receiptFor(state, id);
    if (rec?.signature) check(rec.fingerprint === fingerprint, "已签名插件禁止被未签名包或其他发布者覆盖");
    if (rec?.signature && rec.version === version) {
      check(rec.hash === digest({manifest: bundle.manifest, files: bundle.files}), "已发布的插件版本不可变更");
    }
    const local = review.previous ? await disk(id) : null;
    const snapshot = kernel.snapshot();
    check(snapshot.generationId === review.expectedGenerationId, "插件已变化，请重新预检");
    const installed = installedMap(snapshot);
    const deps = dependencies(bundle.manifest, installed);
    const blockedReason = dependencyProblem(id, version, deps, state, installed);
    const localHash = local ? digest(local) : "";
    const replacesLocal = Boolean(local && fingerprint && (!rec?.signature || rec.hash !== localHash));
    let downgrade = false;
    if (local) {
      try { downgrade = compareVersions(version, review.previous.version) < 0; }
      catch { downgrade = false; }
    }
    const sourceId = source?.id || "";
    const reviewToken = createHmac("sha256", reviewKey).update(canonical({
      generation: review.expectedGenerationId, bundle, localHash,
      source: source?.sourceFingerprint || "", deps, blockedReason,
    })).digest("hex");
    return {
      bundle, source, localHash, review: {
        ...review, sourceId, fingerprint, signed: Boolean(fingerprint), trusted: Boolean(source),
        reviewToken, dependencies: deps, downgrade, replacesLocal, blockedReason,
      },
    };
  }

  async function commit(state, bundle, source, {expectedGenerationId, grantedCapabilities, autoUpdate, beforeHash, automatic}) {
    const {manifest, files, signature} = bundle;
    const {id, version} = manifest;
    const hash = digest({manifest, files});
    const receipt = source ? {
      id, version, hash, signature, autoUpdate,
      fingerprint: source.fingerprint, sourceId: source.id, sourceFingerprint: source.sourceFingerprint,
      dependencies: dependencies(manifest).map(({id, range}) => ({id, range})),
    } : null;
    // Keep the receipt recoverable if the host exits after the directory swap.
    if (receipt || receiptFor(state, id)) {
      state.pending = {id, receipt, hash, beforeHash};
      await save(state);
    }
    let snapshot;
    try {
      if (automatic && !canAutoUpdate()) return null;
      snapshot = await kernel.installPluginBundle({manifest, files, expectedGenerationId, grantedCapabilities});
      setReceipt(state, id, receipt);
    } finally {
      if (state.pending) {
        delete state.pending;
        await save(state);
      }
    }
    return snapshot;
  }

  async function install(state, params) {
    check(typeof params.reviewToken === "string" && HASH.test(params.reviewToken) &&
      typeof params.expectedGenerationId === "string", "请先预检并确认安装");
    check(Array.isArray(params.grantedCapabilities), "请确认插件权限");
    const {bundle, source, review, localHash} = await prepare(state, params);
    check(!review.signed || review.trusted, "请先核对指纹并订阅签名来源");
    check(review.reviewToken === params.reviewToken && review.expectedGenerationId === params.expectedGenerationId,
      "预检已失效，请重新预检并确认安装");
    check(!review.blockedReason, review.blockedReason);
    check(!review.downgrade || params.version === review.manifest.version, "请明确选择要降级的版本");
    const previous = review.previous && receiptFor(state, review.manifest.id);
    const keepAuto = Boolean(previous?.autoUpdate && source?.sourceFingerprint === previous.sourceFingerprint &&
      !review.downgrade && !review.replacesLocal);
    return commit(state, bundle, source, {
      expectedGenerationId: review.expectedGenerationId, grantedCapabilities: params.grantedCapabilities,
      autoUpdate: keepAuto, beforeHash: localHash,
    });
  }

  async function exportBundle(state, {pluginId}) {
    const result = await kernel.exportPluginBundle(checkId(pluginId));
    const receipt = receiptFor(state, pluginId);
    if (receipt?.signature && digest(result.payload) === receipt.hash) {
      const signedPayload = {...result.payload, signature: receipt.signature};
      check(checkSignature("plugin", signedPayload) === receipt.fingerprint, "已安装插件签名不匹配");
      result.payload = signedPayload;
    }
    return result;
  }

  // Recheck current policy, grants, files and dependency versions after each successful swap.
  // Unsatisfied edges are retried only if another package actually advanced in this pass.
  async function autoUpdate(state, {refresh = true}) {
    const results = [];
    const initial = kernel.snapshot();
    const active = installedMap(initial);
    const targets = new Map();
    const bySource = new Map();
    for (const rec of state.receipts.filter(r => r.autoUpdate)) {
      const current = active.get(rec.id);
      if (!canAutoUpdate()) {
        results.push({id: rec.id, status: "skipped", error: "插件使用中，已暂停自动更新"});
        continue;
      }
      if (!current || !current.enabled || current.status !== "active" || initial.safeMode || initial.stateError) {
        results.push({id: rec.id, status: "skipped", error: "插件未运行或处于安全模式"});
        continue;
      }
      const source = state.sources.find(s => s.sourceFingerprint === rec.sourceFingerprint);
      if (!source) continue;
      if (!bySource.has(source)) bySource.set(source, []);
      bySource.get(source).push(rec);
    }
    if (refresh) await refreshSources(state, [...bySource.keys()]);
    for (const [source, receipts] of bySource) {
      let catalog;
      try {
        check(!source.error, source.error);
        catalog = await cached(source);
      } catch (error) {
        for (const {id} of receipts) results.push({id, status: "failed", error: problem(error)});
        continue;
      }
      for (const rec of receipts) {
        const next = catalog.groups.get(rec.id)?.[0];
        if (next) targets.set(rec.id, {rec, source, next});
        else results.push({id: rec.id, status: "failed", error: "来源已下架此插件"});
      }
    }
    while (targets.size) {
      let advanced = false;
      for (const [id, target] of targets) {
        const {rec, source, next} = target;
        try {
          const snapshot = kernel.snapshot();
          const installed = installedMap(snapshot);
          const current = installed.get(id);
          check(current, "插件已卸载");
          if (compareVersions(next.manifest.version, current.version) <= 0) {
            results.push({id, status: "current"});
          } else {
            const local = await disk(id);
            const deps = dependencies(next.bundle.manifest, installed);
            target.blocked = autoBlock(snapshot, current, rec, source, next, local, deps) ||
              dependencyProblem(id, next.manifest.version, deps, state, installed);
            if (target.blocked) continue;
            const updated = await commit(state, next.bundle, source, {
              expectedGenerationId: snapshot.generationId, grantedCapabilities: current.configuredCapabilities,
              autoUpdate: true, beforeHash: rec.hash, automatic: true,
            });
            if (!updated) {
              target.blocked = "插件使用中，已暂停自动更新";
              continue;
            }
            results.push({id, status: "updated"});
            advanced = true;
          }
        } catch (error) {
          // The kernel restores the previous directory and grant set on activation failure.
          results.push({id, status: "failed", error: problem(error)});
        }
        targets.delete(id);
      }
      if (!advanced) break;
    }
    for (const [id, target] of targets) results.push({id, status: "skipped", error: target.blocked});
    return {...await list(state), results};
  }

  return {
    inspect: async params => (await getCatalog(params)).info,
    list: serialized(list), subscribe: serialized(subscribe), refresh: serialized(refresh),
    remove: serialized(remove), removeInstalled: serialized(removeInstalled), updatePolicy: serialized(updatePolicy),
    preview: serialized(async (state, params) => (await prepare(state, params)).review),
    install: serialized(install), autoUpdate: serialized(autoUpdate), exportBundle: serialized(exportBundle),
  };
}
