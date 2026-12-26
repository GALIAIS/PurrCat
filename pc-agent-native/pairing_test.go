package main

import (
	"bytes"
	"encoding/json"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestPairingQRNeverEmbedsPermanentCredentials(t *testing.T) {
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, PairID: "sample-computer", Token: "test-credential", PermissionLevel: "operate"}
	a := newDesktopAgent(cfg, t.TempDir(), true, &fakeBackend{})
	state := a.buildConsoleStatePayload(false)
	old := renderQRSVG(buildPairingJSON(cfg, ""), "PurrCat 电脑配对二维码")
	if state["pairingQrSvg"] == old {
		t.Fatal("QR contains the reusable pairing JSON")
	}
}

func TestQrPairBoundSingleUse(t *testing.T) {
	cfg := &AgentConfig{Host: "192.168.2.8", TLS: true, Port: 29840, PairID: "test-pair", Token: "never-in-qr", RelaySecret: "private-relay", RelayURL: "https://example.invalid"}
	a := newDesktopAgent(cfg, t.TempDir(), true, &fakeBackend{})
	a.tlsFingerprint = strings.Repeat("E", 64)
	get := func() pairingCode { a.pairingView(); return a.pairing.code }
	code := get()
	raw, _ := json.Marshal(code)
	if code != get() || code.Fingerprint != a.tlsFingerprint || len(code.Ticket) != 64 ||
		strings.Contains(string(raw), cfg.Token) || strings.Contains(string(raw), cfg.RelaySecret) {
		t.Fatal("unstable or unsafe pairing payload")
	}
	try := func(c pairingCode, secure bool, origin string) bool {
		body, _ := json.Marshal(c)
		url := "https://192.168.2.8:29840/qr-pair"
		if !secure {
			url = "http://192.168.2.8:29840/qr-pair"
		}
		r := httptest.NewRequest("POST", url, bytes.NewReader(body))
		r.RemoteAddr = "192.168.2.21:41234"
		r.Header.Set("X-PurrCat-Pair", "1")
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		a.httpHandler().ServeHTTP(w, r)
		if w.Header().Get("Cache-Control") != "no-store" || strings.Contains(w.Body.String(), cfg.Token) != (w.Code == 200) {
			t.Error("invalid response")
		}
		return w.Code == 200
	}
	wrong := code
	wrong.PairID = "other"
	if try(code, false, "") || try(wrong, true, "") || try(code, true, "https://example.invalid") {
		t.Fatal("accepted wrong channel or identity")
	}
	a.pairing.expires = time.Now().Add(-time.Second)
	if try(code, true, "") {
		t.Fatal("accepted expired ticket")
	}
	fresh := get()
	if fresh == code || try(code, true, "") {
		t.Fatal("failed to rotate")
	}
	a.pairing.renew()
	if try(fresh, true, "") {
		t.Fatal("accepted prior ticket")
	}
	fresh = get()
	if _, err := a.toggleEmergencyStop(); err != nil {
		t.Fatal(err)
	}
	if try(fresh, true, "") {
		t.Fatal("accepted while paused")
	}
	if _, err := a.toggleEmergencyStop(); err != nil {
		t.Fatal(err)
	}
	if try(fresh, true, "") {
		t.Fatal("accepted pre-stop ticket")
	}
	fresh = get()
	result := make(chan bool, 8)
	for i := 0; i < 8; i++ {
		go func() { result <- try(fresh, true, "") }()
	}
	successes := 0
	for i := 0; i < 8; i++ {
		if <-result {
			successes++
		}
	}
	if successes != 1 || get().Ticket != "" {
		t.Fatal("redemption was not exclusive")
	}
}

func TestQrPairUSBRequiresLocalClient(t *testing.T) {
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, PairID: "usb", Token: "private"}
	a := newDesktopAgent(cfg, t.TempDir(), true, &fakeBackend{})
	a.pairingView()
	data, _ := json.Marshal(a.pairing.code)
	for _, remote := range []string{"192.168.2.15:1234", "127.0.0.1:1234"} {
		r := httptest.NewRequest("POST", "http://127.0.0.1:29840/qr-pair", bytes.NewReader(data))
		r.Header.Set("X-PurrCat-Pair", "1")
		r.RemoteAddr = remote
		w := httptest.NewRecorder()
		a.httpHandler().ServeHTTP(w, r)
		if (w.Code == 200) != isLoopbackRemoteAddr(remote) {
			t.Fatal("USB pairing source check failed")
		}
	}
	a.pairing.renew()
	cfg.DisableUsbAutoPair = true
	if svg, _, _, _ := a.pairingView(); svg != "" {
		t.Fatal("USB auto-pair disabled")
	}
}
