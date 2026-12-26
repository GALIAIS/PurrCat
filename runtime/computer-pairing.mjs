import net from "node:net";

// Verify the QR-provided address and pin before sending the one-time ticket. Never retry via another transport.
export async function redeemComputerQr(params, {httpJsonRequest, callPcRpcDirect, active}) {
  const {address, port, pairId, ticket, tlsFingerprint} = params;
  const usb = address === "127.0.0.1";
  const privateIp = net.isIPv4(address) && /^(?:10\.|192\.168\.|172\.(?:1[6-9]|2\d|3[01])\.)/.test(address);
  const hex64 = value => typeof value === "string" && /^[a-fA-F0-9]{64}$/.test(value);
  if ((!usb && !privateIp) || !Number.isInteger(port) || port < 1 || port > 65535 ||
      typeof pairId !== "string" || !pairId.trim() || pairId.length > 128 ||
      !hex64(ticket) || !(hex64(tlsFingerprint) || (usb && tlsFingerprint === ""))) {
    throw new Error("电脑二维码无效，请重新扫码");
  }
  const transport = usb ? "usb" : "lan";
  const pin = tlsFingerprint.toUpperCase();
  const base = (pin ? "https" : "http") + "://" + address + ":" + port;
  const claim = await httpJsonRequest(base + "/qr-pair", {
    headers: {"x-purrcat-pair": "1"}, body: JSON.stringify({pairId, ticket}),
    timeoutMs: 4500, tlsFingerprint: pin, beforeSend: active,
  });
  active();
  if (claim.status !== 200 || claim.json?.ok !== true || claim.json.pairId !== pairId ||
      typeof claim.json.token !== "string" || !claim.json.token.trim()) {
    throw new Error("二维码已失效或电脑拒绝配对，请在电脑上换码后重扫");
  }
  const host = {address, port, transport, pairId, token: claim.json.token, tls: Boolean(pin), tlsFingerprint: pin};
  let remote;
  try {
    const ep = {rpcUrl: base + "/rpc", via: transport};
    remote = (await callPcRpcDirect(host, ep, "agent/ping", {}, 4500, active)).data;
  } catch {
    active();
    throw new Error("未通过电脑签名验证，请在电脑上换码后重扫");
  }
  active();
  if (remote?.pairId !== pairId || remote.emergencyStopActive !== false || !["observe", "operate", "admin"].includes(remote.permissionLevel)) {
    throw new Error("电脑身份不符或已暂停，未保存连接");
  }
  return {host, remote};
}

export function saveVerifiedRoute(hosts, {host, remote}, newHostId) {
  const {transport, pairId, tlsFingerprint: pin} = host;
  // Only update the route of a verified record. Never replace credentials or follow a QR-supplied URL.
  const matches = hosts.filter(h => h.transport === transport && h.pairId === pairId);
  const prev = matches[0];
  if (matches.length > 1 || (prev && (prev.token !== host.token || prev.url || (prev.tls && !pin) ||
      (prev.tlsFingerprint && String(prev.tlsFingerprint).replace(/:/g, "").toUpperCase() !== pin)))) {
    throw new Error("已保存的电脑身份与本次扫码不一致，请核对原连接");
  }
  const saved = {
    ...(prev || {id: newHostId(hosts), name: String(remote.hostname || "我的电脑").slice(0, 100),
      permissionLevel: remote.permissionLevel === "observe" ? "observe" : "operate", allowForeground: false}),
    ...host, tlsInsecure: false, os: String(remote.platform || "auto"), engine: String(remote.engine || ""),
    updatedAt: Date.now(),
  };
  if (prev) hosts[hosts.indexOf(prev)] = saved;
  else hosts.push(saved);
  return saved;
}
