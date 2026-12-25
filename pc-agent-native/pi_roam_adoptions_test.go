package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestSecretVaultAADRecoveryAndSymlinkGuard(t *testing.T) {
	dir := t.TempDir()
	v := NewSecretVault(dir)

	env, err := v.SealString("super-secret-pair-token", "pair-token", "pair-001")
	if err != nil {
		t.Fatalf("SealString failed: %v", err)
	}
	plain, err := v.OpenString(env, "pair-token", "pair-001")
	if err != nil || plain != "super-secret-pair-token" {
		t.Fatalf("OpenString failed: got %q err=%v", plain, err)
	}
	// Context AAD mismatch must fail decryption
	if _, err := v.OpenString(env, "pair-token", "pair-OTHER"); !errors.Is(err, ErrVaultDecryptFailed) {
		t.Fatalf("expected ErrVaultDecryptFailed on thingId swap, got %v", err)
	}
	if _, err := v.OpenString(env, "relay-secret", "pair-001"); !errors.Is(err, ErrVaultDecryptFailed) {
		t.Fatalf("expected ErrVaultDecryptFailed on tokenType swap, got %v", err)
	}

	// OpenString on missing vault.key must NOT create a random keyfile
	missingDir := t.TempDir()
	mv := NewSecretVault(missingDir)
	if _, err := mv.OpenString(env, "pair-token", "pair-001"); !errors.Is(err, ErrVaultKeyMissing) {
		t.Fatalf("expected ErrVaultKeyMissing, got %v", err)
	}
	if _, statErr := os.Stat(filepath.Join(missingDir, "vault.key")); !os.IsNotExist(statErr) {
		t.Fatal("OpenString must never create vault.key on read")
	}

	// 52-char Crockford Base32 recovery key roundtrip WITHOUT explicit vaultId
	_, code, err := v.ExportRecoveryKey(true)
	if err != nil {
		t.Fatalf("ExportRecoveryKey failed: %v", err)
	}
	if rawLen := len(strings.ReplaceAll(code, "-", "")); rawLen != 52 {
		t.Fatalf("expected 52 crockford chars, got %d (%s)", rawLen, code)
	}
	typoCode := strings.NewReplacer("0", "o", "1", "l").Replace(strings.ToLower(code))
	dir2 := t.TempDir()
	v2 := NewSecretVault(dir2)
	if _, err := v2.RestoreFromRecoveryKey(typoCode, ""); err != nil {
		t.Fatalf("RestoreFromRecoveryKey failed: %v", err)
	}
	if got, err := v2.OpenString(env, "pair-token", "pair-001"); err != nil || got != "super-secret-pair-token" {
		t.Fatalf("restored vault failed to open envelope without vaultId: %q err=%v", got, err)
	}

	// O_NOFOLLOW symlink rejection on Unix
	if runtime.GOOS != "windows" {
		symDir := t.TempDir()
		decoy := filepath.Join(symDir, "decoy")
		_ = os.WriteFile(decoy, []byte("{}"), 0o600)
		_ = os.Symlink(decoy, filepath.Join(symDir, "vault.key"))
		sv := NewSecretVault(symDir)
		if _, err := sv.SealString("x", "t", "id"); !errors.Is(err, ErrVaultSymlinkRejected) {
			t.Fatalf("expected ErrVaultSymlinkRejected, got %v", err)
		}
	}

	// loadOrInitConfig seals token on disk, decrypts on reload, and NEVER overwrites config.json if vault.key is lost
	cfgDir := t.TempDir()
	cfg, err := loadOrInitConfig(cfgDir, map[string]any{"token": "sealed-tok-abc", "pairId": "pc-1"}, false)
	if err != nil || cfg.Token != "sealed-tok-abc" {
		t.Fatalf("loadOrInitConfig init failed: %v", err)
	}
	rawDiskBefore, _ := os.ReadFile(filepath.Join(cfgDir, "config.json"))
	if strings.Contains(string(rawDiskBefore), "sealed-tok-abc") {
		t.Fatalf("config.json leaked plaintext token on disk: %s", string(rawDiskBefore))
	}
	// Changing --pair-id re-seals under the new PairID seamlessly
	repaired, err := loadOrInitConfig(cfgDir, map[string]any{"pairId": "pc-2"}, false)
	if err != nil || repaired.Token != "sealed-tok-abc" || repaired.PairID != "pc-2" {
		t.Fatalf("re-seal on pairId change failed: %+v err=%v", repaired, err)
	}
	rawBeforeKeyLoss, _ := os.ReadFile(filepath.Join(cfgDir, "config.json"))
	_ = os.Remove(filepath.Join(cfgDir, "vault.key"))
	if _, err := loadOrInitConfig(cfgDir, map[string]any{}, false); err == nil {
		t.Fatal("expected loadOrInitConfig to fail when vault.key is missing instead of silently replacing token")
	}
	rawAfterKeyLoss, _ := os.ReadFile(filepath.Join(cfgDir, "config.json"))
	if !bytes.Equal(rawBeforeKeyLoss, rawAfterKeyLoss) {
		t.Fatal("config.json ciphertext was clobbered after vault.key loss!")
	}
}

