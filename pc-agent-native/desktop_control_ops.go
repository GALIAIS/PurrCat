package main

import (
	"fmt"
	"strings"
	"time"
)

func (a *DesktopAgent) snapshotDesktopContext() (cx, cy int, hasCur bool, activeWin string, mons []MonitorInfo) {
	if fb, ok := a.backend.(FineDesktopBackend); ok {
		cx, cy, hasCur = fb.CursorPos()
		activeWin = fb.ActiveWindowTitle()
		mons = fb.Monitors()
	}
	return
}

func (a *DesktopAgent) markObservationFromBackend() int64 {
	if a.inputGuard == nil {
		return time.Now().UnixMilli()
	}
	cx, cy, hasCur, activeWin, _ := a.snapshotDesktopContext()
	return a.inputGuard.MarkObservation(cx, cy, hasCur, activeWin)
}

func (a *DesktopAgent) captureScreenWithPeek(params map[string]any) (*ScreenCaptureResult, error) {
	shot, err := a.backend.CaptureScreen(params)
	if err != nil || shot == nil {
		return shot, err
	}
	if !paramBool(params, "includePeek", false) || len(shot.Monitors) <= 1 {
		return shot, nil
	}
	activeIdx := paramInt(params, "monitor", 0)
	if activeIdx < 0 {
		return shot, nil
	}
	composed, _ := ComposeMultiScreenPeek(shot, activeIdx, func(idx int) (*ScreenCaptureResult, error) {
		sub := map[string]any{
			"monitor":  idx,
			"maxWidth": 480,
			"quality":  62,
		}
		return a.backend.CaptureScreen(sub)
	})
	return composed, nil
}

func (a *DesktopAgent) executeUiTreeEnhanced(params map[string]any, activeWin string) (map[string]any, error) {
	res, err := a.backend.UITree(params)
	if err != nil || res == nil {
		return res, err
	}
	wantPrune := paramBool(params, "prune", false)
	wantDiff := paramBool(params, "diff", false)
	if !wantPrune && !wantDiff {
		return res, nil
	}
	nodes := extractUINodesFromMap(res)
	maxN := paramInt(params, "maxNodes", 120)
	pruned := PruneUINodes(nodes, activeWin, maxN)
	if wantPrune {
		res["nodes"] = pruned.Nodes
		res["nodeCount"] = pruned.KeptCount
		res["pruning"] = pruned.MetaMap()
		res["outline"] = pruned.Outline
		res["privateContextDetected"] = pruned.PrivateContextDetected
		if pruned.PrivateContextReason != "" {
			res["privateContextReason"] = pruned.PrivateContextReason
		}
	}
	if wantDiff && a.uiDiff != nil {
		scope := strings.TrimSpace(paramStr(params, "windowTitle", activeWin))
		diffOut := a.uiDiff.Compute(scope, pruned.Outline, paramBool(params, "forceFull", false))
		res["uiTreeDiff"] = diffOut
	}
	return res, nil
}

func (a *DesktopAgent) guardBeforeMutation(action string, params map[string]any) map[string]any {
	if a.inputGuard == nil {
		return nil
	}
	_, hasExpected := params["expectedObservationRevision"]
	checkFlag := paramBool(params, "checkUserInterruption", hasExpected)
	if !checkFlag {
		return nil
	}
	cx, cy, hasCur, activeWin, _ := a.snapshotDesktopContext()
	a.inputGuard.PollPhysicalUserActivity(cx, cy, hasCur, activeWin, time.Now().UnixMilli())
	expected := int64(paramInt(params, "expectedObservationRevision", 0))
	if !hasExpected {
		expected = a.inputGuard.CurrentObservationRevision()
	}
	check := a.inputGuard.CheckFreshness(expected)
	if !check.Nacked {
		return nil
	}
	return map[string]any{
		"ok":         false,
		"nacked":     true,
		"code":       "user_input_interruption",
		"action":     action,
		"error":      check.Reason,
		"inputGuard": check.ToMap(),
	}
}

func (a *DesktopAgent) runGuardedAction(mutating bool, fn func() (map[string]any, error)) (map[string]any, error) {
	if !mutating || a.inputGuard == nil {
		return fn()
	}
	a.inputGuard.BeginInjecting()
	res, err := fn()
	cx, cy, hasCur, activeWin, _ := a.snapshotDesktopContext()
	a.inputGuard.EndInjecting(320, cx, cy, hasCur, activeWin)
	return res, err
}

func (a *DesktopAgent) handleOverlayRPC(params map[string]any) (map[string]any, error) {
	if a.overlay == nil {
		return map[string]any{"ok": true, "supported": false}, nil
	}
	op := strings.ToLower(strings.TrimSpace(paramStr(params, "operation", paramStr(params, "action", "status"))))
	if op == "" {
		op = "status"
	}
	switch op {
	case "status":
		return a.overlay.Status(), nil
	case "annotate", "guide":
		_, _, _, _, mons := a.snapshotDesktopContext()
		ttlMs := int64(paramInt(params, "ttlMs", 12_000))
		replace := paramBool(params, "replace", true)
		banner := strings.TrimSpace(paramStr(params, "banner", paramStr(params, "instruction", "")))
		shapes := parseOverlayShapes(params, mons, ttlMs)
		return a.overlay.Annotate(shapes, replace, banner, ttlMs), nil
	case "cursor":
		_, _, _, _, mons := a.snapshotDesktopContext()
		x, y := resolveMonitorCoords(params, mons, paramFloat(params, "x", 0), paramFloat(params, "y", 0))
		label := paramStr(params, "label", "")
		col := paramStr(params, "color", "green")
		holdMs := int64(paramInt(params, "holdMs", 1600))
		return a.overlay.ShowCursor(x, y, label, col, holdMs), nil
	case "hide_cursor":
		a.overlay.HideCursor()
		return map[string]any{"ok": true, "supported": a.overlay.Supported()}, nil
	case "clear", "clear_annotations":
		a.overlay.Clear()
		return map[string]any{"ok": true, "cleared": true, "supported": a.overlay.Supported()}, nil
	default:
		return nil, fmt.Errorf("未知桌面浮层操作: %s", op)
	}
}

func (a *DesktopAgent) handleInputGuardRPC(params map[string]any) (map[string]any, error) {
	if a.inputGuard == nil {
		return map[string]any{"ok": true}, nil
	}
	op := strings.ToLower(strings.TrimSpace(paramStr(params, "operation", paramStr(params, "action", "status"))))
	if op == "" {
		op = "status"
	}
	cx, cy, hasCur, activeWin, _ := a.snapshotDesktopContext()
	switch op {
	case "status":
		a.inputGuard.PollPhysicalUserActivity(cx, cy, hasCur, activeWin, time.Now().UnixMilli())
		return map[string]any{"ok": true, "inputGuard": a.inputGuard.StatusMap()}, nil
	case "ack", "ack_user_input":
		rev := a.inputGuard.MarkObservation(cx, cy, hasCur, activeWin)
		if ts := int64(paramInt(params, "nackTimeMs", 0)); ts > 0 {
			a.inputGuard.AcknowledgeNack(ts)
		}
		return map[string]any{"ok": true, "observationRevision": rev, "inputGuard": a.inputGuard.StatusMap()}, nil
	case "reset":
		a.inputGuard.Reset()
		return map[string]any{"ok": true, "inputGuard": a.inputGuard.StatusMap()}, nil
	default:
		return nil, fmt.Errorf("未知输入防抢占操作: %s", op)
	}
}
