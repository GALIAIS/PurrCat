package main

import (
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"html"
	"net"
	"net/http"
	"os"
	"runtime"
	"strings"
)

func isLoopbackRemoteAddr(remoteAddr string) bool {
	host, _, err := net.SplitHostPort(strings.TrimSpace(remoteAddr))
	if err != nil {
		host = strings.TrimSpace(remoteAddr)
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func sanitizeHostID(hostname string) string {
	id := strings.ToLower(hostname)
	var clean strings.Builder
	for _, r := range id {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-' {
			clean.WriteRune(r)
		} else {
			clean.WriteRune('-')
		}
	}
	hostID := strings.Trim(clean.String(), "-")
	if hostID == "" {
		return "desktop"
	}
	return hostID
}

func (a *DesktopAgent) surfaceStatus() string {
	if a.stopFileExists() {
		return solPaused + " · 急停保护已开启"
	}
	return solReady
}

func (a *DesktopAgent) localPairUIURL() string {
	scheme := "http"
	if a.cfg.TLS {
		scheme = "https"
	}
	return fmt.Sprintf("%s://127.0.0.1:%d/pair-ui?k=%s", scheme, a.cfg.Port, a.uiSecret)
}

// handleUsbHello serves non-secret host metadata strictly over loopback (127.0.0.1 / ::1)
// so a USB-connected PurrCat phone (via adb reverse) can auto-recognize this PC instantly.
func (a *DesktopAgent) handleUsbHello(w http.ResponseWriter, r *http.Request) {
	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		http.Error(w, `{"ok":false,"error":"loopback only"}`, http.StatusForbidden)
		return
	}
	host, _ := os.Hostname()
	nets := collectNetworks()
	lanIP := ""
	mac := ""
	if len(nets) > 0 {
		lanIP = nets[0].Address
		mac = nets[0].MAC
	}
	w.Header().Set("content-type", "application/json; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"ok":                  true,
		"magic":               "GALIAIS_USB_V1",
		"id":                  sanitizeHostID(host),
		"name":                host,
		"hostname":            host,
		"os":                  runtime.GOOS,
		"arch":                runtime.GOARCH,
		"port":                a.cfg.Port,
		"lanAddress":          lanIP,
		"mac":                 mac,
		"tls":                 a.cfg.TLS,
		"tlsFingerprint":      a.tlsFingerprint,
		"pairId":              a.cfg.PairID,
		"permissionLevel":     a.cfg.PermissionLevel,
		"emergencyStopActive": a.stopFileExists(),
		"engine":              "native-go",
		"version":             agentVersion,
		"usbDevices":          a.usbDevicesSnapshot(),
	})
}

