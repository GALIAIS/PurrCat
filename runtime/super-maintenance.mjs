// Unattended checks read committed objects only. No checkout, project scripts,
// external diff drivers, working files or model-generated commands.
import fs from 'node:fs/promises';
import {watch} from 'node:fs';
import path from 'node:path';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {createHash} from 'node:crypto';

const exec = promisify(execFile);
const hash = (...parts) => createHash('sha256').update(JSON.stringify(parts)).digest('hex');
const objectId = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/;
const limit = 2 * 1024 * 1024;

async function git(cwd, ...args) {
  const {stdout} = await exec('git', ['--no-optional-locks', '--no-replace-objects', '--literal-pathspecs',
    '-c', 'core.fsmonitor=false', '-c', 'core.hooksPath=/dev/null', '-c', 'protocol.allow=never', ...args], {
    cwd, timeout: 12_000, maxBuffer: limit + 1024, encoding: 'buffer',
    env: {PATH: process.env.PATH, GIT_CONFIG_NOSYSTEM:'1', GIT_CONFIG_GLOBAL:'/dev/null',
      GIT_TERMINAL_PROMPT:'0', GIT_NO_LAZY_FETCH:'1', LC_ALL:'C'},
  });
  return stdout;
}
const read = async (...args) => (await git(...args)).toString().trim();

// Preserve containment for authorization checks without storing raw paths in the journal.
export async function resolveResources({cwd, projectCwd = cwd}) {
  if (![cwd, projectCwd].every(x => typeof x === 'string' && path.isAbsolute(x))) throw new Error('工作目录必须是绝对路径');
  const dir = await fs.realpath(cwd);
  const target = cwd === projectCwd ? dir : await fs.realpath(projectCwd);
  let project = target;
  try { project = await fs.realpath(path.resolve(target, await read(target, 'rev-parse', '--git-common-dir'))); }
  catch (error) {
    if (!String(error.stderr).includes('not a git repository')) throw new Error('无法核实项目身份');
  }
  const scope = ['root', ...dir.split('/').filter(Boolean)].map(x => hash('dir', x)).join('/');
  return {scope, project:hash('project', project)};
}

async function project({repoCwd, identity, branch}) {
  if (!repoCwd || !path.isAbsolute(repoCwd)) throw new Error('请选择 Git 仓库根目录');
  const root = await fs.realpath(repoCwd);
  if (root !== await fs.realpath(await read(root, 'rev-parse', '--show-toplevel'))) throw new Error('请选择 Git 仓库根目录');
  const gitDir = await fs.realpath(await read(root, 'rev-parse', '--absolute-git-dir'));
  const stat = await fs.stat(gitDir, {bigint: true});
  const actual = hash(root, gitDir, String(stat.dev), String(stat.ino), String(stat.birthtimeNs));
  if (identity && identity !== actual) throw new Error('仓库身份已变化，请重新授权');
  const ref = await read(root, 'symbolic-ref', 'HEAD');
  if (!ref.startsWith('refs/heads/') || branch && ref !== 'refs/heads/' + branch) throw new Error('目标分支已变化');
  const head = await read(root, 'rev-parse', '--verify', 'HEAD');
  if (!objectId.test(head)) throw new Error('无效提交');
  return {root, identity:actual, branch:ref.slice(11), head, gitDir, ref};
}

export async function checkGitFile(root, tree, file, baseline = '') {
  if (!objectId.test(tree) || typeof file !== 'string' || !file || file.length > 512 ||
      /[\0\r\n\\]/.test(file) || file.split('/').some(x => !x || x === '..' || x === '.' || x === '.git')) {
    throw new Error('请输入仓库内的文件相对路径');
  }
  const entry = await read(root, 'ls-tree', '-z', tree, '--', file);
  const match = /^100(?:644|755) blob ([0-9a-f]+)\t/.exec(entry);
  const input = hash('text-v1', file, entry);
  const result = (code, message) => ({input, code, message, ok:code === 'pass'});
  if (!entry) return result('missing', '目标文件缺失');
  if (!match) return result('unsupported', '仅支持已提交的普通文件');
  if (baseline === input) return {...result('pass','文件内容未变化'), skipped:true};
  const length = Number(await read(root, 'cat-file', '-s', match[1]));
  if (!Number.isSafeInteger(length) || length > limit) return result('unsupported', '文件超过 2 MB');
  const buf = await git(root, 'cat-file', 'blob', match[1]);
  if (buf.length !== length) throw new Error('读取不完整');
  if (buf.includes(0)) return result('unsupported', '文件为二进制内容');
  let text;
  try { text = new TextDecoder('utf-8', {fatal:true}).decode(buf); }
  catch { return result('unsupported', '文件不是 UTF-8 文本'); }
  if (!text.trim()) return result('empty', '文件内容为空');
  if (/^(?:<{7}|>{7})(?: |$)/m.test(text)) return result('conflict','检测到合并冲突标记');
  if (/\.json$/i.test(file)) {
    try { JSON.parse(text); } catch { return result('invalid-json', 'JSON 格式无效'); }
  }
  return result('pass', '文件检查通过');
}

export async function inspectProject(params) {
  const p = await project(params);
  const check = await checkGitFile(p.root, p.head, params.file, params.baseline);
  const latest = await project({...params, identity:p.identity, branch:p.branch});
  if (p.head !== latest.head) throw new Error('检查期间目标提交已变化');
  return {...check, identity:p.identity, branch:p.branch, head:p.head};
}

// One subscription list belongs to the attached phone. Replace as a generation,
// close stale watchers and coalesce bursts from Git's lock/rename protocol.
let generation = 0;
let watchers = [];
export async function watchProjects(items, onChange) {
  if (!Array.isArray(items) || items.length > 64) throw new Error('最多监听 64 个项目');
  const epoch = ++generation;
  for (const close of watchers) close();
  watchers = [];
  const unavailable = [];
  for (const item of items) {
    try {
      const p = await project(item);
      const refPath = path.resolve(p.root, await read(p.root, 'rev-parse', '--git-path', p.ref));
      if (generation !== epoch) break;
      let timer;
      const handlers = [];
      const stop = () => { clearTimeout(timer); for (const handler of handlers) handler.close(); };
      watchers.push(stop);
      for (const [dir, names] of [[p.gitDir,['HEAD','packed-refs']], [path.dirname(refPath),[path.basename(refPath)]]]) {
        const handler = watch(dir, {persistent:false}, (_, name) => {
          if (epoch !== generation || name && !names.includes(name)) return;
          clearTimeout(timer);
          timer = setTimeout(() => { if (epoch === generation) onChange(item.id); }, 350);
        });
        handler.on('error', () => { stop(); if (epoch === generation) onChange(item.id); });
        handlers.push(handler);
      }
    } catch { unavailable.push(item.id); }
  }
  return {unavailable};
}

// Only aggregated figures leave the usage ledger. Unknown rates must not become zero-cost calls.
export function aggregateUsage(records, {sessionId, until}) {
  let micros = 0, requests = 0, unknown = 0, estimated = false;
  for (const r of records) {
    if (r.t > until || (sessionId && sessionId !== r.sessionId)) continue;
    requests++;
    if (r.priceMatched !== true || !Number.isFinite(r.cost) || r.cost < 0) unknown++;
    else micros += Math.round(r.cost * 1e6);
    if (!r.exact || r.billingKind !== 'free') estimated = true;
  }
  return {micros, requests, unknown, estimated};
}
