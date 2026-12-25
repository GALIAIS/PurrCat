//go:build windows

package main

import (
	"math"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

var (
	pSetLayeredWindowAttr     = modUser32.NewProc("SetLayeredWindowAttributes")
	pSetWindowDisplayAffinity = modUser32.NewProc("SetWindowDisplayAffinity")
	pInvalidateRect           = modUser32.NewProc("InvalidateRect")
	pBeginPaint               = modUser32.NewProc("BeginPaint")
	pEndPaint                 = modUser32.NewProc("EndPaint")
	pFillRect                 = modUser32.NewProc("FillRect")
	pCreateSolidBrush         = modGdi32.NewProc("CreateSolidBrush")
	pCreatePen                = modGdi32.NewProc("CreatePen")
	pGetStockObject           = modGdi32.NewProc("GetStockObject")
	pRoundRect                = modGdi32.NewProc("RoundRect")
	pEllipse                  = modGdi32.NewProc("Ellipse")
	pPolygon                  = modGdi32.NewProc("Polygon")
	pMoveToEx                 = modGdi32.NewProc("MoveToEx")
	pLineTo                   = modGdi32.NewProc("LineTo")
	pSetBkMode                = modGdi32.NewProc("SetBkMode")
	pSetTextColor             = modGdi32.NewProc("SetTextColor")
	pTextOutW                 = modGdi32.NewProc("TextOutW")
	pGetTextExtentPoint32W    = modGdi32.NewProc("GetTextExtentPoint32W")
	pSetTimer                 = modUser32.NewProc("SetTimer")
	pKillTimer                = modUser32.NewProc("KillTimer")
)

var overlayClassOnce sync.Once

const (
	ovWsPopup           = 0x80000000
	ovWsExTopmost       = 0x00000008
	ovWsExTransparent   = 0x00000020
	ovWsExToolWindow    = 0x00000080
	ovWsExLayered       = 0x00080000
	ovWsExNoActivate    = 0x08000000
	ovLwaColorKey       = 0x00000001
	ovWdaExcludeCapture = 0x00000011
	ovWmPaint           = 0x000F
	ovWmTimer           = 0x0113
	ovWmDisplayChange   = 0x007E
	ovWmRefresh         = wmApp + 30
	ovWmQuit            = wmApp + 31
	ovTimerRepaintID    = 1
	ovTimerPruneID      = 2
	ovSrcCopy           = 0x00CC0020
	ovSwHide            = 0
	ovSwShowNA          = 8
	ovHudKeyBGR         = 0x00030201 // RGB(1,2,3) transparent color key
)

type winSize struct {
	CX int32
	CY int32
}

type winPoint struct {
	X int32
	Y int32
}

type ovPaintStruct struct {
	Hdc         uintptr
	FErase      int32
	RcPaint     winRect
	FRestore    int32
	FIncUpdate  int32
	RgbReserved [32]byte
}

type windowsDesktopOverlay struct {
	mu      sync.Mutex
	hwnd    uintptr
	ox, oy  int
	w, h    int
	state   DesktopOverlayState
	dirty   bool
	started bool
	ready   bool
	stopped bool
	doneCh  chan struct{}
	timer   *time.Timer
}

var (
	winOvMu  sync.RWMutex
	activeOv *windowsDesktopOverlay
)

func NewPlatformDesktopOverlay() DesktopOverlay {
	return &windowsDesktopOverlay{}
}

func (o *windowsDesktopOverlay) Supported() bool { return true }

func (o *windowsDesktopOverlay) EnsureStarted() {
	o.mu.Lock()
	if o.started || o.stopped {
		o.mu.Unlock()
		return
	}
	o.started = true
	o.doneCh = make(chan struct{})
	o.mu.Unlock()
	go o.run()
}

func (o *windowsDesktopOverlay) schedulePruneLocked() {
	if o.timer != nil {
		o.timer.Stop()
		o.timer = nil
	}
	now := time.Now().UnixMilli()
	var earliest int64
	for _, s := range o.state.Shapes {
		if s.ExpiresAtMs > now && (earliest == 0 || s.ExpiresAtMs < earliest) {
			earliest = s.ExpiresAtMs
		}
	}
	if o.state.ShowCursor && o.state.CursorExpiresAt > now && (earliest == 0 || o.state.CursorExpiresAt < earliest) {
		earliest = o.state.CursorExpiresAt
	}
	for _, ac := range o.state.AgentCursors {
		if ac.ExpiresAtMs > now && (earliest == 0 || ac.ExpiresAtMs < earliest) {
			earliest = ac.ExpiresAtMs
		}
	}
	if earliest == 0 {
		return
	}
	wait := time.Duration(earliest-now+80) * time.Millisecond
	o.timer = time.AfterFunc(wait, func() { o.pruneExpired() })
}

func (o *windowsDesktopOverlay) pruneExpired() {
	now := time.Now().UnixMilli()
	o.mu.Lock()
	kept := o.state.Shapes[:0]
	for _, s := range o.state.Shapes {
		if s.ExpiresAtMs == 0 || s.ExpiresAtMs > now {
			kept = append(kept, s)
		}
	}
	o.state.Shapes = kept
	if len(kept) == 0 {
		o.state.Banner = ""
	}
	if o.state.ShowCursor && o.state.CursorExpiresAt > 0 && o.state.CursorExpiresAt <= now {
		o.state.ShowCursor = false
		o.state.CursorLabel = ""
	}
	for id, ac := range o.state.AgentCursors {
		if ac.ExpiresAtMs > 0 && ac.ExpiresAtMs <= now {
			delete(o.state.AgentCursors, id)
		}
	}
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor || len(o.state.AgentCursors) > 0
	o.schedulePruneLocked()
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
}

func (o *windowsDesktopOverlay) Annotate(shapes []OverlayShape, replace bool, banner string, ttlMs int64) map[string]any {
	o.EnsureStarted()
	o.mu.Lock()
	if replace {
		o.state.Shapes = append([]OverlayShape(nil), shapes...)
	} else {
		o.state.Shapes = append(o.state.Shapes, shapes...)
	}
	if replace || strings.TrimSpace(banner) != "" {
		o.state.Banner = strings.TrimSpace(banner)
	}
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor || len(o.state.AgentCursors) > 0
	o.dirty = true
	o.schedulePruneLocked()
	h := o.hwnd
	cnt := len(o.state.Shapes)
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
	return map[string]any{
		"ok":         true,
		"supported":  true,
		"shapeCount": cnt,
		"banner":     strings.TrimSpace(banner),
		"ttlMs":      ttlMs,
	}
}

func (o *windowsDesktopOverlay) ShowCursor(x, y int, label, col string, holdMs int64) map[string]any {
	o.EnsureStarted()
	if holdMs <= 0 {
		holdMs = 1600
	}
	if holdMs > 12_000 {
		holdMs = 12_000
	}
	o.mu.Lock()
	dx := float64(x - o.state.CursorX)
	dy := float64(y - o.state.CursorY)
	if math.Hypot(dx, dy) > 4 {
		o.state.PointerAngle = math.Atan2(dy, dx) * 180.0 / math.Pi
	}
	o.state.ShowCursor = true
	o.state.CursorX = x
	o.state.CursorY = y
	o.state.CursorLabel = strings.TrimSpace(label)
	if strings.TrimSpace(col) != "" {
		o.state.CursorColor = col
	} else {
		o.state.CursorColor = "green"
	}
	o.state.CursorExpiresAt = time.Now().UnixMilli() + holdMs
	o.state.Enabled = true
	o.schedulePruneLocked()
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
	return map[string]any{"ok": true, "supported": true, "x": x, "y": y, "holdMs": holdMs}
}

func (o *windowsDesktopOverlay) HideCursor() {
	o.mu.Lock()
	o.state.ShowCursor = false
	o.state.CursorLabel = ""
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || len(o.state.AgentCursors) > 0
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
}

func (o *windowsDesktopOverlay) UpsertAgentCursor(c AgentCursorState) {
	o.EnsureStarted()
	o.mu.Lock()
	if o.state.AgentCursors == nil {
		o.state.AgentCursors = make(map[string]AgentCursorState)
	}
	cp := c
	cp.Trail = append([][2]int(nil), c.Trail...)
	o.state.AgentCursors[c.AgentID] = cp
	o.state.Enabled = true
	// Coalesce high-frequency multi-cursor updates via 30Hz timer instead of spamming ovWmRefresh per tick!
	o.dirty = true
	o.mu.Unlock()
}

func (o *windowsDesktopOverlay) RemoveAgentCursor(agentID string) {
	o.mu.Lock()
	delete(o.state.AgentCursors, agentID)
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor || len(o.state.AgentCursors) > 0
	o.dirty = true
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
}

func (o *windowsDesktopOverlay) ClearAgentCursors() {
	o.mu.Lock()
	clear(o.state.AgentCursors)
	o.state.Enabled = len(o.state.Shapes) > 0 || o.state.Banner != "" || o.state.ShowCursor
	o.dirty = true
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
}

func (o *windowsDesktopOverlay) ListAgentCursors() []AgentCursorState {
	o.mu.Lock()
	defer o.mu.Unlock()
	out := make([]AgentCursorState, 0, len(o.state.AgentCursors))
	for _, c := range o.state.AgentCursors {
		cp := c
		cp.Trail = append([][2]int(nil), c.Trail...)
		out = append(out, cp)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].AgentID < out[j].AgentID })
	return out
}

