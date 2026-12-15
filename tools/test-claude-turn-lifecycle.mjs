import assert from "node:assert/strict";
import {claudeControlSession, claudeAttachmentMap, claudeAttachmentPrompts, claudeForkCheckpoint, interruptClaudeTurn, reloadClaudeMcp} from "../runtime/claude-turn-lifecycle.mjs";

export async function testClaudeTurnLifecycle() {
  const remote = {isRemote: true, query: {setMcpServers() { assert.fail("local config reached remote"); }}};
  const local = {query: {}};
  const closed = {closed: true, query: {}};
  const sessions = new Map([["remote", remote], ["closed", closed]]);
  const byId = params => sessions.get(params.sessionId);
  assert.equal(claudeControlSession({}, sessions, byId), undefined);
  sessions.set("local", local);
  assert.equal(claudeControlSession({}, sessions, byId), local);
  assert.equal(claudeControlSession({sessionId: "remote"}, sessions, byId), remote);
  await assert.rejects(reloadClaudeMcp(remote, () => assert.fail("loaded phone config")), /不支持/);

  const delegation = {type:"sdk",name:"galiais"};
  const webSearch = {type:"sdk",name:"websearch"};
  const calls = [];
  const target = {delegation:{sdkServer:delegation}, webSearchServer:webSearch, query:{
    async setMcpServers(servers) { calls.push(servers); return {errors:{}}; },
  }};
  const demo = {type:"stdio",command:"demo",env:{TOKEN:"private"}};
  assert.deepEqual(await reloadClaudeMcp(target, async () => ({demo})), {servers:["demo","galiais","websearch"]});
  assert.equal(calls[0].galiais, delegation);
  assert.equal(calls[0].websearch, webSearch);
  assert.equal(calls[0].demo, demo);
  await reloadClaudeMcp(target, async () => ({}));
  assert.deepEqual(calls[1], {galiais:delegation, websearch:webSearch});
  target.busy = true;
  await assert.rejects(reloadClaudeMcp(target, () => assert.fail("busy")), /执行任务/);
  target.busy = false;
  await assert.rejects(reloadClaudeMcp(target, async () => {
    target.busy = true;
    return {demo};
  }), /状态已变化/);
  assert.equal(calls.length, 2);
  target.busy = false;
  target.query.setMcpServers = async () => ({errors:{demo:"token=private"}});
  await assert.rejects(reloadClaudeMcp(target, async () => ({demo})), e => e.message.includes("demo") && !e.message.includes("private"));
  assert.equal(target.reloadingMcp, false);
  target.closed = true;
  await assert.rejects(reloadClaudeMcp(target, () => assert.fail("closed")), /不支持/);

  const history = [
    {uuid: "a", type: "user"}, {uuid: "tool", type: "assistant"}, {uuid: "data", type: "user", tool: true},
    {uuid: "reply", type: "assistant"}, {uuid: "metadata", type: "system"},
    {uuid: "b", type: "user"}, {uuid: "last", type: "assistant"},
  ];
  const isPrompt = m => m.type === "user" && !m.tool;
  assert.equal(claudeForkCheckpoint(history, "a", false, isPrompt), "a");
  assert.equal(claudeForkCheckpoint(history, "a", true, isPrompt), "reply");
  assert.equal(claudeForkCheckpoint(history, "b", true, isPrompt), "last");
  assert.throws(() => claudeForkCheckpoint(history, "data", true, isPrompt), /历史节点未找到/);
  assert.throws(() => claudeForkCheckpoint(history, "expired", true, isPrompt), /历史节点未找到/);
  const doc = {type: "user", uuid: "original", timestamp: "time", message: {content: [{type: "document", title: "note"}]}};
  const image = {...doc, uuid: "later", message: {content: [{type: "image"}]}};
  const originals = claudeAttachmentPrompts([...history, doc, image], isPrompt, "original");
  const copied = claudeAttachmentPrompts([...history, {...doc, uuid: "copy", timestamp: "later"}], isPrompt);
  assert.deepEqual(claudeAttachmentMap(originals, copied), {original: "copy"});
  assert.equal(claudeAttachmentMap(originals, claudeAttachmentPrompts([...history, image], isPrompt)), null);
  assert.equal(claudeAttachmentMap(originals, claudeAttachmentPrompts([doc], isPrompt)), null);
  assert.equal(claudeAttachmentMap(originals, []), null);
  const setup = () => {
    let complete;
    const session = {busy: true, closed: false, turnFinished: new Promise(resolve => { complete = resolve; }), query: {interrupt: async () => {}}};
    let notices = 0;
    const options = {acknowledgementMs: 10, graceMs: 10,
      closeSession: target => { target.busy = false; target.closed = true; complete(); },
      onClosed: () => { notices++; },
    };
    return {session, options, complete: () => { session.busy = false; complete(); }, notices: () => notices};
  };
  for (const control of [async () => {}, () => new Promise(() => {}), async () => { throw new Error("closed channel"); }]) {
    const f = setup(); f.session.query.interrupt = control;
    assert.deepEqual(await interruptClaudeTurn(f.session, f.options), {interrupted: true, closed: true});
    assert.equal(f.session.busy, false); assert.equal(f.notices(), 1);
  }
  const ccr = setup();
  ccr.session.isRemote = true;
  ccr.session.query.interrupt = async () => {};
  await assert.rejects(interruptClaudeTurn(ccr.session, ccr.options), /远端/);
  assert.equal(ccr.session.closed, false);
  assert.equal(ccr.notices(), 0);
  const normal = setup();
  normal.session.query.interrupt = async () => normal.complete();
  assert.deepEqual(await interruptClaudeTurn(normal.session, normal.options), {interrupted: true});
  assert.equal(normal.session.closed, false); assert.equal(normal.notices(), 0);
  assert.equal(normal.session.interruptedTurn, true);

  const idle = setup(); idle.complete();
  idle.session.query.interrupt = () => { throw new Error("Idle sessions must not be interrupted"); };
  assert.deepEqual(await interruptClaudeTurn(idle.session, idle.options), {});

  const next = setup();
  next.session.query.interrupt = async () => {
    next.complete();
    next.session.turnFinished = new Promise(() => {}); next.session.busy = true; next.session.interruptedTurn = false;
  };
  await interruptClaudeTurn(next.session, next.options);
  assert.equal(next.session.closed, false); assert.equal(next.session.busy, true);
  assert.equal(next.notices(), 0);
}