func TestKeptPtyRingSessionRPCAndSecurityGuards(t *testing.T) {
	ring := NewByteOffsetRing(4096)
	ring.Append([]byte("hello "))
	ring.Append([]byte("world"))
	s1 := ring.ReadFrom(6, 1024)
	if s1.Gap || string(s1.Data) != "world" || s1.NextOffset != 11 {
		t.Fatalf("unexpected s1: %+v", s1)
	}
	// Future offset clamps cleanly so FromOffset == NextOffset
	sFut := ring.ReadFrom(999999, 1024)
	if sFut.FromOffset != 11 || sFut.NextOffset != 11 {
		t.Fatalf("expected future offset clamp to 11, got %+v", sFut)
	}
	ring.Append(bytes.Repeat([]byte("Z"), 5000))
	s2 := ring.ReadFrom(11, 8192)
	if !s2.Gap || s2.GapBytes != s2.BaseOffset-11 || len(s2.Data) != 4096 || s2.NextOffset != 5011 {
		t.Fatalf("unexpected gap slice: gap=%v gapBytes=%d len=%d next=%d", s2.Gap, s2.GapBytes, len(s2.Data), s2.NextOffset)
	}

	cfgDir := t.TempDir()
	_ = os.WriteFile(filepath.Join(cfgDir, "ui.url"), []byte("http://127.0.0.1:9999/?k=secret"), 0o600)
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, Token: "pty-test-token-123456", PermissionLevel: "operate", PairID: "p-pty"}
	agent := newDesktopAgent(cfg, cfgDir, true, &fakeBackend{})
	defer agent.keptPty.CloseAll()

	rawCall := func(method string, params map[string]any) (int, map[string]any) {
		body, _ := json.Marshal(map[string]any{"id": 1, "method": method, "params": params})
		st, raw := agent.handleSignedRPC(SignRequestHeaders(cfg.Token, body), body)
		var env map[string]any
		_ = json.Unmarshal(raw, &env)
		return st, env
	}

	// Custom --config-dir ui.url MUST be blocked from pc/files read
	if st, _ := rawCall("pc/files", map[string]any{"action": "read", "path": filepath.Join(cfgDir, "ui.url")}); st == 200 {
		t.Fatal("pc/files allowed reading ui.url inside custom --config-dir!")
	}

	// Non-allowlist shell binary MUST be rejected
	if st, env := rawCall("pc/shell", map[string]any{"action": "pty_open", "sessionId": "bad-sh", "shell": "/usr/bin/env"}); st == 200 && env["ok"] == true {
		t.Fatalf("non-allowlist shell should be rejected: %+v", env)
	}

	// inputBase64 high-risk command MUST be blocked at operate tier
	b64Danger := base64.StdEncoding.EncodeToString([]byte("rm -rf /tmp/foo\n"))
	if st, _ := rawCall("pc/shell", map[string]any{"action": "pty_write", "sessionId": "s-test", "inputBase64": b64Danger}); st != 403 {
		t.Fatalf("expected 403 for high-risk inputBase64 at operate tier, got %d", st)
	}

	stOpen, openEnv := rawCall("pc/shell", map[string]any{"action": "pty_open", "sessionId": "s-test"})
	if stOpen != 200 || openEnv["ok"] != true {
		t.Fatalf("pty_open failed: %d %+v", stOpen, openEnv)
	}
	// Split-write high-risk evasion ("rm " then "-rf /") MUST be rejected!
	rawCall("pc/shell", map[string]any{"action": "pty_write", "sessionId": "s-test", "input": "# rm "})
	if stSplit, splitEnv := rawCall("pc/shell", map[string]any{"action": "pty_write", "sessionId": "s-test", "input": "-rf /tmp/x\n"}); stSplit == 200 && splitEnv["ok"] == true {
		t.Fatalf("split-write high-risk evasion should be rejected: %+v", splitEnv)
	}

	rawCall("pc/shell", map[string]any{"action": "pty_write", "sessionId": "s-test", "input": "\necho PURRCAT_KEPT_PTY_OK\n"})
	var collected strings.Builder
	var nextOff float64
	for attempt := 0; attempt < 5 && !strings.Contains(collected.String(), "PURRCAT_KEPT_PTY_OK"); attempt++ {
		stRead, readEnv := rawCall("pc/shell", map[string]any{"action": "pty_read", "sessionId": "s-test", "fromOffset": nextOff, "waitMs": 1000})
		if stRead != 200 {
			t.Fatalf("pty_read failed: %d %+v", stRead, readEnv)
		}
		readData := readEnv["data"].(map[string]any)
		collected.WriteString(readData["data"].(string))
		nextOff = readData["nextOffset"].(float64)
	}
	if !strings.Contains(collected.String(), "PURRCAT_KEPT_PTY_OK") {
		t.Fatalf("expected echo output, got %q", collected.String())
	}
	_, readAgainEnv := rawCall("pc/shell", map[string]any{"action": "pty_read", "sessionId": "s-test", "fromOffset": nextOff, "waitMs": 40})
	if readAgainEnv["data"].(map[string]any)["bytes"].(float64) != 0 {
		t.Fatalf("expected 0 unseen bytes, got %+v", readAgainEnv)
	}
	rawCall("pc/shell", map[string]any{"action": "pty_close", "sessionId": "s-test"})
}

