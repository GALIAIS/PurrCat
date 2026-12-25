//go:build !windows

package main

import (
	"sort"
	"sync"
	"time"
)

type noopDesktopOverlay struct {
	mu    sync.Mutex
	state DesktopOverlayState
}

func NewPlatformDesktopOverlay() DesktopOverlay { return &noopDesktopOverlay{} }

func (o *noopDesktopOverlay) Supported() bool { return false }
func (o *noopDesktopOverlay) EnsureStarted()  {}

func (o *noopDesktopOverlay) Annotate(shapes []OverlayShape, replace bool, banner string, ttlMs int64) map[string]any {
	o.mu.Lock()
	if replace {
		o.state.Shapes = append([]OverlayShape(nil), shapes...)
	} else {
		o.state.Shapes = append(o.state.Shapes, shapes...)
	}
	o.state.Banner = banner
	o.state.Enabled = len(o.state.Shapes) > 0 || banner != "" || o.state.ShowCursor || len(o.state.AgentCursors) > 0
	cnt := len(o.state.Shapes)
	o.mu.Unlock()
	return map[string]any{
		"ok":         true,
		"supported":  false,
		"shapeCount": cnt,
		"reason":     "当前系统平台未启用原生透明桌面浮层（仅记录状态）",
	}
}

func (o *noopDesktopOverlay) ShowCursor(x, y int, label, col string, holdMs int64) map[string]any {
	o.mu.Lock()
	o.state.ShowCursor = true
	o.state.CursorX, o.state.CursorY = x, y
	o.state.CursorLabel, o.state.CursorColor = label, col
	o.mu.Unlock()
	return map[string]any{"ok": true, "supported": false, "x": x, "y": y}
}

func (o *noopDesktopOverlay) HideCursor() {
	o.mu.Lock()
	o.state.ShowCursor = false
	o.mu.Unlock()
}

func (o *noopDesktopOverlay) UpsertAgentCursor(c AgentCursorState) {
	o.mu.Lock()
	if o.state.AgentCursors == nil {
		o.state.AgentCursors = make(map[string]AgentCursorState)
	}
	cp := c
	cp.Trail = append([][2]int(nil), c.Trail...)
	o.state.AgentCursors[c.AgentID] = cp
	o.state.Enabled = true
	o.mu.Unlock()
}

func (o *noopDesktopOverlay) RemoveAgentCursor(agentID string) {
	o.mu.Lock()
	delete(o.state.AgentCursors, agentID)
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor || len(o.state.AgentCursors) > 0
	o.mu.Unlock()
}

func (o *noopDesktopOverlay) ClearAgentCursors() {
	o.mu.Lock()
	clear(o.state.AgentCursors)
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor
	o.mu.Unlock()
}

func (o *noopDesktopOverlay) ListAgentCursors() []AgentCursorState {
	o.mu.Lock()
	defer o.mu.Unlock()
	now := time.Now().UnixMilli()
	out := make([]AgentCursorState, 0, len(o.state.AgentCursors))
	for id, c := range o.state.AgentCursors {
		if c.ExpiresAtMs > 0 && c.ExpiresAtMs <= now {
			delete(o.state.AgentCursors, id)
			continue
		}
		cp := c
		cp.Trail = append([][2]int(nil), c.Trail...)
		out = append(out, cp)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].AgentID < out[j].AgentID })
	return out
}

func (o *noopDesktopOverlay) Clear() {
	o.mu.Lock()
	o.state = DesktopOverlayState{}
	o.mu.Unlock()
}

func (o *noopDesktopOverlay) Status() map[string]any {
	o.mu.Lock()
	defer o.mu.Unlock()
	return map[string]any{
		"ok":                  true,
		"supported":           false,
		"excludedFromCapture": false,
		"enabled":             o.state.Enabled,
		"shapeCount":          len(o.state.Shapes),
		"showCursor":          o.state.ShowCursor,
		"agentCursorCount":    len(o.state.AgentCursors),
	}
}

func (o *noopDesktopOverlay) Stop() {}
