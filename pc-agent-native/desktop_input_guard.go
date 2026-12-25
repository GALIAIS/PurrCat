package main

import (
	"fmt"
	"math"
	"strings"
	"sync"
	"time"
)

// DesktopFreshnessCheck describes whether the desktop state is still fresh relative to
// the Agent's last observation, or whether physical user pointer/window takeover occurred.
type DesktopFreshnessCheck struct {
	Fresh                       bool   `json:"fresh"`
	Nacked                      bool   `json:"nacked"`
	Reason                      string `json:"reason"`
	ExpectedObservationRevision int64  `json:"expectedObservationRevision"`
	CurrentObservationRevision  int64  `json:"currentObservationRevision"`
	UserInputRevision           int64  `json:"userInputRevision"`
	LastUserEventScope          string `json:"lastUserEventScope"`
	LastUserEventAtMs           int64  `json:"lastUserEventAtMs"`
	LastActiveWindow            string `json:"lastActiveWindow"`
	RequiresFreshPicture        bool   `json:"requiresFreshPicture"`
}

func (c DesktopFreshnessCheck) ToMap() map[string]any {
	return map[string]any{
		"fresh":                       c.Fresh,
		"nacked":                      c.Nacked,
		"reason":                      c.Reason,
		"expectedObservationRevision": c.ExpectedObservationRevision,
		"currentObservationRevision":  c.CurrentObservationRevision,
		"userInputRevision":           c.UserInputRevision,
		"lastUserEventScope":          c.LastUserEventScope,
		"lastUserEventAtMs":           c.LastUserEventAtMs,
		"lastActiveWindow":            c.LastActiveWindow,
		"requiresFreshPicture":        c.RequiresFreshPicture,
	}
}

// DesktopInputGuard monitors physical user mouse movement and active window changes
// while suppressing self-injection echoes during agent-controlled mouse/keyboard actions.
type DesktopInputGuard struct {
	mu                     sync.Mutex
	observationRev         int64
	userInputRev           int64
	acknowledgedUserRev    int64
	activeInjectionDepth   int
	suppressEchoUntilMs    int64
	hasRefCursor           bool
	refCursorX             int
	refCursorY             int
	refActiveWindow        string
	lastObservedAtMs       int64
	lastUserEventScope     string
	lastUserEventAtMs      int64
	lastActiveWindow       string
	moveThresholdPx        int
	advertisedNackTimes    []int64
	acknowledgedNackTimes  map[int64]bool
	interruptionCount      int
}

func NewDesktopInputGuard() *DesktopInputGuard {
	return &DesktopInputGuard{
		lastUserEventScope:    "passive",
		moveThresholdPx:       28,
		acknowledgedNackTimes: make(map[int64]bool),
	}
}

func (g *DesktopInputGuard) BeginInjecting() {
	g.mu.Lock()
	g.activeInjectionDepth++
	g.mu.Unlock()
}

func (g *DesktopInputGuard) EndInjecting(settleEchoMs int64, cursorX, cursorY int, hasCursor bool, activeWindow string) {
	now := time.Now().UnixMilli()
	if settleEchoMs < 0 {
		settleEchoMs = 0
	}
	if settleEchoMs > 1500 {
		settleEchoMs = 1500
	}
	g.mu.Lock()
	if g.activeInjectionDepth > 0 {
		g.activeInjectionDepth--
	}
	if g.activeInjectionDepth == 0 {
		until := now + settleEchoMs
		if until > g.suppressEchoUntilMs {
			g.suppressEchoUntilMs = until
		}
		if hasCursor {
			g.refCursorX, g.refCursorY, g.hasRefCursor = cursorX, cursorY, true
		}
		if strings.TrimSpace(activeWindow) != "" {
			g.refActiveWindow = strings.TrimSpace(activeWindow)
		}
	}
	g.mu.Unlock()
}

// MarkObservation issues a fresh observation revision and anchors physical cursor & window state.
func (g *DesktopInputGuard) MarkObservation(cursorX, cursorY int, hasCursor bool, activeWindow string) int64 {
	now := time.Now().UnixMilli()
	g.mu.Lock()
	defer g.mu.Unlock()
	g.observationRev++
	g.acknowledgedUserRev = g.userInputRev
	g.lastObservedAtMs = now
	if hasCursor {
		g.refCursorX, g.refCursorY, g.hasRefCursor = cursorX, cursorY, true
	}
	win := strings.TrimSpace(activeWindow)
	if win != "" {
		g.refActiveWindow = win
		g.lastActiveWindow = win
	}
	return g.observationRev
}

