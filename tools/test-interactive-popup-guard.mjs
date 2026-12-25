#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {
  isInteractiveUserDialogRequest,
  resolveAutoBypassPermission,
  resolveClientRequestTimeoutMs,
} from "../runtime/hub-extensions.mjs";
import {MOBILE_HOST_REPLY_MS} from "../runtime/galiais-ctl-client.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, "..");

let passed = 0;
async function runTest(name, fn) {
  await fn();
  passed++;
  console.log(`PASS: ${name}`);
}

await runTest("interactive popups have zero wall-clock timeout (fixes 90s auto-skip)", async () => {
  const zeroTimeoutMethods = [
    "agent/requestElicitation",
    "agent/requestPermission",
    "agent/requestUserInput",
    "computerUse/approveHighRisk",
    "approval/ask",
    "galiais/userRequest",
    "agent/delegate",
    "session/ask_question",
    "custom/confirmDialog",
  ];
  for (const method of zeroTimeoutMethods) {
    assert.equal(
      resolveClientRequestTimeoutMs(method, {}, {mobileHostReplyMs: MOBILE_HOST_REPLY_MS}),
      0,
      `${method} must never auto-timeout`,
    );
  }
});

await runTest("mobileUse/execute preserves full approval+exec budget for all actions", async () => {
  for (const action of ["host", "sms", "phone", "intent", "click", "notification"]) {
    const ms = resolveClientRequestTimeoutMs("mobileUse/execute", {action}, {mobileHostReplyMs: MOBILE_HOST_REPLY_MS});
    assert.ok(ms >= MOBILE_HOST_REPLY_MS, `mobileUse/execute (${action}) got ${ms}ms, expected >= ${MOBILE_HOST_REPLY_MS}ms`);
  }
  assert.equal(resolveClientRequestTimeoutMs("browser/execute", {}), 65_000);
  assert.equal(resolveClientRequestTimeoutMs("toolchains/aptExec", {}), 10 * 60 * 1000);
  assert.equal(resolveClientRequestTimeoutMs("selfBuild/installApk", {}), 10 * 60 * 1000);
  assert.equal(resolveClientRequestTimeoutMs("selfBuild/hostStatus", {}), 90_000);
});

await runTest("bypassPermissions never auto-cancels custom choices or bypasses user dialogs", async () => {
  // Normal tool permission with allow_once/allow_always still auto-approves in bypass mode
  const normalTool = {
    toolCall: {title: "run_command", kind: "execute", rawInput: {command: "ls"}},
    options: [
      {optionId: "allow_once", kind: "allow_once", name: "Allow once"},
      {optionId: "reject_once", kind: "reject_once", name: "Reject"},
    ],
  };
  assert.deepEqual(resolveAutoBypassPermission(normalTool, true), {
    outcome: {outcome: "selected", optionId: "allow_once"},
  });
  assert.equal(resolveAutoBypassPermission(normalTool, false), null);

  // Custom options without allow/approve MUST return null (show popup), NEVER cancelled!
  const customChoices = {
    toolCall: {title: "choose_route", kind: "other", rawInput: {}},
    options: [
      {optionId: "opt_a", kind: "other", name: "方案 A"},
      {optionId: "opt_b", kind: "other", name: "方案 B"},
    ],
  };
  assert.equal(resolveAutoBypassPermission(customChoices, true), null);

  // Interactive human-decision dialogs MUST NEVER be auto-approved even when allow_once exists
  const mustPromptCases = [
    {title: "Pi 确认请求", isUserDialog: true, options: [{optionId: "allow", kind: "allow_once", name: "确认"}]},
    {toolCall: {title: "ExitPlanMode", kind: "plan", rawInput: {plan: "# Plan"}}, options: [{optionId: "allow", kind: "allow_once", name: "Allow"}]},
    {toolCall: {title: "write_plan", kind: "edit", rawInput: {RequestFeedback: true}}, options: [{optionId: "allow", kind: "allow_once", name: "Allow"}]},
    {toolCall: {title: "ask_question", kind: "other", rawInput: {questions: [{question: "Pick?"}]}}, options: [{optionId: "allow", kind: "allow_once", name: "Allow"}]},
    {toolCall: {title: "AskUserQuestion", kind: "other", rawInput: {}}, options: [{optionId: "allow", kind: "allow_once", name: "Allow"}]},
  ];
  for (const req of mustPromptCases) {
    assert.equal(isInteractiveUserDialogRequest(req), true, `should classify as interactive user dialog: ${JSON.stringify(req)}`);
    assert.equal(resolveAutoBypassPermission(req, true), null, `must not auto-bypass: ${JSON.stringify(req)}`);
  }
});

await runTest("runtime drivers wire user-dialog guard and idle-reaper protection", async () => {
  const piSrc = await fs.readFile(path.join(repoRoot, "runtime/pi-rpc-driver.mjs"), "utf8");
  assert.match(piSrc, /method === "confirm"[\s\S]{0,600}isUserDialog:\s*true/, "Pi confirm dialog must set isUserDialog: true");

  const hubSrc = await fs.readFile(path.join(repoRoot, "runtime/agent-hub.mjs"), "utf8");
  assert.match(hubSrc, /resolveClientRequestTimeoutMs\(method, params/, "agent-hub must delegate timeout resolution to resolveClientRequestTimeoutMs");
  assert.match(hubSrc, /resolveAutoBypassPermission\(params, liveBypass\(\)\)/, "agent-hub must delegate bypass permission to resolveAutoBypassPermission");
  assert.match(hubSrc, /activeClientRequests[\s\S]{0,120}hasPendingClient/, "idle reaper must not kill drivers with open interactive popups");
});

console.log(`\nALL ${passed} INTERACTIVE POPUP GUARD TESTS PASSED`);
