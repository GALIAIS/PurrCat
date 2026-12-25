import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  matchesSwarmMemberMention,
  extractSwarmMentions,
  extractSwarmChannelMentions,
  extractSeqCitations,
  resolveSwarmRole,
  isSwarmRoleWorker,
  effectiveSwarmChannels,
  buildSwarmChannelRegistry,
  currentSwarmChannels,
  countVisibleUnreadForMember,
  readSwarmForConversation,
  listLocalSwarms,
  listSwarmRosterMembersForParent,
} from "../runtime/agy-swarm-reader.mjs";
import {listAntigravitySubagents} from "../runtime/history-search.mjs";
import {collectSessionBrainPlans, listAgyArtifacts, snapshotBrainArtifacts} from "../runtime/agy-session-files.mjs";

test("brain plans use the requested profile and emit each changed file once", async t => {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "agy-plans-"));
  t.after(() => fs.rm(home, {recursive: true, force: true}));
  const profile = path.join(home, "clone");
  const session = "test-session";
  for (const dir of [profile, path.join(home, ".gemini")]) {
    const brain = path.join(dir, "antigravity-cli", "brain", session);
    await fs.mkdir(brain, {recursive: true});
    await fs.writeFile(path.join(brain, "task.md"), "# " + path.basename(dir));
  }
  const baseline = await snapshotBrainArtifacts(session, profile);
  assert.equal(baseline.size, 1);
  assert.deepEqual(await collectSessionBrainPlans(session, profile, baseline), []);
  const plan = path.join(profile, "antigravity-cli", "brain", session, "plan.md");
  await fs.writeFile(plan, "# New plan");
  const changes = await collectSessionBrainPlans(session, profile, baseline);
  assert.deepEqual(changes.map(p => [p.path, p.title, p.requestFeedback]), [[plan, "New plan", true]]);
  assert.deepEqual(await collectSessionBrainPlans(session, profile, baseline), []);
  assert.deepEqual((await listAgyArtifacts(home)).artifacts.map(a => a.name), ["task.md"]);
});

test("mention, channel-mention and seq citation parsing", () => {
  const names = ["coordinator", "worker-1", "worker-2", "reviewer", "narrator"];

  assert.equal(matchesSwarmMemberMention("hi @worker-1 please check", "worker-1"), true);
  assert.equal(matchesSwarmMemberMention("hi @worker please check", "worker-1"), true);
  assert.equal(matchesSwarmMemberMention("hi @worker please check", "worker-2"), true);
  assert.equal(matchesSwarmMemberMention("email foo@worker-1.com should not match", "worker-1"), false);
  assert.equal(matchesSwarmMemberMention("hi @reviewer_extra", "reviewer"), false);

  const m1 = extractSwarmMentions("Ping @worker and @reviewer, plus @all!", names);
  assert.equal(m1.all, true);
  assert.deepEqual(m1.mentions.sort(), ["reviewer", "worker-1", "worker-2"]);

  const chs = extractSwarmChannelMentions("Please coordinate in @#backend and @#qa-lane (not x@#bad)");
  assert.deepEqual(chs, ["backend", "qa-lane"]);

  const cites = extractSeqCitations("Fixed per #2, verified against #5 and #99 (ignore #0 and #5 dup)", 10);
  assert.deepEqual(cites, [2, 5]);
});

test("channel registry, role workers and visibility unread counts", () => {
  assert.equal(resolveSwarmRole("", "narrator-1"), "narrator");
  assert.equal(resolveSwarmRole("", "monitor"), "monitor");
  assert.equal(resolveSwarmRole("coordinator", "coordinator"), "coordinator");
  assert.equal(isSwarmRoleWorker("", "narrator"), true);
  assert.equal(isSwarmRoleWorker("", "monitor-2"), true);
  assert.equal(isSwarmRoleWorker("worker", "backend"), false);

  assert.deepEqual(effectiveSwarmChannels("narrator", ["main"], "narrator"), ["*"]);
  assert.deepEqual(effectiveSwarmChannels("worker", ["design"], "backend"), ["main", "design"]);

  const messages = [
    {seq: 1, agent: "coordinator", channel: "main", text: "kickoff @all"},
    {seq: 2, agent: "coordinator", channel: "main", control: {op: "create", channel: "api", topic: "API work", members: ["backend"]}},
    {seq: 3, agent: "backend", channel: "api", text: "api draft ready"},
    {seq: 4, agent: "coordinator", channel: "main", control: {op: "subscribe", channel: "api", members: ["frontend"]}},
    {seq: 5, agent: "frontend", channel: "api", text: "integrated api"},
    {seq: 6, agent: "coordinator", channel: "main", control: {op: "archive", channel: "api"}},
  ];

  const reg = buildSwarmChannelRegistry(messages);
  const apiEntry = reg.find(c => c.name === "api");
  assert.equal(apiEntry?.archived, true);
  assert.equal(apiEntry?.topic, "API work");

  assert.deepEqual(currentSwarmChannels("frontend", ["main"], messages), ["main", "api"]);
  // frontend joined #api at seq 4, seq 5 is its own post, seq 1 on main is visible -> unread after 0 = 1
  const frontendUnread = countVisibleUnreadForMember("frontend", "worker", ["main", "api"], messages, 0, reg);
  assert.equal(frontendUnread, 1);
  // coordinator sees all non-self posts (seq 3, seq 5) -> unread after 0 = 2
  const coordUnread = countVisibleUnreadForMember("coordinator", "coordinator", ["*"], messages, 0, reg);
  assert.equal(coordUnread, 2);
});

