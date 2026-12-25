import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";

import {DurableTurnGuard} from "../runtime/durable-turn-guard.mjs";
import {SecretVault, encodeRecoveryKey, decodeRecoveryKey, isVaultEnvelope} from "../runtime/secret-vault.mjs";
import {AccountPoolStore} from "../runtime/account-pool.mjs";
import {KeptPtyRingBuffer} from "../runtime/kept-pty-ring.mjs";
import {PendingOps, RopeSafeTextBuffer, DualCadenceStreamPump, UnsafePathError} from "../runtime/stream-coalescer.mjs";
import {validateHostBridgeMessage, buildHelloMessage} from "../runtime/host-bridge-v1.mjs";
import {McpToolCatalog, renderDeclarations} from "../runtime/mcp-bm25-discovery.mjs";
import {McpBackendPool, startMcpPoolServer} from "../runtime/mcp-pool-gateway.mjs";
import {OutboxBackupQueue, sanitizeForRestoreCarryOvers} from "../runtime/outbox-backup.mjs";
import {MCP_PC_TOOLS, MCP_PC_ACTIONS} from "../runtime/mcp-tools-pc.mjs";
import {MultiCursorSwarmStore, DEFAULT_SWARM_CURSORS} from "../runtime/multicursor-swarm.mjs";
import {createPcAgentApp} from "../pc-agent/galiais-pc-agent.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, "..");

function makeTmpDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

