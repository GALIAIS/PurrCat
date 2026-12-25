#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import {execFileSync} from "node:child_process";
import {createDevToolsHub} from "../runtime/dev-tools-hub.mjs";
import path from "node:path";
import {
  applyUnifiedDiffReverse,
  captureFileCheckpoint,
  computeUnifiedDiff,
  revertFileCheckpoint,
  revertTurnFilesBatch,
  reverseApplyUnifiedDiffs,
} from "../runtime/safe-file-io.mjs";

const tmpRoot = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-turn-revert-"));
const cwd = path.join(tmpRoot, "project");
const cpRoot = path.join(tmpRoot, "checkpoints");
await fs.mkdir(cwd, {recursive: true});
await fs.mkdir(cpRoot, {recursive: true});

let passed = 0;
async function runTest(name, fn) {
  await fn();
  passed++;
  console.log(`PASS: ${name}`);
}

try {
  await runTest("idle reuse rechecks dirty text and never reopens a discarded token", async () => {
    const dir = path.join(tmpRoot, "repeat");
    await fs.mkdir(dir);
    execFileSync("git", ["init", "-q"], {cwd: dir});
    const file = path.join(dir, "draft.kt");
    const hub = createDevToolsHub({home: tmpRoot});
    try {
      await fs.writeFile(file, "first\n");
      const old = await hub.turnFiles({cwd: dir, capture: true});
      await hub.turnFiles({cwd: dir, before: old, discard: true});
      await fs.writeFile(file, "later\n");
      const fresh = await hub.turnFiles({cwd: dir, capture: true});
      assert.notEqual(fresh.token, old.token);
      await fs.writeFile(file, "final\n");
      assert.equal((await hub.turnFiles({cwd: dir, before: old})).diff, "");
      const {diff} = await hub.turnFiles({cwd: dir, before: fresh});
      assert.match(diff, /-later\n\+final/);
      assert.doesNotMatch(diff, /first/);
    } finally { await hub.closeAll(); }
  });

  await runTest("turn summary excludes older edits and handles nested projects, deletes and new text", async () => {
    const repo = path.join(tmpRoot, "sample");
    const work = path.join(repo, "nested");
    await fs.mkdir(work, {recursive: true});
    const git = (...args) => execFileSync("git", args, {cwd: repo, env: {...process.env, GIT_CONFIG_NOSYSTEM: "1"}});
    git("init", "-q");
    for (const name of ["先前.txt", "改 动.txt", "gone.txt"]) await fs.writeFile(path.join(work, name), "old\n");
    git("add", ".");
    git("-c", "user.name=Fixture", "-c", "user.email=test@example.invalid", "commit", "-qm", "sample");
    await fs.writeFile(path.join(work, "先前.txt"), "previous\n");
    await fs.writeFile(path.join(work, "prior.txt"), "prior\n");
    const hub = createDevToolsHub({home: tmpRoot});
    const before = await hub.turnFiles({cwd: work});
    await fs.writeFile(path.join(work, "改 动.txt"), "new\n");
    await fs.unlink(path.join(work, "gone.txt"));
    await fs.writeFile(path.join(work, "added.txt"), "added\n");
    await fs.writeFile(path.join(work, "binary"), Buffer.from([0, 7]));
    await fs.symlink("prior.txt", path.join(work, "link"));
    await fs.writeFile(path.join(repo, "unrelated.txt"), "other\n");
    const {diff} = await hub.turnFiles({cwd: work, before});
    assert.match(diff, /diff --git a\/改 动.txt b\/改 动.txt/);
    assert.match(diff, /-old\n\+new/);
    assert.match(diff, /deleted file mode/);
    assert.match(diff, /new file mode/);
    assert.match(diff, /\+added/);
    assert.doesNotMatch(diff, /prior|previous|先前|binary|link|unrelated/);
    assert.equal((await hub.turnFiles({cwd: work, before: await hub.turnFiles({cwd: work})})).diff, "");
    assert.equal((await hub.turnFiles({cwd: work, before: {...before, head: "different"}})).diff, "");
    await hub.closeAll();
  });

  await runTest("a shell turn can edit an already modified file without attributing earlier changes", async () => {
    const dir = path.join(tmpRoot, "dirty");
    await fs.mkdir(dir);
    const git = (...args) => execFileSync("git", args, {cwd: dir, env: {...process.env, GIT_CONFIG_NOSYSTEM: "1"}});
    git("init", "-q");
    const file = path.join(dir, "index.kt");
    await fs.writeFile(file, "base\n");
    git("add", ".");
    git("-c", "user.name=Fixture", "-c", "user.email=test@example.invalid", "commit", "-qm", "sample");
    await fs.writeFile(file, "prior\n");
    await fs.writeFile(path.join(dir, "draft.kt"), "local\n");
    await fs.writeFile(path.join(dir, ".env"), "private\n");
    const hub = createDevToolsHub({home: tmpRoot});
    try {
      const before = await hub.turnFiles({cwd: dir, capture: true});
      assert.doesNotMatch(JSON.stringify(before), /prior|local|private/);
      await fs.writeFile(file, "final\n");
      await fs.writeFile(path.join(dir, "draft.kt"), "local\nextra\n");
      await fs.writeFile(path.join(dir, ".env"), "other\n");
      const {diff} = await hub.turnFiles({cwd: dir, before});
      assert.match(diff, /-prior\n\+final/);
      assert.match(diff, /draft.kt[\s\S]*\+extra/);
      assert.doesNotMatch(diff, /-base|\+local|private|\.env/);
      assert.equal((await hub.turnFiles({cwd: dir, before})).diff, "");
    } finally { await hub.closeAll(); }
  });

  await runTest("parent workspace reports only projects identified by completed commands", async () => {
    const parent = path.join(tmpRoot, "parent");
    await fs.mkdir(parent);
    const hub = createDevToolsHub({home: tmpRoot});
    try {
      for (const name of ["test project", "sibling"]) {
        const dir = path.join(parent, name);
        await fs.mkdir(dir);
        execFileSync("git", ["init", "-q"], {cwd: dir});
        await fs.writeFile(path.join(dir, "existing.kt"), "before\n");
      }
      await fs.symlink(path.join(parent, "sibling"), path.join(parent, "alias"));
      assert.deepEqual(await hub.turnFiles({cwd: tmpRoot, capture: true}), {});
      const abandoned = await hub.turnFiles({cwd: parent, capture: true});
      const before = await hub.turnFiles({cwd: parent, capture: true});
      assert.deepEqual(before.projects.sort(), ["sibling", "test project"]);
      await fs.writeFile(path.join(parent, "sibling", "noise.kt"), "private\n");
      await fs.writeFile(path.join(parent, "test project", "existing.kt"), "changed\n");
      await fs.writeFile(path.join(parent, "test project", "新.kt"), "new\n");
      await fs.writeFile(path.join(parent, "test project", "credentials.txt"), "sensitive\n");
      assert.equal((await hub.turnFiles({cwd: parent, before: abandoned, discard: true})).diff, "");
      assert.equal((await hub.turnFiles({cwd: parent, before: abandoned, projects: ["sibling"]})).diff, "");
      const {diff} = await hub.turnFiles({cwd: parent, before, projects: ["test project", "../dirty", "alias"]});
      assert.match(diff, /diff --git a\/test project\/existing.kt b\/test project\/existing.kt/);
      assert.match(diff, /-before\n\+changed/);
      assert.match(diff, /diff --git a\/test project\/新.kt b\/test project\/新.kt/);
      assert.doesNotMatch(diff, /sibling|private|alias|dirty|sensitive/);
    } finally { await hub.closeAll(); }
  });

  await runTest("forceNotExisted checkpoint deletes newly created file and saves undo backup", async () => {
    const file = path.join(cwd, "brand-new.txt");
    await fs.writeFile(file, "created by agent\n", "utf8");
    const cp = await captureFileCheckpoint(file, {
      checkpointRoot: cpRoot,
      sessionId: "s-add",
      forceNotExisted: true,
    });
    assert.equal(cp.existed, false);

    const res = await revertFileCheckpoint({
      checkpointRoot: cpRoot,
      sessionId: "s-add",
      filePath: file,
    });
    assert.equal(res.reverted, true);
    assert.equal(res.action, "deleted");
    assert.ok(res.undoCheckpointId, "should capture undo checkpoint before deleting");
    await assert.rejects(() => fs.stat(file), {code: "ENOENT"});

    // Undo checkpoint can restore the deleted file safely
    const undoRes = await revertFileCheckpoint({
      checkpointRoot: cpRoot,
      sessionId: "s-add",
      checkpointId: res.undoCheckpointId,
      filePath: file,
    });
    assert.equal(undoRes.reverted, true);
    assert.equal(await fs.readFile(file, "utf8"), "created by agent\n");
  });

  await runTest("revertFileCheckpoint with sinceTs picks earliest pre-turn snapshot across multiple edits", async () => {
    const file = path.join(cwd, "multi-edit.txt");
    await fs.writeFile(file, "v0\n", "utf8");
    const turnStart = Date.now();
    await captureFileCheckpoint(file, {checkpointRoot: cpRoot, sessionId: "s-multi"});
    await fs.writeFile(file, "v1\n", "utf8");
    await new Promise(r => setTimeout(r, 15));
    await captureFileCheckpoint(file, {checkpointRoot: cpRoot, sessionId: "s-multi"});
    await fs.writeFile(file, "v2\n", "utf8");

    const res = await revertFileCheckpoint({
      checkpointRoot: cpRoot,
      sessionId: "s-multi",
      filePath: file,
      sinceTs: turnStart,
      allowFallbackLatest: false,
    });
    assert.equal(res.reverted, true);
    assert.equal(await fs.readFile(file, "utf8"), "v0\n");
  });

  await runTest("applyUnifiedDiffReverse handles multi-hunk edits and preserves unrelated earlier edits", async () => {
    const base = Array.from({length: 30}, (_, i) => `line-${i + 1}`).join("\n") + "\n";
    const edited = base
      .replace("line-4\n", "line-4-changed\nline-4-extra\n")
      .replace("line-24\nline-25\n", "line-24-25-merged\n");
    const diff = computeUnifiedDiff("demo.txt", base, edited);

    const rev = applyUnifiedDiffReverse(edited, diff);
    assert.equal(rev.ok, true);
    assert.equal(rev.text, base);

    // Unrelated edit at top shifts line numbers slightly; offset search should still reverse cleanly
    const withEarlierEdit = "user-header-1\nuser-header-2\n" + edited;
    const revShifted = applyUnifiedDiffReverse(withEarlierEdit, diff);
    assert.equal(revShifted.ok, true);
    assert.equal(revShifted.text, "user-header-1\nuser-header-2\n" + base);
  });

  await runTest("reverseApplyUnifiedDiffs unwinds chained edits in reverse chronological order", async () => {
    const v0 = "alpha\nbeta\ngamma\ndelta\n";
    const v1 = "alpha\nbeta-1\ngamma\ndelta\n";
    const v2 = "alpha\nbeta-2\ngamma\ndelta-2\n";
    const d1 = computeUnifiedDiff("chain.txt", v0, v1);
    const d2 = computeUnifiedDiff("chain.txt", v1, v2);

    const rev = reverseApplyUnifiedDiffs(v2, [{kind: "update", diff: d1}, {kind: "update", diff: d2}]);
    assert.equal(rev.ok, true);
    assert.equal(rev.text, v0);
  });

  await runTest("applyUnifiedDiffReverse preserves CRLF, no-trailing-newline, and fails closed on mismatch", async () => {
    const v0 = "first\r\nsecond\r\nthird";
    const v1 = "first\r\nSECOND\r\nthird";
    const diff = "--- a/win.txt\n+++ b/win.txt\n@@ -1,3 +1,3 @@\n first\n-second\n+SECOND\n third\n\\ No newline at end of file\n";
    const rev = applyUnifiedDiffReverse(v1, diff);
    assert.equal(rev.ok, true);
    assert.equal(rev.text, v0);

    // Conflicting modification on disk must fail closed
    const conflict = applyUnifiedDiffReverse("first\r\nCOMPLETELY_DIFFERENT\r\nthird", diff);
    assert.equal(conflict.ok, false);
  });

  await runTest("applyUnifiedDiffReverse recreates deleted file with trailing newline", async () => {
    const orig = "hello\nworld\n";
    const delDiff = computeUnifiedDiff("gone.txt", orig, "");
    const rev = applyUnifiedDiffReverse("", delDiff);
    assert.equal(rev.ok, true);
    assert.equal(rev.text, orig);
  });

  await runTest("worktree undo rejects later changes instead of falling back to Git or deleting them", async () => {
    for (const kind of ["update", "add"]) {
      const name = kind + ".txt";
      const file = path.join(cwd, name);
      await fs.writeFile(file, "manual\n");
      let restored = false;
      const result = await revertTurnFilesBatch({
        cwd, allowedRoot: tmpRoot, checkpointRoot: cpRoot, sessionId: "later",
        files: [{path: name, kind, worktree: true, diffs: [{kind, diff: computeUnifiedDiff(name, kind === "add" ? "" : "prior\n", "final\n")}]}],
        gitRestore: async () => { restored = true; return {reverted: true}; },
      });
      assert.equal(result.failedCount, 1);
      assert.equal(restored, false);
      assert.equal(await fs.readFile(file, "utf8"), "manual\n");
    }
  });

  await runTest("revertTurnFilesBatch runs 3-tier cascade, preserves BOM+CRLF, and isolates partial failures", async () => {
    // 1. Tier 1: checkpoint file
    const fCp = path.join(cwd, "tier1.txt");
    await fs.writeFile(fCp, "before-turn\n", "utf8");
    const sinceTs = Date.now();
    await captureFileCheckpoint(fCp, {checkpointRoot: cpRoot, sessionId: "s-batch"});
    await fs.writeFile(fCp, "after-turn\n", "utf8");

    // 2. Tier 2: reverse diff on UTF-8 BOM + CRLF file (no checkpoint)
    const fDiff = path.join(cwd, "tier2-bom.txt");
    const bom = Buffer.from([0xef, 0xbb, 0xbf]);
    const origText = "a\nb\nc\n";
    const modText = "a\nb-edited\nc\n";
    await fs.writeFile(fDiff, Buffer.concat([bom, Buffer.from(modText.replace(/\n/g, "\r\n"), "utf8")]));
    const fDiffPatch = computeUnifiedDiff("tier2-bom.txt", origText, modText);

    // 3. Tier 2: added file deletion + already-absent added file
    const fAdded = path.join(cwd, "tier2-added.txt");
    await fs.writeFile(fAdded, "new file\n", "utf8");
    const fAlreadyGone = path.join(cwd, "tier2-added-then-deleted.txt");

    // 4. Tier 3: gitRestore callback fallback
    const fGit = path.join(cwd, "tier3-git.txt");
    await fs.writeFile(fGit, "dirty-unmatched\n", "utf8");

    // 5. Partial failure: mismatched file without checkpoint or git
    const fConflict = path.join(cwd, "conflict.txt");
    await fs.writeFile(fConflict, "manually-rewritten-by-user\n", "utf8");

    const res = await revertTurnFilesBatch({
      checkpointRoot: cpRoot,
      cwd,
      allowedRoot: tmpRoot,
      sessionId: "s-batch",
      sinceTs,
      files: [
        {path: "tier1.txt", kind: "update", diffs: []},
        {path: "tier2-bom.txt", kind: "update", diffs: [{kind: "update", diff: fDiffPatch}]},
        {path: "tier2-added.txt", kind: "add", diffs: [{kind: "add", diff: ""}]},
        {path: "tier2-added-then-deleted.txt", kind: "add", diffs: [{kind: "add", diff: ""}]},
        {path: "tier3-git.txt", kind: "update", diffs: [{kind: "update", diff: "@@ -1,1 +1,1 @@\n-old\n+other\n"}]},
        {path: "conflict.txt", kind: "update", diffs: [{kind: "update", diff: "@@ -1,1 +1,1 @@\n-old\n+never-matched\n"}]},
        {path: "../../outside-escape.txt", kind: "update", diffs: []},
      ],
      gitRestore: async target => {
        if (target === fGit) {
          await fs.writeFile(target, "git-head\n", "utf8");
          return {reverted: true, action: "git_restored", method: "git", filePath: target};
        }
        return null;
      },
    });

    assert.equal(res.revertedCount, 5);
    assert.equal(res.failedCount, 2);
    assert.equal(res.totalCount, 7);

    // Verify disk states
    assert.equal(await fs.readFile(fCp, "utf8"), "before-turn\n");
    const bomBuf = await fs.readFile(fDiff);
    assert.deepEqual(bomBuf.subarray(0, 3), bom, "UTF-8 BOM should be preserved");
    assert.equal(bomBuf.subarray(3).toString("utf8"), "a\r\nb\r\nc\r\n", "CRLF should be preserved");
    await assert.rejects(() => fs.stat(fAdded), {code: "ENOENT"});
    assert.equal(await fs.readFile(fGit, "utf8"), "git-head\n");
    // Conflict file MUST remain untouched on disk!
    assert.equal(await fs.readFile(fConflict, "utf8"), "manually-rewritten-by-user\n");
  });

  console.log(`\nALL ${passed} TURN FILE REVERT RUNTIME TESTS PASSED`);
} finally {
  await fs.rm(tmpRoot, {recursive: true, force: true}).catch(() => {});
}