// PollPhysicalUserActivity detects whether the user physically moved the cursor or switched windows
// outside an active agent injection window.
func (g *DesktopInputGuard) PollPhysicalUserActivity(cursorX, cursorY int, hasCursor bool, activeWindow string, nowMs int64) bool {
	if nowMs <= 0 {
		nowMs = time.Now().UnixMilli()
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.activeInjectionDepth > 0 || nowMs <= g.suppressEchoUntilMs {
		if hasCursor {
			g.refCursorX, g.refCursorY, g.hasRefCursor = cursorX, cursorY, true
		}
		return false
	}
	win := strings.TrimSpace(activeWindow)
	if win != "" {
		g.lastActiveWindow = win
	}
	if hasCursor {
		if !g.hasRefCursor {
			g.refCursorX, g.refCursorY, g.hasRefCursor = cursorX, cursorY, true
		} else {
			dx := float64(cursorX - g.refCursorX)
			dy := float64(cursorY - g.refCursorY)
			if math.Hypot(dx, dy) >= float64(g.moveThresholdPx) {
				g.refCursorX, g.refCursorY = cursorX, cursorY
				g.recordInterruptionLocked("pointer", nowMs)
				return true
			}
		}
	}
	if win != "" && g.refActiveWindow != "" && !strings.EqualFold(win, g.refActiveWindow) {
		g.refActiveWindow = win
		g.recordInterruptionLocked("window", nowMs)
		return true
	}
	return false
}

func (g *DesktopInputGuard) recordInterruptionLocked(scope string, nowMs int64) {
	g.userInputRev++
	g.lastUserEventScope = scope
	g.lastUserEventAtMs = nowMs
	g.interruptionCount++
	ts := nowMs
	if n := len(g.advertisedNackTimes); n > 0 && ts <= g.advertisedNackTimes[n-1] {
		ts = g.advertisedNackTimes[n-1] + 1
	}
	g.advertisedNackTimes = append(g.advertisedNackTimes, ts)
	if len(g.advertisedNackTimes) > 64 {
		g.advertisedNackTimes = g.advertisedNackTimes[len(g.advertisedNackTimes)-64:]
	}
}

func (g *DesktopInputGuard) AcknowledgeNack(nackTimeMs int64) {
	if nackTimeMs <= 0 {
		return
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	for _, adv := range g.advertisedNackTimes {
		if adv <= nackTimeMs {
			g.acknowledgedNackTimes[adv] = true
		}
	}
	if len(g.acknowledgedNackTimes) > 128 {
		clear(g.acknowledgedNackTimes)
	}
}

func (g *DesktopInputGuard) CheckFreshness(expectedObservationRev int64) DesktopFreshnessCheck {
	g.mu.Lock()
	defer g.mu.Unlock()
	curObs := g.observationRev
	curUser := g.userInputRev
	ackedUser := g.acknowledgedUserRev
	staleObs := expectedObservationRev > 0 && expectedObservationRev < curObs
	userInterrupted := curUser > ackedUser
	nacked := userInterrupted || staleObs
	reason := "fresh"
	switch {
	case userInterrupted:
		reason = fmt.Sprintf("检测到电脑端用户物理操作（%s），已暂停旧坐标动作，请重新观测最新画面", g.lastUserEventScope)
	case staleObs:
		reason = fmt.Sprintf("画面观测版本已过期（期望 #%d，当前 #%d）", expectedObservationRev, curObs)
	}
	return DesktopFreshnessCheck{
		Fresh:                       !nacked,
		Nacked:                      nacked,
		Reason:                      reason,
		ExpectedObservationRevision: expectedObservationRev,
		CurrentObservationRevision:  curObs,
		UserInputRevision:           curUser,
		LastUserEventScope:          g.lastUserEventScope,
		LastUserEventAtMs:           g.lastUserEventAtMs,
		LastActiveWindow:            g.lastActiveWindow,
		RequiresFreshPicture:        nacked,
	}
}

func (g *DesktopInputGuard) CurrentObservationRevision() int64 {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.observationRev
}

func (g *DesktopInputGuard) CurrentUserInputRevision() int64 {
	g.mu.Lock()
	defer g.mu.Unlock()
	return g.userInputRev
}

func (g *DesktopInputGuard) Reset() {
	g.mu.Lock()
	defer g.mu.Unlock()
	g.activeInjectionDepth = 0
	g.suppressEchoUntilMs = 0
	g.acknowledgedUserRev = g.userInputRev
}

func (g *DesktopInputGuard) StatusMap() map[string]any {
	g.mu.Lock()
	defer g.mu.Unlock()
	var latestUnacked int64
	for i := len(g.advertisedNackTimes) - 1; i >= 0; i-- {
		ts := g.advertisedNackTimes[i]
		if !g.acknowledgedNackTimes[ts] {
			latestUnacked = ts
			break
		}
	}
	return map[string]any{
		"observationRevision":           g.observationRev,
		"userInputRevision":             g.userInputRev,
		"acknowledgedUserRevision":      g.acknowledgedUserRev,
		"interruptedSinceLastObserve":   g.userInputRev > g.acknowledgedUserRev,
		"injecting":                     g.activeInjectionDepth > 0,
		"lastUserEventScope":            g.lastUserEventScope,
		"lastUserEventAtMs":             g.lastUserEventAtMs,
		"lastActiveWindow":              g.lastActiveWindow,
		"lastObservedAtMs":              g.lastObservedAtMs,
		"latestUnacknowledgedNackMs":    latestUnacked,
		"interruptionCount":             g.interruptionCount,
		"moveThresholdPx":               g.moveThresholdPx,
	}
}
