package main

import (
	"crypto/subtle"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"net"
	"net/http"
	"os"
	"strconv"
	"sync"
	"time"
)

type pairingAddress struct {
	Address     string `json:"address"`
	Port        int    `json:"port"`
	Fingerprint string `json:"tlsFingerprint"`
}

type pairingCode struct {
	pairingAddress
	Kind   string `json:"kind"`
	PairID string `json:"pairId"`
	Name   string `json:"name"`
	Ticket string `json:"ticket"`
}

type desktopPairing struct {
	sync.Mutex
	code     pairingCode
	expires  time.Time
	redeemed bool
	wifi     *http.Server
	endpoint pairingAddress
}

func (p *desktopPairing) renew() {
	p.Lock()
	defer p.Unlock()
	p.code = pairingCode{}
	p.redeemed = false
}

func privateNetworkIP() string {
	for _, n := range collectNetworks() {
		if net.ParseIP(n.Address).IsPrivate() {
			return n.Address
		}
	}
	return ""
}

func (a *DesktopAgent) pairingAddress(cfg AgentConfig) pairingAddress {
	if a.pairing.wifi != nil {
		return a.pairing.endpoint
	}
	ip := cfg.Host
	if cfg.TLS && a.tlsFingerprint != "" {
		if ip == "0.0.0.0" || ip == "::" {
			ip = privateNetworkIP()
		}
		if net.ParseIP(ip).IsPrivate() && net.ParseIP(ip).To4() != nil {
			return pairingAddress{ip, cfg.Port, a.tlsFingerprint}
		}
	}
	// The non-TLS case is restricted to local adb reverse, exactly like /usb-pair-token.
	if !cfg.DisableUsbAutoPair && (cfg.Host == "127.0.0.1" || cfg.Host == "localhost" || cfg.Host == "0.0.0.0") {
		return pairingAddress{"127.0.0.1", cfg.Port, a.tlsFingerprint}
	}
	return pairingAddress{}
}

// A single in-memory ticket per agent. Console polling must not invalidate a scan in progress.
func (a *DesktopAgent) pairingView() (svg, caption, wifiAction string, wifiEnabled bool) {
	p := &a.pairing
	p.Lock()
	defer p.Unlock()
	cfg := a.configSnapshot()
	ep := a.pairingAddress(cfg)
	if p.wifi != nil {
		wifiEnabled = true
		wifiAction = "关闭本次 Wi-Fi 连接"
	} else if ep.Address == "" || ep.Address == "127.0.0.1" {
		wifiAction = "开启本次 Wi-Fi 扫码"
	}
	if a.stopFileExists() {
		p.code = pairingCode{}
		return "", "急停中，已停止配对", wifiAction, wifiEnabled
	}
	if ep.Address == "" {
		return "", "请开启 Wi-Fi 扫码，或使用手动配对", wifiAction, wifiEnabled
	}
	if p.redeemed {
		return "", "二维码已使用。配对其他手机请点换码", wifiAction, wifiEnabled
	}
	if time.Now().After(p.expires) || p.code.pairingAddress != ep || p.code.PairID != cfg.PairID {
		name, _ := os.Hostname()
		if runes := []rune(name); len(runes) > 36 {
			name = string(runes[:36])
		}
		p.code = pairingCode{ep, "purrcat-pair-v1", cfg.PairID, name, randomHex(32)}
		p.expires = time.Now().Add(2 * time.Minute)
	}
	raw, _ := json.Marshal(p.code)
	svg = renderQRSVG(string(raw), "PurrCat 电脑配对二维码")
	if svg == "" {
		return "", "配对信息过长，请手动配对", wifiAction, wifiEnabled
	}
	mode := "Wi-Fi 加密连接 · " + ep.Address
	if ep.Address == "127.0.0.1" {
		mode = "USB 直连 · 请插入数据线"
	}
	return svg, mode + " · 一次有效，2 分钟自动换码", wifiAction, wifiEnabled
}

