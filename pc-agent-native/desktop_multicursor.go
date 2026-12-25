package main

import (
	"fmt"
	"math"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	multiCursorDefaultAgents      = 16 // 默认 16 个，不设硬上限（maxAgents == 0 表示无上限，用户自由设定）
	multiCursorDefaultConcurrency = 16
	multiCursorDefaultLeaseMs     = 60_000
	multiCursorMaxLeaseMs         = 600_000
	multiCursorDefaultCursorTTL   = 45_000
	multiCursorMaxTrailPoints     = 8
)

// goldenAngleColorHex generates visually distinct saturated colors for unlimited cursor counts (1..N).
func goldenAngleColorHex(index int) string {
	base := []string{
		"#38BDF8", "#22C55E", "#F59E0B", "#A855F7",
		"#F43F5E", "#14B8A6", "#6366F1", "#EC4899",
	}
	if index >= 0 && index < len(base) {
		return base[index]
	}
	// Golden angle (~137.508 deg) spreads unlimited agents evenly across the hue wheel
	h := math.Mod(float64(index)*137.50776405, 360.0)
	s, l := 0.82, 0.56
	c := (1 - math.Abs(2*l-1)) * s
	x := c * (1 - math.Abs(math.Mod(h/60.0, 2)-1))
	m := l - c/2
	var r1, g1, b1 float64
	switch {
	case h < 60:
		r1, g1, b1 = c, x, 0
	case h < 120:
		r1, g1, b1 = x, c, 0
	case h < 180:
		r1, g1, b1 = 0, c, x
	case h < 240:
		r1, g1, b1 = 0, x, c
	case h < 300:
		r1, g1, b1 = x, 0, c
	default:
		r1, g1, b1 = c, 0, x
	}
	r := int(math.Round((r1 + m) * 255))
	g := int(math.Round((g1 + m) * 255))
	b := int(math.Round((b1 + m) * 255))
	return fmt.Sprintf("#%02X%02X%02X", r, g, b)
}

func normalizeAgentID(raw string) string {
	s := strings.TrimSpace(raw)
	runes := []rune(s)
	if len(runes) > 64 {
		return string(runes[:64])
	}
	return s
}

// AgentCursorState represents one colored named virtual cursor belonging to an AI subagent.
type AgentCursorState struct {
	AgentID      string   `json:"agentId"`
	Label        string   `json:"label"`
	Color        string   `json:"color"`
	GroupID      string   `json:"groupId,omitempty"`
	ProviderID   string   `json:"providerId,omitempty"`
	Engine       string   `json:"engine,omitempty"`
	Model        string   `json:"model,omitempty"`
	Role         string   `json:"role,omitempty"`
	Priority     int      `json:"priority,omitempty"`
	Paused       bool     `json:"paused,omitempty"`
	Speed        float64  `json:"speed,omitempty"`      // 0.25..4.0 multiplier (1.0 default)
	BadgeStyle   string   `json:"badgeStyle,omitempty"` // pill | compact | dot | hidden
	X            int      `json:"x"`
	Y            int      `json:"y"`
	Angle        float64  `json:"angle"`
	ActionState  string   `json:"actionState,omitempty"`
	TargetKey    string   `json:"targetKey,omitempty"`
	TargetTitle  string   `json:"targetTitle,omitempty"`
	Trail        [][2]int `json:"trail,omitempty"`
	Epoch        uint64   `json:"-"` // guards against mid-glide resurrection after Remove/Clear
	UpdatedAtMs  int64    `json:"updatedAtMs"`
	ExpiresAtMs  int64    `json:"expiresAtMs"`
}

// TargetLease binds a resolved window (root hwnd/title) or background browser tab exclusively to one agentId.
type TargetLease struct {
	TargetKey   string `json:"targetKey"`
	AgentID     string `json:"agentId"`
	Label       string `json:"label"`
	Hwnd        string `json:"hwnd,omitempty"`
	WindowTitle string `json:"windowTitle,omitempty"`
	TabID       string `json:"tabId,omitempty"`
	ClaimedAtMs int64  `json:"claimedAtMs"`
	ExpiresAtMs int64  `json:"expiresAtMs"`
}

type FocuslessDispatchReq struct {
	Action      string
	Hwnd        string
	WindowTitle string
	X           int
	Y           int
	HasCoords   bool
	Relative    bool
	Button      string
	DoubleClick bool
	Text        string
	Key         string
	DeltaY      int
	ControlName string
}

type FocuslessDispatchResult struct {
	OK          bool           `json:"ok"`
	Mode        string         `json:"mode"`
	FocusStolen bool           `json:"focusStolen"`
	ScreenX     int            `json:"screenX"`
	ScreenY     int            `json:"screenY"`
	RootKey     string         `json:"rootKey,omitempty"`
	Hwnd        string         `json:"hwnd,omitempty"`
	WindowTitle string         `json:"windowTitle,omitempty"`
	Detail      map[string]any `json:"detail,omitempty"`
}

type FocuslessDispatcher interface {
	SupportedMode() string
	Dispatch(req FocuslessDispatchReq, backend OSBackend) (FocuslessDispatchResult, error)
}

type MultiCursorManager struct {
	mu               sync.Mutex
	agents           map[string]*AgentCursorState
	leases           map[string]*TargetLease
	pausedGroups     map[string]bool
	paletteIdx       int
	epoch            uint64
	defaultCount     int // defaults to 16; informational target
	maxAgents        int // 0 = UNLIMITED (no hard cap!)
	concurrencyLimit int // 0 = UNLIMITED (defaults to 16)
	overlay          DesktopOverlay
	dispatcher       FocuslessDispatcher
	animateSteps     int
	animateDurMs     int
}

