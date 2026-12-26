import os from "node:os";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";

export async function testLatestThreeAgentProtocolAdaptations() {
  const {parseAntigravityUsageJson} = await import("../runtime/account-pool.mjs");
  const {AcpDriver} = await import("../runtime/acp-driver.mjs");
  const {estimateCostUsd} = await import("../runtime/usage-ledger.mjs");

  // 1. agy 1.5.22+/1.5.24 command.data.groups[].buckets[] 实时额度解析
  const sampleAgyJson = JSON.stringify({
    conversation_id: "",
    status: "SUCCESS",
    response: "Gemini Models\tWeekly Limit Remaining\t88%\t2026-12-10T18:08:13Z\n",
    command: {
      name: "usage",
      data: {
        description: "Shared limits",
        groups: [
          {
            name: "Gemini Models",
            buckets: [
              {id: "gemini-weekly", name: "Weekly Limit Remaining", window: "weekly", remaining_fraction: 0.8849, reset_time: "2026-12-10T18:08:13Z"},
              {id: "gemini-5h", name: "Five Hour Limit Remaining", window: "5h", remaining_fraction: 0.9279, reset_time: "2026-12-04T10:15:57Z"},
            ],
          },
          {
            name: "Claude and GPT models",
            buckets: [
              {id: "3p-weekly", name: "Weekly Limit Remaining", window: "weekly", remaining_fraction: 1, reset_time: "1970-01-01T00:00:00Z"},
              {id: "3p-5h", name: "Five Hour Limit Remaining", window: "5h", remaining_fraction: 1, reset_time: "1970-01-01T00:00:00Z"},
            ],
          },
        ],
      },
    },
  });
  const parsed = parseAntigravityUsageJson(sampleAgyJson);
  assert.ok(parsed, "parseAntigravityUsageJson should parse command.data.groups[].buckets[]");
  assert.equal(parsed.windows.length, 4);
  assert.equal(parsed.fiveHourUsedPercent, 7);
  assert.equal(parsed.fiveHourResetAt, "2026-12-04T10:15:57Z");
  assert.equal(parsed.weeklyUsedPercent, 12);
  assert.equal(parsed.weeklyResetAt, "2026-12-10T18:08:13Z");
  assert.equal(parsed.windows[0].usedPercentPrecise, 11.5);
  assert.equal(parsed.windows[2].resetTime, null, "1970-01-01 epoch resetTime must normalize to null");

  const tsvFallback = parseAntigravityUsageJson({
    response: "Gemini Models\tFive Hour Limit Remaining\t80%\t2026-12-04T12:00:00Z\n",
  });
  assert.ok(tsvFallback && tsvFallback.windows.length === 1);
  assert.equal(tsvFallback.fiveHourUsedPercent, 20);

  // 2. AcpDriver 保留 JSON-RPC error.code (-32002) 及原生 session/fork
  const drv = new AcpDriver({agentId: "antigravity", command: "true", args: [], cwd: "/tmp"});
  let capturedErr = null;
  await new Promise((resolve) => {
    drv.pending.set(77, {
      resolve: () => resolve(),
      reject: (err) => { capturedErr = err; resolve(); },
      timer: null,
    });
    drv.handleMessage({jsonrpc: "2.0", id: 77, error: {code: -32002, message: "session not found", data: {sessionId: "abc"}}});
  });
  assert.ok(capturedErr, "Expected rejected error from handleMessage");
  assert.equal(capturedErr.code, -32002);
  assert.deepEqual(capturedErr.data, {sessionId: "abc"});

  drv.start = async () => {};
  drv.agentCapabilities = {sessionCapabilities: {}};
  assert.equal(await drv.forkSession("s1", "/tmp"), null, "forkSession should return null when unsupported");
  let forkCall = null;
  drv.agentCapabilities = {sessionCapabilities: {fork: {}, additionalDirectories: true}};
  drv.request = async (method, params) => { forkCall = {method, params}; return {sessionId: "forked-s2"}; };
  const forkRes = await drv.forkSession("s1", "/tmp", [{name: "m"}], ["/extra"]);
  assert.equal(forkRes.sessionId, "forked-s2");
  assert.equal(forkCall.method, "session/fork");
  assert.equal(forkCall.params.sessionId, "s1");
  assert.deepEqual(forkCall.params.additionalDirectories, ["/extra"]);

  // 3. usage-ledger 1h 提示缓存写入单价按 2.0x 核算（不与 5m 1.25x 重复计费）
  const cost5m = estimateCostUsd("claude-sonnet-4-6", {in: 1_000_000, out: 0, cacheRead: 0, cacheWrite: 1_000_000}, 1.0, "payg");
  const cost1h = estimateCostUsd("claude-sonnet-4-6", {in: 1_000_000, out: 0, cacheRead: 0, cacheWrite: 1_000_000, cacheWrite1h: 1_000_000}, 1.0, "payg");
  assert.equal(cost5m, 3.75);
  assert.equal(cost1h, 6.0);

  // 4. runtime/components.json 三 Agent 默认版本同步检查
  const manifest = JSON.parse(fs.readFileSync(path.resolve("runtime/components.json"), "utf8"));
  assert.equal(manifest.engines.codex, "0.180.0");
  assert.equal(manifest.engines.claude, "2.1.358");
  assert.equal(manifest.sdk.version, "0.3.358");
  assert.equal(manifest.sdk.archive, "claude-agent-sdk-0.3.358.tgz");
  assert.equal(manifest.engines.antigravity, "1.6.4");

  // Antigravity lists hook groups by name, even when the plugin is disabled.
  const {agyPluginSummary, reviewAgyPlugin} = await import("../runtime/agent-config-helpers.mjs");
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "agy-review-"));
  try {
    const dir = path.join(home, ".gemini/config/plugins/fixture-hooks");
    fs.mkdirSync(dir, {recursive: true});
    const file = path.join(dir, "hooks.json");
    const plugin = {name: "fixture-hooks", path: dir, enabled: false, version: "1.0.0", hooks: ["fixture-hooks"]};
    const writeHook = command => fs.writeFileSync(file, JSON.stringify({
      "fixture-hooks": {PreToolUse: [{matcher: "*", hooks: [{type: "command", command, timeout: 60}]}]}
    }));
    writeHook("echo fixture");
    assert.equal(agyPluginSummary(plugin).hasHooks, true);
    assert.equal(agyPluginSummary({...plugin, enabled: true, needsReview: true}).enabled, false);
    assert.equal(agyPluginSummary(plugin).path, undefined);
    assert.equal(reviewAgyPlugin({...plugin, hooks: []}, home), null);
    const review = reviewAgyPlugin(plugin, home);
    assert.match(review.commands, /PreToolUse.*echo fixture/s);
    assert.equal(reviewAgyPlugin(plugin, home, review.id), null);
    writeHook("echo changed");
    assert.notEqual(reviewAgyPlugin(plugin, home, review.id).id, review.id);
    assert.throws(() => reviewAgyPlugin({...plugin, path: home}, home), /plugin/);
    assert.throws(() => reviewAgyPlugin({...plugin, hooks: ["absent"]}, home), /plugin/);
    fs.writeFileSync(file, "x".repeat(65537));
    assert.throws(() => reviewAgyPlugin(plugin, home), /plugin/);
    fs.renameSync(file, path.join(home, "elsewhere"));
    fs.symlinkSync(path.join(home, "elsewhere"), file);
    assert.throws(() => reviewAgyPlugin(plugin, home), /plugin/);
  } finally {
    fs.rmSync(home, {recursive: true, force: true});
  }
}