func (o *windowsDesktopOverlay) Clear() {
	o.mu.Lock()
	if o.timer != nil {
		o.timer.Stop()
		o.timer = nil
	}
	o.state = DesktopOverlayState{}
	h := o.hwnd
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmRefresh, 0, 0)
	}
}

func (o *windowsDesktopOverlay) Status() map[string]any {
	o.mu.Lock()
	defer o.mu.Unlock()
	return map[string]any{
		"ok":                  true,
		"supported":           true,
		"excludedFromCapture": true,
		"ready":               o.ready,
		"enabled":             o.state.Enabled,
		"shapeCount":          len(o.state.Shapes),
		"banner":              o.state.Banner,
		"showCursor":          o.state.ShowCursor,
		"cursorX":             o.state.CursorX,
		"cursorY":             o.state.CursorY,
		"agentCursorCount":    len(o.state.AgentCursors),
	}
}

func (o *windowsDesktopOverlay) Stop() {
	o.mu.Lock()
	o.stopped = true
	if o.timer != nil {
		o.timer.Stop()
		o.timer = nil
	}
	h := o.hwnd
	done := o.doneCh
	o.mu.Unlock()
	if h != 0 {
		pPostMessageW.Call(h, ovWmQuit, 0, 0)
	}
	if done != nil {
		<-done
	}
}

