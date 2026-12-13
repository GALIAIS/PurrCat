// Read-only upstream check. Never install an Agent or change the pinned manifest.
import {mkdtemp, rm} from "node:fs/promises";
import {tmpdir} from "node:os";
import {join, resolve} from "node:path";
import {fileURLToPath} from "node:url";

const piPackage = "@earendil-works/pi-coding-agent";

async function piVersion() {
  const response = await fetch("https://registry.npmjs.org/" + piPackage + "/latest",
    {signal: AbortSignal.timeout(20000), redirect: "error"});
  if (!response.ok) throw new Error("Pi HTTP " + response.status);
  const data = await response.json();
  if (data.name !== piPackage || !/^\d+\.\d+\.\d+(?:-[\w.-]+)?$/.test(data.version)) {
    throw new Error("Invalid Pi metadata");
  }
  return data.version;
}

export async function inspect({cliComponents, compareCliVersions}, updater, readPi = piVersion) {
  const rows = await Promise.all(["codex", "claude", "antigravity", "pi"].map(async id => {
    const pinned = cliComponents.engines[id] ?? null;
    try {
      if (id === "pi") return {id, pinned, upstream: await readPi(), status: "on-demand"};
      // An empty installation has no auto-check targets. Query each CLI explicitly.
      const {updates: [result]} = await updater.check({agentId: id});
      // The updater deliberately falls back to the pinned version on network failure.
      if (result.id !== id || result.phase !== "idle" || result.error) throw new Error("unverified");
      const upstream = result.latestVersion;
      const delta = compareCliVersions(upstream, pinned);
      return {id, pinned, upstream, status: delta > 0 ? "update" : delta < 0 ? "ahead" : "current"};
    } catch {
      return {id, pinned, upstream: null, status: "unknown"};
    }
  }));
  return {arch: process.arch, checkedAt: new Date().toISOString(), rows};
}

async function main() {
  const home = await mkdtemp(join(tmpdir(), "purrcat-upstream-"));
  const previous = process.env.HOME;
  let updater;
  try {
    process.env.HOME = home;
    const cli = await import("../runtime/cli-components.mjs");
    updater = cli.createCliUpdater({notify() {}, baseEnv: () => ({HOME: home, PATH: process.env.PATH}),
      getNetwork: () => ({})});
    const report = await inspect(cli, updater);
    console.log(JSON.stringify(report, null, 2));
    if (report.rows.some(row => row.status === "unknown")) process.exitCode = 1;
  } finally {
    updater?.close();
    if (previous === undefined) delete process.env.HOME;
    else process.env.HOME = previous;
    await rm(home, {recursive: true, force: true});
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) await main();