func NewMultiCursorManager(overlay DesktopOverlay) *MultiCursorManager {
	return &MultiCursorManager{
		agents:           make(map[string]*AgentCursorState),
		leases:           make(map[string]*TargetLease),
		pausedGroups:     make(map[string]bool),
		defaultCount:     multiCursorDefaultAgents,
		maxAgents:        0, // 0 = no hard cap; user chooses freely
		concurrencyLimit: multiCursorDefaultConcurrency,
		overlay:          overlay,
		dispatcher:       NewPlatformFocuslessDispatcher(),
		animateSteps:     8,
		animateDurMs:     120,
	}
}

func canonicalTargetKey(hwnd, windowTitle, tabID string) string {
	if t := strings.TrimSpace(tabID); t != "" {
		return "cdp:" + strings.ToLower(t)
	}
	if h := strings.TrimSpace(hwnd); h != "" {
		// Normalize hex/decimal hwnd string to canonical decimal when numeric
		if n, ok := parseUintAuto(h); ok && n > 0 {
			return fmt.Sprintf("hwnd:%d", n)
		}
		return "hwnd:" + strings.ToLower(h)
	}
	if w := strings.TrimSpace(windowTitle); w != "" {
		return "title:" + strings.ToLower(w)
	}
	return ""
}

func parseUintAuto(s string) (uint64, bool) {
	s = strings.TrimSpace(s)
	if s == "" {
		return 0, false
	}
	var base uint64 = 10
	if strings.HasPrefix(s, "0x") || strings.HasPrefix(s, "0X") {
		base = 16
		s = s[2:]
	}
	if s == "" {
		return 0, false
	}
	var val uint64
	for i := 0; i < len(s); i++ {
		c := s[i]
		var d uint64
		switch {
		case c >= '0' && c <= '9':
			d = uint64(c - '0')
		case base == 16 && c >= 'a' && c <= 'f':
			d = uint64(c-'a') + 10
		case base == 16 && c >= 'A' && c <= 'F':
			d = uint64(c-'A') + 10
		default:
			return 0, false
		}
		val = val*base + d
	}
	return val, true
}

func isHardDeniedMultiCursorTarget(nameOrTitle string) bool {
	low := strings.ToLower(strings.TrimSpace(nameOrTitle))
	if low == "" {
		return false
	}
	for _, tok := range hardDenyDesktopAppTokens {
		if tok != "" && strings.Contains(low, tok) {
			return true
		}
	}
	return false
}

// Configure allows setting desired cursor count (default 16, NO hard cap) and concurrencyLimit (0 = unlimited).
func (m *MultiCursorManager) Configure(totalCursors, concurrencyLimit int) map[string]any {
	m.mu.Lock()
	if totalCursors >= 1 {
		m.defaultCount = totalCursors
	}
	if concurrencyLimit >= 0 {
		m.concurrencyLimit = concurrencyLimit
	}
	defCnt := m.defaultCount
	conc := m.concurrencyLimit
	maxAg := m.maxAgents
	m.mu.Unlock()
	return map[string]any{
		"ok":               true,
		"defaultCursors":   defCnt,
		"maxAgents":        maxAg, // 0 means unlimited
		"unlimited":        maxAg == 0,
		"concurrencyLimit": conc,
	}
}

func (m *MultiCursorManager) pruneExpiredLocked(now int64) []string {
	for k, lease := range m.leases {
		if lease.ExpiresAtMs > 0 && lease.ExpiresAtMs <= now {
			delete(m.leases, k)
		}
	}
	var removedIDs []string
	for id, ag := range m.agents {
		if ag.ExpiresAtMs > 0 && ag.ExpiresAtMs <= now {
			delete(m.agents, id)
			removedIDs = append(removedIDs, id)
			for lk, lease := range m.leases {
				if lease.AgentID == id {
					delete(m.leases, lk)
				}
			}
		}
	}
	return removedIDs
}

func (m *MultiCursorManager) syncRemovalsToOverlay(ids []string) {
	if m.overlay == nil || len(ids) == 0 {
		return
	}
	for _, id := range ids {
		m.overlay.RemoveAgentCursor(id)
	}
}