func (o *windowsDesktopOverlay) run() {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	defer close(o.doneCh)

	hInst, _, _ := pGetModuleHandleW.Call(0)
	cls, _ := syscall.UTF16PtrFromString("PurrCatDesktopOverlayClass")
	overlayClassOnce.Do(func() {
		wc := trayWndClassExW{
			CbSize:        uint32(unsafe.Sizeof(trayWndClassExW{})),
			LpfnWndProc:   syscall.NewCallback(desktopOverlayWndProc),
			HInstance:     hInst,
			LpszClassName: cls,
		}
		pRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))
	})

	vx, _, _ := pGetSystemMetrics.Call(76) // SM_XVIRTUALSCREEN
	vy, _, _ := pGetSystemMetrics.Call(77) // SM_YVIRTUALSCREEN
	vw, _, _ := pGetSystemMetrics.Call(78) // SM_CXVIRTUALSCREEN
	vh, _, _ := pGetSystemMetrics.Call(79) // SM_CYVIRTUALSCREEN
	if vw == 0 || vh == 0 {
		vw, _, _ = pGetSystemMetrics.Call(0)
		vh, _, _ = pGetSystemMetrics.Call(1)
	}
	o.ox, o.oy, o.w, o.h = int(int32(vx)), int(int32(vy)), int(vw), int(vh)

	winOvMu.Lock()
	activeOv = o
	winOvMu.Unlock()
	defer func() {
		winOvMu.Lock()
		if activeOv == o {
			activeOv = nil
		}
		winOvMu.Unlock()
	}()

	title, _ := syscall.UTF16PtrFromString("PurrCat Desktop Overlay")
	exStyle := uintptr(ovWsExTopmost | ovWsExTransparent | ovWsExToolWindow | ovWsExLayered | ovWsExNoActivate)
	hwnd, _, _ := pCreateWindowExW.Call(
		exStyle,
		uintptr(unsafe.Pointer(cls)),
		uintptr(unsafe.Pointer(title)),
		ovWsPopup,
		uintptr(o.ox), uintptr(o.oy), uintptr(o.w), uintptr(o.h),
		0, 0, hInst, 0,
	)
	if hwnd == 0 {
		return
	}
	pSetLayeredWindowAttr.Call(hwnd, ovHudKeyBGR, 255, ovLwaColorKey)
	// Exclude overlay from BitBlt / Desktop Duplication capture so AI vision never sees its own annotations.
	pSetWindowDisplayAffinity.Call(hwnd, ovWdaExcludeCapture)

	o.mu.Lock()
	if o.stopped {
		o.mu.Unlock()
		pDestroyWindow.Call(hwnd)
		return
	}
	o.hwnd = hwnd
	o.ready = true
	hasPending := o.state.Enabled
	o.mu.Unlock()
	// Fixed 33ms (~30Hz) repaint coalescer + 1s expiry pruner keeps 64/128+ cursors silky smooth.
	pSetTimer.Call(hwnd, ovTimerRepaintID, 33, 0)
	pSetTimer.Call(hwnd, ovTimerPruneID, 1000, 0)
	if hasPending {
		pPostMessageW.Call(hwnd, ovWmRefresh, 0, 0)
	}

	var msg trayMsg
	for {
		ret, _, _ := pGetMessageW.Call(uintptr(unsafe.Pointer(&msg)), 0, 0, 0)
		if int32(ret) <= 0 {
			break
		}
		pTranslateMessage.Call(uintptr(unsafe.Pointer(&msg)))
		pDispatchMessageW.Call(uintptr(unsafe.Pointer(&msg)))
	}
	o.mu.Lock()
	o.hwnd = 0
	o.ready = false
	o.mu.Unlock()
}

