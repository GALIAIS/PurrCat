import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";

const run = promisify(execFile);
function directory(cwd) {
  if (typeof cwd !== "string" || !cwd.startsWith("/") || cwd.includes("\0") || cwd.split("/").includes("..")) {
    throw new Error("工作目录无效");
  }
  return cwd;
}

// Private app RPC. Preserve argv boundaries and ordinary nonzero exit codes.
export async function workspaceExec({command, cwd, env, timeoutMs, outputBytesCap}, baseEnv) {
  if (!Array.isArray(command) || !command[0] || command.some(arg => typeof arg !== "string" || arg.includes("\0"))) {
    throw new Error("命令无效");
  }
  const options = {
    cwd: directory(cwd), env: {...baseEnv, ...env}, killSignal: "SIGKILL",
    timeout: Math.min(600_000, Math.max(1, Number(timeoutMs) || 30_000)),
    maxBuffer: Math.min(1024 * 1024, Math.max(1, Number(outputBytesCap) || 256 * 1024)),
  };
  try {
    return {exitCode: 0, ...await run(command[0], command.slice(1), options)};
  } catch (error) {
    if (error.killed) throw new Error("命令执行超时或输出过大");
    if (!Number.isInteger(error.code)) throw error;
    return {exitCode: error.code, stdout: error.stdout, stderr: error.stderr};
  }
}

export async function workspaceSearch({cwd, query}, env) {
  const token = Array.from(String(query || "").slice(0, 256).toLowerCase());
  const proc = spawn("rg", ["--files", "--null", "--hidden", "-g", "!.git"], {
    cwd: directory(cwd), env, stdio: ["ignore", "pipe", "ignore"], timeout: 8_000,
  });
  const exited = new Promise(resolve => {
    proc.once("error", resolve);
    proc.once("close", (code, signal) => resolve(code === 0 || code === 1 ? null :
      new Error(signal ? "文件搜索超时" : "无法搜索工作区文件")));
  });
  const files = [];
  let partial = "";
  try {
    search: for await (const chunk of proc.stdout.setEncoding("utf8")) {
      const names = (partial + chunk).split("\0");
      partial = names.pop();
      if (partial.length > 16_384) throw new Error("文件路径过长");
      for (const name of names) {
        let pos = 0;
        for (const c of name.toLowerCase()) if (c === token[pos]) pos++;
        if (pos !== token.length) continue;
        files.push({path: name, file_name: name.split("/").at(-1)});
        if (files.length >= 128) break search;
      }
    }
  } finally {
    if (proc.exitCode === null && (files.length >= 128 || !proc.stdout.readableEnded)) proc.kill();
  }
  const error = await exited;
  if (error && files.length < 128) throw error;
  return {files};
}