func (m *MultiCursorManager) ensureAgentLocked(agentID string, meta map[string]any, ttlMs int64, now int64) (*AgentCursorState, error) {
	id := normalizeAgentID(agentID)
	if id == "" {
		return nil, fmt.Errorf("agentId 不能为空")
	}
	if ttlMs <= 0 {
		ttlMs = multiCursorDefaultCursorTTL
	}
	if ttlMs > multiCursorMaxLeaseMs {
		ttlMs = multiCursorMaxLeaseMs
	}
	applyMeta := func(ag *AgentCursorState) {
		if meta == nil {
			return
		}
		if v := strings.TrimSpace(paramStr(meta, "label", "")); v != "" {
			ag.Label = v
		}
		if v := strings.TrimSpace(paramStr(meta, "color", "")); v != "" {
			ag.Color = v
		}
		if _, has := meta["groupId"]; has {
			ag.GroupID = strings.TrimSpace(paramStr(meta, "groupId", ""))
		}
		if _, has := meta["providerId"]; has {
			ag.ProviderID = strings.TrimSpace(paramStr(meta, "providerId", ""))
		}
		if _, has := meta["engine"]; has {
			ag.Engine = strings.TrimSpace(paramStr(meta, "engine", ""))
		}
		if _, has := meta["model"]; has {
			ag.Model = strings.TrimSpace(paramStr(meta, "model", ""))
		}
		if _, has := meta["role"]; has {
			ag.Role = strings.TrimSpace(paramStr(meta, "role", ""))
		}
		if _, has := meta["priority"]; has {
			ag.Priority = paramInt(meta, "priority", ag.Priority)
		}
		if _, has := meta["paused"]; has {
			ag.Paused = paramBool(meta, "paused", ag.Paused)
		}
		if _, has := meta["speed"]; has {
			sp := paramFloat(meta, "speed", 1.0)
			if sp < 0.25 {
				sp = 0.25
			}
			if sp > 4.0 {
				sp = 4.0
			}
			ag.Speed = sp
		}
		if v := strings.ToLower(strings.TrimSpace(paramStr(meta, "badgeStyle", ""))); v == "pill" || v == "compact" || v == "dot" || v == "hidden" {
			ag.BadgeStyle = v
		}
	}

	if cur, ok := m.agents[id]; ok {
		applyMeta(cur)
		cur.UpdatedAtMs = now
		cur.ExpiresAtMs = now + ttlMs
		return cur, nil
	}
	if m.maxAgents > 0 && len(m.agents) >= m.maxAgents {
		return nil, fmt.Errorf("并发多光标 Agent 数量已达配置上限 (%d)", m.maxAgents)
	}
	ag := &AgentCursorState{
		AgentID:     id,
		Label:       id,
		Color:       goldenAngleColorHex(m.paletteIdx),
		Speed:       1.0,
		BadgeStyle:  "pill",
		ActionState: "idle",
		Epoch:       m.epoch,
		UpdatedAtMs: now,
		ExpiresAtMs: now + ttlMs,
	}
	m.paletteIdx++
	applyMeta(ag)
	m.agents[id] = ag
	return ag, nil
}

// SpawnOrUpdate registers or updates a colored named AI cursor (supports unlimited agents!).
func (m *MultiCursorManager) SpawnOrUpdate(agentID string, meta map[string]any, x, y int, hasPos bool, ttlMs int64) (AgentCursorState, error) {
	now := time.Now().UnixMilli()
	m.mu.Lock()
	expired := m.pruneExpiredLocked(now)
	ag, err := m.ensureAgentLocked(agentID, meta, ttlMs, now)
	if err != nil {
		m.mu.Unlock()
		m.syncRemovalsToOverlay(expired)
		return AgentCursorState{}, err
	}
	if hasPos {
		ag.X = x
		ag.Y = y
	}
	snap := *ag
	snap.Trail = append([][2]int(nil), ag.Trail...)
	ov := m.overlay
	m.mu.Unlock()
	m.syncRemovalsToOverlay(expired)
	if ov != nil && (hasPos || snap.X != 0 || snap.Y != 0) {
		ov.UpsertAgentCursor(snap)
	}
	return snap, nil
}

// SetGroupPaused pauses or resumes every cursor belonging to groupID.
func (m *MultiCursorManager) SetGroupPaused(groupID string, paused bool) map[string]any {
	gid := strings.TrimSpace(groupID)
	now := time.Now().UnixMilli()
	m.mu.Lock()
	if gid != "" {
		if paused {
			m.pausedGroups[gid] = true
		} else {
			delete(m.pausedGroups, gid)
		}
	}
	affected := 0
	var updated []AgentCursorState
	for _, ag := range m.agents {
		if gid == "" || ag.GroupID == gid {
			ag.Paused = paused
			ag.UpdatedAtMs = now
			affected++
			cp := *ag
			cp.Trail = append([][2]int(nil), ag.Trail...)
			updated = append(updated, cp)
		}
	}
	ov := m.overlay
	m.mu.Unlock()
	if ov != nil {
		for _, c := range updated {
			if c.X != 0 || c.Y != 0 {
				ov.UpsertAgentCursor(c)
			}
		}
	}
	return map[string]any{"ok": true, "groupId": gid, "paused": paused, "affected": affected}
}

// ClearGroup removes all cursors and leases in groupID.
func (m *MultiCursorManager) ClearGroup(groupID string) map[string]any {
	gid := strings.TrimSpace(groupID)
	if gid == "" {
		return m.Clear()
	}
	m.mu.Lock()
	delete(m.pausedGroups, gid)
	var removedIDs []string
	released := 0
	for id, ag := range m.agents {
		if ag.GroupID == gid {
			delete(m.agents, id)
			removedIDs = append(removedIDs, id)
			for lk, l := range m.leases {
				if l.AgentID == id {
					delete(m.leases, lk)
					released++
				}
			}
		}
	}
	m.mu.Unlock()
	m.syncRemovalsToOverlay(removedIDs)
	return map[string]any{"ok": true, "groupId": gid, "clearedCursors": len(removedIDs), "clearedLeases": released}
}

func (m *MultiCursorManager) isAgentPausedLocked(ag *AgentCursorState) bool {
	if ag == nil {
		return false
	}
	if ag.Paused {
		return true
	}
	return ag.GroupID != "" && m.pausedGroups[ag.GroupID]
}

