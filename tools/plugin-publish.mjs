#!/usr/bin/env node
import {generateKeyPairSync, createPrivateKey} from "node:crypto";
import fs from "node:fs/promises";
import {
  inspectPluginCatalog, publisherFingerprint, signPluginBundle, signPluginCatalog,
} from "../runtime/plugin-market.mjs";

const usage = [
  "node tools/plugin-publish.mjs keygen private.pem",
  "node tools/plugin-publish.mjs sign private.pem bundle.json signed.json",
  "node tools/plugin-publish.mjs catalog private.pem source.id 来源名称 1 catalog.json signed.json ...",
  "node tools/plugin-publish.mjs verify catalog.json [https://example.org/catalog.json]",
].join("\n");

async function readKey(file) {
  const stat = await fs.stat(file);
  if (!stat.isFile() || (stat.mode & 0o077)) throw new Error("私钥必须仅允许所有者读写");
  return createPrivateKey(await fs.readFile(file));
}

async function write(file, data) {
  const info = inspectPluginCatalog(data);
  await fs.writeFile(file, JSON.stringify(data) + "\n", {flag: "wx", mode: 0o600});
  return info;
}

async function run([command, ...args]) {
  const [file, input, output] = args;
  if (command === "keygen" && args.length === 1) {
    const {privateKey} = generateKeyPairSync("ed25519");
    await fs.writeFile(file, privateKey.export({type: "pkcs8", format: "pem"}), {mode: 0o600, flag: "wx"});
    return {algorithm: "Ed25519", fingerprint: publisherFingerprint(privateKey)};
  }
  if (command === "sign" && args.length === 3) {
    return write(output, signPluginBundle(await readKey(file), await fs.readFile(input, "utf8")));
  }
  if (command === "catalog" && args.length >= 6) {
    const [, id, name, sequence, destination, ...packages] = args;
    const key = await readKey(file);
    const entries = [];
    for (const source of packages) {
      const record = JSON.parse(await fs.readFile(source, "utf8"));
      entries.push(record.payload ?? record);
    }
    return write(destination, signPluginCatalog(key, {id, name, sequence: Number(sequence), packages: entries}));
  }
  if (command === "verify" && (args.length === 1 || args.length === 2)) {
    return inspectPluginCatalog(await fs.readFile(file, "utf8"), input);
  }
  throw new Error(usage);
}

try {
  console.log(JSON.stringify(await run(process.argv.slice(2)), null, 2));
} catch (error) {
  console.error(error instanceof SyntaxError ? "JSON 格式错误" : error.message);
  process.exitCode = 1;
}