test("readSwarmForConversation end-to-end fixture with reverse lookup, transcript telemetry, screenshots and subagent roster merge", async () => {
  const tmpHome = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-swarm-test-"));
  try {
    const brainRoot = path.join(tmpHome, ".gemini", "antigravity-cli", "brain");
    const coordId = "conv-coord-0001";
    const workerAId = "conv-worker-a001";
    const workerBId = "conv-worker-b002";
    const narratorId = "conv-narrator-003";

    const swarmDir = path.join(brainRoot, coordId, ".system_generated", "swarm");
    await fs.mkdir(swarmDir, {recursive: true});

    // Create a valid screenshot inside coordinator brain dir and a traversal path outside brain
    const shotPath = path.join(brainRoot, coordId, "progress.png");
    await fs.writeFile(shotPath, Buffer.from([0x89, 0x50, 0x4e, 0x47]));

    await fs.writeFile(path.join(swarmDir, "members.json"), JSON.stringify({
      title: "Refactor & Audit Swarm",
      members: {
        coordinator: {
          conversation_id: coordId,
          model: "Gemini Neon (High)",
          role: "coordinator",
          wake_mode: "any",
          last_read_seq: 4,
          killed: false,
          channels: ["*"],
          workspace: "inherit",
        },
        "worker-a": {
          conversation_id: workerAId,
          model: "Gemini Carbon (High)",
          role: "worker",
          wake_mode: "mentioned",
          last_read_seq: 1,
          killed: false,
          channels: ["main", "backend"],
          workspace: "share",
        },
        "worker-b": {
          conversation_id: workerBId,
          model: "Gemini Helium (High)",
          role: "worker",
          wake_mode: "mentioned",
          last_read_seq: 2,
          killed: false,
          channels: ["main"],
          workspace: "branch",
        },
        narrator: {
          conversation_id: narratorId,
          model: "Gemini Flash",
          role: "narrator",
          wake_mode: "any",
          last_read_seq: 3,
          killed: false,
          channels: ["*"],
          workspace: "inherit",
        },
      },
    }), "utf8");

    const nowIso = new Date().toISOString();
    const boardLines = [
      JSON.stringify({seq: 1, agent: "coordinator", channel: "main", time: nowIso, text: "@worker-a @worker-b start parallel tasks"}),
      JSON.stringify({seq: 2, agent: "coordinator", channel: "main", time: nowIso, control: {op: "create", channel: "backend", topic: "API fixes", members: ["worker-a"]}}),
      JSON.stringify({seq: 3, agent: "worker-a", channel: "backend", time: nowIso, text: `Done phase 1 per #1.\nScreenshot: ${shotPath} | API dashboard passes\nScreenshot: /etc/passwd | should be ignored`}),
      JSON.stringify({seq: 4, agent: "worker-b", channel: "main", time: nowIso, text: "@coordinator blocked by quota, see #1"}),
    ];
    await fs.writeFile(path.join(swarmDir, "board.jsonl"), boardLines.join("\n") + "\n", "utf8");

    await fs.writeFile(path.join(swarmDir, "plan.json"), JSON.stringify({
      goal: {title: "Refactor API", line: "Ship cleanly with tests"},
      tasks: {"worker-a": "Fix backend", "worker-b": "Add UI"},
      threads: [{id: "t1", title: "Core", goal: "Stabilize runtime", tasks: ["worker-a", "worker-b"]}],
    }), "utf8");

    await fs.writeFile(path.join(swarmDir, "view.json"), JSON.stringify({
      version: 2,
      as_of_seq: 3,
      updated_at: nowIso,
      headline: "Backend green, UI hit quota",
      running_summary: "Worker A finished backend verification; Worker B needs model switch.",
      goal: {title: "Refactor API", line: "Ship cleanly with tests"},
      phase: {label: "Implementation", index: 2, total: 3},
      attention: [
        {id: "att1", kind: "blocked", severity: "high", title: "Worker B quota exhausted", why: "Hit 429 on Helium", refs: [{seq: 4}, {member: "worker-b"}]},
      ],
      workstreams: [
        {id: "ws1", title: "Backend", owners: ["worker-a"], state: "active", note: "Tests green", progress: {done: 2, total: 3}, refs: [{seq: 3}]},
      ],
      threads: [{id: "t1", title: "Core", goal: "Stabilize runtime", now: "Backend passing", workstreams: ["ws1"], attention: ["att1"]}],
      milestones: [{id: "m1", text: "Phase 1 API green", refs: [{seq: 3}]}],
      risks: [{id: "r1", text: "Model quota pressure", refs: [{seq: 4}]}],
      reel: {frames: [{path: shotPath, seq: 3, caption: "API dashboard passes"}, {path: "/etc/passwd", seq: 3, caption: "bad"}]},
      feedback_ack: {text: "Switched focus", through_seq: 3},
    }), "utf8");

    // Worker A transcript: active tool call (working)
    const workerALogs = path.join(brainRoot, workerAId, ".system_generated", "logs");
    await fs.mkdir(workerALogs, {recursive: true});
    await fs.writeFile(path.join(workerALogs, "transcript.jsonl"), [
      JSON.stringify({type: "CORTEX_STEP_TYPE_USER_INPUT", status: "DONE", timestamp: nowIso}),
      JSON.stringify({type: "CORTEX_STEP_TYPE_PLANNER_RESPONSE", status: "RUNNING", toolCalls: [{name: "edit_file", arguments: {Path: "src/api.ts"}}], timestamp: nowIso}),
    ].join("\n") + "\n", "utf8");

    // Worker B transcript: hit RESOURCE_EXHAUSTED quota error -> systemAttention alert
    const workerBLogs = path.join(brainRoot, workerBId, ".system_generated", "logs");
    await fs.mkdir(workerBLogs, {recursive: true});
    await fs.writeFile(path.join(workerBLogs, "transcript.jsonl"), [
      JSON.stringify({type: "CORTEX_STEP_TYPE_ERROR_MESSAGE", status: "DONE", error: "429 RESOURCE_EXHAUSTED quota exceeded", timestamp: nowIso}),
    ].join("\n") + "\n", "utf8");

    // Narrator transcript: parked on swarm_wait (watching)
    const narratorLogs = path.join(brainRoot, narratorId, ".system_generated", "logs");
    await fs.mkdir(narratorLogs, {recursive: true});
    await fs.writeFile(path.join(narratorLogs, "transcript.jsonl"), [
      JSON.stringify({type: "CORTEX_STEP_TYPE_PLANNER_RESPONSE", status: "DONE", toolCalls: [{name: "swarm_wait", arguments: {since: 3, wake: "any"}}], timestamp: nowIso}),
    ].join("\n") + "\n", "utf8");

    // 1. Lookup via coordinator conversation ID
    const snap = await readSwarmForConversation({home: tmpHome, conversationIds: [coordId], tail: 100});
    assert.equal(snap.hasSwarm, true);
    assert.equal(snap.title, "Refactor & Audit Swarm");
    assert.equal(snap.selfMember, "coordinator");
    assert.equal(snap.head, 4);
    assert.equal(snap.summary.totalWorkers, 2); // worker-a + worker-b (coordinator & narrator excluded)
    assert.equal(snap.summary.active, 1); // worker-a working

    const memA = snap.members.find(m => m.name === "worker-a");
    assert.equal(memA?.status, "working");
    assert.equal(memA?.workspace, "share");

    const memB = snap.members.find(m => m.name === "worker-b");
    assert.equal(memB?.failure?.kind, "quota");
    assert.equal(snap.systemAttention.some(a => a.member === "worker-b" && a.kind === "quota"), true);

    // Screenshot containment check: valid brain screenshot kept, /etc/passwd rejected
    assert.equal(snap.screenshots.length, 1);
    assert.equal(snap.screenshots[0].path, shotPath);
    assert.equal(snap.screenshots[0].seq, 3);

    // Narrator lag check (head=4, as_of_seq=3 -> lag=1; fresh mtime avoids premature stale flicker)
    assert.equal(snap.narrator?.name, "narrator");
    assert.equal(snap.narrator?.lag, 1);

    // View parsed properly
    assert.equal(snap.view?.phase?.index, 2);
    assert.equal(snap.view?.attention.length, 1);
    assert.equal(snap.view?.workstreams.length, 1);

    // 2. Reverse lookup from worker conversation ID
    const workerSnap = await readSwarmForConversation({home: tmpHome, conversationIds: [workerAId]});
    assert.equal(workerSnap.hasSwarm, true);
    assert.equal(workerSnap.coordinatorId, coordId);
    assert.equal(workerSnap.selfMember, "worker-a");

    // 3. listLocalSwarms discovers our fixture
    const listed = await listLocalSwarms({home: tmpHome, limit: 10});
    assert.equal(listed.length, 1);
    assert.equal(listed[0].coordinatorId, coordId);
    assert.equal(listed[0].title, "Refactor & Audit Swarm");

    // 4. listSwarmRosterMembersForParent & listAntigravitySubagents include non-coordinator Swarm members
    const roster = await listSwarmRosterMembersForParent(brainRoot, [coordId]);
    assert.equal(roster.length, 3); // worker-a, worker-b, narrator
    assert.equal(roster.some(r => r.id === workerAId && r.role === "worker-a"), true);

    const mergedSubs = await listAntigravitySubagents({home: tmpHome, parentIds: [coordId]});
    assert.equal(mergedSubs.some(s => s.id === workerAId), true);
    assert.equal(mergedSubs.some(s => s.id === workerBId), true);
  } finally {
    await fs.rm(tmpHome, {recursive: true, force: true});
  }
});