func desktopOverlayWndProc(hwnd uintptr, msg uint32, wParam, lParam uintptr) uintptr {
	winOvMu.RLock()
	o := activeOv
	winOvMu.RUnlock()
	if o == nil {
		r, _, _ := pDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
		return r
	}
	switch msg {
	case ovWmTimer:
		if wParam == ovTimerRepaintID {
			o.mu.Lock()
			wasDirty := o.dirty
			o.dirty = false
			st := o.state
			o.mu.Unlock()
			if wasDirty {
				visible := st.Enabled && (len(st.Shapes) > 0 || st.Banner != "" || st.ShowCursor || len(st.AgentCursors) > 0)
				if visible {
					pShowWindow.Call(hwnd, ovSwShowNA)
					pInvalidateRect.Call(hwnd, 0, 0)
				} else {
					pShowWindow.Call(hwnd, ovSwHide)
				}
			}
			return 0
		}
		if wParam == ovTimerPruneID {
			o.pruneExpired()
			return 0
		}
		return 0
	case ovWmDisplayChange:
		vx, _, _ := pGetSystemMetrics.Call(76)
		vy, _, _ := pGetSystemMetrics.Call(77)
		vw, _, _ := pGetSystemMetrics.Call(78)
		vh, _, _ := pGetSystemMetrics.Call(79)
		if vw > 0 && vh > 0 {
			o.mu.Lock()
			o.ox, o.oy, o.w, o.h = int(int32(vx)), int(int32(vy)), int(vw), int(vh)
			o.dirty = true
			o.mu.Unlock()
			pMoveWindow.Call(hwnd, uintptr(int32(vx)), uintptr(int32(vy)), vw, vh, 1)
		}
		return 0
	case ovWmRefresh:
		o.mu.Lock()
		o.dirty = false
		st := o.state
		o.mu.Unlock()
		visible := st.Enabled && (len(st.Shapes) > 0 || st.Banner != "" || st.ShowCursor || len(st.AgentCursors) > 0)
		if visible {
			pShowWindow.Call(hwnd, ovSwShowNA)
			pInvalidateRect.Call(hwnd, 0, 0)
		} else {
			pShowWindow.Call(hwnd, ovSwHide)
		}
		return 0
	case ovWmQuit:
		pKillTimer.Call(hwnd, ovTimerRepaintID)
		pKillTimer.Call(hwnd, ovTimerPruneID)
		pDestroyWindow.Call(hwnd)
		return 0
	case ovWmPaint:
		o.paint(hwnd)
		return 0
	case wmDestroy:
		pPostQuitMessage.Call(0)
		return 0
	}
	r, _, _ := pDefWindowProcW.Call(hwnd, uintptr(msg), wParam, lParam)
	return r
}

