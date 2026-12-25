package main

import (
	"bytes"
	"encoding/json"
	"image"
	"image/color"
	"net/http"
	"strings"
	"testing"
)

type fineFakeBackend struct {
	fakeBackend
	curX, curY int
	activeWin  string
	monitors   []MonitorInfo
	lastMouse  map[string]any
	lastKey    map[string]any
}

func (f *fineFakeBackend) CursorPos() (int, int, bool) { return f.curX, f.curY, true }
func (f *fineFakeBackend) ActiveWindowTitle() string   { return f.activeWin }
func (f *fineFakeBackend) Monitors() []MonitorInfo     { return f.monitors }
func (f *fineFakeBackend) DesktopSecurity() (map[string]any, error) {
	return map[string]any{"ok": true, "appName": f.activeWin, "secureInput": false}, nil
}

func (f *fineFakeBackend) CaptureScreen(params map[string]any) (*ScreenCaptureResult, error) {
	monIdx := paramInt(params, "monitor", 0)
	col := color.RGBA{R: 40, G: 120, B: 200, A: 255}
	if monIdx == 1 {
		col = color.RGBA{R: 200, G: 90, B: 40, A: 255}
	}
	img := image.NewRGBA(image.Rect(0, 0, 640, 360))
	for y := 0; y < 360; y++ {
		for x := 0; x < 640; x++ {
			img.Set(x, y, col)
		}
	}
	jpg, err := encodeJPEG(img, 75)
	if err != nil {
		return nil, err
	}
	ox, oy := 0, 0
	if monIdx >= 0 && monIdx < len(f.monitors) {
		ox, oy = f.monitors[monIdx].X, f.monitors[monIdx].Y
	}
	return &ScreenCaptureResult{
		JPEG: jpg, Width: 640, Height: 360,
		ScreenWidth: 1920, ScreenHeight: 1080,
		OriginX: ox, OriginY: oy, Monitors: f.monitors,
	}, nil
}

func (f *fineFakeBackend) MouseAction(params map[string]any) (map[string]any, error) {
	f.lastMouse = params
	act := paramStr(params, "action", "click")
	if act == "cursor_pos" {
		return map[string]any{"ok": true, "action": act, "x": f.curX, "y": f.curY, "monitors": f.monitors}, nil
	}
	return map[string]any{"ok": true, "action": act, "x": paramInt(params, "x", f.curX), "y": paramInt(params, "y", f.curY)}, nil
}

func (f *fineFakeBackend) KeyboardAction(params map[string]any) (map[string]any, error) {
	f.lastKey = params
	return map[string]any{"ok": true, "action": paramStr(params, "action", "type")}, nil
}

func (f *fineFakeBackend) UITree(params map[string]any) (map[string]any, error) {
	return map[string]any{
		"ok": true,
		"nodes": []UINode{
			{ID: "0", Name: "", ControlType: "Pane", X: 0, Y: 0, Width: 0, Height: 0},
			{ID: "1", Name: "", ControlType: "Group", X: 0, Y: 0, Width: 800, Height: 600},
			{ID: "2", Name: "保存设置", ControlType: "Button", X: 100, Y: 100, Width: 160, Height: 48, CX: 180, CY: 124},
			{ID: "3", Name: "保存设置", ControlType: "Text", X: 102, Y: 102, Width: 156, Height: 44, CX: 180, CY: 124},
			{ID: "4", Name: "开启同步", ControlType: "Text", X: 40, Y: 220, Width: 160, Height: 32, CX: 120, CY: 236},
			{ID: "5", Name: "", ControlType: "CheckBox", X: 220, Y: 220, Width: 32, Height: 32, CX: 236, CY: 236},
			{ID: "6", Name: "分隔", ControlType: "Text", X: 40, Y: 300, Width: 80, Height: 24, CX: 80, CY: 312},
			{ID: "7", Name: "分隔", ControlType: "Text", X: 40, Y: 330, Width: 80, Height: 24, CX: 80, CY: 342},
			{ID: "8", Name: "https://example.com/very/long/nested/path/with/many/segments?secret=1234567890", ControlType: "Text", X: 40, Y: 400, Width: 500, Height: 24, CX: 290, CY: 412},
		},
	}, nil
}

func TestDesktopUIPrunerAndDiff(t *testing.T) {
	fb := &fineFakeBackend{activeWin: "Settings"}
	res, err := fb.UITree(nil)
	if err != nil {
		t.Fatal(err)
	}
	nodes := extractUINodesFromMap(res)
	pruned := PruneUINodes(nodes, "Chrome - Incognito", 80)
	if pruned.PrunedCount <= 0 {
		t.Fatalf("expected nodes to be pruned, got raw=%d kept=%d", pruned.RawCount, pruned.KeptCount)
	}
	if !pruned.PrivateContextDetected {
		t.Fatalf("expected incognito window to be flagged as private context")
	}
	foundCheckbox := false
	for _, n := range pruned.Nodes {
		if n.ControlType == "CheckBox" && strings.Contains(n.Name, "开启同步") {
			foundCheckbox = true
		}
		if strings.Contains(n.Name, "secret=123456") {
			t.Fatalf("expected long URL to be shortened, got %q", n.Name)
		}
	}
	if !foundCheckbox {
		t.Fatalf("expected unlabeled CheckBox to inherit adjacent static label, nodes=%+v", pruned.Nodes)
	}
	diffStore := NewDesktopUITreeDiffStore()
	first := diffStore.Compute("Settings", pruned.Outline, false)
	if first["mode"] != "full" {
		t.Fatalf("expected first diff mode=full, got %v", first["mode"])
	}
	second := diffStore.Compute("Settings", pruned.Outline, false)
	if second["mode"] != "diff" || second["changed"] != false {
		t.Fatalf("expected unchanged diff, got %+v", second)
	}
}

