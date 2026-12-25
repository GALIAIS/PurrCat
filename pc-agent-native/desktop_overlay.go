package main

import (
	"fmt"
	"strings"
	"time"
)

// OverlayShape describes a vector/ink shape rendered on the click-through desktop overlay.
type OverlayShape struct {
	ID          string   `json:"id"`
	Kind        string   `json:"kind"` // box | rect | fill | circle | ring | arc | line | arrow | polyline | ink | label
	X           float64  `json:"x"`
	Y           float64  `json:"y"`
	Width       float64  `json:"width,omitempty"`
	Height      float64  `json:"height,omitempty"`
	EndX        float64  `json:"endX,omitempty"`
	EndY        float64  `json:"endY,omitempty"`
	Radius      float64  `json:"radius,omitempty"`
	Points      [][2]int `json:"points,omitempty"`
	Label       string   `json:"label,omitempty"`
	Color       string   `json:"color,omitempty"`
	StrokeWidth int      `json:"strokeWidth,omitempty"`
	ExpiresAtMs int64    `json:"expiresAtMs,omitempty"`
}

// DesktopOverlayState snapshots active annotations and virtual cursor state.
type DesktopOverlayState struct {
	Enabled         bool
	Shapes          []OverlayShape
	Banner          string
	ShowCursor      bool
	CursorX         int
	CursorY         int
	CursorLabel     string
	CursorColor     string
	PointerAngle    float64
	CursorExpiresAt int64
	AgentCursors    map[string]AgentCursorState
}

// DesktopOverlay renders click-through native visual guidance and multi-agent virtual cursors
// excluded from screen capture so automated vision loops are never polluted.
type DesktopOverlay interface {
	Supported() bool
	EnsureStarted()
	Annotate(shapes []OverlayShape, replace bool, banner string, ttlMs int64) map[string]any
	ShowCursor(x, y int, label, color string, holdMs int64) map[string]any
	HideCursor()
	UpsertAgentCursor(c AgentCursorState)
	RemoveAgentCursor(agentID string)
	ClearAgentCursors()
	ListAgentCursors() []AgentCursorState
	Clear()
	Status() map[string]any
	Stop()
}

func parseOverlayShapes(params map[string]any, mons []MonitorInfo, defaultTtlMs int64) []OverlayShape {
	if params == nil {
		return nil
	}
	arr, ok := params["shapes"].([]any)
	if !ok || len(arr) == 0 {
		return nil
	}
	now := time.Now().UnixMilli()
	if defaultTtlMs <= 0 {
		defaultTtlMs = 12_000
	}
	if defaultTtlMs > 120_000 {
		defaultTtlMs = 120_000
	}
	norm := paramBool(params, "normalized", false)
	out := make([]OverlayShape, 0, len(arr))
	for i, item := range arr {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		kind := strings.ToLower(strings.TrimSpace(paramStr(m, "kind", paramStr(m, "type", "box"))))
		if kind == "" {
			kind = "box"
		}
		ttl := int64(paramInt(m, "ttlMs", int(defaultTtlMs)))
		if ttl < 500 {
			ttl = 500
		}
		if ttl > 120_000 {
			ttl = 120_000
		}
		x := paramFloat(m, "x", paramFloat(m, "left", 0))
		y := paramFloat(m, "y", paramFloat(m, "top", 0))
		w := paramFloat(m, "width", paramFloat(m, "w", 0))
		h := paramFloat(m, "height", paramFloat(m, "h", 0))
		x2 := paramFloat(m, "x2", paramFloat(m, "endX", 0))
		y2 := paramFloat(m, "y2", paramFloat(m, "endY", 0))
		if norm && len(mons) > 0 {
			ax, ay := resolveMonitorCoords(params, mons, x, y)
			x, y = float64(ax), float64(ay)
			if w > 0 || h > 0 {
				ax2, ay2 := resolveMonitorCoords(params, mons, paramFloat(m, "x", 0)+w, paramFloat(m, "y", 0)+h)
				w, h = float64(ax2-ax), float64(ay2-ay)
			}
			if x2 != 0 || y2 != 0 {
				ex, ey := resolveMonitorCoords(params, mons, x2, y2)
				x2, y2 = float64(ex), float64(ey)
			}
		}
		pts := parseCoordPoints(m, mons)
		if len(pts) == 0 && norm {
			if rawPts, has := m["points"]; has {
				tmp := map[string]any{"points": rawPts, "normalized": true, "monitor": paramInt(params, "monitor", 0)}
				pts = parseCoordPoints(tmp, mons)
			}
		}
		stroke := paramInt(m, "strokeWidth", 4)
		if stroke < 1 {
			stroke = 1
		}
		if stroke > 24 {
			stroke = 24
		}
		out = append(out, OverlayShape{
			ID:          paramStr(m, "id", fmt.Sprintf("shape_%d_%d", i, now)),
			Kind:        kind,
			X:           x,
			Y:           y,
			Width:       w,
			Height:      h,
			EndX:        x2,
			EndY:        y2,
			Radius:      paramFloat(m, "radius", paramFloat(m, "r", 34)),
			Points:      pts,
			Label:       strings.TrimSpace(paramStr(m, "label", paramStr(m, "text", ""))),
			Color:       paramStr(m, "color", "cyan"),
			StrokeWidth: stroke,
			ExpiresAtMs: now + ttl,
		})
	}
	return out
}
