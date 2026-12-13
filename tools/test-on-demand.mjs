import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {workspaceExec, workspaceSearch} from "../runtime/workspace-service.mjs";

const before = process.env.HOME;
const home = await fs.realpath(await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-tests-")));
const root = path.join(home, ".galiais", "cli");
const updaters = [];
try {
  process.env.HOME = home;
  const {recommendedCliRelease, cliComponents, resolveCliInstallation, createCliUpdater, cliPathDirectories} =
    await import("../runtime/cli-components.mjs?on-demand");
  function updater() {
    const api = createCliUpdater({notify() {}, getNetwork: () => ({}), baseEnv: () => ({HOME: home})});
    updaters.push(api);
    return api;
  }
  const first = updater();
  const fresh = (await first.status()).updates;
  assert.equal(fresh.length, 3);
  assert.deepEqual(await cliPathDirectories(), []);
  assert.deepEqual(await first.check(), {updates: []});
  for (const {id, currentVersion, installedVersion, bundled, canRestore} of fresh) {
    assert.equal(currentVersion + installedVersion, "");
    assert.equal(bundled || canRestore, false);
    await assert.rejects(first.restore({agentId: id}), /未预装/);
    await assert.rejects(first.markApplied(id), /先安装/);
    const release = recommendedCliRelease(id, "arm64");
    assert.equal(release.version, cliComponents.engines[id]);
    assert.deepEqual(release.files.map(f => f.name).sort(),
      {codex: ["codex", "codex-code-mode-host"], claude: ["claude", "sdk"], antigravity: ["agy"]}[id]);
    for (const file of release.files) {
      assert.match(file.url, /^https:\/\//);
      assert.ok(file.url.includes(file.sdk ? cliComponents.sdk.version : release.version));
      assert.equal(Buffer.from(file.digest, file.encoding || "hex").length, file.algorithm === "sha256" ? 32 : 64);
      if (!file.sdk) assert.match(file.unpackedSha256, /^[a-f0-9]{64}$/);
    }
  }
  const version = cliComponents.engines.codex;
  const release = version + "-abcdef12";
  const dir = path.join(root, "codex", "versions", release);
  const active = path.join(root, "codex", "active.json");
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(active, JSON.stringify({version, release}));
  await fs.writeFile(path.join(dir, "release.json"), JSON.stringify({id: "codex", version}));
  await fs.writeFile(path.join(dir, "codex"), "fixture", {mode: 0o700});
  assert.equal((await resolveCliInstallation("codex")).version, "");
  const paired = path.join(dir, "codex-code-mode-host");
  await fs.writeFile(paired, "fixture", {mode: 0o700});
  assert.equal((await updater().status()).updates.find(item => item.id === "codex").currentVersion, version);
  assert.deepEqual(await cliPathDirectories(), [dir]);
  await fs.access(active);
  await fs.unlink(paired);
  assert.ok((await resolveCliInstallation("codex")).warning);
  const cwd = path.join(home, "中文 directory");
  await fs.mkdir(cwd);
  assert.deepEqual(await workspaceSearch({cwd, query: ""}, process.env), {files: []});
  const env = {HOME: home, PATH: process.env.PATH};
  const command = [process.execPath, "-e", "process.stdout.write(process.argv[1]);process.exitCode=17", "a b;*"];
  assert.deepEqual(await workspaceExec({command, cwd}, env), {exitCode: 17, stdout: "a b;*", stderr: ""});
  await assert.rejects(workspaceExec({command, cwd: cwd + "/.."}, env), /工作目录/);
  await assert.rejects(workspaceExec({command: [], cwd}, env), /命令无效/);
  await assert.rejects(workspaceExec({command: [process.execPath, "-e", "setTimeout(()=>{},5000)"], cwd, timeoutMs: 20}, env), /超时/);
  await fs.writeFile(path.join(cwd, "Ab\ncd 我🧵.png"), "fixture");
  assert.equal((await workspaceSearch({cwd, query: "ac🧵"}, env)).files[0].file_name, "Ab\ncd 我🧵.png");
  for (let i = 0; i < 140; i++) await fs.writeFile(path.join(cwd, `item-${i}`), "");
  assert.equal((await workspaceSearch({cwd, query: "i"}, env)).files.length, 128);
  console.log("ON_DEMAND_AND_WORKSPACE_TESTS_PASSED");
} finally {
  for (const api of updaters) api.close();
  if (before === undefined) delete process.env.HOME;
  else process.env.HOME = before;
  await fs.rm(home, {recursive: true, force: true});
}