// ClaimTarget acquires an exclusive TTL lease on a window or browser tab for agentID.
func (m *MultiCursorManager) ClaimTarget(agentID string, meta map[string]any, hwnd, windowTitle, tabID string, leaseMs int64) (map[string]any, error) {
	if isHardDeniedMultiCursorTarget(windowTitle) {
		return nil, fmt.Errorf("安全策略禁止多光标代理接管敏感/密码管理窗口: %s", windowTitle)
	}
	tKey := canonicalTargetKey(hwnd, windowTitle, tabID)
	if tKey == "" {
		return nil, fmt.Errorf("claim 需要提供 hwnd、windowTitle 或 tabId 至少一项")
	}
	if leaseMs <= 0 {
		leaseMs = multiCursorDefaultLeaseMs
	}
	if leaseMs > multiCursorMaxLeaseMs {
		leaseMs = multiCursorMaxLeaseMs
	}
	now := time.Now().UnixMilli()
	m.mu.Lock()
	expired := m.pruneExpiredLocked(now)
	ag, err := m.ensureAgentLocked(agentID, meta, leaseMs, now)
	if err != nil {
		m.mu.Unlock()
		m.syncRemovalsToOverlay(expired)
		return nil, err
	}
	// Check both exact key AND cross-key aliasing (same Hwnd or same normalized WindowTitle)
	normTitle := strings.ToLower(strings.TrimSpace(windowTitle))
	normHwnd := canonicalTargetKey(hwnd, "", "")
	for _, existing := range m.leases {
		if existing.AgentID == ag.AgentID {
			continue
		}
		aliasHit := existing.TargetKey == tKey ||
			(normHwnd != "" && canonicalTargetKey(existing.Hwnd, "", "") == normHwnd) ||
			(normTitle != "" && existing.WindowTitle != "" && strings.ToLower(existing.WindowTitle) == normTitle)
		if aliasHit {
			conflict := *existing
			m.mu.Unlock()
			m.syncRemovalsToOverlay(expired)
			return map[string]any{
				"ok":           false,
				"conflict":     true,
				"code":         "target_lease_conflict",
				"targetKey":    tKey,
				"ownerAgentId": conflict.AgentID,
				"ownerLabel":   conflict.Label,
				"expiresAtMs":  conflict.ExpiresAtMs,
				"error":        fmt.Sprintf("目标窗口 %s 正由 %s (%s) 独占操作", tKey, conflict.Label, conflict.AgentID),
			}, nil
		}
	}
	lease := &TargetLease{
		TargetKey:   tKey,
		AgentID:     ag.AgentID,
		Label:       ag.Label,
		Hwnd:        strings.TrimSpace(hwnd),
		WindowTitle: strings.TrimSpace(windowTitle),
		TabID:       strings.TrimSpace(tabID),
		ClaimedAtMs: now,
		ExpiresAtMs: now + leaseMs,
	}
	m.leases[tKey] = lease
	ag.TargetKey = tKey
	ag.TargetTitle = strings.TrimSpace(windowTitle)
	if ag.TargetTitle == "" {
		ag.TargetTitle = tKey
	}
	ag.UpdatedAtMs = now
	ag.ExpiresAtMs = now + leaseMs
	leaseSnap := *lease
	agSnap := *ag
	m.mu.Unlock()
	m.syncRemovalsToOverlay(expired)
	return map[string]any{
		"ok":     true,
		"lease":  leaseSnap,
		"cursor": agSnap,
	}, nil
}

// ReleaseTarget requires matching owner agentId (or explicit force=true) and clears owner's TargetKey.
func (m *MultiCursorManager) ReleaseTarget(agentID, hwnd, windowTitle, tabID string, force bool) map[string]any {
	id := normalizeAgentID(agentID)
	tKey := canonicalTargetKey(hwnd, windowTitle, tabID)
	released := 0
	m.mu.Lock()
	if tKey != "" {
		if l, ok := m.leases[tKey]; ok && (force || (id != "" && l.AgentID == id)) {
			ownerID := l.AgentID
			delete(m.leases, tKey)
			released++
			if owner, ok := m.agents[ownerID]; ok && owner.TargetKey == tKey {
				owner.TargetKey = ""
				owner.TargetTitle = ""
			}
		}
	} else if id != "" {
		for k, l := range m.leases {
			if l.AgentID == id {
				delete(m.leases, k)
				released++
			}
		}
		if ag, ok := m.agents[id]; ok {
			ag.TargetKey = ""
			ag.TargetTitle = ""
		}
	}
	m.mu.Unlock()
	return map[string]any{"ok": true, "released": released, "agentId": id}
}

func (m *MultiCursorManager) checkLeaseOrAutoClaim(agentID string, meta map[string]any, hwnd, windowTitle, tabID string) (map[string]any, bool, error) {
	tKey := canonicalTargetKey(hwnd, windowTitle, tabID)
	if tKey == "" {
		return nil, false, nil
	}
	id := normalizeAgentID(agentID)
	now := time.Now().UnixMilli()
	m.mu.Lock()
	existing := m.leases[tKey]
	alreadyOwned := existing != nil && existing.AgentID == id && (existing.ExpiresAtMs == 0 || existing.ExpiresAtMs > now)
	m.mu.Unlock()
	res, err := m.ClaimTarget(id, meta, hwnd, windowTitle, tabID, multiCursorDefaultLeaseMs)
	if err != nil {
		return nil, false, err
	}
	if conflict, _ := res["conflict"].(bool); conflict {
		return res, false, nil
	}
	return nil, !alreadyOwned, nil
}