func (o *windowsDesktopOverlay) paint(hwnd uintptr) {
	var ps ovPaintStruct
	screenDC, _, _ := pBeginPaint.Call(hwnd, uintptr(unsafe.Pointer(&ps)))
	if screenDC == 0 {
		return
	}
	defer pEndPaint.Call(hwnd, uintptr(unsafe.Pointer(&ps)))

	o.mu.Lock()
	st := o.state
	shapes := append([]OverlayShape(nil), st.Shapes...)
	agentCursors := make([]AgentCursorState, 0, len(st.AgentCursors))
	for _, ac := range st.AgentCursors {
		cp := ac
		cp.Trail = append([][2]int(nil), ac.Trail...)
		agentCursors = append(agentCursors, cp)
	}
	ox, oy, ow, oh := o.ox, o.oy, o.w, o.h
	o.mu.Unlock()
	sort.Slice(agentCursors, func(i, j int) bool { return agentCursors[i].AgentID < agentCursors[j].AgentID })

	// Off-screen double buffering eliminates full-screen FillRect flicker even with 64/128+ moving cursors!
	hdc := screenDC
	var memDC, memBmp, oldBmp uintptr
	if ow > 0 && oh > 0 {
		if mdc, _, _ := pCreateCompatibleDC.Call(screenDC); mdc != 0 {
			if bmp, _, _ := pCreateCompatibleBitmap.Call(screenDC, uintptr(ow), uintptr(oh)); bmp != 0 {
				memDC = mdc
				memBmp = bmp
				oldBmp, _, _ = pSelectObject.Call(memDC, memBmp)
				hdc = memDC
			} else {
				pDeleteDC.Call(mdc)
			}
		}
	}
	defer func() {
		if memDC != 0 {
			pBitBlt.Call(screenDC, 0, 0, uintptr(ow), uintptr(oh), memDC, 0, 0, ovSrcCopy)
			pSelectObject.Call(memDC, oldBmp)
			pDeleteObject.Call(memBmp)
			pDeleteDC.Call(memDC)
		}
	}()

	bgBrush, _, _ := pCreateSolidBrush.Call(ovHudKeyBGR)
	full := winRect{0, 0, int32(ow), int32(oh)}
	pFillRect.Call(hdc, uintptr(unsafe.Pointer(&full)), bgBrush)
	pDeleteObject.Call(bgBrush)

	nullBrush, _, _ := pGetStockObject.Call(5) // NULL_BRUSH
	oldBrush, _, _ := pSelectObject.Call(hdc, nullBrush)
	defer pSelectObject.Call(hdc, oldBrush)
	pSetBkMode.Call(hdc, 1)

	if st.Banner != "" {
		drawOverlayText(hdc, 28, 22, st.Banner, 0x00F8BD38)
	}

	for _, sh := range shapes {
		col := parseOverlayColorBGR(sh.Color)
		sw := sh.StrokeWidth
		if sw <= 0 {
			sw = 4
		}
		pen, _, _ := pCreatePen.Call(0, uintptr(sw), col)
		oldPen, _, _ := pSelectObject.Call(hdc, pen)
		x1 := int(math.Round(sh.X)) - ox
		y1 := int(math.Round(sh.Y)) - oy
		switch sh.Kind {
		case "box", "rect", "fill":
			w := maxInt(16, int(math.Round(sh.Width)))
			h := maxInt(16, int(math.Round(sh.Height)))
			pRoundRect.Call(hdc, uintptr(x1), uintptr(y1), uintptr(x1+w), uintptr(y1+h), 12, 12)
		case "circle", "ring", "arc":
			r := maxInt(12, int(math.Round(sh.Radius)))
			pEllipse.Call(hdc, uintptr(x1-r), uintptr(y1-r), uintptr(x1+r), uintptr(y1+r))
		case "line", "arrow":
			x2 := int(math.Round(sh.EndX)) - ox
			y2 := int(math.Round(sh.EndY)) - oy
			pMoveToEx.Call(hdc, uintptr(x1), uintptr(y1), 0)
			pLineTo.Call(hdc, uintptr(x2), uintptr(y2))
			if sh.Kind == "arrow" {
				ang := math.Atan2(float64(y2-y1), float64(x2-x1))
				head := 16.0
				a1, a2 := ang-math.Pi/6.0, ang+math.Pi/6.0
				pMoveToEx.Call(hdc, uintptr(x2), uintptr(y2), 0)
				pLineTo.Call(hdc, uintptr(x2-int(math.Round(head*math.Cos(a1)))), uintptr(y2-int(math.Round(head*math.Sin(a1)))))
				pMoveToEx.Call(hdc, uintptr(x2), uintptr(y2), 0)
				pLineTo.Call(hdc, uintptr(x2-int(math.Round(head*math.Cos(a2)))), uintptr(y2-int(math.Round(head*math.Sin(a2)))))
			}
		case "polyline", "ink":
			if len(sh.Points) >= 2 {
				pMoveToEx.Call(hdc, uintptr(sh.Points[0][0]-ox), uintptr(sh.Points[0][1]-oy), 0)
				for i := 1; i < len(sh.Points); i++ {
					pLineTo.Call(hdc, uintptr(sh.Points[i][0]-ox), uintptr(sh.Points[i][1]-oy))
				}
			}
		case "label":
			if sh.Label != "" {
				drawOverlayText(hdc, x1, y1, sh.Label, col)
			}
		}
		if sh.Label != "" && sh.Kind != "label" {
			drawOverlayText(hdc, x1+4, maxInt(6, y1-22), sh.Label, col)
		}
		pSelectObject.Call(hdc, oldPen)
		pDeleteObject.Call(pen)
	}

	if st.ShowCursor {
		px, py := st.CursorX-ox, st.CursorY-oy
		col := parseOverlayColorBGR(st.CursorColor)
		pen, _, _ := pCreatePen.Call(0, 3, col)
		oldPen, _, _ := pSelectObject.Call(hdc, pen)
		pEllipse.Call(hdc, uintptr(px-13), uintptr(py-13), uintptr(px+13), uintptr(py+13))
		rad := st.PointerAngle * math.Pi / 180.0
		ax := px + int(math.Round(22*math.Cos(rad)))
		ay := py + int(math.Round(22*math.Sin(rad)))
		pMoveToEx.Call(hdc, uintptr(px), uintptr(py), 0)
		pLineTo.Call(hdc, uintptr(ax), uintptr(ay))
		if st.CursorLabel != "" {
			drawOverlayText(hdc, px+18, py+12, st.CursorLabel, col)
		}
		pSelectObject.Call(hdc, oldPen)
		pDeleteObject.Call(pen)
	}

	// Render every active multi-agent colored pointer + trail + screen-clamped badge (supports pill/compact/dot/hidden)
	for _, ac := range agentCursors {
		if ac.BadgeStyle == "hidden" {
			continue
		}
		px, py := ac.X-ox, ac.Y-oy
		// Cull cursors far outside virtual screen bounds
		if px < -80 || py < -80 || px > ow+80 || py > oh+80 {
			continue
		}
		col := parseOverlayColorBGR(ac.Color)
		if ac.Paused {
			col = 0x00888888 // muted slate when paused
		}
		pen, _, _ := pCreatePen.Call(0, 2, col)
		oldPen, _, _ := pSelectObject.Call(hdc, pen)

		if ac.BadgeStyle == "dot" {
			fillBrush, _, _ := pCreateSolidBrush.Call(col)
			prevBrush, _, _ := pSelectObject.Call(hdc, fillBrush)
			pEllipse.Call(hdc, uintptr(px-7), uintptr(py-7), uintptr(px+7), uintptr(py+7))
			pSelectObject.Call(hdc, prevBrush)
			pDeleteObject.Call(fillBrush)
			pSelectObject.Call(hdc, oldPen)
			pDeleteObject.Call(pen)
			continue
		}

		for ti := 0; ti < len(ac.Trail)-1; ti++ {
			tx, ty := ac.Trail[ti][0]-ox, ac.Trail[ti][1]-oy
			r := 2 + (ti*2)/maxInt(1, len(ac.Trail))
			pEllipse.Call(hdc, uintptr(tx-r), uintptr(ty-r), uintptr(tx+r), uintptr(ty+r))
		}
		if ac.ActionState == "clicking" || ac.ActionState == "typing" {
			pEllipse.Call(hdc, uintptr(px-14), uintptr(py-14), uintptr(px+14), uintptr(py+14))
		}

		fillBrush, _, _ := pCreateSolidBrush.Call(col)
		prevBrush, _, _ := pSelectObject.Call(hdc, fillBrush)
		whitePen, _, _ := pCreatePen.Call(0, 2, 0x00FFFFFF)
		pSelectObject.Call(hdc, whitePen)
		arrow := [4]winPoint{
			{X: int32(px), Y: int32(py)},
			{X: int32(px), Y: int32(py + 20)},
			{X: int32(px + 6), Y: int32(py + 15)},
			{X: int32(px + 15), Y: int32(py + 14)},
		}
		pPolygon.Call(hdc, uintptr(unsafe.Pointer(&arrow[0])), 4)

		tagText := ac.Label
		if tagText == "" {
			tagText = ac.AgentID
		}
		if ac.Paused {
			tagText = tagText + " · 暂停"
		} else if ac.BadgeStyle != "compact" && ac.ActionState != "" && ac.ActionState != "idle" && ac.ActionState != "moving" {
			tagText = tagText + " · " + ac.ActionState
		}
		runes := []rune(tagText)
		if len(runes) > 28 {
			tagText = string(runes[:27]) + "…"
		}
		textW, textH := measureOverlayText(hdc, tagText)
		pillW := maxInt(48, textW+16)
		pillH := maxInt(22, textH+8)
		pillX, pillY := px+16, py+16
		// Flip badge inward if near right/bottom display boundary so CJK badges never clip off-screen
		if ow > 0 && pillX+pillW > ow-8 {
			pillX = maxInt(4, px-pillW-10)
		}
		if oh > 0 && pillY+pillH > oh-8 {
			pillY = maxInt(4, py-pillH-10)
		}
		pSelectObject.Call(hdc, pen)
		pRoundRect.Call(hdc, uintptr(pillX), uintptr(pillY), uintptr(pillX+pillW), uintptr(pillY+pillH), 10, 10)
		drawOverlayText(hdc, pillX+8, pillY+4, tagText, 0x00FFFFFF)

		pSelectObject.Call(hdc, prevBrush)
		pDeleteObject.Call(fillBrush)
		pSelectObject.Call(hdc, oldPen)
		pDeleteObject.Call(whitePen)
		pDeleteObject.Call(pen)
	}
}