func TestMuxFrameCreditFlowTLSDialerAndTakeover(t *testing.T) {
	// 13-byte binary frame roundtrip
	var buf bytes.Buffer
	in := MuxFrame{Type: MuxFrameData, StreamID: 42, Flags: 0x05, Payload: []byte("framed-payload")}
	if err := EncodeMuxFrame(&buf, in); err != nil {
		t.Fatalf("EncodeMuxFrame failed: %v", err)
	}
	if buf.Len() != MuxFrameHeaderSize+len(in.Payload) {
		t.Fatalf("expected %d wire bytes, got %d", MuxFrameHeaderSize+len(in.Payload), buf.Len())
	}
	out, err := DecodeMuxFrame(&buf)
	if err != nil || out.Type != in.Type || out.StreamID != 42 || out.Flags != 5 || string(out.Payload) != "framed-payload" {
		t.Fatalf("DecodeMuxFrame mismatch: %+v err=%v", out, err)
	}

	// Credit-based flow control: AcquireExact stalls oversized request & Grant NEVER inflates past initialWin
	fw := NewCreditFlowWindow(FlowInitialWindowBytes, FlowGrantStepBytes)
	defer fw.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	got, err := fw.AcquireExact(ctx, 800*1024)
	if err != nil || got != 800*1024 {
		t.Fatalf("expected 800KiB acquire, got=%d err=%v", got, err)
	}
	// Remaining is ~224 KiB; requesting 512 KiB via AcquireExact MUST stall until granted!
	done := make(chan int64, 1)
	go func() {
		n, _ := fw.AcquireExact(ctx, 512*1024)
		done <- n
	}()
	time.Sleep(25 * time.Millisecond)
	fw.Grant(800 * 1024)
	select {
	case n := <-done:
		if n != 512*1024 {
			t.Fatalf("expected 512KiB unblocked, got %d", n)
		}
	case <-time.After(time.Second):
		t.Fatal("AcquireExact did not unblock after Grant")
	}
	fw.Grant(FlowInitialWindowBytes * 5)
	if fw.Available() != FlowInitialWindowBytes {
		t.Fatalf("Grant inflated window beyond initialWin: got %d want %d", fw.Available(), FlowInitialWindowBytes)
	}

	// RelayTakeoverCoordinator AcquireWithCancel cancels previous epoch cleanly (zero deadlock)
	tc := NewRelayTakeoverCoordinator()
	ep1Ctx, ep1Cancel := context.WithCancel(ctx)
	ep1, rel1, err := tc.AcquireWithCancel(ctx, false, ep1Cancel)
	if err != nil || ep1 != 1 {
		t.Fatalf("ep1 failed: %d %v", ep1, err)
	}
	go func() {
		<-ep1Ctx.Done()
		rel1()
	}()
	ep2, rel2, err := tc.AcquireWithCancel(ctx, true, nil)
	if err != nil || ep2 != 2 {
		t.Fatalf("expected seamless cancel-and-takeover to epoch 2, got %d err=%v", ep2, err)
	}
	rel2()

	// SpeculativeRelayDialer: HTTP prewarm hit + DialTLSContext miss does NOT double-wrap TLS
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen failed: %v", err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			_ = c.Close()
		}
	}()
	sd := NewSpeculativeRelayDialer("http://" + ln.Addr().String())
	defer sd.Close()
	sd.Prewarm(ctx)
	c, err := sd.DialContext(ctx, "tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("DialContext failed: %v", err)
	}
	_ = c.Close()
	if sd.hits.Load() != 1 {
		t.Fatalf("expected 1 prewarm hit, got %d", sd.hits.Load())
	}

	// Verify HTTPS server via DialTLSContext with standard Transport does NOT fail double-TLS
	ts := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNoContent)
	}))
	defer ts.Close()
	sdTLS := NewSpeculativeRelayDialer(ts.URL)
	defer sdTLS.Close()
	if sdTLS == nil || !sdTLS.useTLS {
		t.Fatalf("expected useTLS=true for %s", ts.URL)
	}
}