// GlideCursor smoothly animates a single agent's virtual cursor along a cubic Bezier curve.
// Epoch check ensures Clear()/RemoveAgent() mid-glide NEVER resurrects a deleted cursor!
func (m *MultiCursorManager) GlideCursor(agentID string, meta map[string]any, actionState string, toX, toY int, ttlMs int64) (AgentCursorState, error) {
	id := normalizeAgentID(agentID)
	now := time.Now().UnixMilli()
	m.mu.Lock()
	expired := m.pruneExpiredLocked(now)
	ag, err := m.ensureAgentLocked(id, meta, ttlMs, now)
	if err != nil {
		m.mu.Unlock()
		m.syncRemovalsToOverlay(expired)
		return AgentCursorState{}, err
	}
	fromX, fromY := ag.X, ag.Y
	speed := ag.Speed
	if speed <= 0 {
		speed = 1.0
	}
	agEpoch := ag.Epoch
	hasOrigin := fromX != 0 || fromY != 0
	steps := m.animateSteps
	durMs := int(math.Round(float64(m.animateDurMs) / speed))
	ov := m.overlay
	m.mu.Unlock()
	m.syncRemovalsToOverlay(expired)

	if !hasOrigin || steps <= 1 || durMs <= 0 || math.Hypot(float64(toX-fromX), float64(toY-fromY)) < 6 {
		snap, _ := m.commitCursorPosIfLive(id, agEpoch, toX, toY, actionState, ttlMs)
		return snap, nil
	}

	dx := float64(toX - fromX)
	dy := float64(toY - fromY)
	dist := math.Hypot(dx, dy)
	arc := math.Min(48.0, dist*0.18)
	nx, ny := -dy/dist, dx/dist
	c1x := float64(fromX) + dx*0.33 + nx*arc
	c1y := float64(fromY) + dy*0.33 + ny*arc
	c2x := float64(fromX) + dx*0.66 + nx*arc*0.4
	c2y := float64(fromY) + dy*0.66 + ny*arc*0.4

	stepSleep := time.Duration(durMs/steps) * time.Millisecond
	var last AgentCursorState
	for i := 1; i <= steps; i++ {
		t := float64(i) / float64(steps)
		u := 1.0 - math.Pow(1.0-t, 3)
		inv := 1.0 - u
		px := int(math.Round(inv*inv*inv*float64(fromX) + 3*inv*inv*u*c1x + 3*inv*u*u*c2x + u*u*u*float64(toX)))
		py := int(math.Round(inv*inv*inv*float64(fromY) + 3*inv*inv*u*c1y + 3*inv*u*u*c2y + u*u*u*float64(toY)))
		st := "moving"
		if i == steps && actionState != "" {
			st = actionState
		}
		snap, alive := m.commitCursorPosIfLive(id, agEpoch, px, py, st, ttlMs)
		if !alive {
			// Agent was removed or swarm cleared mid-glide: stop immediately without resurrecting!
			return AgentCursorState{}, nil
		}
		last = snap
		if ov != nil && i < steps && stepSleep > 0 {
			time.Sleep(stepSleep)
		}
	}
	return last, nil
}

func (m *MultiCursorManager) commitCursorPosIfLive(agentID string, expectedEpoch uint64, x, y int, actionState string, ttlMs int64) (AgentCursorState, bool) {
	now := time.Now().UnixMilli()
	if ttlMs <= 0 {
		ttlMs = multiCursorDefaultCursorTTL
	}
	m.mu.Lock()
	ag, ok := m.agents[agentID]
	if !ok || ag.Epoch != expectedEpoch {
		m.mu.Unlock()
		return AgentCursorState{}, false
	}
	dx, dy := float64(x-ag.X), float64(y-ag.Y)
	if math.Hypot(dx, dy) > 2 {
		ag.Angle = math.Atan2(dy, dx) * 180.0 / math.Pi
	}
	ag.X = x
	ag.Y = y
	if actionState != "" {
		ag.ActionState = actionState
	}
	ag.Trail = append(ag.Trail, [2]int{x, y})
	if len(ag.Trail) > multiCursorMaxTrailPoints {
		ag.Trail = ag.Trail[len(ag.Trail)-multiCursorMaxTrailPoints:]
	}
	ag.UpdatedAtMs = now
	ag.ExpiresAtMs = now + ttlMs
	snap := *ag
	snap.Trail = append([][2]int(nil), ag.Trail...)
	ov := m.overlay
	m.mu.Unlock()
	if ov != nil {
		ov.UpsertAgentCursor(snap)
	}
	return snap, true
}

func (m *MultiCursorManager) RemoveAgent(agentID string) map[string]any {
	id := normalizeAgentID(agentID)
	m.mu.Lock()
	_, existed := m.agents[id]
	delete(m.agents, id)
	released := 0
	for k, l := range m.leases {
		if l.AgentID == id {
			delete(m.leases, k)
			released++
		}
	}
	ov := m.overlay
	m.mu.Unlock()
	if ov != nil {
		ov.RemoveAgentCursor(id)
	}
	return map[string]any{"ok": true, "agentId": id, "removed": existed, "releasedLeases": released}
}

func (m *MultiCursorManager) Clear() map[string]any {
	m.mu.Lock()
	m.epoch++
	cnt := len(m.agents)
	leaseCnt := len(m.leases)
	clear(m.agents)
	clear(m.leases)
	clear(m.pausedGroups)
	ov := m.overlay
	m.mu.Unlock()
	if ov != nil {
		ov.ClearAgentCursors()
	}
	return map[string]any{"ok": true, "clearedCursors": cnt, "clearedLeases": leaseCnt}
}