func measureOverlayText(hdc uintptr, text string) (int, int) {
	u16, err := syscall.UTF16FromString(text)
	if err != nil || len(u16) <= 1 {
		return 0, 14
	}
	var sz winSize
	if ok, _, _ := pGetTextExtentPoint32W.Call(hdc, uintptr(unsafe.Pointer(&u16[0])), uintptr(len(u16)-1), uintptr(unsafe.Pointer(&sz))); ok != 0 {
		return int(sz.CX), int(sz.CY)
	}
	return len([]rune(text)) * 12, 16
}

func drawOverlayText(hdc uintptr, x, y int, text string, col uintptr) {
	u16, err := syscall.UTF16FromString(text)
	if err != nil || len(u16) <= 1 {
		return
	}
	pSetTextColor.Call(hdc, 0x00101010)
	pTextOutW.Call(hdc, uintptr(x+1), uintptr(y+1), uintptr(unsafe.Pointer(&u16[0])), uintptr(len(u16)-1))
	pSetTextColor.Call(hdc, col)
	pTextOutW.Call(hdc, uintptr(x), uintptr(y), uintptr(unsafe.Pointer(&u16[0])), uintptr(len(u16)-1))
}

func parseOverlayColorBGR(s string) uintptr {
	switch strings.ToLower(strings.TrimSpace(s)) {
	case "red", "danger":
		return 0x004444EF
	case "green", "lime", "act", "safe":
		return 0x005EC522
	case "blue", "cyan", "sky", "guide", "primary":
		return 0x00F8BD38
	case "yellow", "amber", "orange", "warn":
		return 0x000B9EF5
	case "purple":
		return 0x00F755A8
	case "white":
		return 0x00FFFFFF
	}
	low := strings.ToLower(strings.TrimSpace(s))
	if strings.HasPrefix(low, "#") && len(low) == 7 {
		if v, err := strconv.ParseUint(low[1:], 16, 32); err == nil {
			r := (v >> 16) & 0xFF
			g := (v >> 8) & 0xFF
			b := v & 0xFF
			return uintptr((b << 16) | (g << 8) | r)
		}
	}
	return 0x00F8BD38
}