func TestDesktopInputGuardAndMultiScreenPeekRPC(t *testing.T) {
	fb := &fineFakeBackend{
		curX: 200, curY: 200, activeWin: "Notepad",
		monitors: []MonitorInfo{
			{Index: 0, Name: "HDMI-1", Primary: true, X: 0, Y: 0, Width: 1920, Height: 1080},
			{Index: 1, Name: "DP-1", Primary: false, X: 1920, Y: 0, Width: 1920, Height: 1080},
		},
	}
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, Token: "fine-control-token-123456", PermissionLevel: "operate", PairID: "p1"}
	agent := newDesktopAgent(cfg, t.TempDir(), true, fb)

	call := func(method string, params map[string]any) (int, map[string]any) {
		body, _ := json.Marshal(map[string]any{"id": "1", "method": method, "params": params})
		st, raw := agent.handleSignedRPC(SignRequestHeaders(cfg.Token, body), body)
		var env map[string]any
		_ = json.Unmarshal(raw, &env)
		return st, env
	}

	// 1. Multi-screen peek screenshot returns peekTiles + observationRevision
	st, env := call("pc/screenshot", map[string]any{"monitor": 0, "includePeek": true})
	if st != http.StatusOK {
		t.Fatalf("screenshot failed: %d %+v", st, env)
	}
	data := env["data"].(map[string]any)
	tiles, ok := data["peekTiles"].([]any)
	if !ok || len(tiles) != 1 {
		t.Fatalf("expected 1 peek tile for 2 monitors, got %+v", data["peekTiles"])
	}
	obsRev := int64(data["observationRevision"].(float64))
	if obsRev <= 0 {
		t.Fatalf("expected positive observationRevision, got %d", obsRev)
	}
	// Verify tile hit testing
	tileMap := tiles[0].(map[string]any)
	pt := PeekTile{
		MonitorIndex: paramInt(tileMap, "monitorIndex", -1),
		X:            paramInt(tileMap, "x", 0),
		Y:            paramInt(tileMap, "y", 0),
		Width:        paramInt(tileMap, "width", 0),
		Height:       paramInt(tileMap, "height", 0),
	}
	if hitMon, hit := FindPeekTile([]PeekTile{pt}, pt.X+pt.Width/2, pt.Y+pt.Height/2); !hit || hitMon != 1 {
		t.Fatalf("expected PeekTile hit for monitor 1, got hit=%v mon=%d", hit, hitMon)
	}

	// 2. Simulate physical user moving cursor after observation -> checkUserInterruption returns NACK!
	fb.curX = 640
	fb.curY = 520
	st, env = call("pc/mouse", map[string]any{"action": "click", "x": 100, "y": 100, "expectedObservationRevision": obsRev, "checkUserInterruption": true})
	if st != http.StatusOK {
		t.Fatalf("expected 200 NACK payload, got %d %+v", st, env)
	}
	mData := env["data"].(map[string]any)
	if mData["nacked"] != true || mData["code"] != "user_input_interruption" {
		t.Fatalf("expected user_input_interruption NACK, got %+v", mData)
	}

	// 3. Re-ack via pc/input_guard -> subsequent click succeeds!
	st, env = call("pc/input_guard", map[string]any{"operation": "ack"})
	if st != http.StatusOK {
		t.Fatalf("input_guard ack failed: %d %+v", st, env)
	}
	newRev := int64(env["data"].(map[string]any)["observationRevision"].(float64))
	st, env = call("pc/mouse", map[string]any{"action": "triple_click", "x": 300, "y": 300, "expectedObservationRevision": newRev})
	if st != http.StatusOK || env["data"].(map[string]any)["ok"] != true {
		t.Fatalf("expected click after ack to succeed, got %d %+v", st, env)
	}

	// 4. Overlay annotate + status + clear
	st, env = call("pc/overlay", map[string]any{
		"operation": "annotate",
		"banner":    "Click target",
		"shapes":    []any{map[string]any{"kind": "box", "x": 100, "y": 100, "width": 120, "height": 50, "color": "cyan"}},
	})
	if st != http.StatusOK || env["data"].(map[string]any)["ok"] != true {
		t.Fatalf("overlay annotate failed: %d %+v", st, env)
	}
	st, env = call("pc/overlay", map[string]any{"operation": "clear"})
	if st != http.StatusOK || env["data"].(map[string]any)["cleared"] != true {
		t.Fatalf("overlay clear failed: %d %+v", st, env)
	}

	// 5. Observe-tier permission allows cursor_pos and overlay status, denies key_down
	cfg.PermissionLevel = "observe"
	st, _ = call("pc/mouse", map[string]any{"action": "cursor_pos"})
	if st != http.StatusOK {
		t.Fatalf("expected observe tier to allow cursor_pos, got %d", st)
	}
	st, _ = call("pc/keyboard", map[string]any{"action": "key_down", "key": "shift"})
	if st != http.StatusForbidden {
		t.Fatalf("expected observe tier to block key_down, got %d", st)
	}

	// 6. Verify parseCoordPoints handles both objects and arrays with normalization
	pts := parseCoordPoints(map[string]any{
		"normalized": true,
		"monitor":    1,
		"points":     []any{map[string]any{"x": 0.0, "y": 500.0}, []any{1000.0, 1000.0}},
	}, fb.monitors)
	if len(pts) != 2 || pts[0][0] != 1920 || pts[0][1] != 540 || pts[1][0] != 3840 || pts[1][1] != 1080 {
		t.Fatalf("unexpected parsed normalized points: %+v", pts)
	}
	_ = bytes.NewReader(nil)
}