func (m *MultiCursorManager) Status() map[string]any {
	now := time.Now().UnixMilli()
	m.mu.Lock()
	expired := m.pruneExpiredLocked(now)
	cursors := make([]AgentCursorState, 0, len(m.agents))
	for _, ag := range m.agents {
		cp := *ag
		cp.Trail = append([][2]int(nil), ag.Trail...)
		cursors = append(cursors, cp)
	}
	sort.Slice(cursors, func(i, j int) bool { return cursors[i].AgentID < cursors[j].AgentID })
	leases := make([]TargetLease, 0, len(m.leases))
	for _, l := range m.leases {
		leases = append(leases, *l)
	}
	sort.Slice(leases, func(i, j int) bool { return leases[i].TargetKey < leases[j].TargetKey })
	pausedGroups := make([]string, 0, len(m.pausedGroups))
	for g := range m.pausedGroups {
		pausedGroups = append(pausedGroups, g)
	}
	sort.Strings(pausedGroups)
	mode := "virtual_only"
	if m.dispatcher != nil {
		mode = m.dispatcher.SupportedMode()
	}
	ovSupported := m.overlay != nil && m.overlay.Supported()
	defCount := m.defaultCount
	maxAg := m.maxAgents
	conc := m.concurrencyLimit
	m.mu.Unlock()
	m.syncRemovalsToOverlay(expired)
	return map[string]any{
		"ok":               true,
		"focuslessMode":    mode,
		"overlaySupported": ovSupported,
		"defaultCursors":   defCount,
		"maxAgents":        maxAg, // 0 = unlimited
		"unlimited":        maxAg == 0,
		"concurrencyLimit": conc,
		"activeCursors":    len(cursors),
		"activeLeases":     len(leases),
		"pausedGroups":     pausedGroups,
		"cursors":          cursors,
		"leases":           leases,
	}
}

func (m *MultiCursorManager) resolveTargetForAgent(agentID, hwnd, windowTitle, tabID string) (string, string, string) {
	if hwnd != "" || windowTitle != "" || tabID != "" {
		return hwnd, windowTitle, tabID
	}
	id := normalizeAgentID(agentID)
	now := time.Now().UnixMilli()
	m.mu.Lock()
	defer m.mu.Unlock()
	if ag := m.agents[id]; ag != nil && ag.TargetKey != "" {
		if l := m.leases[ag.TargetKey]; l != nil && l.AgentID == id && (l.ExpiresAtMs == 0 || l.ExpiresAtMs > now) {
			return l.Hwnd, l.WindowTitle, l.TabID
		}
	}
	return "", "", ""
}

func (a *DesktopAgent) handleMultiCursorRPC(params map[string]any) (map[string]any, error) {
	if a.multiCursor == nil {
		return nil, fmt.Errorf("多光标引擎尚未初始化")
	}
	if a.stopFileExists() {
		return nil, fmt.Errorf("电脑端已急停，拒绝执行多光标操作")
	}
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", paramStr(params, "operation", "status"))))
	if act == "" {
		act = "status"
	}
	switch act {
	case "status", "list", "swarm_status":
		return a.multiCursor.Status(), nil
	case "configure":
		total := paramInt(params, "totalCursors", 0)
		conc := -1
		if _, has := params["concurrencyLimit"]; has {
			conc = paramInt(params, "concurrencyLimit", multiCursorDefaultConcurrency)
		}
		return a.multiCursor.Configure(total, conc), nil
	case "clear":
		return a.multiCursor.Clear(), nil
	case "group_pause":
		return a.multiCursor.SetGroupPaused(paramStr(params, "groupId", ""), true), nil
	case "group_resume":
		return a.multiCursor.SetGroupPaused(paramStr(params, "groupId", ""), false), nil
	case "group_clear":
		return a.multiCursor.ClearGroup(paramStr(params, "groupId", "")), nil
	case "cursor_pause":
		paramsCopy := map[string]any{"paused": true}
		cur, err := a.multiCursor.SpawnOrUpdate(paramStr(params, "agentId", ""), paramsCopy, 0, 0, false, int64(paramInt(params, "ttlMs", multiCursorDefaultCursorTTL)))
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "cursor": cur}, nil
	case "cursor_resume":
		paramsCopy := map[string]any{"paused": false}
		cur, err := a.multiCursor.SpawnOrUpdate(paramStr(params, "agentId", ""), paramsCopy, 0, 0, false, int64(paramInt(params, "ttlMs", multiCursorDefaultCursorTTL)))
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "cursor": cur}, nil
	case "remove":
		return a.multiCursor.RemoveAgent(paramStr(params, "agentId", "")), nil
	case "spawn", "cursor_update":
		agentID := paramStr(params, "agentId", "")
		_, hasX := params["x"]
		_, hasY := params["y"]
		ttlMs := int64(paramInt(params, "ttlMs", multiCursorDefaultCursorTTL))
		cur, err := a.multiCursor.SpawnOrUpdate(
			agentID,
			params,
			paramInt(params, "x", 0),
			paramInt(params, "y", 0),
			hasX || hasY,
			ttlMs,
		)
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "cursor": cur}, nil
	case "claim":
		return a.multiCursor.ClaimTarget(
			paramStr(params, "agentId", ""),
			params,
			paramStr(params, "hwnd", ""),
			paramStr(params, "windowTitle", ""),
			paramStr(params, "tabId", ""),
			int64(paramInt(params, "leaseMs", multiCursorDefaultLeaseMs)),
		)
	case "release":
		return a.multiCursor.ReleaseTarget(
			paramStr(params, "agentId", ""),
			paramStr(params, "hwnd", ""),
			paramStr(params, "windowTitle", ""),
			paramStr(params, "tabId", ""),
			paramBool(params, "force", false),
		), nil
	case "move":
		agentID := paramStr(params, "agentId", "")
		_, _, _, _, mons := a.snapshotDesktopContext()
		x, y := resolveMonitorCoords(params, mons, paramFloat(params, "x", 0), paramFloat(params, "y", 0))
		cur, err := a.multiCursor.GlideCursor(
			agentID,
			params,
			paramStr(params, "state", "moving"),
			x, y,
			int64(paramInt(params, "ttlMs", multiCursorDefaultCursorTTL)),
		)
		if err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "cursor": cur, "focusStolen": false}, nil
	case "click", "double_click", "right_click", "type", "key", "scroll", "click_control":
		return a.executeFocuslessAgentAction(act, params)
	case "browser":
		return a.executeMultiCursorBrowserAction(params)
	case "batch":
		return a.executeMultiCursorBatch(params)
	default:
		return nil, fmt.Errorf("未知多光标操作: %s", act)
	}
}

