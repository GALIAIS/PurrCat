import http from "node:http";
import assert from "node:assert/strict";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";

import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";
import {createPcAgentApp} from "../pc-agent/galiais-pc-agent.mjs";
import {parseAdbTrackPayload} from "../pc-agent/usb-watcher.mjs";

const hostIdPattern = /^pc-[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/;

async function testQrPairing(home, agent, token) {
  const hub = createComputerUseHub({home});
  let next = "a".repeat(64), badSignature = true;
  const server = http.createServer(async (req, res) => {
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = Buffer.concat(chunks).toString();
    if (req.url === "/qr-pair" && req.headers["x-purrcat-pair"] === "1" && JSON.parse(body).ticket === next) {
      next = null;
      return res.end(JSON.stringify({ok: true, pairId: agent.config.pairId, token}));
    }
    if (req.url === "/rpc") {
      if (badSignature) return res.end(JSON.stringify({ok: true}));
      const rpc = await agent.handleSignedRpcPayload(req.headers, body);
      res.writeHead(rpc.status).end(rpc.body);
      return;
    }
    res.writeHead(403).end();
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const request = {action: "qr_pair", address: "127.0.0.1", port: server.address().port, pairId: agent.config.pairId,
      tlsFingerprint: "", ticket: next, permissionLevel: "admin", allowForeground: true, id: "untrusted"};
    await assert.rejects(hub.hosts(request, {origin: "mcp"}), /拒绝/);
    for (const address of ["10.0.0.1", "example.com", "192.168.1.4", "127.0.0.1:1/path"]) {
      await assert.rejects(hub.hosts({...request, address}), /二维码无效/);
    }
    await assert.rejects(hub.hosts(request), /签名/);
    assert.equal((await hub.hosts()).hosts.length, 0);
    badSignature = false;
    next = request.ticket = "b".repeat(64);
    const result = await hub.hosts(request);
    assert.ok(result.verified && !JSON.stringify(result).includes(token));
    assert.match(result.host.id, hostIdPattern);
    assert.equal(result.host.permissionLevel, "operate");
    assert.equal(result.host.allowForeground, false);
    await assert.rejects(hub.hosts(request), /换码/);
    next = request.ticket = "c".repeat(64);
    assert.equal((await hub.hosts(request)).host.id, result.host.id);
    const stored = await fsp.readFile(path.join(home, ".galiais/computer-use/hosts.json"), "utf8");
    assert.equal(JSON.parse(stored).hosts.length, 1);
    assert.ok(!stored.includes(request.ticket) && !JSON.stringify(await hub.hosts({action: "audit"})).includes(request.ticket));
    await hub.hosts({action: "emergency_stop", enabled: true});
    next = request.ticket = "d".repeat(64);
    await assert.rejects(hub.hosts(request), /急停/);
    assert.equal(next, request.ticket);
  } finally {
    server.closeAllConnections();
    server.close();
  }
}

async function testHostIdentity(home) {
  const hub = createComputerUseHub({home});
  const create = (id, name) => hub.hosts({action: "add", id, name, token: "test-only-token"});
  const created = await Promise.all(["desk", "desk", "桌面", "桌面"].map(name => create("", name)));
  const ids = created.map(({host}) => host.id);
  assert.equal(new Set(ids).size, ids.length, "concurrent same-name adds must be independent");
  for (const id of ids) assert.match(id, hostIdPattern);
  await assert.rejects(hub.hosts({action: "remove", hostId: "desk"}), /重名|同名/);
  await create("first", "target");
  await create("target", "other");
  assert.equal((await hub.hosts({action: "set_default", hostId: "target"})).defaultHostId, "target");
  assert.equal((await hub.hosts({action: "set_default", hostId: "other"})).defaultHostId, "target");
  await assert.rejects(create("target", "changed"), /已存在/);
  await assert.rejects(hub.hosts({action: "update", name: "target", token: "different"}), /ID/);
  await assert.rejects(hub.hosts({action: "update", id: "target!", token: "different"}), /不存在/);
  const updated = await hub.hosts({action: "update", id: ids[0], name: "重命名"});
  assert.equal(updated.host.id, ids[0]);
  assert.equal(updated.host.hasToken, true);
  const reloaded = await createComputerUseHub({home}).hosts();
  assert.deepEqual(reloaded.hosts.map(h => h.id), [...ids, "first", "target"]);
  assert.equal(reloaded.hosts.at(-1).name, "other");
  await assert.rejects(hub.execute("screenshot", {hostId: "other", expectedHostUpdatedAt: 0}), /主机配置/);
  await assert.rejects(hub.execute("mouse", {action: "click", hostId: "target", expectedHostUpdatedAt: 1}), /主机配置/);
}

async function testSshDeploymentIdentity(home) {
  let count = 0;
  const deploySsh = async ({registerHost, sshAlias, port, transport}) => registerHost({
    action: "add", id: "ssh-lab", engine: "native-go", sshAlias, port, transport, address: "127.0.0.1",
    token: `test-token-${++count}`, permissionLevel: "operate",
  });
  const hub = createComputerUseHub({home, deploySsh});
  const deploy = port => hub.hosts({action: "deploy_ssh", port, sshAlias: "lab"});
  await hub.hosts({
    action: "add", id: "ssh-lab", sshAlias: "lab", address: "127.0.0.1", port: 29840,
    transport: "ssh", token: "old-token", engine: "native-go", permissionLevel: "operate",
  });
  const first = await deploy(29841);
  assert.notEqual(first.host.id, "ssh-lab");
  await hub.hosts({action: "update", id: first.host.id, name: "Renamed"});
  assert.equal((await deploy(29841)).host.id, first.host.id);
  assert.equal((await deploy(29840)).host.id, "ssh-lab");
  assert.deepEqual((await hub.hosts()).hosts.map(h => h.port), [29840, 29841]);
}

async function testUsbIdentity(home, hello) {
  const hub = createComputerUseHub({home});
  const {port, pairId, name, mac} = hello;
  await hub.hosts({action: "add", id: "old", name, port, mac, pairId: "previous", token: "old-token", transport: "usb"});
  await hub.hosts({action: "add", id: "other", name, port, mac, pairId, token: "other-token", transport: "usb"});
  const before = await hub.hosts();
  const pair = () => hub.hosts({action: "usb_auto_pair", name, port, pairId, setDefault: false});
  const [a, b] = await Promise.all([pair(), pair()]);
  const after = await hub.hosts();
  assert.equal(after.hosts.length, 3, "matching name, port, MAC or public pair ID must not overwrite credentials");
  assert.equal(a.host.id, b.host.id);
  assert.match(a.host.id, hostIdPattern);
  assert.deepEqual(after.hosts.slice(0, 2), before.hosts);
  assert.equal(after.defaultHostId, "old");
  await hub.hosts({action: "update", id: a.host.id, name: "自定义名称", port: 1, permissionLevel: "observe"});
  const repeat = await pair();
  assert.equal(repeat.host.id, a.host.id);
  assert.equal(repeat.host.name, "自定义名称");
  assert.equal(repeat.host.permissionLevel, "observe");
  assert.equal(repeat.host.port, port);
  await assert.rejects(hub.hosts({action: "usb_fetch_token", port, pairId: "another-pc"}), /pairId|配对/);
  const saved = await hub.hosts();
  await Promise.all([
    assert.rejects(pair(), /急停/),
    hub.hosts({action: "emergency_stop", enabled: true}),
    hub.hosts({action: "emergency_stop", enabled: false}),
  ]);
  assert.deepEqual(await hub.hosts(), saved, "a stopped pairing must not commit after emergency stop is released");
}

async function testInputAudit(hub, calls) {
  for (const [tool, action] of [["mouse", "click"], ["mouse", "scroll"], ["keyboard", "type"]]) {
    const result = await hub.execute(tool, {hostId: "office-pc", action, text: "private-test-text"});
    assert.equal(result.reason, "stale observation");
    assert.equal(result.hostId, "office-pc");
    assert.equal(result.via, "usb(auto)");
    if (action === "click") assert.equal(result.nacked, true);
    else assert.equal(result.ok, false);
  }
  assert.deepEqual(calls, ["click", "scroll", "type"], "refused actions must not be replayed");
  const {entries} = await hub.hosts({action: "audit"});
  const inputs = entries.filter(e => ["mouse", "keyboard"].includes(e.action));
  assert.equal(inputs.length, 3);
  assert.ok(inputs.every(e => e.ok === false), "refused input must be audited as failed, even on HTTP 200");
  assert.equal(JSON.stringify(inputs).includes("private-test-text"), false);
}

export async function testPcUsbAutodetect() {
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "galiais-pc-usb-test-"));
  try {
    // 1. ADB host:track-devices parser
    const parsedAdb = parseAdbTrackPayload("SER123\tdevice\r\nEMU01\toffline\nBADLINE\n");
    assert.equal(parsedAdb.size, 2);
    assert.equal(parsedAdb.get("SER123"), "device");
    assert.equal(parsedAdb.get("EMU01"), "offline");
    assert.equal(parseAdbTrackPayload("").size, 0);

    // 2. Node PC Agent /usb-hello loopback discovery + never exposes token
    const usbToken = "usb-auto-token-256bit-test-value";
    const inputCalls = [];
    const captures = [];
    const refuse = async ({action}) => {
      inputCalls.push(action);
      return {hostId: "other-pc", via: "unknown", reason: "stale observation", ...(action === "click" ? {nacked: true} : {ok: false})};
    };
    const usbAgent = createPcAgentApp({
      dedicatedDesktop: true,
      backend: {
        screenshot: async params => {
          captures.push(params.maxWidth);
          if (!params.maxWidth) throw Object.assign(new Error("未知电脑代理方法"), {status: 404});
          return {ok: true};
        },
        desktopSecurity: async () => ({secureInput: false}),
        mouseAction: refuse,
        keyboardAction: refuse,
      },
      host: "127.0.0.1",
      port: 0,
      token: usbToken,
      pairId: "usb-pair-test-1",
      permissionLevel: "operate",
      ephemeralConfig: true,
      noUsbWatch: true,
      configDir: path.join(tmp, "usb-pc-cfg"),
    });
    const startedUsb = await usbAgent.start();
    try {
      const helloRes = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-hello`);
      assert.equal(helloRes.status, 200);
      const helloText = await helloRes.text();
      assert.equal(helloText.includes(usbToken), false, "/usb-hello must NEVER leak token");
      const helloJson = JSON.parse(helloText);
      assert.equal(helloJson.magic, "GALIAIS_USB_V1");
      assert.equal(helloJson.pairId, "usb-pair-test-1");
      assert.equal(helloJson.port, startedUsb.port);
      assert.equal(helloJson.usbAutoPair, true);

      // 2b. /usb-pair-token requires POST + X-Galiais-Usb-Pair header + no Origin/proxy headers
      const badMethod = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`);
      assert.equal(badMethod.status, 405);
      const noHdr = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {method: "POST"});
      assert.equal(noHdr.status, 403);
      const withOrigin = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {
        method: "POST",
        headers: {"x-galiais-usb-pair": "1", origin: "http://evil.example"},
      });
      assert.equal(withOrigin.status, 403);
      const withProxy = await fetch(`http://127.0.0.1:${startedUsb.port}/usb-pair-token`, {
        method: "POST",
        headers: {"x-galiais-usb-pair": "1", "x-forwarded-for": "192.168.1.99"},
      });
      assert.equal(withProxy.status, 403);

      await testHostIdentity(path.join(tmp, "identity"));
      await testQrPairing(path.join(tmp, "qr"), usbAgent, usbToken);
      await testUsbIdentity(path.join(tmp, "identity-usb"), helloJson);
      await testSshDeploymentIdentity(path.join(tmp, "identity-ssh"));

      // 3. Computer Use Hub discover_usb detects unpaired PC first (still without token in discover_usb)
      const hubHome = path.join(tmp, "usb-hub-home");
      await fsp.mkdir(hubHome, {recursive: true});
      const events = [];
      const hub = createComputerUseHub({home: hubHome, onNotify: (m, p) => events.push({m, p})});

      const unpaired = await hub.execute("hosts", {action: "discover_usb", ports: [startedUsb.port]});
      assert.equal(unpaired.ok, true);
      assert.equal(unpaired.hosts.length, 1);
      assert.equal(unpaired.hosts[0].matchedHostId, "");
      assert.equal(unpaired.hosts[0].verified, false);
      assert.equal(unpaired.hosts[0].usbAutoPair, true);
      assert.equal(JSON.stringify(unpaired).includes(usbToken), false, "discover_usb must never expose raw token");
      assert.equal(events.some(e => e.m === "computerUse/usbDetected"), true);

      // 3b. usb_fetch_token claims & HMAC-verifies pairing token over USB loopback for auto-fill
      const fetched = await hub.execute("hosts", {action: "usb_fetch_token", port: startedUsb.port, pairId: "usb-pair-test-1"});
      assert.equal(fetched.ok, true);
      assert.equal(fetched.verified, true);
      assert.equal(fetched.host.transport, "usb");
      assert.equal(fetched.host.address, "127.0.0.1");
      assert.equal(fetched.host.token, usbToken);
      assert.match(fetched.host.id, hostIdPattern);

      // 3c. usb_auto_pair saves & verifies USB host in one step without manual token entry
      const autoPaired = await hub.execute("hosts", {action: "usb_auto_pair", port: startedUsb.port, name: "USB 一键电脑"});
      assert.equal(autoPaired.ok, true);
      assert.equal(autoPaired.verified, true);
      assert.equal(autoPaired.host.transport, "usb");
      assert.equal(autoPaired.host.hasToken, true);
      assert.equal(autoPaired.host.token, undefined, "usb_auto_pair response must redact token");
      const autoPairedPing = await hub.execute("hosts", {action: "ping", hostId: autoPaired.host.id});
      assert.equal(autoPairedPing.ok, true);
      assert.equal(autoPairedPing.via, "usb(adb-reverse)");
      await hub.execute("hosts", {action: "remove", hostId: autoPaired.host.id});

      // 4. Register a LAN host (unreachable LAN IP 198.51.100.10) with matching pairId & token -> discover_usb verifies via HMAC & enables usb(auto) fast-path!
      await hub.execute("hosts", {
        action: "add",
        id: "office-pc",
        name: "办公室电脑",
        transport: "lan",
        address: "198.51.100.10",
        port: startedUsb.port,
        pairId: "usb-pair-test-1",
        token: usbToken,
      });
      const paired = await hub.execute("hosts", {action: "discover_usb", ports: [startedUsb.port]});
      assert.equal(paired.ok, true);
      assert.equal(paired.hosts.length, 1);
      assert.equal(paired.hosts[0].matchedHostId, "office-pc");
      assert.equal(paired.hosts[0].verified, true);
      assert.deepEqual(paired.matchedHostIds, ["office-pc"]);

      // 5. Subsequent ping on the LAN-configured host seamlessly routes via usb(auto)!
      const autoPing = await hub.execute("hosts", {action: "ping", hostId: "office-pc"});
      assert.equal(autoPing.ok, true);
      assert.equal(autoPing.via, "usb(auto)");
      assert.equal(autoPing.remote.pairId, "usb-pair-test-1");
      const observe = origin => hub.execute("observe", {hostId: "office-pc", includeUiTree: false}, {origin});
      await assert.rejects(observe("mcp"), /404|未知电脑代理方法/);
      assert.deepEqual(captures, [undefined], "dedicated desktop must never fall back to foreground capture");
      assert.equal((await observe("ui")).legacyFallback, true, "foreground legacy fallback remains available");
      assert.deepEqual(captures, [undefined, undefined, 1080]);
      await testInputAudit(hub, inputCalls);
      const original = await hub.execute("hosts", {action: "list"});
      await assert.rejects(hub.execute("hosts", {
        action: "add", createOnly: true, id: "office-pc", name: "other", token: "different",
      }), /已存在/);
      assert.deepEqual(await hub.execute("hosts", {action: "list"}), original);
      await hub.execute("hosts", {action: "update", id: "office-pc", address: "127.0.0.1"});
      const direct = await hub.execute("hosts", {action: "ping", hostId: "office-pc"});
      assert.equal(direct.via, "lan");
      await hub.execute("hosts", {action: "remove", hostId: "office-pc"});
      await assert.rejects(hub.execute("hosts", {
        action: "update", id: "office-pc", token: usbToken, transport: "usb",
      }), /不存在/);
    } finally {
      await usbAgent.stop();
    }
  } finally {
    await fsp.rm(tmp, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testPcUsbAutodetect();
  console.log("PC_USB_AUTODETECT_TESTS_PASSED");
}
