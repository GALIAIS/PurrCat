//go:build linux

package main

import (
	"os"
	"path/filepath"
	"testing"
	"time"
)

func surfaceHelper(t *testing.T, dir, name, body string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, name), []byte("#!/bin/sh\n"+body+"\n"), 0700); err != nil {
		t.Fatal(err)
	}
}

func TestTrayRequiresDisplayAndReadySignal(t *testing.T) {
	bin := t.TempDir()
	t.Setenv("PATH", bin)
	t.Setenv("DISPLAY", "")
	t.Setenv("WAYLAND_DISPLAY", "")
	quit := make(chan struct{}, 1)
	start := func() *TrayController {
		return startSystemTray(nil, true, func() { quit <- struct{}{} })
	}
	surfaceHelper(t, bin, "python3", "echo ready; exec /bin/sleep 10")
	if tray := start(); tray != nil {
		tray.Stop()
		t.Fatal("headless session displayed tray")
	}
	t.Setenv("DISPLAY", ":19")
	surfaceHelper(t, bin, "python3", "echo quit; exit 1")
	if tray := start(); tray != nil || len(quit) != 0 {
		t.Fatal("accepted an event from an unavailable menu")
	}
	surfaceHelper(t, bin, "python3", "echo ready; echo ready; exec /bin/sleep 10")
	tray := start()
	if !tray.Active() {
		t.Fatal("lost ready signal")
	}
	tray.Stop()
	tray.Stop()
	if tray.Active() || len(quit) != 0 {
		t.Fatal("helper exit must only remove the menu")
	}
	surfaceHelper(t, bin, "python3", "echo ready; echo quit; exec /bin/sleep 10")
	tray = start()
	defer tray.Stop()
	select {
	case <-quit:
	case <-time.After(3 * time.Second):
		t.Fatal("missing explicit quit")
	}
}

func TestClipboardCommandMustSucceed(t *testing.T) {
	bin := t.TempDir()
	t.Setenv("PATH", bin)
	b := &linuxBackend{}
	write := func() (map[string]any, error) {
		return b.ClipboardAction(map[string]any{"action": "set", "text": "测试🐈"})
	}
	if result, err := write(); err == nil || result != nil {
		t.Fatal("missing clipboard reported success")
	}
	for _, cmd := range []string{"xclip", "wl-copy"} {
		display := ""
		if cmd == "wl-copy" {
			display = "wayland-test"
		}
		t.Setenv("WAYLAND_DISPLAY", display)
		surfaceHelper(t, bin, cmd, "exit 7")
		if result, err := write(); err == nil || result != nil {
			t.Fatalf("%s failure reported success", cmd)
		}
		surfaceHelper(t, bin, cmd, "test \"$(/bin/cat)\" = '测试🐈'")
		if result, err := write(); err != nil || result["ok"] != true || result["length"] != 3 {
			t.Fatalf("%s write failed: %v %v", cmd, err, result)
		}
	}
}