func (a *DesktopAgent) executeFocuslessAgentAction(act string, params map[string]any) (map[string]any, error) {
	agentID := normalizeAgentID(paramStr(params, "agentId", ""))
	if agentID == "" {
		return nil, fmt.Errorf("多光标操作 %s 必须指定 agentId", act)
	}
	// Check paused status before executing
	a.multiCursor.mu.Lock()
	paused := a.multiCursor.isAgentPausedLocked(a.multiCursor.agents[agentID])
	a.multiCursor.mu.Unlock()
	if paused {
		return map[string]any{"ok": false, "paused": true, "agentId": agentID, "error": "该光标或所属编队已暂停"}, nil
	}

	ttlMs := int64(paramInt(params, "ttlMs", multiCursorDefaultCursorTTL))
	hwnd := paramStr(params, "hwnd", "")
	winTitle := paramStr(params, "windowTitle", "")
	tabID := paramStr(params, "tabId", "")
	hwnd, winTitle, tabID = a.multiCursor.resolveTargetForAgent(agentID, hwnd, winTitle, tabID)
	if isHardDeniedMultiCursorTarget(winTitle) {
		return nil, fmt.Errorf("安全策略禁止多光标代理操作敏感窗口: %s", winTitle)
	}
	conflict, autoClaimed, err := a.multiCursor.checkLeaseOrAutoClaim(agentID, params, hwnd, winTitle, tabID)
	if err != nil {
		return nil, err
	}
	if conflict != nil {
		return conflict, nil
	}

	_, _, _, _, mons := a.snapshotDesktopContext()
	_, hasX := params["x"]
	_, hasY := params["y"]
	x, y := resolveMonitorCoords(params, mons, paramFloat(params, "x", 0), paramFloat(params, "y", 0))
	req := FocuslessDispatchReq{
		Action:      act,
		Hwnd:        hwnd,
		WindowTitle: winTitle,
		X:           x,
		Y:           y,
		HasCoords:   hasX || hasY,
		Relative:    paramBool(params, "relative", false),
		Button:      paramStr(params, "button", "left"),
		DoubleClick: act == "double_click" || paramBool(params, "doubleClick", false),
		Text:        paramStr(params, "text", ""),
		Key:         paramStr(params, "key", ""),
		DeltaY:      paramInt(params, "deltaY", -3),
		ControlName: paramStr(params, "controlName", paramStr(params, "clickName", "")),
	}
	if act == "right_click" {
		req.Button = "right"
	}

	res, err := a.multiCursor.dispatcher.Dispatch(req, a.backend)
	if err != nil {
		if autoClaimed {
			a.multiCursor.ReleaseTarget(agentID, hwnd, winTitle, tabID, false)
		}
		return nil, err
	}
	stateLabel := act
	if act == "click" || act == "double_click" || act == "right_click" || act == "click_control" {
		stateLabel = "clicking"
	} else if act == "type" || act == "key" {
		stateLabel = "typing"
	}
	curX, curY := res.ScreenX, res.ScreenY
	if curX == 0 && curY == 0 && (hasX || hasY) {
		curX, curY = x, y
	}
	cur, _ := a.multiCursor.GlideCursor(agentID, params, stateLabel, curX, curY, ttlMs)
	return map[string]any{
		"ok":          res.OK,
		"agentId":     agentID,
		"action":      act,
		"mode":        res.Mode,
		"focusStolen": res.FocusStolen,
		"rootKey":     res.RootKey,
		"hwnd":        res.Hwnd,
		"windowTitle": res.WindowTitle,
		"screenX":     curX,
		"screenY":     curY,
		"cursor":      cur,
		"detail":      res.Detail,
	}, nil
}

func (a *DesktopAgent) executeMultiCursorBrowserAction(params map[string]any) (map[string]any, error) {
	agentID := normalizeAgentID(paramStr(params, "agentId", ""))
	if agentID == "" {
		return nil, fmt.Errorf("多光标浏览器操作必须指定 agentId")
	}
	a.multiCursor.mu.Lock()
	paused := a.multiCursor.isAgentPausedLocked(a.multiCursor.agents[agentID])
	a.multiCursor.mu.Unlock()
	if paused {
		return map[string]any{"ok": false, "paused": true, "agentId": agentID, "error": "该光标或所属编队已暂停"}, nil
	}
	// Resolve tabId / targetId consistently so isolated CDP receives `targetId` AND lease keys match!
	tabID := strings.TrimSpace(paramStr(params, "targetId", paramStr(params, "tabId", paramStr(params, "url", "default"))))
	conflict, autoClaimed, err := a.multiCursor.checkLeaseOrAutoClaim(agentID, params, "", "", tabID)
	if err != nil {
		return nil, err
	}
	if conflict != nil {
		return conflict, nil
	}
	browserParams := make(map[string]any, len(params)+2)
	for k, v := range params {
		browserParams[k] = v
	}
	browserParams["action"] = paramStr(params, "browserAction", "snapshot")
	if tabID != "" && tabID != "default" && paramStr(browserParams, "targetId", "") == "" {
		browserParams["targetId"] = tabID
	}
	cdpPort := a.configSnapshot().CDPPort
	res, err := handleBrowserCDPMode(browserParams, cdpPort, true)
	if err != nil {
		if autoClaimed {
			a.multiCursor.ReleaseTarget(agentID, "", "", tabID, false)
		}
		return nil, err
	}
	if _, hasX := params["x"]; hasX {
		_, _ = a.multiCursor.GlideCursor(agentID, params, "browser", paramInt(params, "x", 0), paramInt(params, "y", 0), multiCursorDefaultCursorTTL)
	}
	return map[string]any{
		"ok":          true,
		"agentId":     agentID,
		"mode":        "cdp_background",
		"focusStolen": false,
		"tabId":       tabID,
		"result":      res,
	}, nil
}

