import fs from "node:fs/promises";
import {constants} from "node:fs";
import {computeUnifiedDiff} from "./safe-file-io.mjs";
import net from "node:net";
import path from "node:path";
import {randomUUID} from "node:crypto";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {createInterface} from "node:readline";
import {assertPathAccess} from "./security-policy.mjs";
import {createTerminalHub} from "./terminal-hub.mjs";

const execFileAsync = promisify(execFile);

/**
 * 手机版 Agent Harness 开发者工具集（运行在隔离 Ubuntu 虚拟机内）：
 * 1. 真内核伪终端（PTY，基于 util-linux `script -qfc` 分配真实 `/dev/pts/N`）；
 * 2. Git SSH 密钥生成与 HTTPS/SSH 仓库克隆（凭据走内存参数，不写入 `.git/config`）；
 * 3. 虚拟机监听端口自动探测（读取 `/proc/net/tcp*`）与高速多路复用本地 TCP 隧道；
 * 4. 外部 Agent 轮次结束自动提取 `git diff` 供手机端改动抽屉查看。
 */
export function createDevToolsHub({home, baseEnv, notify, prepareSshPtyLaunch = null, preparePtyEnv = null}) {
  const terminals = createTerminalHub({home, baseEnv, notify, prepareSshPtyLaunch, preparePtyEnv});
  const tcpConns = new Map(); // connId -> {state, socket}
  const clones = new Set();


  async function ensureSshKey() {
    const sshDir = path.join(home, ".ssh");
    const keyPath = path.join(sshDir, "id_ed25519");
    const pubPath = keyPath + ".pub";
    await fs.mkdir(sshDir, {recursive: true, mode: 0o700});
    try {
      await fs.stat(pubPath);
    } catch {
      await execFileAsync("/usr/bin/ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-C", "galiais-vm-git", "-f", keyPath], {timeout: 15_000});
      const cfgPath = path.join(sshDir, "config");
      try { await fs.stat(cfgPath); } catch {
        await fs.writeFile(cfgPath, "Host *\n  StrictHostKeyChecking accept-new\n  IdentityFile ~/.ssh/id_ed25519\n", {mode: 0o600});
      }
    }
    const publicKey = (await fs.readFile(pubPath, "utf8")).trim();
    return {publicKey};
  }

  async function cloneRepo({url, targetDir, branch, token}) {
    const cleanUrl = String(url || "").trim();
    if (!cleanUrl || (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("git@") && !cleanUrl.startsWith("ssh://"))) {
      throw new Error("仅支持 https://、git@ 或 ssh:// 格式的 Git 仓库地址");
    }
    const parsedUrl = cleanUrl.startsWith("git@") ? null : new URL(cleanUrl);
    if (parsedUrl && (parsedUrl.password || parsedUrl.search || parsedUrl.hash || (parsedUrl.protocol === "https:" && parsedUrl.username))) {
      throw new Error("仓库地址不能包含密码或查询参数，请在令牌栏填写凭据");
    }
    const dest = path.resolve(home, String(targetDir || "").trim());
    if (!dest.startsWith(home + "/") || dest === home) {
      throw new Error("目标目录必须位于 /home/agent/ 下");
    }
    await fs.mkdir(path.dirname(dest), {recursive: true});

    const args = [];
    const env = {...baseEnv(null, null), GIT_TERMINAL_PROMPT: "0"};
    if (token && cleanUrl.startsWith("https://")) {
      const basic = Buffer.from(`x-access-token:${String(token).trim()}`, "utf8").toString("base64");
      env.GIT_CONFIG_COUNT = "1";
      env.GIT_CONFIG_KEY_0 = `http.${parsedUrl.origin}/.extraHeader`;
      env.GIT_CONFIG_VALUE_0 = `Authorization: Basic ${basic}`;
    }
    args.push("clone", "--progress");
    if (branch && String(branch).trim()) args.push("--branch", String(branch).trim());
    args.push("--", cleanUrl, dest);

    if (cleanUrl.startsWith("git@") || cleanUrl.startsWith("ssh://")) {
      await ensureSshKey();
    }

    const child = spawn("/usr/bin/git", args, {cwd: home, env, detached: process.platform !== "win32", stdio: ["ignore", "pipe", "pipe"]});
    clones.add(child);
    let timedOut = false;
    const stopClone = () => {
      const send = sig => {
        try {
          if (process.platform !== "win32" && child.pid) process.kill(-child.pid, sig);
          else if (child.exitCode === null && child.signalCode === null) child.kill(sig);
        } catch (err) {
          if (err?.code === "ESRCH") return;
          if (child.exitCode === null && child.signalCode === null) {
            try { child.kill(sig); } catch {}
          }
        }
      };
      send("SIGTERM");
      setTimeout(() => send("SIGKILL"), 2500).unref?.();
    };
    const timer = setTimeout(() => { timedOut = true; stopClone(); }, 5 * 60 * 1000);
    const forward = (stream) => {
      const rl = createInterface({input: stream, crlfDelay: Infinity});
      rl.on("line", line => notify("git/cloneLog", {line: line.replace(/\r/g, " ").slice(0, 400)}));
    };
    forward(child.stdout);
    forward(child.stderr);

    const code = await new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("close", c => resolve(c ?? 1));
    }).finally(() => { clearTimeout(timer); clones.delete(child); });
    if (timedOut) throw new Error("git clone 超时，已停止；目标目录可能包含未完成的下载");
    if (code !== 0) throw new Error(`git clone 失败 · 退出码 ${code}`);
    return {ok: true, path: dest};
  }

  async function listListeningPorts(excludePorts = []) {
    const excluded = new Set([22, ...excludePorts.map(Number)]);
    const found = new Set();
    for (const procFile of ["/proc/net/tcp", "/proc/net/tcp6"]) {
      let text = "";
      try { text = await fs.readFile(procFile, "utf8"); } catch { continue; }
      const lines = text.trim().split("\n").slice(1);
      for (const line of lines) {
        const cols = line.trim().split(/\s+/);
        if (cols.length < 4 || cols[3] !== "0A") continue; // 0A = TCP_LISTEN
        const local = cols[1];
        const portHex = local.split(":")[1];
        const port = Number.parseInt(portHex, 16);
        if (port >= 1024 && port <= 65535 && !excluded.has(port)) found.add(port);
      }
    }
    return {ports: [...found].sort((a, b) => a - b)};
  }

  async function openTcp({connId, port}) {
    const p = Number(port);
    if (typeof connId !== "string" || !/^[a-zA-Z0-9-]{1,100}$/.test(connId) || !Number.isInteger(p) || p < 1024 || p > 65535) throw new Error("无效连接标识或端口");
    if (tcpConns.has(connId)) throw new Error("连接标识已被占用");
    if (tcpConns.size >= 64) throw new Error("预览连接过多，请关闭不用的页面");
    const entry = {state: "connecting", socket: null};
    tcpConns.set(connId, entry);
    const ownsEntry = () => tcpConns.get(connId) === entry;
    const connectHost = (host) => new Promise((resolve, reject) => {
      const s = net.createConnection({host, port: p});
      entry.socket = s;
      s.once("close", () => reject(new Error("连接已关闭")));
      let done = false;
      s.setTimeout(5_000, () => { if (!done) { done = true; s.destroy(); reject(new Error("连接超时")); } });
      s.once("connect", () => { if (!done) { done = true; s.setTimeout(0); resolve(s); } });
      s.once("error", err => { if (!done) { done = true; reject(err); } });
    });
    let sock;
    try {
      sock = await connectHost("127.0.0.1");
    } catch (err4) {
      if (!ownsEntry()) throw err4;
      try {
        sock = await connectHost("::1");
      } catch {
        if (ownsEntry()) tcpConns.delete(connId);
        throw new Error(`连接 localhost:${p} 失败：${err4.message}`);
      }
    }
    if (!ownsEntry()) { sock.destroy(); throw new Error("连接已关闭"); }
    entry.state = "open";
    let offset = 0;
    const MAX_CHUNK = 32 * 1024;
    let pumping = false;
    let socketEnded = false;
    let aborted = false;
    const queue = [];
    const emitClosedIfDone = () => {
      if (!socketEnded) return;
      if (queue.length > 0 && !aborted) return;
      if (ownsEntry()) {
        tcpConns.delete(connId);
        notify("tcp/closed", {connId, finalOffset: offset});
      }
    };
    const flushQueue = () => {
      if (pumping) return;
      pumping = true;
      const step = () => {
        if (!ownsEntry() || aborted) { queue.length = 0; pumping = false; emitClosedIfDone(); return; }
        if (queue.length === 0) {
          pumping = false;
          if (!socketEnded && !sock.destroyed && sock.isPaused()) sock.resume();
          emitClosedIfDone();
          return;
        }
        const slice = queue.shift();
        try {
          notify("tcp/data", {connId, offset, dataBase64: slice.toString("base64")});
          offset += slice.length;
        } catch {
          aborted = true;
          sock.destroy();
          queue.length = 0;
          pumping = false;
          emitClosedIfDone();
          return;
        }
        if (queue.length > 0) setImmediate(step);
        else {
          pumping = false;
          if (!socketEnded && !sock.destroyed && sock.isPaused()) sock.resume();
          emitClosedIfDone();
        }
      };
      step();
    };
    sock.on("data", chunk => {
      for (let off = 0; off < chunk.length; off += MAX_CHUNK) {
        queue.push(chunk.subarray(off, Math.min(off + MAX_CHUNK, chunk.length)));
      }
      if (queue.length >= 4) sock.pause();
      flushQueue();
    });
    sock.once("error", () => {
      socketEnded = true;
      flushQueue();
    });
    sock.once("close", () => {
      socketEnded = true;
      if (queue.length === 0 || aborted) emitClosedIfDone();
      else flushQueue();
    });
    return {ok: true};
  }

  async function writeTcp({connId, dataBase64}) {
    const entry = tcpConns.get(connId);
    const sock = entry?.socket;
    if (entry?.state !== "open" || !sock || sock.destroyed) return {ok: false};
    if (typeof dataBase64 !== "string" || dataBase64.length > 1024 * 1024) throw new Error("TCP 数据超过传输上限");
    await new Promise((resolve, reject) => sock.write(Buffer.from(dataBase64, "base64"), error => error ? reject(error) : resolve()));
    return {ok: true};
  }

  function closeTcp({connId}) {
    const entry = tcpConns.get(connId);
    if (entry) {
      tcpConns.delete(connId);
      entry.socket?.destroy();
    }
    return {ok: true};
  }

  function endTcp({connId}) {
    const entry = tcpConns.get(connId);
    if (entry?.state === "open" && !entry.socket.destroyed) entry.socket.end();
    return {ok: true};
  }

  // The app receives only a one-use handle. Never send pre-existing worktree contents in a baseline.
  const captures = new Map();
  // One recently idle slot can supply unchanged text, never a Git status or a reusable token.
  const idle = Symbol("idle");
  function discardCapture(id) {
    clearTimeout(captures.get(id)?.timer);
    captures.delete(id);
  }

  const DIRTY_TEXT_EXT_RE = /\.(?:[cm]?[jt]sx?|kts?|java|go|py|rb|rs|sh|zsh|fish|bash|bat|ps1|c|cc|cpp|cxx|h|hh|hpp|m|mm|cs|php|swift|vue|svelte|astro|css|scss|sass|less|html|md|txt|xml|gradle|dart|sql|json|jsonc|toml|ya?ml|properties|pro|proto|graphql|aidl|lua|zig|scala|groovy|exs?|tf|hcl|ini|cfg|conf|cmake|mk|csv|tsv|tex|bib)$/i;
  const DIRTY_TEXT_BASE_RE = /^(?:Makefile|Dockerfile|CMakeLists\.txt|Gemfile|Podfile|Procfile|Justfile|BUILD|WORKSPACE)$/;
  const COMMIT_SHA_RE = /^[0-9a-f]{40}$/i;

  function isTrackableDirtyText(rel) {
    if (!rel || /(?:^|\/)\.|[\r\n\uFFFD]|(?:secret|credential|password|private[-_]?key)/i.test(rel)) return false;
    return DIRTY_TEXT_EXT_RE.test(rel) || DIRTY_TEXT_BASE_RE.test(path.basename(rel));
  }

  function isGitMarker(stat) {
    return Boolean(stat && (stat.isDirectory() || stat.isFile()));
  }

  async function turnFiles({cwd, before, capture = false, projects = [], discard = false, incremental = false}) {
    // Leave time for the reply inside the Android client's five-second RPC limit.
    const deadline = Date.now() + 4000;
    if (before?.token) {
      const entry = captures.get(before.token);
      if (!entry || entry.cwd !== cwd) return {diff: ""};
      if (incremental) {
        entry.timer?.refresh?.();
        if (!entry.cursorRepos) entry.cursorRepos = new Map(entry.repos);
        const budget = {remaining: 4 * 1024 * 1024, files: 512, reuse: entry.cursorRepos};
        let diff = "";
        for (const [project, saved] of [...entry.cursorRepos.entries()]) {
          if (Date.now() >= deadline) break;
          if (project && (!Array.isArray(projects) || !projects.includes(project))) continue;
          const dir = path.join(cwd, project);
          if (await fs.realpath(dir).catch(() => null) !== dir) continue;
          const part = await repoFiles(dir, saved, project, budget, deadline, {advance: true, allowCommitted: true}).catch(() => null);
          if (part?.nextSaved) entry.cursorRepos.set(project, part.nextSaved);
          if (part?.diff && diff.length + part.diff.length <= 200000) diff += part.diff;
        }
        return {diff};
      }
      discardCapture(before.token);
      if (discard) {
        discardCapture(idle);
        const timer = setTimeout(() => discardCapture(idle), 30_000).unref();
        captures.set(idle, {cwd, repos: entry.repos, timer});
        return {diff: ""};
      }
      let diff = "";
      for (const [project, saved] of entry.repos) {
        if (Date.now() >= deadline) break;
        if (project && (!Array.isArray(projects) || !projects.includes(project))) continue;
        const dir = path.join(cwd, project);
        if (await fs.realpath(dir).catch(() => null) !== dir) continue;
        const part = await repoFiles(dir, saved, project, null, deadline, {allowCommitted: true}).catch(() => null);
        if (part?.diff && diff.length + part.diff.length <= 200000) diff += part.diff;
      }
      return {diff};
    }
    if (!capture || before) return repoFiles(cwd, before);
    if (cwd === home) return {};
    const repos = new Map();
    const recent = captures.get(idle);
    discardCapture(idle);
    const budget = {remaining: 4 * 1024 * 1024, files: 512, reuse: recent?.cwd === cwd ? recent.repos : null};
    try {
      repos.set("", await repoFiles(cwd, null, "", budget, deadline));
    } catch (error) {
      // A workspace may contain several repositories. Never recurse into arbitrary directories.
      if (error.code !== 128 || !error.stderr?.includes("not a git repository")) throw error;
      const dirs = (await fs.readdir(cwd, {withFileTypes: true})).filter(d => d.isDirectory() && !d.name.startsWith("."));
      const candidates = [];
      for (const {name} of dirs.slice(0, 64)) {
        const dir = path.join(cwd, name);
        const gitStat = await fs.lstat(path.join(dir, ".git")).catch(() => null);
        if (!isGitMarker(gitStat)) continue;
        if (await fs.realpath(dir).catch(() => null) !== dir) continue;
        const dirStat = await fs.lstat(dir).catch(() => null);
        candidates.push({name, dir, mtimeMs: Math.max(dirStat?.mtimeMs || 0, gitStat?.mtimeMs || 0)});
      }
      candidates.sort((a, b) => b.mtimeMs - a.mtimeMs);
      if (!candidates.length) {
        const plain = await plainSnapshot(cwd, null, deadline).catch(() => null);
        if (plain) repos.set("", plain);
      }
      const selected = candidates.slice(0, 24);
      let cursor = 0;
      const workerCount = Math.min(6, selected.length);
      await Promise.all(Array.from({length: workerCount}, async () => {
        while (cursor < selected.length && Date.now() < deadline) {
          const item = selected[cursor++];
          const repoDeadline = Math.min(deadline, Date.now() + 1500);
          const saved = await repoFiles(item.dir, null, item.name, budget, repoDeadline).catch(() => null);
          if (saved) repos.set(item.name, saved);
        }
      }));
    }
    if (!repos.size) return {};
    const token = randomUUID();
    if (captures.size >= 8) discardCapture(captures.keys().next().value);
    const timer = setTimeout(() => discardCapture(token), 120 * 60_000).unref();
    captures.set(token, {cwd, repos, cursorRepos: null, timer});
    return {token, projects: [...repos.keys()].filter(Boolean)};
  }

  async function localText(cwd, rel, limit, prior) {
    const file = path.join(cwd, rel);
    try {
      const check = assertPathAccess(file, "read", {homeDir: home, allowedRoot: cwd, rejectHardlinks: true});
      if (check.realPath !== file) return null;
      const stat = await fs.lstat(file);
      if (!stat.isFile() || stat.nlink !== 1 || stat.size > limit) return null;
      const stamp = [stat.dev, stat.ino, stat.size, stat.mtimeMs, stat.ctimeMs].join(":");
      // Some Android mounts have coarse timestamps. Always read recent same-length rewrites.
      if (prior?.stamp === stamp && Date.now() - stat.ctimeMs > 2000) return prior;
      const handle = await fs.open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
      try {
        const opened = await handle.stat();
        if (opened.dev !== stat.dev || opened.ino !== stat.ino || opened.nlink !== 1) return null;
        const bytes = Buffer.alloc(stat.size + 1);
        const {bytesRead} = await handle.read(bytes, 0, bytes.length, 0);
        if (bytesRead !== stat.size || bytes.subarray(0, bytesRead).includes(0)) return null;
        const text = bytes.toString("utf8", 0, bytesRead);
        return text.includes("\uFFFD") ? null : {text, stamp, size: stat.size};
      } finally { await handle.close(); }
    } catch { return null; }
  }

  // No Git history: compare a bounded set of source files, never a whole workspace tree.
  async function plainSnapshot(cwd, prior, deadline) {
    const local = new Map();
    const paths = new Set();
    let bytes = 2 * 1024 * 1024;
    const queue = [""];
    const sourceDirs = new Set(["src", "lib", "scripts", "test", "tests"]);
    let entriesLeft = 1024;
    for (const sub of queue) {
      const dir = path.join(cwd, sub);
      if (Date.now() >= deadline || await fs.realpath(dir) !== dir) return null;
      const entries = await fs.readdir(dir, {withFileTypes: true});
      entriesLeft -= entries.length;
      if (entriesLeft < 0 || entries.some(d => d.name === ".git")) return null;
      for (const entry of entries) {
        if (Date.now() >= deadline) return null;
        const rel = path.join(sub, entry.name);
        if (entry.isDirectory()) {
          if (sub ? sub.split("/").length >= 4 || /^(?:\.|node_modules$|build$|dist$|vendor$|__pycache__$)/.test(entry.name)
                  : !sourceDirs.has(entry.name)) continue;
          if (queue.length >= 48) return null;
          queue.push(rel);
          continue;
        }
        if (!isTrackableDirtyText(rel) || /(?:^|\/)(?:auth|tokens?|keyring|secrets?)(?:[._-]|$)/i.test(rel)) continue;
        paths.add(rel);
        if (!entry.isFile() || !bytes || local.size >= 256) continue;
        const file = await localText(cwd, rel, Math.min(256 * 1024, bytes), prior?.local.get(rel));
        if (file) {
          local.set(rel, file);
          bytes -= file.size;
        }
      }
    }
    return {plain: true, paths, local};
  }

  async function plainFiles(cwd, before, deadline) {
    const nextSaved = await plainSnapshot(cwd, before, deadline);
    if (!nextSaved) return null;
    let diff = "";
    for (const rel of new Set([...before.local.keys(), ...nextSaved.local.keys()])) {
      if (Date.now() >= deadline) break;
      const old = before.local.get(rel), current = nextSaved.local.get(rel);
      // Unreadable, linked and over-budget files must not become spurious adds or deletes.
      if ((!old && before.paths.has(rel)) || (!current && nextSaved.paths.has(rel)) || old?.text === current?.text) continue;
      if (!current && !await fs.lstat(path.join(cwd, rel)).then(() => false, e => e.code === "ENOENT")) continue;
      const patch = computeUnifiedDiff(rel, old?.text ?? "", current?.text ?? "", 3, 200000);
      if (!patch.includes("\n@@ ") || patch.includes("@@ ...")) continue;
      const mode = !old ? "new file mode 100644\n" : !current ? "deleted file mode 100644\n" : "";
      const part = `diff --git a/${rel} b/${rel}\n${mode}${patch}`;
      if (diff.length + part.length <= 200000) diff += part;
    }
    return {diff, nextSaved};
  }

  async function captureDirtySnapshot(cwd, head, dirty, prefix, project, budget, deadline) {
    const saved = {head, paths: [...dirty.keys()]};
    if (!budget) return saved;
    saved.local = new Map();
    // A dirty path cannot be diffed against HEAD. Save bounded source text only in this process.
    for (const [name, fresh] of dirty) {
      if (!budget.remaining || !budget.files || Date.now() >= deadline) break;
      const rel = name.slice(prefix.length);
      if (!name.startsWith(prefix) || !isTrackableDirtyText(rel)) continue;
      budget.files--;
      const prior = await localText(cwd, rel, Math.min(budget.remaining, fresh ? 65536 : 256 * 1024),
        budget.reuse?.get(project)?.local?.get(rel));
      if (prior) { saved.local.set(rel, prior); budget.remaining -= prior.size; }
    }
    return saved;
  }

  async function repoFiles(cwd, before, project = "", budget = null, deadline = Infinity, options = {}) {
    if (before?.plain && before.local instanceof Map) return plainFiles(cwd, before, deadline);
    const git = async args => (await execFileAsync("/usr/bin/git", [
      "--no-optional-locks", "--literal-pathspecs", "-c", "core.quotepath=false",
      "-c", "core.fsmonitor=false", ...args,
    ], {cwd, env: {...process.env, LC_ALL: "C"}, timeout: Math.max(1, Math.min(2500, deadline - Date.now())), maxBuffer: 256 * 1024})).stdout;
    const status = await git(["status", "--porcelain=v2", "--branch", "--no-renames", "-z",
      "--untracked-files=all", "--ignore-submodules=all", "--", "."]);
    const rows = status.split("\0");
    const head = rows.find(row => row.startsWith("# branch.oid "))?.slice(13);
    const dirty = new Map();
    for (const row of rows) {
      if (row.startsWith("? ")) dirty.set(row.slice(2), true);
      else if (row.startsWith("1 ")) dirty.set(row.split(" ").slice(8).join(" "), false);
      else if (row.startsWith("u ")) dirty.set(row.split(" ").slice(10).join(" "), false);
    }
    const needsPrefix = dirty.size > 0 || (Boolean(before) && before.head !== head);
    const root = project || !needsPrefix || await fs.lstat(path.join(cwd, ".git")).then(isGitMarker, () => false);
    const prefix = root ? "" : (await git(["rev-parse", "--show-prefix"])).replace(/\n$/, "");
    const base = project ? project + "/" : "";
    if (!before) {
      return await captureDirtySnapshot(cwd, head, dirty, prefix, project, budget, deadline);
    }
    const nextSaved = options.advance
      ? await captureDirtySnapshot(cwd, head, dirty, prefix, project, budget, deadline)
      : null;
    const wrap = diff => (options.advance ? {diff, nextSaved} : {diff});
    if (!head || !Array.isArray(before.paths)) return wrap("");
    let baseRef = head;
    const committedNames = [];
    if (before.head !== head) {
      const canDiffCommitted = (options.allowCommitted || options.advance) &&
        before.local instanceof Map &&
        COMMIT_SHA_RE.test(String(before.head || "")) &&
        COMMIT_SHA_RE.test(String(head));
      if (!canDiffCommitted) return wrap("");
      try {
        await git(["merge-base", "--is-ancestor", before.head, head]);
        const count = Number((await git(["rev-list", "--count", `${before.head}..${head}`])).trim());
        if (!Number.isSafeInteger(count) || count < 1 || count > 50) return wrap("");
        const namesOut = await git(["diff", "--name-only", "-z", before.head, head, "--", "."]);
        for (const name of namesOut.split("\0")) {
          if (name) committedNames.push(name);
        }
        baseRef = before.head;
      } catch {
        return wrap("");
      }
    }
    const beforePathSet = new Set(before.paths);
    for (const name of beforePathSet) dirty.delete(name);
    for (const name of committedNames) {
      if (!beforePathSet.has(name) && !dirty.has(name)) dirty.set(name, false);
    }
    if (dirty.size > 100) return wrap("");
    let localDiff = "";
    if (before.local instanceof Map) for (const [rel, prior] of before.local) {
      if (Date.now() >= deadline) break;
      const after = await localText(cwd, rel, 256 * 1024, prior);
      if (!after || prior.text === after.text) continue;
      const file = base + rel;
      const patch = computeUnifiedDiff(file, prior.text, after.text, 3, 200000);
      if (!patch.includes("\n@@ ") || patch.includes("@@ ...")) continue;
      const part = `diff --git a/${file} b/${file}\n` + patch;
      if (localDiff.length + part.length <= 200000) localDiff += part;
    }
    if (!dirty.size) return wrap(localDiff);
    const tracked = [], added = [];
    for (const [name, fresh] of dirty) {
      if (!name.startsWith(prefix) || /[\r\n\uFFFD]/.test(name)) continue;
      const rel = name.slice(prefix.length);
      if (!rel || rel !== rel.trim() || rel.startsWith("/") || rel.split("/").includes("..")) continue;
      if (before.local && /(?:^|\/)\.|(?:secret|credential|password|private[-_]?key)/i.test(rel)) continue;
      try { assertPathAccess(path.join(cwd, rel), "read", {homeDir: home, allowedRoot: cwd, rejectHardlinks: true}); } catch { continue; }
      (fresh ? added : tracked).push(rel);
    }
    const opts = ["diff", `--src-prefix=a/${base}`, `--dst-prefix=b/${base}`, "--no-ext-diff", "--no-textconv", "--no-renames", "--no-color"];
    let diff = tracked.length && baseRef !== "(initial)"
      ? await git([...opts, "--relative", baseRef, "--", ...tracked]).catch(() => "") : "";
    // git diff --no-index exits with 1 on a difference. Never read link targets or binary previews.
    for (const rel of added.slice(0, 12)) {
      if (Date.now() >= deadline) break;
      const stat = await fs.lstat(path.join(cwd, rel)).catch(() => null);
      if (!stat?.isFile() || stat.size > 65536) continue;
      const patch = await git([...opts, "--no-index", "--", "/dev/null", rel])
        .catch(error => error.code === 1 ? error.stdout : "");
      if (!patch?.includes("\nnew file mode 100") || patch.includes("\nBinary files ")) continue;
      if (diff.length + patch.length > 200000) break;
      diff += patch;
    }
    return wrap(localDiff + (diff.length + localDiff.length <= 200000 ? diff : ""));
  }

  async function captureGitDiff(cwd) {
    try {
      const {stdout} = await execFileAsync("/usr/bin/git", ["diff", "HEAD"], {
        cwd,
        timeout: 6000,
        maxBuffer: 1024 * 1024,
      });
      return stdout.trim() ? stdout.slice(0, 200_000) : null;
    } catch {
      return null;
    }
  }

  async function detectLatexEngine() {
    const candidates = [
      {id: "tectonic", paths: [path.join(home, ".local", "bin", "tectonic"), "/usr/local/bin/tectonic", "/usr/bin/tectonic"]},
      {id: "xelatex", paths: ["/usr/local/bin/xelatex", "/usr/bin/xelatex"]},
      {id: "lualatex", paths: ["/usr/local/bin/lualatex", "/usr/bin/lualatex"]},
      {id: "pdflatex", paths: ["/usr/local/bin/pdflatex", "/usr/bin/pdflatex"]},
    ];
    for (const c of candidates) {
      for (const p of c.paths) {
        try {
          const st = await fs.stat(p);
          if (st.isFile() && (st.mode & 0o111)) return {id: c.id, path: p};
        } catch {}
      }
    }
    return null;
  }

  async function latexStatus() {
    const native = await detectLatexEngine();
    return {
      offlineEngine: "galiais-latex-v1",
      nativeAvailable: Boolean(native),
      nativeEngine: native?.id || null,
      nativePath: native?.path || null,
    };
  }

  async function compileLatex({source, cwd, filename}) {
    const texSource = String(source || "");
    if (!texSource.trim() || Buffer.byteLength(texSource, "utf8") > 2 * 1024 * 1024) {
      throw new Error("LaTeX 源码为空或超过 2 MB 上限");
    }
    const native = await detectLatexEngine();
    if (!native) {
      return {
        ok: false,
        nativeAvailable: false,
        engine: "galiais-latex-v1",
        log: "Linux 环境未安装 tectonic/xelatex/pdflatex，已使用内置离线 LaTeX 引擎渲染并支持直接导出 PDF。",
      };
    }
    const baseName = String(filename || "document").replace(/[^a-zA-Z0-9._-]+/g, "_").replace(/\.tex$/i, "").slice(0, 64) || "document";
    const tmpDir = await fs.mkdtemp("/tmp/galiais-tex-");
    try {
      const texFile = path.join(tmpDir, `${baseName}.tex`);
      const fullTex = /\\documentclass\b/.test(texSource)
        ? texSource
        : `\\documentclass[11pt]{article}\n\\usepackage{amsmath,amssymb}\n\\begin{document}\n${texSource}\n\\end{document}\n`;
      await fs.writeFile(texFile, fullTex, "utf8");
      const args = native.id === "tectonic"
        ? ["-X", "compile", texFile, "--outdir", tmpDir]
        : ["-interaction=nonstopmode", "-halt-on-error", "-no-shell-escape", "-output-directory", tmpDir, texFile];
      let logText = "";
      try {
        const {stdout, stderr} = await execFileAsync(native.path, args, {
          cwd: tmpDir,
          timeout: 60_000,
          maxBuffer: 2 * 1024 * 1024,
          env: baseEnv(null, null),
        });
        logText = (stdout + "\n" + stderr).trim();
      } catch (err) {
        logText = `${err.stdout || ""}\n${err.stderr || ""}\n${err.message || ""}`.trim();
        return {ok: false, nativeAvailable: true, engine: native.id, log: logText.slice(-8000)};
      }
      const pdfTmp = path.join(tmpDir, `${baseName}.pdf`);
      const pdfBytes = await fs.readFile(pdfTmp);
      let savedPath = null;
      if (typeof cwd === "string" && path.isAbsolute(cwd)) {
        const resolved = path.resolve(cwd);
        if (resolved === home || resolved.startsWith(home + "/")) {
          const outDir = path.join(resolved, "artifacts");
          await fs.mkdir(outDir, {recursive: true});
          savedPath = path.join(outDir, `${baseName}.pdf`);
          await fs.writeFile(savedPath, pdfBytes);
        }
      }
      return {
        ok: true,
        nativeAvailable: true,
        engine: native.id,
        pdfPath: savedPath,
        pdfSize: pdfBytes.length,
        pdfBase64: pdfBytes.length <= 4 * 1024 * 1024 ? pdfBytes.toString("base64") : null,
        log: logText.slice(-4000),
      };
    } finally {
      await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
    }
  }

  async function closeAll() {
    for (const token of captures.keys()) discardCapture(token);
    for (const entry of tcpConns.values()) { try { entry.socket?.destroy(); } catch {} }
    tcpConns.clear();
    for (const child of clones) {
      const send = sig => {
        try {
          if (process.platform !== "win32" && child.pid) process.kill(-child.pid, sig);
          else if (child.exitCode === null && child.signalCode === null) child.kill(sig);
        } catch (err) {
          if (err?.code === "ESRCH") return;
          if (child.exitCode === null && child.signalCode === null) {
            try { child.kill(sig); } catch {}
          }
        }
      };
      send("SIGTERM");
      setTimeout(() => send("SIGKILL"), 2500).unref?.();
    }
    clones.clear();
    await terminals.closeAll();
  }

  return {
    ...terminals,
    ensureSshKey, cloneRepo,
    listListeningPorts, openTcp, writeTcp, endTcp, closeTcp,
    turnFiles, captureGitDiff, latexStatus, compileLatex, closeAll,
  };
}
