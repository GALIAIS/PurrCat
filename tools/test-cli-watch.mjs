import {test} from "node:test";
import assert from "node:assert/strict";
import {compareCliVersions} from "../runtime/cli-components.mjs";
import {inspect} from "./cli-watch.mjs";

const engines = {codex: "1.0.9", claude: "2.0.0", antigravity: "1.0.0"};
const cli = {cliComponents: {engines}, compareCliVersions};

test("checks all three uninstalled CLIs and keeps on-demand Pi separate", async () => {
  const upstream = {codex: "1.0.10", claude: "2.0.0", antigravity: "1.0.0-rc.1"};
  const updater = {check: async ({agentId: id}) => ({updates: [{id, phase: "idle", latestVersion: upstream[id]}]})};
  const {rows} = await inspect(cli, updater, async () => "0.1.2");
  assert.deepEqual(rows.map(r => r.status), ["update", "current", "ahead", "on-demand"]);
  assert.equal(rows[3].pinned, null);
  assert.equal(engines.codex, "1.0.9");
});

test("network failure and fallback pins never count as verified updates", async () => {
  const updater = {check: async ({agentId: id}) => ({updates: [{id, phase: "failed", latestVersion: engines[id]}]})};
  const {rows} = await inspect(cli, updater, async () => { throw new Error("network"); });
  assert.equal(rows.filter(r => r.status === "unknown" && r.upstream === null).length, 4);
});