func (a *DesktopAgent) handleQrPair(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("Content-Type", "application/json")
	deny := func() { w.WriteHeader(http.StatusForbidden) }
	if r.Method != http.MethodPost || r.Header.Get("X-PurrCat-Pair") != "1" || hasBlockedUsbPairHeaders(r.Header) {
		deny()
		return
	}
	var req struct {
		PairID string `json:"pairId"`
		Ticket string `json:"ticket"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048)).Decode(&req); err != nil {
		deny()
		return
	}
	p := &a.pairing
	p.Lock()
	cfg := a.configSnapshot()
	ep := a.pairingAddress(cfg)
	peer, _, _ := net.SplitHostPort(r.RemoteAddr)
	local := ep.Address == "127.0.0.1"
	valid := r.Host == net.JoinHostPort(ep.Address, strconv.Itoa(ep.Port)) &&
		((local && !cfg.DisableUsbAutoPair && isLoopbackRemoteAddr(r.RemoteAddr)) ||
			(!local && r.TLS != nil && ep.Fingerprint != "" && net.ParseIP(peer).IsPrivate())) &&
		(ep.Fingerprint == "") == (r.TLS == nil) &&
		!p.redeemed && !a.stopFileExists() && time.Now().Before(p.expires) &&
		ep == p.code.pairingAddress && cfg.PairID != "" && cfg.PairID == p.code.PairID && req.PairID == cfg.PairID &&
		len(req.Ticket) == 64 && subtle.ConstantTimeCompare([]byte(req.Ticket), []byte(p.code.Ticket)) == 1
	if valid {
		p.code = pairingCode{}
		p.redeemed = true
	}
	p.Unlock()
	if !valid {
		deny()
		return
	}
	go a.logAudit(map[string]any{"method": "qr/pair", "ok": true})
	_ = json.NewEncoder(w).Encode(map[string]any{"ok": true, "pairId": cfg.PairID, "token": cfg.Token})
}

// USB-only installations stay local until the user enables Wi-Fi in the local console.
// Only the native signed RPC endpoints and one-time exchange are exposed on a private IPv4 interface.
func (a *DesktopAgent) setPairWifi(enable bool) error {
	p := &a.pairing
	p.Lock()
	defer p.Unlock()
	if (p.wifi != nil) == enable {
		return nil
	}
	if !enable {
		_ = p.wifi.Close()
		p.wifi = nil
	} else {
		if a.stopFileExists() {
			return fmt.Errorf("急停中，无法开启连接")
		}
		ep := a.pairingAddress(a.configSnapshot())
		if ep.Address != "" && ep.Address != "127.0.0.1" {
			return fmt.Errorf("加密局域网连接已开启")
		}
		ip := privateNetworkIP()
		if ip == "" {
			return fmt.Errorf("未找到局域网地址，请检查 Wi-Fi 或网线")
		}
		cert, key, _, err := ensureSelfSignedTLS(a.cfgDir)
		if err != nil {
			return fmt.Errorf("无法创建本机证书")
		}
		conf, fp, err := loadTLSConfig(cert, key)
		if err != nil {
			return fmt.Errorf("无法加载本机证书")
		}
		ln, err := net.Listen("tcp4", net.JoinHostPort(ip, "29842"))
		if err != nil {
			ln, err = net.Listen("tcp4", net.JoinHostPort(ip, "0"))
		}
		if err != nil {
			return fmt.Errorf("无法在局域网启动加密连接")
		}
		rpc := a.httpHandler()
		handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			peer, _, _ := net.SplitHostPort(r.RemoteAddr)
			if !net.ParseIP(peer).IsPrivate() || (r.URL.Path != "/qr-pair" && r.URL.Path != "/rpc" && r.URL.Path != "/stream") {
				http.NotFound(w, r)
				return
			}
			rpc.ServeHTTP(w, r)
		})
		srv := &http.Server{Handler: handler, ReadHeaderTimeout: 8 * time.Second, IdleTimeout: 60 * time.Second}
		p.endpoint = pairingAddress{ip, ln.Addr().(*net.TCPAddr).Port, fp}
		p.wifi = srv
		go func() {
			_ = srv.Serve(tls.NewListener(ln, conf))
			p.Lock()
			defer p.Unlock()
			if p.wifi == srv {
				p.wifi = nil
				p.code = pairingCode{}
			}
		}()
	}
	p.code = pairingCode{}
	p.redeemed = false
	return nil
}