async function testDurableTurnGuard() {
  const dir = makeTmpDir("purrcat-durable-");
  const statePath = path.join(dir, "durable-turns.json");
  let clock = 1_000_000;
  try {
    const g1 = new DurableTurnGuard({statePath, restartLimit: 3, now: () => clock});
    const sub1 = g1.acceptSubmission("claude:s1", "req-001", {turnId: "t1"});
    assert.equal(sub1.accepted, true);
    assert.equal(sub1.duplicate, false);
    assert.equal(g1.commitCount, 1);

    // Duplicate requestId must be rejected with zero extra commits
    const dup = g1.acceptSubmission("claude:s1", "req-001", {turnId: "t1-dup"});
    assert.equal(dup.accepted, false);
    assert.equal(dup.duplicate, true);
    assert.equal(dup.turnId, "t1");
    assert.equal(g1.commitCount, 1);

    // Restart before a snapshot, during a torn append and after compaction.
    const journalPath = path.join(dir, "journal.json");
    const sample = new DurableTurnGuard({statePath: journalPath});
    const {turnKey} = sample.acceptSubmission("a:s", "r", {turnId: "t"});
    for (let i = 0; i < 100; ++i) {
      sample.commitToolIntent(turnKey, String(i), {name: "ls"});
      sample.settleToolIntent(turnKey, String(i));
    }
    assert.ok(fs.statSync(journalPath + ".tools").size < 100000);
    sample.commitToolIntent(turnKey, "pending", {name: "shell"});
    const stale = fs.readFileSync(journalPath + ".tools");
    fs.appendFileSync(journalPath + ".tools", "[202,");
    const restart = new DurableTurnGuard({statePath: journalPath});
    assert.equal(restart.snapshot().commitSeq, 202);
    assert.equal(restart.commitToolIntent(turnKey, "98").alreadySettled, true);
    assert.deepEqual(restart.recoverUnfinishedOnBoot().interruptedTools.map(t => t.toolCallId), ["pending"]);
    restart.settleTurn(turnKey);
    assert.equal(fs.existsSync(journalPath + ".tools"), false);
    fs.writeFileSync(journalPath + ".tools", stale);
    const completed = new DurableTurnGuard({statePath: journalPath});
    assert.equal(completed.acceptSubmission("a:s", "r").status, "completed");
    assert.equal(completed.snapshot().activeTurns, 0);
    fs.appendFileSync(journalPath + ".tools", "{broken}\n");
    const recovered = new DurableTurnGuard({statePath: journalPath});
    assert.ok(fs.existsSync(recovered.corruptBackupPath));
    assert.equal(recovered.acceptSubmission("a:s", "r").status, "completed");

    // Commit-Before-Execute: 1 safe tool, 1 unsafe side-effect tool, 1 parked tool
    g1.commitToolIntent(sub1.turnKey, "tc-read", {name: "read_file", input: {path: "a.txt"}});
    g1.commitToolIntent(sub1.turnKey, "tc-bash", {name: "run_shell", replay: "unsafe", input: {cmd: "rm foo"}});
    g1.commitToolIntent(sub1.turnKey, "tc-ci", {name: "wait_ci", replay: "safe"});
    g1.parkTool(sub1.turnKey, "tc-ci", {kind: "wait", signalKey: "ci:job-42", checkpoint: {step: 2}});
    assert.equal(g1.commitCount, 5);

    // Simulate process crash & reboot #1
    clock += 5000;
    const g2 = new DurableTurnGuard({statePath, restartLimit: 3, now: () => clock});
    const rec1 = g2.recoverUnfinishedOnBoot();
    assert.equal(rec1.recoveredTurns, 1);
    assert.equal(rec1.replayedTools.length, 0, "the recovery scan did not run tools");
    assert.equal(rec1.pendingTools.length, 1);
    assert.equal(rec1.pendingTools[0].toolCallId, "tc-read");
    assert.equal(rec1.interruptedTools.length, 1);
    assert.equal(rec1.interruptedTools[0].toolCallId, "tc-bash");
    assert.equal(rec1.parkedTools.length, 1);
    assert.equal(rec1.circuitBrokenTurns.length, 0);

    // Deliver signal wakes parked tool & early signal buffers for later wait
    const wake = g2.deliverSignal("ci:job-42", {passed: true});
    assert.equal(wake.delivered, true);
    assert.equal(wake.woken.length, 1);
    assert.equal(wake.woken[0].toolCallId, "tc-ci");

    const early = g2.deliverSignal("approval:early-1", {approved: true});
    assert.equal(early.bufferedEarly, true);
    g2.commitToolIntent(sub1.turnKey, "tc-approve", {name: "approve"});
    const parkEarly = g2.parkTool(sub1.turnKey, "tc-approve", {kind: "wait", signalKey: "approval:early-1"});
    assert.equal(parkEarly.parked, false);
    assert.equal(parkEarly.immediateSignal.payload.approved, true);

    // Sleep wake test
    g2.commitToolIntent(sub1.turnKey, "tc-sleep", {name: "sleep_wait", replay: "safe"});
    g2.parkTool(sub1.turnKey, "tc-sleep", {kind: "sleep", wakeAtMs: clock + 2000, checkpoint: {n: 9}});
    assert.equal(g2.pollDueWakes(clock + 1000).length, 0);
    const due = g2.pollDueWakes(clock + 2500);
    assert.equal(due.length, 1);
    assert.equal(due[0].checkpoint.n, 9);

    // Crash loop hits restartLimit = 3 -> circuit opens; live activeTurnKeys are skipped safely
    const gLive = new DurableTurnGuard({statePath, restartLimit: 3, now: () => clock + 8_000});
    const skipped = gLive.recoverUnfinishedOnBoot({activeTurnKeys: new Set([sub1.turnKey])});
    assert.equal(skipped.skippedLiveTurns, 1);
    assert.equal(skipped.recoveredTurns, 0);

    const g3 = new DurableTurnGuard({statePath, restartLimit: 3, now: () => clock + 10_000});
    assert.equal(g3.recoverUnfinishedOnBoot().circuitBrokenTurns.length, 0); // restartCount = 2
    const g4 = new DurableTurnGuard({statePath, restartLimit: 3, now: () => clock + 20_000});
    const rec3 = g4.recoverUnfinishedOnBoot(); // restartCount = 3 >= limit
    assert.equal(rec3.circuitBrokenTurns.length, 1);
    assert.throws(() => g4.commitToolIntent(sub1.turnKey, "tc-more", {name: "read_file"}), /DURABLE_RESTART_LIMIT|崩溃熔断/);

    // releaseSubmission rolls back pre-turn failure so same requestId can be retried cleanly
    const preSub = g4.acceptSubmission("claude:s2", "req-pre-cancel", {turnId: "t-pre"});
    assert.equal(preSub.accepted, true);
    assert.equal(g4.releaseSubmission("claude:s2", "req-pre-cancel", preSub.turnKey), true);
    const retrySub = g4.acceptSubmission("claude:s2", "req-pre-cancel", {turnId: "t-pre-2"});
    assert.equal(retrySub.accepted, true);
    assert.equal(retrySub.duplicate, false);

    // Corrupt state file preserved as .corrupt.<ts> backup instead of silently wiped
    const corruptPath = path.join(dir, "corrupt-durable.json");
    fs.writeFileSync(corruptPath, "{broken json", "utf8");
    const gCorrupt = new DurableTurnGuard({statePath: corruptPath});
    assert.ok(gCorrupt.corruptBackupPath && fs.existsSync(gCorrupt.corruptBackupPath));
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

async function testSecretVaultAndAccountPool() {
  const dir = makeTmpDir("purrcat-vault-");
  try {
    const keyFile = path.join(dir, "vault.key");
    const vault = new SecretVault({keyFilePath: keyFile});
    const env = vault.sealJson({accessToken: "sk-live-secret-999"}, {tokenType: "account-bundle", thingId: "codex:u1"});
    assert.equal(isVaultEnvelope(env), true);
    assert.equal(vault.openJson(env, {tokenType: "account-bundle", thingId: "codex:u1"}).accessToken, "sk-live-secret-999");

    // AAD context binding rejects moving ciphertext to another thingId or tokenType
    assert.throws(() => vault.openJson(env, {tokenType: "account-bundle", thingId: "codex:u2"}), /AAD|解密失败/);
    assert.throws(() => vault.openJson(env, {tokenType: "other-token", thingId: "codex:u1"}), /AAD|解密失败/);

    // Truncated 4-byte GCM auth tag MUST be rejected (prevents 32-bit forgery)
    const truncatedEnv = {...env, tag: Buffer.from(env.tag, "base64").subarray(0, 4).toString("base64")};
    assert.throws(() => vault.openJson(truncatedEnv, {tokenType: "account-bundle", thingId: "codex:u1"}), err => err?.code === "VAULT_DECRYPT_FAILED");

    // Missing vault.key on read MUST NOT create a new random keyfile (prevents split-brain)
    const missingKeyPath = path.join(dir, "never-created.key");
    const missingVault = new SecretVault({keyFilePath: missingKeyPath});
    assert.throws(() => missingVault.openJson(env, {tokenType: "account-bundle", thingId: "codex:u1"}), err => err?.code === "VAULT_KEY_MISSING");
    assert.equal(fs.existsSync(missingKeyPath), false, "openJson must not create vault.key on read");

    // 52-char Crockford Base32 recovery key roundtrip & typo tolerance (I/L/O + lowercase + dashes)
    const {vaultId, recoveryKey} = vault.exportRecoveryKey({grouped: true});
    assert.equal(recoveryKey.replace(/-/g, "").length, 52);
    const decoded = decodeRecoveryKey(recoveryKey.toLowerCase().replace(/0/g, "o").replace(/1/g, "l"));
    assert.equal(encodeRecoveryKey(decoded, {grouped: true}), recoveryKey);

    // Restore on fresh vault key file WITHOUT providing old vaultId still opens original envelope via GCM AAD
    const restoredVault = new SecretVault({keyFilePath: path.join(dir, "restored.key")});
    restoredVault.restoreFromRecoveryKey(recoveryKey);
    assert.equal(restoredVault.openJson(env, {tokenType: "account-bundle", thingId: "codex:u1"}).accessToken, "sk-live-secret-999");
    assert.ok(vaultId);

    // O_NOFOLLOW symlink attack rejection on Unix
    if (process.platform !== "win32") {
      const target = path.join(dir, "decoy.txt");
      fs.writeFileSync(target, "{}", "utf8");
      const symKey = path.join(dir, "sym-vault.key");
      fs.symlinkSync(target, symKey);
      const symVault = new SecretVault({keyFilePath: symKey});
      assert.throws(() => symVault.getVaultId(), err => err?.code === "VAULT_SYMLINK_REJECTED");
    }

    // AccountPoolStore encrypts new bundles and transparently reads legacy plaintext bundles
    const poolDir = path.join(dir, "accounts");
    const store = new AccountPoolStore({dataDir: poolDir, home: dir});
    const savedPath = store._saveBundle("claude", "user@example.com", {files: {a: "top-secret-token"}});
    const rawDisk = fs.readFileSync(savedPath, "utf8");
    assert.ok(!rawDisk.includes("top-secret-token"), "disk bundle must not contain plaintext secret");
    assert.equal(isVaultEnvelope(JSON.parse(rawDisk)), true);
    assert.equal(store._readBundle("claude", "user@example.com").files.a, "top-secret-token");

    // Legacy plaintext backward compatibility + vault key rotation re-encrypts live bundles
    const legacyPath = store._bundlePath("codex", "legacy@example.com");
    fs.writeFileSync(legacyPath, JSON.stringify({files: {auth: "legacy-plain"}}), "utf8");
    assert.equal(store._readBundle("codex", "legacy@example.com").files.auth, "legacy-plain");
    const rot = store.rotateVaultKey();
    assert.equal(rot.recoveryKey.replace(/-/g, "").length, 52);
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

function testKeptPtyRing() {
  const ring = new KeptPtyRingBuffer({capacityBytes: 4096});
  const o1 = ring.append("hello ");
  const o2 = ring.append("world\n");
  assert.equal(o1, 6);
  assert.equal(o2, 12);

  // Exact incremental replay from offset 6
  const s1 = ring.readFrom(6);
  assert.equal(s1.gap, false);
  assert.equal(s1.data.toString("utf8"), "world\n");
  assert.equal(s1.nextOffset, 12);

  // Overflow beyond ring capacity reports exact gapBytes
  ring.append("A".repeat(5000));
  const s2 = ring.readFrom(12);
  assert.equal(s2.gap, true);
  assert.equal(s2.gapBytes, ring.baseOffset - 12);
  assert.equal(s2.data.length, 4096);
  assert.equal(s2.nextOffset, 5012);
}

async function testDeltaCoalescerAndCountedWork() {
  // Counted-work & anti-rope stress test: 20,000 x 40-char chunks
  const rope = new RopeSafeTextBuffer();
  const pending = new PendingOps({maxOps: 10_000});
  const t0 = performance.now();
  const chunk = "0123456789abcdefghijklmnopqrstuvwxyzABCD";
  for (let i = 0; i < 20_000; i++) {
    rope.append(chunk);
    pending.push(["a", ["messages", 0, "text"], chunk]);
  }
  const elapsedMs = performance.now() - t0;
  assert.equal(rope.length, 800_000);
  assert.equal(rope.toString().length, 800_000);
  assert.equal(pending.size, 1, "20k consecutive appends must fold into exactly 1 op");
  assert.equal(pending.foldedCount, 19_999);
  assert.ok(elapsedMs < 2000, `20k chunk append should avoid V8 quadratic cliff, took ${elapsedMs.toFixed(1)}ms`);

  const drained = pending.drain();
  assert.equal(drained.length, 1);
  assert.equal(drained[0][0], "a");
  assert.equal(drained[0][2].length, 800_000);

  // Overwrite folding & collapse threshold
  const pSmall = new PendingOps({maxOps: 32});
  for (let i = 0; i < 40; i++) {
    pSmall.push(["s", ["items", i], i], () => ({full: true, count: i + 1}));
  }
  assert.equal(pSmall.collapsed, true);
  assert.equal(pSmall.collapseCount, 1);
  assert.deepEqual(pSmall.drain(), [["r", {full: true, count: 40}]]);

  // Prototype pollution path guard (including coercible object segments)
  assert.throws(() => pending.push(["s", ["__proto__", "polluted"], true]), err => err instanceof UnsafePathError);
  assert.throws(() => pending.push(["s", ["a", "constructor", "b"], 1]), err => err instanceof UnsafePathError);
  assert.throws(() => pending.push(["s", [{toString: () => "__proto__"}], 1]), err => err instanceof UnsafePathError);

  // Ordering invariant: Set -> Append -> Set must NOT fold the 2nd Set behind the Append!
  const pOrder = new PendingOps();
  pOrder.push(["s", ["msg"], "v1"]);
  pOrder.push(["a", ["msg"], "x"]);
  pOrder.push(["s", ["msg"], "v2"]);
  const orderedOps = pOrder.drain();
  assert.equal(orderedOps.length, 3);
  assert.deepEqual(orderedOps[2], ["s", ["msg"], "v2"]);

  // Parent delete invalidates descendant setIndex so post-delete child write stays AFTER delete
  pOrder.push(["s", ["a", "b"], 1]);
  pOrder.push(["d", ["a"]]);
  pOrder.push(["s", ["a", "b"], 2]);
  const parentOps = pOrder.drain();
  assert.equal(parentOps.length, 3);
  assert.deepEqual(parentOps[1], ["d", ["a"]]);
  assert.deepEqual(parentOps[2], ["s", ["a", "b"], 2]);

  // DualCadenceStreamPump counted flush test
  let uiFlushes = 0;
  let persistFlushes = 0;
  const pump = new DualCadenceStreamPump({
    uiIntervalMs: 30,
    persistIntervalMs: 120,
    onUiFlush: () => { uiFlushes++; },
    onPersistFlush: () => { persistFlushes++; },
    snapshotProvider: () => ({ok: true}),
  });
  for (let i = 0; i < 200; i++) pump.push(["a", ["stream"], "x"]);
  await new Promise(r => setTimeout(r, 50));
  assert.equal(uiFlushes, 1, "200 rapid pushes must coalesce into 1 UI flush");
  assert.equal(persistFlushes, 0, "persist cadence must not fire early");
  pump.close();
  assert.equal(persistFlushes, 1);
}

function testHostBridgeConformance() {
  const specPath = path.join(rootDir, "runtime", "host-bridge-conformance.json");
  const spec = JSON.parse(fs.readFileSync(specPath, "utf8"));
  assert.equal(spec.version, 1);
  for (const v of spec.validVectors) {
    const res = validateHostBridgeMessage(v.raw);
    assert.equal(res.ok, true, `valid vector failed: ${v.name} -> ${res.code}`);
    assert.equal(res.message.type, v.expectType);
    if (v.expectTheme) assert.equal(res.message.theme, v.expectTheme);
    if (v.expectFrames) assert.equal(res.message.frames, v.expectFrames);
  }
  for (const v of spec.invalidVectors) {
    const res = validateHostBridgeMessage(v.raw);
    assert.equal(res.ok, false, `invalid vector unexpectedly passed: ${v.name}`);
    assert.equal(res.code, v.expectError, `wrong error code for ${v.name}: got ${res.code}`);
  }
  const hello = buildHelloMessage({token: "tok-xyz", theme: "dark", surface: "plugin:p1"});
  assert.equal(validateHostBridgeMessage(JSON.stringify(hello)).ok, true);
  // Deep nested array DoS protection
  const deepJson = "[".repeat(40) + "]".repeat(40);
  assert.equal(validateHostBridgeMessage(deepJson).code, "INVALID_JSON");
}

async function testMcpBm25AndGateway() {
  const catalog = new McpToolCatalog();
  catalog.registerNamespaceTools("github", [
    {
      name: "get_me",
      description: "Get authenticated GitHub user profile",
      inputSchema: {type: "object", properties: {includeEmails: {type: "boolean", default: false}}},
    },
    {
      name: "create_issue",
      description: "Create a new repository issue with title and labels",
      inputSchema: {
        type: "object",
        required: ["repo", "title"],
        $defs: {Node: {type: "object", properties: {next: {$ref: "#/$defs/Node"}}}},
        properties: {
          repo: {type: "string"},
          title: {type: "string"},
          priority: {type: "integer", minimum: 1, maximum: 5},
          cycleTest: {$ref: "#/$defs/Node"},
        },
      },
    },
  ]);
  catalog.registerNamespaceTools("zh_ops", [
    {
      name: "query_invoice",
      description: "查询电子发票与报销单据状态",
      inputSchema: {type: "object", properties: {invoiceNo: {type: "string"}}},
    },
  ]);

  // English BM25 + loose spelling + duplicate exact query must NOT fall through to fuzzy search
  const res1 = await catalog.api(["mcp__github__get_me", "github.get_me"], {sessionId: "sess-A"});
  assert.equal(res1.tools.length, 1);
  assert.equal(res1.tools[0].fullName, "github.get_me");
  assert.ok(res1.loadedModelTools.includes("github.get_me"));

  // Per-session isolation: sess-B gets its own control.addTools
  const resB = await catalog.api(["github.get_me", "repository issue"], {sessionId: "sess-B"});
  assert.ok(resB.control.addTools.includes("github.get_me"));
  assert.ok(resB.tools.some(t => t.fullName === "github.create_issue"));
  assert.ok(resB.declarations.includes("@integer @minimum 1 @maximum 5"));
  assert.ok(resB.declarations.includes("declare const github:"));

  // AbortSignal cancels pending wait immediately
  catalog.markNamespacePending("aborted_mcp");
  const ac = new AbortController();
  setTimeout(() => ac.abort(), 20);
  const resAbort = await catalog.api(["aborted_mcp.x"], {pendingTimeoutMs: 5000, signal: ac.signal});
  assert.equal(resAbort.pendingWaited[0].ready, false);
  catalog.unregisterNamespace("aborted_mcp");

  // CJK Intl.Segmenter BM25 recall
  const resZh = catalog.searchCatalog("电子发票状态");
  assert.equal(resZh[0].tool.fullName, "zh_ops.query_invoice");

  // Pending namespace wait wakes up when registered
  catalog.markNamespacePending("slow_mcp");
  setTimeout(() => {
    catalog.registerNamespaceTools("slow_mcp", [{name: "ping_db", description: "Ping database"}]);
  }, 40);
  const resWait = await catalog.api(["slow_mcp.ping_db"], {pendingTimeoutMs: 2000});
  assert.equal(resWait.pendingWaited.length, 1);
  assert.equal(resWait.pendingWaited[0].ready, true);
  assert.equal(resWait.tools[0].fullName, "slow_mcp.ping_db");

  // Declaration char cap safety
  const hugeDecl = renderDeclarations(
    Array.from({length: 400}, (_, i) => ({fullName: `ns.tool_${i}`, description: "d".repeat(120), inputSchema: {type: "object", properties: {a: {type: "string"}}}})),
    {maxChars: 2000},
  );
  assert.ok(hugeDecl.length <= 2000);

  // Live Unix socket gateway `catalog_api` roundtrip
  const dir = makeTmpDir("purrcat-mcp-bm25-");
  const sock = path.join(dir, "mcp.sock");
  const pool = new McpBackendPool({maxBackends: 2});
  const srv = await startMcpPoolServer({socketPath: sock, pool, catalog});
  try {
    const reply = await new Promise((resolve, reject) => {
      const client = net.createConnection(sock, () => {
        client.write(JSON.stringify({type: "catalog_api", queries: ["github.create_issue"]}) + "\n");
      });
      let data = "";
      client.on("data", chunk => {
        data += chunk.toString("utf8");
        const nl = data.indexOf("\n");
        if (nl >= 0) {
          client.destroy();
          resolve(JSON.parse(data.slice(0, nl)));
        }
      });
      client.on("error", reject);
    });
    assert.equal(reply.type, "catalog_api_result");
    assert.equal(reply.tools[0].fullName, "github.create_issue");
  } finally {
    await srv.close();
    pool.close();
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

async function testOutboxAndRestoreCarryOvers() {
  const q = new OutboxBackupQueue({maxChunkBytes: 4096});
  // Fold 10 edits on same key into 1 pending item
  for (let i = 0; i < 10; i++) q.enqueue("session:1", {rev: i});
  q.enqueue("session:2", {rev: 1});
  assert.equal(q.enqueueCount, 11);
  assert.equal(q.foldedCount, 9);
  assert.equal(q.pendingCount, 2);

  // Single-chunk backpressure + chunkId verification on ack
  const c1 = q.nextChunk();
  assert.ok(c1);
  assert.equal(q.nextChunk(), null);
  assert.equal(q.ack(c1.checkpointSeq, "wrong-chunk-id"), false);
  assert.equal(q.ack(c1.checkpointSeq, c1.chunkId), true);
  assert.equal(q.pendingCount, 0);
  assert.equal(q.uploadedChunks, 1);

  // RestoreCarryOvers strips device secrets, traversal, case/slash bypasses & prototype keys
  const restored = sanitizeForRestoreCarryOvers({
    config: {
      host: "127.0.0.1",
      token: "old-secret-token",
      relaySecret: "old-relay",
      pairId: "old-device-1",
      nested: {refresh_token: "old-rt", apiKey: "sk-1", theme: "dark"},
    },
    files: {
      "STOP": "stopped",
      "VAULT.KEY": "secret-upper",
      "vault.key/.": "secret-dot",
      "../../.ssh/authorized_keys": "ssh-rsa evil",
      "accounts/vault/claude__u1.json": "sealed",
      "tls/server.key": "privkey",
      "sessions/s1.json": "{\"ok\":true}",
    },
  }, {carryOvers: {pairId: "new-device-2", token: "fresh-token"}});

  assert.equal(restored.config.pairId, "new-device-2");
  assert.equal(restored.config.token, "fresh-token");
  assert.equal(restored.config.relaySecret, undefined);
  assert.equal(restored.config.nested.refresh_token, undefined);
  assert.equal(restored.config.nested.apiKey, undefined);
  assert.equal(restored.config.nested.theme, "dark");
  assert.deepEqual(Object.keys(restored.files), ["sessions/s1.json"]);
  assert.ok(restored.strippedFiles.includes("VAULT.KEY"));
  assert.ok(restored.strippedFiles.includes("vault.key/."));
  assert.ok(restored.strippedFiles.includes("../../.ssh/authorized_keys"));
  assert.ok(restored.strippedFiles.includes("accounts/vault/claude__u1.json"));

  // Multi-cursor MCP tool registration & expanded swarm schema check
  const mcTool = MCP_PC_TOOLS.find(t => t.name === "galiais_pc_multicursor");
  assert.ok(mcTool, "galiais_pc_multicursor must be registered in MCP_PC_TOOLS");
  assert.equal(MCP_PC_ACTIONS.galiais_pc_multicursor, "pcMultiCursor");
  for (const act of ["swarm_status", "configure", "allocate", "rebalance", "group_create", "group_pause", "cursor_update", "batch", "claim", "click_control"]) {
    assert.ok(mcTool.inputSchema.properties.action.enum.includes(act), `missing multicursor action: ${act}`);
  }
  for (const prop of ["totalCursors", "concurrencyLimit", "allocations", "strategy", "groupId", "groupPolicy", "providerId", "engine", "model", "speed", "badgeStyle"]) {
    assert.ok(mcTool.inputSchema.properties[prop], `missing multicursor property: ${prop}`);
  }
}

async function testMultiCursorSwarmControlPlaneAndFallback() {
  const dir = makeTmpDir("purrcat-swarm-");
  try {
    const filePath = path.join(dir, "swarm-config.json");
    const store = new MultiCursorSwarmStore({filePath});
    // Default 16 cursors, unlimited flag
    const init = store.snapshot("pc-1");
    assert.equal(DEFAULT_SWARM_CURSORS, 16);
    assert.equal(init.totalCursors, 16);
    assert.equal(init.cursors.length, 16);
    assert.equal(init.unlimited, true);

    // Scale freely beyond 16 (no hard upper cap): 64 cursors, unlimited concurrency (0)
    const scaled = store.configure("pc-1", {totalCursors: 64, concurrencyLimit: 0});
    assert.equal(scaled.totalCursors, 64);
    assert.equal(scaled.concurrencyLimit, 0);
    assert.equal(scaled.cursors.length, 64);

    // Create two squads with custom policies
    const sample = new MultiCursorSwarmStore().upsertGroup("fixture", {
      groupId: "g1", groupPolicy: {concurrency: 3, isolation: "tab"},
    });
    assert.equal(sample.group.groupPolicy.concurrencyLimit, 3);
    assert.equal(sample.group.groupPolicy.isolation, "tab");
    store.upsertGroup("pc-1", {groupId: "web", groupName: "网页编队", groupColor: "#38BDF8", groupPolicy: {concurrency: 0, speedMultiplier: 1.5, isolation: "tab"}});
    store.upsertGroup("pc-1", {groupId: "doc", groupName: "文档编队", groupColor: "#22C55E", groupPolicy: {concurrency: 8, speedMultiplier: 1.0, isolation: "window"}});

    // Multi-provider exact allocation: 36 OpenAI + 20 Anthropic + 8 Gemini = 64
    const allocated = store.allocate("pc-1", [
      {providerId: "openai", providerName: "OpenAI", engine: "codex", model: "gpt-5", count: 36, groupId: "web", role: "网页采集"},
      {providerId: "anthropic", providerName: "Claude", engine: "claude", model: "claude-sonnet-4", count: 20, groupId: "doc", role: "文档录入"},
      {providerId: "google", providerName: "Gemini", engine: "agy", model: "gemini-3", count: 8, groupId: "web", role: "视觉巡检"},
    ], {strategy: "exact"});
    assert.equal(allocated.cursors.filter(c => c.providerId === "openai").length, 36);
    assert.equal(allocated.cursors.filter(c => c.providerId === "anthropic").length, 20);
    assert.equal(allocated.cursors.filter(c => c.providerId === "google").length, 8);

    // Group pause blocks execution; resume unblocks
    store.setGroupPaused("pc-1", "web", true);
    assert.equal(store.checkExecutionAllowed("pc-1", "cursor-1").allowed, false);
    assert.equal(store.checkExecutionAllowed("pc-1", "cursor-40").allowed, true);
    store.setGroupPaused("pc-1", "web", false);
    assert.equal(store.checkExecutionAllowed("pc-1", "cursor-1").allowed, true);

    // Single cursor customization + param enrichment + reload persistence
    store.updateCursor("pc-1", "cursor-1", {label: "主侦察手", speed: 2.0, badgeStyle: "compact", priority: 10});
    const enriched = store.enrichParamsForCursor("pc-1", {agentId: "cursor-1", action: "click"});
    assert.equal(enriched.label, "主侦察手");
    assert.equal(enriched.badgeStyle, "compact");
    assert.equal(enriched.speed, 3.0); // 2.0 * group speedMultiplier 1.5

    const reloaded = new MultiCursorSwarmStore({filePath});
    const rSnap = reloaded.snapshot("pc-1", {cursors: [{agentId: "cursor-1", x: 120, y: 240, actionState: "moving"}], focuslessMode: "win32_postmessage", overlaySupported: true});
    assert.equal(rSnap.totalCursors, 64);
    assert.equal(rSnap.activeCursors, 1);
    assert.equal(rSnap.cursors[0].online, true);
    assert.equal(rSnap.cursors[0].x, 120);

    // Node fallback pc-agent pc/multicursor must NOT throw appState ReferenceError and must enforce HWND normalization
    const pcApp = createPcAgentApp({configDir: path.join(dir, "pc-agent"), ephemeralConfig: true, noUsbWatch: true});
    const token = pcApp.config.token;
    const crypto = await import("node:crypto");
    const callFallback = async (method, params) => {
      const body = JSON.stringify({id: Math.random(), method, params});
      const ts = String(Date.now());
      const nonce = crypto.randomBytes(8).toString("hex");
      const bodyHash = crypto.createHash("sha256").update(body, "utf8").digest("hex");
      const sig = crypto.createHmac("sha256", token).update(`${ts}.${nonce}.${bodyHash}`, "utf8").digest("hex");
      const res = await pcApp.handleSignedRpcPayload({"x-galiais-timestamp": ts, "x-galiais-nonce": nonce, "x-galiais-signature": sig}, body);
      return {status: res.status, json: JSON.parse(res.body)};
    };
    const rSpawn = await callFallback("pc/multicursor", {action: "spawn", agentId: "fb-1", bypassSensitiveAppGuard: true, x: 50, y: 60});
    assert.equal(rSpawn.status, 200);
    assert.equal(rSpawn.json.ok, true);
    const rClaim1 = await callFallback("pc/multicursor", {action: "claim", agentId: "fb-1", hwnd: "0x100", bypassSensitiveAppGuard: true});
    assert.equal(rClaim1.json.data.ok, true);
    const rClaim2 = await callFallback("pc/multicursor", {action: "claim", agentId: "fb-2", hwnd: "256", bypassSensitiveAppGuard: true});
    assert.equal(rClaim2.json.data.conflict, true);
  } finally {
    fs.rmSync(dir, {recursive: true, force: true});
  }
}

export async function testPiRoamAdoptions() {
  await testDurableTurnGuard();
  await testSecretVaultAndAccountPool();
  testKeptPtyRing();
  await testDeltaCoalescerAndCountedWork();
  testHostBridgeConformance();
  await testMcpBm25AndGateway();
  await testOutboxAndRestoreCarryOvers();
  await testMultiCursorSwarmControlPlaneAndFallback();
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  testPiRoamAdoptions()
    .then(() => console.log("ALL PI-ROAM ADOPTIONS NODE TESTS PASSED"))
    .catch(err => {
      console.error(err);
      process.exit(1);
    });
}