// handlePairUI renders a self-contained local status & pairing web page opened from the system tray.
func (a *DesktopAgent) handlePairUI(w http.ResponseWriter, r *http.Request) {
	if !isLoopbackRemoteAddr(r.RemoteAddr) {
		http.Error(w, "Forbidden", http.StatusForbidden)
		return
	}
	if strings.EqualFold(r.Header.Get("Sec-Fetch-Site"), "cross-site") {
		http.Error(w, "Forbidden", http.StatusForbidden)
		return
	}
	key := r.URL.Query().Get("k")
	if a.uiSecret == "" || subtle.ConstantTimeCompare([]byte(key), []byte(a.uiSecret)) != 1 {
		http.Error(w, "请从电脑代理重新打开配对页", http.StatusForbidden)
		return
	}

	host, _ := os.Hostname()
	pairJSON := buildPairingJSON(a.cfg, a.tlsFingerprint)
	usbDevs := a.usbDevicesSnapshot()
	var usbRows strings.Builder
	if len(usbDevs) == 0 {
		usbRows.WriteString(`<div class="empty">暂未检测到 USB 手机。请用数据线连接已开启 USB 调试的手机，系统将自动识别并建立直连通道。</div>`)
	} else {
		for _, d := range usbDevs {
			label := d.Model
			if label == "" {
				label = d.Serial
			}
			badge := "已连接"
			if d.GaliaisRunning && d.Reversed {
				badge = "PurrCat 运行中 · USB 直连就绪"
			} else if d.GaliaisInstalled && d.Reversed {
				badge = "已安装 PurrCat · 通道就绪"
			} else if d.Reversed {
				badge = "USB 通道已建立"
			} else {
				badge = d.State
			}
			usbRows.WriteString(fmt.Sprintf(
				`<div class="dev-row"><span class="dev-name">%s</span><span class="badge">%s</span></div>`,
				html.EscapeString(label),
				html.EscapeString(badge),
			))
		}
	}

	autostartLabel := "未开启"
	if isAutostartInstalled() {
		autostartLabel = "已开启，登录后在后台运行"
	}
	stopLabel := a.surfaceStatus()

	w.Header().Set("content-type", "text/html; charset=utf-8")
	w.Header().Set("cache-control", "no-store")
	w.Header().Set("x-frame-options", "DENY")
	w.Header().Set("content-security-policy", "default-src 'self' 'unsafe-inline'; frame-ancestors 'none'")

	page := fmt.Sprintf(`<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>PurrCat 电脑代理 · %s</title>
<style>
  %s
  :root { --bg:var(--sol-bg); --card:var(--sol-card); --subtle:var(--sol-subtle); --ink:var(--sol-ink); --muted:var(--sol-muted); --accent:var(--sol-accent); --border:var(--sol-border); --ok:var(--sol-ok); --okbg:var(--sol-ok-bg); }
  * { box-sizing:border-box; }
  body { margin:0; padding:28px 18px; background:var(--bg); color:var(--ink); font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif; }
  .wrap { max-width:680px; margin:0 auto; display:flex; flex-direction:column; gap:16px; }
  .card { background:var(--card); border:1px solid var(--border); border-radius:var(--sol-radius-panel); padding:18px 20px; }
  h1 { margin:0 0 6px; font-size:20px; }
  .sub { color:var(--muted); font-size:13px; margin:0; }
  .grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:10px; margin-top:14px; }
  .kv { background:var(--subtle); border-radius:10px; padding:10px 12px; }
  .k { font-size:11px; color:var(--muted); margin-bottom:4px; }
  .v { font-size:13px; font-weight:600; word-break:break-all; }
  h2 { margin:0 0 10px; font-size:15px; }
  pre { margin:0; background:var(--subtle); border:1px solid var(--border); border-radius:12px; padding:12px; font-size:12px; overflow:auto; white-space:pre-wrap; word-break:break-all; font-family:ui-monospace,SFMono-Regular,Consolas,monospace; }
  .actions { display:flex; gap:10px; margin-top:12px; align-items:center; }
  button { border:none; background:var(--accent); color:var(--sol-on-accent); min-height:var(--sol-pointer-lg); border-radius:999px; padding:9px 18px; font-size:13px; font-weight:600; cursor:pointer; }
  button:hover { background:var(--sol-hover); }
  button:active { background:var(--sol-pressed); }
  button[aria-disabled=true] { cursor:progress; }
  :focus-visible { outline:var(--sol-focus-ring) solid var(--sol-focus); outline-offset:var(--sol-focus-offset); }
  .hint[data-error] { color:var(--sol-danger); }
  .actions,.dev-row { flex-wrap:wrap; }
  .sub,.dev-name,.hint { overflow-wrap:anywhere; }
  @media(max-width:32rem){ .grid { grid-template-columns:minmax(0,1fr); } .card { padding:14px; } }
  .hint { font-size:12px; color:var(--ok); }
  .dev-row { display:flex; justify-content:space-between; align-items:center; padding:8px 10px; background:var(--subtle); border-radius:10px; margin-bottom:8px; }
  .dev-name { font-size:13px; font-weight:600; }
  .badge { font-size:12px; color:var(--ok); background:var(--okbg); padding:3px 10px; border-radius:999px; }
  .empty { font-size:13px; color:var(--muted); background:var(--subtle); padding:12px; border-radius:10px; }
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>PurrCat 电脑代理</h1>
    <p class="sub">主机 %s · 版本 %s (%s/%s)</p>
    <div class="grid">
      <div class="kv"><div class="k">监听地址</div><div class="v">%s</div></div>
      <div class="kv"><div class="k">运行状态</div><div class="v">%s</div></div>
      <div class="kv"><div class="k">权限档位</div><div class="v">%s</div></div>
      <div class="kv"><div class="k">开机自启</div><div class="v">%s</div></div>
    </div>
  </div>
  <div class="card">
    <h2>USB 手机自动识别状态</h2>
    %s
  </div>
  <div class="card">
    <h2>配对令牌</h2>
    <pre tabindex="0" id="token">%s</pre>
    <div class="actions">
      <button data-copy="token" aria-describedby="tokmsg">复制配对令牌</button>
      <span class="hint" aria-live="polite" id="tokmsg"></span>
    </div>
  </div>
  <div class="card">
    <h2>手机端配对 JSON</h2>
    <pre tabindex="0" id="pair">%s</pre>
    <div class="actions">
      <button data-copy="pair" aria-describedby="msg">复制配对 JSON</button>
      <span class="hint" aria-live="polite" id="msg"></span>
    </div>
  </div>
</div>
<script>
%s
bindSolClipboard(document)
</script>
</body>
</html>`,
		html.EscapeString(host),
		solCSS,
		html.EscapeString(host),
		html.EscapeString(agentVersion),
		html.EscapeString(runtime.GOOS),
		html.EscapeString(runtime.GOARCH),
		html.EscapeString(formatBannerAddr(a.cfg, a.tlsFingerprint)),
		html.EscapeString(stopLabel),
		html.EscapeString(a.cfg.PermissionLevel),
		html.EscapeString(autostartLabel),
		usbRows.String(),
		html.EscapeString(a.cfg.Token),
		html.EscapeString(pairJSON),
		solClipboard,
	)
	_, _ = w.Write([]byte(page))
}