// executeMultiCursorBatch groups steps into per-agent FIFO queues (guaranteeing strict intra-agent ordering
// with ZERO race!) and runs distinct agents in parallel under configurable concurrencyLimit (0 = unlimited).
// Global barrier ops (`clear`/`status`/`group_*`) drain active waves first so they never race live actions.
func (a *DesktopAgent) executeMultiCursorBatch(params map[string]any) (map[string]any, error) {
	rawSteps, ok := params["steps"].([]any)
	if !ok || len(rawSteps) == 0 {
		return nil, fmt.Errorf("batch 必须提供非空 steps 数组")
	}
	type indexedStep struct {
		idx     int
		agentID string
		step    map[string]any
		global  bool
	}
	results := make([]map[string]any, len(rawSteps))
	var wave []indexedStep

	a.multiCursor.mu.Lock()
	concLimit := a.multiCursor.concurrencyLimit
	a.multiCursor.mu.Unlock()
	if _, has := params["concurrencyLimit"]; has {
		concLimit = paramInt(params, "concurrencyLimit", concLimit)
	}

	runWave := func(items []indexedStep) {
		if len(items) == 0 {
			return
		}
		// Group into per-agent FIFO slices so each agent executes its own steps strictly in array order!
		byAgent := make(map[string][]indexedStep)
		agentOrder := make([]string, 0)
		for _, it := range items {
			if _, exists := byAgent[it.agentID]; !exists {
				agentOrder = append(agentOrder, it.agentID)
			}
			byAgent[it.agentID] = append(byAgent[it.agentID], it)
		}
		workerCap := len(agentOrder)
		if concLimit > 0 && workerCap > concLimit {
			workerCap = concLimit
		}
		if workerCap < 1 {
			workerCap = 1
		}
		sem := make(chan struct{}, workerCap)
		var wg sync.WaitGroup
		for _, aid := range agentOrder {
			fifo := byAgent[aid]
			wg.Add(1)
			sem <- struct{}{}
			go func(queue []indexedStep) {
				defer wg.Done()
				defer func() { <-sem }()
				for _, q := range queue {
					if a.stopFileExists() {
						results[q.idx] = map[string]any{"ok": false, "index": q.idx, "agentId": q.agentID, "error": "电脑端已急停"}
						continue
					}
					if err := checkDesktopAppTier("pc/multicursor", q.step); err != nil {
						results[q.idx] = map[string]any{"ok": false, "index": q.idx, "agentId": q.agentID, "error": err.Error()}
						continue
					}
					out, err := a.handleMultiCursorRPC(q.step)
					if err != nil {
						results[q.idx] = map[string]any{"ok": false, "index": q.idx, "agentId": q.agentID, "error": err.Error()}
						continue
					}
					outCopy := make(map[string]any, len(out)+2)
					for k, v := range out {
						outCopy[k] = v
					}
					outCopy["index"] = q.idx
					results[q.idx] = outCopy
				}
			}(fifo)
		}
		wg.Wait()
	}

	isGlobalBarrierOp := func(act string) bool {
		switch act {
		case "clear", "status", "list", "swarm_status", "configure", "group_pause", "group_resume", "group_clear":
			return true
		default:
			return false
		}
	}

	for i, item := range rawSteps {
		stepMap, ok := item.(map[string]any)
		if !ok {
			results[i] = map[string]any{"ok": false, "index": i, "error": "步骤格式无效"}
			continue
		}
		stAct := strings.ToLower(strings.TrimSpace(paramStr(stepMap, "action", "")))
		if stAct == "batch" {
			results[i] = map[string]any{"ok": false, "index": i, "error": "禁止嵌套 batch"}
			continue
		}
		if isGlobalBarrierOp(stAct) {
			runWave(wave)
			wave = wave[:0]
			out, err := a.handleMultiCursorRPC(stepMap)
			if err != nil {
				results[i] = map[string]any{"ok": false, "index": i, "error": err.Error()}
			} else {
				outCopy := make(map[string]any, len(out)+1)
				for k, v := range out {
					outCopy[k] = v
				}
				outCopy["index"] = i
				results[i] = outCopy
			}
			continue
		}
		aid := normalizeAgentID(paramStr(stepMap, "agentId", ""))
		if aid == "" {
			aid = fmt.Sprintf("agent-%d", i)
			cloned := make(map[string]any, len(stepMap)+1)
			for k, v := range stepMap {
				cloned[k] = v
			}
			cloned["agentId"] = aid
			stepMap = cloned
		}
		wave = append(wave, indexedStep{idx: i, agentID: aid, step: stepMap})
	}
	runWave(wave)

	okCount := 0
	for _, r := range results {
		if ok, _ := r["ok"].(bool); ok {
			okCount++
		}
	}
	return map[string]any{
		"ok":          okCount == len(results),
		"total":       len(results),
		"succeeded":   okCount,
		"focusStolen": false,
		"results":     results,
		"status":      a.multiCursor.Status(),
	}, nil
}
