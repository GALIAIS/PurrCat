// Local peer for TurnHubTest. Only accepts the fixed sample sequence under a fresh temporary HOME.
import assert from "node:assert/strict";
import {execFileSync, spawn} from "node:child_process";
import {randomUUID} from "node:crypto";
import {mkdir, mkdtemp, readFile, rm, writeFile} from "node:fs/promises";
import {createServer} from "node:net";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const home = await mkdtemp(path.join(os.tmpdir(), "purrcat-turn-"));
const env = {HOME: home, PATH: process.env.PATH, GIT_CONFIG_NOSYSTEM: "1", GALIAIS_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")};
const hub = spawn(process.execPath, [fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url))],
  {cwd: home, env, stdio: ["pipe", "pipe", "inherit"]});
const done = new Promise(resolve => hub.once("close", resolve));
const output = createInterface({input: hub.stdout})[Symbol.asyncIterator]();
let id = 0;
async function rpc(method, params = {}) {
  hub.stdin.write(JSON.stringify({id: ++id, method, params}) + "\n");
  for (;;) {
    const reply = JSON.parse((await output.next()).value);
    if (reply.id !== id) continue;
    assert.ifError(reply.error);
    return reply.result;
  }
}

const server = createServer();
const nonce = randomUUID();
let peer;
const deadline = setTimeout(() => { peer?.destroy(); server.close(); hub.kill(); }, 180_000);
try {
  await rpc("initialize");
  const ready = new Promise(resolve => server.once("connection", resolve));
  server.listen(0, "127.0.0.1", () => console.log(JSON.stringify({port: server.address().port, nonce})));
  peer = await ready;
  server.close();
  const input = createInterface({input: peer})[Symbol.asyncIterator]();
  const take = async () => JSON.parse((await input.next()).value);
  const send = value => peer.write(JSON.stringify(value) + "\n");
  assert.equal((await take()).nonce, nonce);
  for (const engine of ["codex", "claude"]) {
    const cwd = path.join(home, engine);
    const file = path.join(cwd, "Project/sample.kt");
    const other = path.join(cwd, "Other/sample.kt");
    const second = path.join(cwd, "Project/second.txt");
    for (const target of [file, other]) {
      const dir = path.dirname(target);
      await mkdir(dir, {recursive: true});
      const git = (...args) => execFileSync("git", args, {cwd: dir, env});
      git("init", "-q");
      await writeFile(target, "base\n");
      git("add", ".");
      git("-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-qm", "base");
    }
    await writeFile(file, "prior\n");
    send({cwd});
    async function request(method) {
      const req = await take();
      assert.equal(req.method, method);
      assert.equal(req.params.cwd, cwd);
      return req.params;
    }
    const capture = await request("git/turnFiles");
    assert.equal(capture.capture, true);
    const before = await rpc("git/turnFiles", capture);
    assert.ok(before.token);
    await writeFile(file, "native\n");
    await writeFile(file, "final\nextra\n");
    await writeFile(second, "added\n");
    await writeFile(other, "unrelated\n");
    send(before);
    const end = await request("git/turnFiles");
    assert.equal(end.before.token, before.token);
    assert.deepEqual(end.projects, ["Project"]);
    const result = await rpc("git/turnFiles", end);
    assert.match(result.diff, /-prior\n\+final\n\+extra/);
    assert.doesNotMatch(result.diff, /Other|unrelated/);
    send(result);
    const undo = await request("files/revertBatch");
    assert.deepEqual(undo.files.map(f => f.path).sort(), ["Project/sample.kt", "Project/second.txt"]);
    const restored = await rpc("files/revertBatch", {...undo, sessionId: engine});
    assert.equal(restored.revertedCount, 2);
    assert.equal(await readFile(file, "utf8"), "prior\n");
    await assert.rejects(readFile(second), {code: "ENOENT"});
    assert.equal(await readFile(other, "utf8"), "unrelated\n");
    send(restored);
    console.log(engine, "summary and undo verified");
  }
} finally {
  clearTimeout(deadline);
  peer?.end();
  server.close();
  hub.kill();
  await done;
  await rm(home, {recursive: true, force: true});
}
