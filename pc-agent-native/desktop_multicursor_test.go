package main

import (
	"encoding/json"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type fakeFocuslessDispatcher struct {
	mu           sync.Mutex
	calls        []FocuslessDispatchReq
	inFlight     atomic.Int32
	maxInFlight  atomic.Int32
	delay        time.Duration
}

func (f *fakeFocuslessDispatcher) SupportedMode() string { return "fake_focusless" }

func (f *fakeFocuslessDispatcher) Dispatch(req FocuslessDispatchReq, backend OSBackend) (FocuslessDispatchResult, error) {
	cur := f.inFlight.Add(1)
	for {
		prev := f.maxInFlight.Load()
		if cur <= prev || f.maxInFlight.CompareAndSwap(prev, cur) {
			break
		}
	}
	if f.delay > 0 {
		time.Sleep(f.delay)
	}
	f.mu.Lock()
	f.calls = append(f.calls, req)
	f.mu.Unlock()
	f.inFlight.Add(-1)

	return FocuslessDispatchResult{
		OK:          true,
		Mode:        "fake_focusless",
		FocusStolen: false,
		ScreenX:     req.X,
		ScreenY:     req.Y,
		Hwnd:        req.Hwnd,
		WindowTitle: req.WindowTitle,
	}, nil
}

func TestMultiCursorLeasesBezierParallelBatchAndSecurity(t *testing.T) {
	cfg := &AgentConfig{
		Host:            "127.0.0.1",
		Port:            29840,
		Token:           "multicursor-test-token-256",
		PermissionLevel: "operate",
		PairID:          "mc-pair-1",
	}
	agent := newDesktopAgent(cfg, t.TempDir(), true, &fineFakeBackend{activeWin: "Code"})
	fakeDisp := &fakeFocuslessDispatcher{delay: 35 * time.Millisecond}
	agent.multiCursor.dispatcher = fakeDisp
	agent.multiCursor.animateSteps = 4
	agent.multiCursor.animateDurMs = 4

	rpc := func(params map[string]any) (int, map[string]any) {
		body, _ := json.Marshal(map[string]any{"id": 1, "method": "pc/multicursor", "params": params})
		st, raw := agent.handleSignedRPC(SignRequestHeaders(cfg.Token, body), body)
		var env map[string]any
		_ = json.Unmarshal(raw, &env)
		return st, env
	}

	// 1. Spawn two distinct agents with auto-assigned palette colors & overlay registration
	st, env := rpc(map[string]any{"action": "spawn", "agentId": "codex-1", "label": "Codex 网页", "x": 100, "y": 120})
	if st != 200 || env["ok"] != true {
		t.Fatalf("spawn codex-1 failed: %d %+v", st, env)
	}
	st2, env2 := rpc(map[string]any{"action": "spawn", "agentId": "claude-2", "label": "Claude 表格", "x": 500, "y": 300})
	if st2 != 200 || env2["ok"] != true {
		t.Fatalf("spawn claude-2 failed: %d %+v", st2, env2)
	}
	c1 := env["data"].(map[string]any)["cursor"].(map[string]any)
	c2 := env2["data"].(map[string]any)["cursor"].(map[string]any)
	if c1["color"] == c2["color"] {
		t.Fatalf("expected distinct auto-assigned colors, both got %v", c1["color"])
	}
	if len(agent.overlay.ListAgentCursors()) != 2 {
		t.Fatalf("expected 2 overlay agent cursors, got %d", len(agent.overlay.ListAgentCursors()))
	}

	// 2. Exclusive window lease prevents agent conflict
	_, claimRes := rpc(map[string]any{"action": "claim", "agentId": "codex-1", "windowTitle": "Notepad"})
	if claimRes["data"].(map[string]any)["ok"] != true {
		t.Fatalf("claim Notepad failed: %+v", claimRes)
	}
	_, conflictRes := rpc(map[string]any{"action": "click", "agentId": "claude-2", "windowTitle": "Notepad", "x": 200, "y": 200})
	conflictData := conflictRes["data"].(map[string]any)
	if conflictData["conflict"] != true || conflictData["code"] != "target_lease_conflict" || conflictData["ownerAgentId"] != "codex-1" {
		t.Fatalf("expected target_lease_conflict owned by codex-1, got %+v", conflictData)
	}

	// 3. Password manager / sensitive window hard-deny
	stDeny, _ := rpc(map[string]any{"action": "claim", "agentId": "codex-1", "windowTitle": "1Password Vault"})
	if stDeny == 200 {
		t.Fatal("expected sensitive window 1Password Vault to be blocked")
	}

	// 4. Smooth Bezier glide updates cursor trail without stealing focus
	_, moveRes := rpc(map[string]any{"action": "move", "agentId": "codex-1", "x": 420, "y": 360})
	moveCur := moveRes["data"].(map[string]any)["cursor"].(map[string]any)
	trail := moveCur["trail"].([]any)
	if len(trail) < 3 {
		t.Fatalf("expected Bezier trail points >= 3, got %d", len(trail))
	}

	// 5. Concurrent multi-agent batch runs 3 separate windows in TRUE parallel (maxInFlight >= 2)
	_, batchEnv := rpc(map[string]any{
		"action": "batch",
		"steps": []map[string]any{
			{"action": "click", "agentId": "codex-1", "windowTitle": "Notepad", "x": 150, "y": 160},
			{"action": "type", "agentId": "claude-2", "label": "Claude 表格", "windowTitle": "Excel Sheet", "x": 600, "y": 240, "text": "hello"},
			{"action": "key", "agentId": "gpt-3", "label": "GPT 终端", "windowTitle": "Terminal", "x": 900, "y": 500, "key": "Enter"},
		},
	})
	batchData := batchEnv["data"].(map[string]any)
	if batchData["ok"] != true || batchData["succeeded"].(float64) != 3 || batchData["focusStolen"] != false {
		t.Fatalf("parallel batch failed: %+v", batchData)
	}
	if fakeDisp.maxInFlight.Load() < 2 {
		t.Fatalf("expected true parallel multi-agent dispatch (maxInFlight >= 2), got %d", fakeDisp.maxInFlight.Load())
	}

	// 6. Status lists all 3 active cursors & 3 active window leases
	_, statusEnv := rpc(map[string]any{"action": "status"})
	statusData := statusEnv["data"].(map[string]any)
	if statusData["activeCursors"].(float64) != 3 || statusData["activeLeases"].(float64) != 3 {
		t.Fatalf("expected 3 cursors & 3 leases, got %+v", statusData)
	}

	// 7. Observe-tier permission blocks mutating multicursor actions (including clear) while allowing status/swarm_status
	cfg.PermissionLevel = "observe"
	stObs, envObs := rpc(map[string]any{"action": "click", "agentId": "codex-1", "windowTitle": "Notepad", "x": 10, "y": 10})
	if stObs != 403 || !strings.Contains(envObs["error"].(string), "权限档位") {
		t.Fatalf("expected 403 at observe tier for multicursor click, got %d %+v", stObs, envObs)
	}
	stClearObs, _ := rpc(map[string]any{"action": "clear"})
	if stClearObs != 403 {
		t.Fatalf("expected clear to be blocked at observe tier, got %d", stClearObs)
	}
	stSwarmObs, _ := rpc(map[string]any{"action": "swarm_status"})
	if stSwarmObs != 200 {
		t.Fatalf("expected swarm_status to succeed at observe tier, got %d", stSwarmObs)
	}
	cfg.PermissionLevel = "operate"
	stClear, _ := rpc(map[string]any{"action": "clear"})
	if stClear != 200 || len(agent.overlay.ListAgentCursors()) != 0 {
		t.Fatalf("expected clear to succeed at operate tier and remove all cursors, got st=%d count=%d", stClear, len(agent.overlay.ListAgentCursors()))
	}
}

func TestMultiCursorUnlimitedScalingFIFOCrossKeyAndPause(t *testing.T) {
	cfg := &AgentConfig{
		Host:            "127.0.0.1",
		Port:            29841,
		Token:           "multicursor-unlimited-token-256",
		PermissionLevel: "operate",
		PairID:          "mc-pair-2",
	}
	agent := newDesktopAgent(cfg, t.TempDir(), true, &fineFakeBackend{activeWin: "Code"})
	fakeDisp := &fakeFocuslessDispatcher{delay: 15 * time.Millisecond}
	agent.multiCursor.dispatcher = fakeDisp
	agent.multiCursor.animateSteps = 2
	agent.multiCursor.animateDurMs = 2

	rpc := func(params map[string]any) (int, map[string]any) {
		body, _ := json.Marshal(map[string]any{"id": 2, "method": "pc/multicursor", "params": params})
		st, raw := agent.handleSignedRPC(SignRequestHeaders(cfg.Token, body), body)
		var env map[string]any
		_ = json.Unmarshal(raw, &env)
		return st, env
	}

	// 1. Default 16, NO hard upper cap: spawn 40 cursors cleanly
	stCfg, envCfg := rpc(map[string]any{"action": "configure", "maxAgents": 0, "concurrencyLimit": 0})
	if stCfg != 200 || envCfg["data"].(map[string]any)["unlimited"] != true {
		t.Fatalf("configure unlimited failed: %d %+v", stCfg, envCfg)
	}
	for i := 1; i <= 40; i++ {
		st, env := rpc(map[string]any{
			"action": "spawn", "agentId": "swarm-" + string(rune('a'+((i-1)%26))) + "-" + json.Number(strings.Repeat("1", 0)).String() + strings.TrimSpace(strings.ReplaceAll(time.Duration(i).String(), "ns", "")),
			"groupId": "squad-alpha", "providerId": "openai", "engine": "codex", "model": "gpt-5", "badgeStyle": "compact", "x": i * 20, "y": i * 10,
		})
		if st != 200 || env["ok"] != true {
			t.Fatalf("spawn cursor #%d failed: %d %+v", i, st, env)
		}
	}
	_, statusEnv := rpc(map[string]any{"action": "swarm_status"})
	statusData := statusEnv["data"].(map[string]any)
	if statusData["activeCursors"].(float64) != 40 || statusData["unlimited"] != true {
		t.Fatalf("expected 40 unlimited cursors, got %+v", statusData)
	}

	// 2. Cross-key HWND normalization (0x1A4 == 420) prevents lease aliasing & verifies owner on release
	_, c1 := rpc(map[string]any{"action": "claim", "agentId": "owner-a", "hwnd": "0x1A4"})
	if c1["data"].(map[string]any)["ok"] != true {
		t.Fatalf("claim 0x1A4 failed: %+v", c1)
	}
	_, c2 := rpc(map[string]any{"action": "claim", "agentId": "intruder-b", "hwnd": "420"})
	if c2["data"].(map[string]any)["conflict"] != true {
		t.Fatalf("expected hex/dec HWND cross-key lease conflict, got %+v", c2)
	}
	_, relWrong := rpc(map[string]any{"action": "release", "agentId": "intruder-b", "hwnd": "420"})
	if relWrong["data"].(map[string]any)["released"].(float64) != 0 {
		t.Fatalf("intruder must not release owner lease: %+v", relWrong)
	}

	// 3. Strict intra-agent FIFO ordering inside parallel batch
	fakeDisp.mu.Lock()
	fakeDisp.calls = nil
	fakeDisp.mu.Unlock()
	_, bEnv := rpc(map[string]any{
		"action": "batch",
		"steps": []map[string]any{
			{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 1},
			{"action": "click", "agentId": "fifo-2", "windowTitle": "EditorB", "x": 20, "y": 1},
			{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 2},
			{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 3},
			{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 4},
		},
	})
	if bEnv["data"].(map[string]any)["ok"] != true {
		t.Fatalf("fifo batch failed: %+v", bEnv)
	}
	fakeDisp.mu.Lock()
	var ySeq []int
	for _, call := range fakeDisp.calls {
		if call.WindowTitle == "EditorA" {
			ySeq = append(ySeq, call.Y)
		}
	}
	fakeDisp.mu.Unlock()
	if len(ySeq) != 4 || ySeq[0] != 1 || ySeq[1] != 2 || ySeq[2] != 3 || ySeq[3] != 4 {
		t.Fatalf("expected strict FIFO ordering [1 2 3 4] for fifo-1, got %v", ySeq)
	}

	// 4. Group pause blocks member execution; group resume unblocks
	_, _ = rpc(map[string]any{"action": "cursor_update", "agentId": "fifo-1", "groupId": "team-red", "speed": 2.0})
	_, _ = rpc(map[string]any{"action": "group_pause", "groupId": "team-red"})
	_, pausedClick := rpc(map[string]any{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 9})
	if pausedClick["data"].(map[string]any)["paused"] != true {
		t.Fatalf("expected paused cursor to be rejected while team-red paused, got %+v", pausedClick)
	}
	_, _ = rpc(map[string]any{"action": "group_resume", "groupId": "team-red"})
	_, resumedClick := rpc(map[string]any{"action": "click", "agentId": "fifo-1", "windowTitle": "EditorA", "x": 10, "y": 9})
	if resumedClick["data"].(map[string]any)["ok"] != true {
		t.Fatalf("expected resumed cursor to execute, got %+v", resumedClick)
	}

	// 5. Clear removes all cursors and bumps epoch (no ghost cursor resurrection)
	_, _ = rpc(map[string]any{"action": "clear"})
	if len(agent.overlay.ListAgentCursors()) != 0 {
		t.Fatalf("expected 0 overlay cursors after clear")
	}
}
