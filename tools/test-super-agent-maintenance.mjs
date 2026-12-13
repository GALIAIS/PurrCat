import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {inspectProject, watchProjects, checkGitFile, aggregateUsage, resolveResources} from '../runtime/super-maintenance.mjs';
import {prepareWorktree, discardWorktree, diffWorktree, verifyWorktree, mergeWorktree} from '../runtime/worktree-manager.mjs';

export async function testSuperMaintenance() {
  const account = aggregateUsage([
    {sessionId:'a', t:2, cost:0.05, priceMatched:true, exact:true},
    {sessionId:'b', t:2, cost:1, priceMatched:true},
    {sessionId:'a', t:3, cost:0, priceMatched:false},
    {sessionId:'a', t:5, cost:9, priceMatched:true},
  ], {sessionId:'a', until:4});
  assert.deepEqual(account,{micros:50000,requests:2,unknown:1,estimated:true});
  const repoCwd = await fs.mkdtemp(path.join(os.tmpdir(), 'super-check-'));
  const git = (...args) => execFileSync('git', args, {cwd: repoCwd, encoding: 'utf8'}).trim();
  const opts = {repoCwd, file: 'config.json'};
  const put = (file, value) => fs.writeFile(path.join(repoCwd, file), value);
  let wt;
  try {
    git('init','-b','main');
    git('config','user.name','Acceptance'); git('config','user.email','test@example.invalid');
    await put(opts.file,'{"secret":"never echo this"');
    await put('keep','stable'); git('add','.'); git('commit','-m','initial');
    const resource = await resolveResources({cwd:repoCwd});
    const nested = path.join(repoCwd, 'dir');
    await fs.mkdir(nested);
    const sub = await resolveResources({cwd:nested});
    assert.equal(resource.project, sub.project);
    assert.ok(sub.scope.startsWith(resource.scope + '/'));
    const alias = path.join(repoCwd, 'linked');
    await fs.symlink(nested, alias);
    assert.deepEqual(sub, await resolveResources({cwd:alias}));
    await fs.unlink(alias);
    const first = await inspectProject(opts);
    assert.equal(first.code, 'invalid-json');
    assert.equal(first.ok, false);
    assert.ok(!JSON.stringify(first).includes('never echo'));
    await assert.rejects(inspectProject({...opts, identity: 'wrong'}), /身份/);
    await assert.rejects(inspectProject({...opts, branch: 'other'}), /分支/);
    for (const file of ['../leak','/etc/hosts','.git/HEAD','a//b','a/../b']) await assert.rejects(inspectProject({...opts, file}));
    assert.equal((await inspectProject({...opts,file:'missing.md'})).code, 'missing');
    await put(opts.file,'{}');
    assert.equal((await inspectProject(opts)).ok, false);
    assert.equal(git('status','--porcelain'), 'M config.json');
    const signals = [];
    await watchProjects([{...opts,id:'one',identity:first.identity,branch:'main'}], id => signals.push(id));
    git('add','.'); git('commit','-m','repair');
    for (let i=0; i<60 && !signals.length; i++) await new Promise(r => setTimeout(r, 50));
    assert.deepEqual([...new Set(signals)], ['one']);
    await watchProjects([], () => assert.fail('stale watcher'));
    const second = await inspectProject(opts);
    assert.equal(second.ok, true);
    assert.equal(second.identity, first.identity);
    assert.notEqual(second.input, first.input);
    git('commit','--allow-empty','-m','no file changes');
    assert.equal((await inspectProject(opts)).input, second.input);
    wt = await prepareWorktree({repoCwd, ticketId: 'maintenance-case'});
    assert.equal((await resolveResources({cwd:wt.targetCwd})).project, resource.project);
    const scoped = {...wt, ruleFile: opts.file};
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"test":true}');
    await assert.rejects(verifyWorktree({...scoped, requiredHead:first.head, previewId:(await diffWorktree(wt)).previewId}), /提交/);
    await fs.writeFile(path.join(wt.targetCwd, opts.file), 'invalid');
    const failed = await verifyWorktree({...scoped, previewId:(await diffWorktree(wt)).previewId});
    assert.equal(failed.ok, false);
    assert.equal(failed.failed,1);
    assert.ok(!failed.verificationId);
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"ok":true}');
    await fs.writeFile(path.join(wt.targetCwd, 'unapproved'), 'no');
    await assert.rejects(verifyWorktree({...scoped, previewId:(await diffWorktree(wt)).previewId}), /范围/);
    await fs.rm(path.join(wt.targetCwd, 'unapproved'));
    const previewId = (await diffWorktree(wt)).previewId;
    await assert.rejects(verifyWorktree({...scoped,previewId,squash:false}), /快照/);
    const verified = await verifyWorktree({...scoped,previewId});
    assert.equal(verified.passed,1);
    assert.equal(verified.ruleFile, opts.file);
    await assert.rejects(mergeWorktree({...wt, previewId, verificationId:verified.verificationId}),/验收/);
    assert.ok((await mergeWorktree({...scoped,previewId,verificationId:verified.verificationId})).ok);
    wt = null;
    wt = await prepareWorktree({repoCwd, ticketId: 'maintenance-moved'});
    await fs.writeFile(path.join(wt.targetCwd, opts.file), '{"current":true}');
    git('commit','--allow-empty','-m','moved during repair');
    await assert.rejects(verifyWorktree({...wt, ruleFile:opts.file, requiredHead:wt.baseCommit,
      previewId:(await diffWorktree(wt)).previewId}), /提交/);
    assert.equal(git('show','HEAD:' + opts.file), '{"ok":true}');
    await discardWorktree(wt);
    wt = null;
    await fs.symlink('keep',path.join(repoCwd,'link'));
    await put('markers.txt','<<<<<<< ours\nvalue');
    git('add','.'); git('commit','-m','more fixtures');
    assert.equal((await inspectProject({...opts,file:'link'})).ok, false);
    assert.equal((await inspectProject({...opts,file:'markers.txt'})).code,'conflict');
    await assert.rejects(checkGitFile(repoCwd, '--help', 'keep'));
  } finally {
    await watchProjects([], () => {});
    if (wt) await discardWorktree(wt);
    await fs.rm(repoCwd, {recursive:true, force:true});
  }
}
if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testSuperMaintenance();
  console.log('SUPER_MAINTENANCE_PASSED');
}