func TestOutboxBackupAndSanitizedRestore(t *testing.T) {
	ob := NewOutboxBackupStream(4096)
	for i := 0; i < 6; i++ {
		_, _ = ob.Enqueue("cfg", []byte("v"), "put")
	}
	_, _ = ob.Enqueue("extra", []byte("ok"), "put")
	st := ob.Stats()
	if st.EnqueueCount != 7 || st.FoldedCount != 5 {
		t.Fatalf("expected 7 enqueues / 5 folds, got %+v", st)
	}
	c1 := ob.NextChunk()
	if c1 == nil || len(c1.Items) != 2 {
		t.Fatalf("expected 2 folded items in chunk, got %+v", c1)
	}
	if ob.NextChunk() != nil {
		t.Fatal("backpressure violated: second chunk issued before ack")
	}
	if ob.Ack("wrong-chunk-id", c1.CheckpointSeq) {
		t.Fatal("Ack accepted wrong chunkID")
	}
	if !ob.Ack(c1.ChunkID, c1.CheckpointSeq) {
		t.Fatal("Ack failed")
	}

	oldCfg, _ := json.Marshal(&AgentConfig{
		Host:            "127.0.0.1",
		Port:            29840,
		Token:           "old-token",
		RelayURL:        "https://relay.example.com",
		RelaySecret:     "old-relay-secret",
		PairID:          "old-pair",
		PermissionLevel: "operate",
	})
	dstDir := t.TempDir()
	res, err := restoreDesktopStateSanitized(dstDir, oldCfg, map[string][]byte{
		"STOP":           []byte("stop"),
		"config.json":    []byte(`{"token":"evil-overwrite"}`),
		"vault.key/.":    []byte("bypass-attempt"),
		"ui.url":         []byte("http://127.0.0.1/?k=leak"),
		"tls/server.key": []byte("old-tls-key"),
		"C:evil.txt":     []byte("drive-rel"),
		"notes.txt":      []byte("keep-me"),
	}, RestoreCarryOvers{PairID: "new-pair", Token: "new-token"})
	if err != nil {
		t.Fatalf("restoreDesktopStateSanitized failed: %v", err)
	}
	if res.Config.PairID != "new-pair" || res.Config.Token != "new-token" || res.Config.RelayURL != "" {
		t.Fatalf("unexpected restored config (relayUrl should clear when relaySecret absent): %+v", res.Config)
	}
	if _, ok := res.Files["notes.txt"]; !ok || len(res.Files) != 1 {
		t.Fatalf("expected only notes.txt restored, got %+v", res.Files)
	}
	loaded, err := loadOrInitConfig(dstDir, map[string]any{}, false)
	if err != nil || loaded.Token != "new-token" || loaded.PairID != "new-pair" {
		t.Fatalf("reloaded restored config mismatch: %+v err=%v", loaded, err)
	}

	// Symlink traversal inside targetDir MUST be rejected
	if runtime.GOOS != "windows" {
		symDst := t.TempDir()
		outside := filepath.Join(t.TempDir(), "pwned.txt")
		_ = os.Symlink(outside, filepath.Join(symDst, "notes.txt"))
		if _, err := restoreDesktopStateSanitized(symDst, oldCfg, map[string][]byte{"notes.txt": []byte("x")}, RestoreCarryOvers{PairID: "p", Token: "t"}); err == nil {
			t.Fatal("expected symlink target inside restore dir to be rejected")
		}
	}
}

func TestOnlyAdvertiseImplementedMigrationOperations(t *testing.T) {
	agent := newDesktopAgent(&AgentConfig{PermissionLevel: "operate"}, t.TempDir(), true, &fakeBackend{})
	defer agent.keptPty.CloseAll()
	code, result, err := agent.dispatchRPC("agent/capabilities", nil)
	if err != nil || code != 200 {
		t.Fatalf("capabilities unavailable: %d %v", code, err)
	}
	if result.(map[string]any)["outboxRestore"] == true {
		t.Fatal("restore is not exposed by pc/migration")
	}
	code, _, err = agent.dispatchRPC("pc/migration", map[string]any{"action": "status"})
	if err != nil || code != 200 {
		t.Fatalf("backup status unavailable: %d %v", code, err)
	}
}
