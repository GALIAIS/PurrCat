//go:build windows

package main

import (
	"fmt"
	"strconv"
	"strings"
	"unicode/utf16"
	"unsafe"
)

var (
	pScreenToClient       = modUser32.NewProc("ScreenToClient")
	pClientToScreen       = modUser32.NewProc("ClientToScreen")
	pChildWindowFromPoint = modUser32.NewProc("ChildWindowFromPointEx")
	pIsWindow             = modUser32.NewProc("IsWindow")
	pGetAncestor          = modUser32.NewProc("GetAncestor")
	pMapVirtualKeyW       = modUser32.NewProc("MapVirtualKeyW")
)

const (
	mcWmMouseMove     = 0x0200
	mcWmLButtonDown   = 0x0201
	mcWmLButtonUp     = 0x0202
	mcWmLButtonDblClk = 0x0203
	mcWmRButtonDown   = 0x0204
	mcWmRButtonUp     = 0x0205
	mcWmMouseWheel    = 0x020A
	mcWmKeyDown       = 0x0100
	mcWmKeyUp         = 0x0101
	mcWmChar          = 0x0102
	mcMkLButton       = 0x0001
	mcMkRButton       = 0x0002
	mcCwpSkipInvis    = 0x0001
	mcCwpSkipTransp   = 0x0004
	mcGaRoot          = 2
	mcHwndBroadcast   = 0xFFFF
)

type windowsFocuslessDispatcher struct{}

func NewPlatformFocuslessDispatcher() FocuslessDispatcher {
	return &windowsFocuslessDispatcher{}
}

func (d *windowsFocuslessDispatcher) SupportedMode() string {
	return "win32_postmessage_uia"
}

func readWinTitleFull(hwnd uintptr) string {
	ln, _, _ := pGetWindowTextLengthW.Call(hwnd)
	if ln == 0 {
		return ""
	}
	if ln > 4096 {
		ln = 4096
	}
	buf := make([]uint16, ln+1)
	n, _, _ := pGetWindowTextW.Call(hwnd, uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)))
	return string(utf16.Decode(buf[:n]))
}

func checkWinHwndSecurity(hwnd uintptr, claimedTitle string) (uintptr, string, error) {
	if hwnd == 0 || hwnd == mcHwndBroadcast {
		return 0, "", fmt.Errorf("拒绝无效或广播窗口句柄 hwnd=%d", hwnd)
	}
	if valid, _, _ := pIsWindow.Call(hwnd); valid == 0 {
		return 0, "", fmt.Errorf("目标窗口已关闭或句柄无效 hwnd=%d", hwnd)
	}
	rootHwnd, _, _ := pGetAncestor.Call(hwnd, mcGaRoot)
	if rootHwnd == 0 {
		rootHwnd = hwnd
	}
	// Always read real OS window title AND owning process name on both target and root window.
	realTitle := readWinTitleFull(hwnd)
	rootTitle := readWinTitleFull(rootHwnd)
	var pid uint32
	pGetWindowThreadProcessId.Call(rootHwnd, uintptr(unsafe.Pointer(&pid)))
	procName := ""
	if pid > 0 {
		procName = queryProcName(pid)
	}
	for _, candidate := range []string{claimedTitle, realTitle, rootTitle, procName} {
		if isHardDeniedMultiCursorTarget(candidate) {
			return 0, "", fmt.Errorf("安全策略禁止多光标代理操作敏感/密码管理窗口: %s", candidate)
		}
	}
	title := rootTitle
	if title == "" {
		title = realTitle
	}
	return rootHwnd, title, nil
}

func resolveWinTargetHwnd(req FocuslessDispatchReq, backend OSBackend) (uintptr, uintptr, string, winRect, error) {
	if hStr := strings.TrimSpace(req.Hwnd); hStr != "" {
		val, err := strconv.ParseUint(hStr, 0, 64)
		if err != nil || val == 0 || val == mcHwndBroadcast {
			return 0, 0, "", winRect{}, fmt.Errorf("无效窗口句柄 hwnd=%s", hStr)
		}
		hwnd := uintptr(val)
		rootHwnd, title, secErr := checkWinHwndSecurity(hwnd, req.WindowTitle)
		if secErr != nil {
			return 0, 0, "", winRect{}, secErr
		}
		var rc winRect
		if ok, _, _ := pGetWindowRect.Call(hwnd, uintptr(unsafe.Pointer(&rc))); ok == 0 {
			return 0, 0, "", winRect{}, fmt.Errorf("无法读取目标窗口矩形 hwnd=%s", hStr)
		}
		return hwnd, rootHwnd, title, rc, nil
	}
	if strings.TrimSpace(req.WindowTitle) != "" && backend != nil {
		listRes, err := backend.WindowAction(map[string]any{"action": "list"})
		if err != nil {
			return 0, 0, "", winRect{}, err
		}
		if rawWins, ok := listRes["windows"].([]WindowItem); ok {
			q := strings.ToLower(strings.TrimSpace(req.WindowTitle))
			for _, w := range rawWins {
				if strings.Contains(strings.ToLower(w.Title), q) {
					if isHardDeniedMultiCursorTarget(w.Title) || isHardDeniedMultiCursorTarget(w.Process) {
						return 0, 0, "", winRect{}, fmt.Errorf("安全策略禁止多光标代理操作敏感窗口: %s (%s)", w.Title, w.Process)
					}
					val, _ := strconv.ParseUint(w.Hwnd, 0, 64)
					if val != 0 && val != mcHwndBroadcast {
						hwnd := uintptr(val)
						rootHwnd, realTitle, secErr := checkWinHwndSecurity(hwnd, w.Title)
						if secErr != nil {
							return 0, 0, "", winRect{}, secErr
						}
						return hwnd, rootHwnd, realTitle, winRect{
							Left:   int32(w.X),
							Top:    int32(w.Y),
							Right:  int32(w.X + w.Width),
							Bottom: int32(w.Y + w.Height),
						}, nil
					}
				}
			}
		}
	}
	return 0, 0, "", winRect{}, fmt.Errorf("未找到目标窗口（请提供 hwnd 或 windowTitle）")
}

func makeWinLParam(x, y int32) uintptr {
	return uintptr(uint32(uint16(x)) | (uint32(uint16(y)) << 16))
}

func childWindowAtPointSafe(parent uintptr, pt winPoint) uintptr {
	// On 64-bit Windows (amd64/arm64), POINT (8 bytes) passes in a single register; on 32-bit it passes as 2 dwords.
	if unsafe.Sizeof(uintptr(0)) == 8 {
		packed := uintptr(uint64(uint32(pt.X)) | (uint64(uint32(pt.Y)) << 32))
		child, _, _ := pChildWindowFromPoint.Call(parent, packed, mcCwpSkipInvis|mcCwpSkipTransp)
		return child
	}
	child, _, _ := pChildWindowFromPoint.Call(parent, uintptr(uint32(pt.X)), uintptr(uint32(pt.Y)), mcCwpSkipInvis|mcCwpSkipTransp)
	return child
}

func descendDeepestChildHwnd(root uintptr, screenX, screenY int) (uintptr, winPoint) {
	cur := root
	var clientPt winPoint
	for depth := 0; depth < 8; depth++ {
		clientPt = winPoint{X: int32(screenX), Y: int32(screenY)}
		pScreenToClient.Call(cur, uintptr(unsafe.Pointer(&clientPt)))
		child := childWindowAtPointSafe(cur, clientPt)
		if child == 0 || child == cur {
			break
		}
		cur = child
	}
	clientPt = winPoint{X: int32(screenX), Y: int32(screenY)}
	pScreenToClient.Call(cur, uintptr(unsafe.Pointer(&clientPt)))
	return cur, clientPt
}

func winVkForKeyName(name string) (uintptr, bool) {
	key := strings.ToLower(strings.TrimSpace(name))
	if vk, ok := winVKMap[key]; ok {
		ext := key == "up" || key == "down" || key == "left" || key == "right" ||
			key == "home" || key == "end" || key == "pageup" || key == "pagedown" ||
			key == "delete" || key == "insert"
		return uintptr(vk), ext
	}
	switch key {
	case "arrowup":
		return 0x26, true
	case "arrowdown":
		return 0x28, true
	case "arrowleft":
		return 0x25, true
	case "arrowright":
		return 0x27, true
	case "return":
		return 0x0D, false
	default:
		if len(name) == 1 {
			ch := strings.ToUpper(name)[0]
			if (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') {
				return uintptr(ch), false
			}
		}
		return 0, false
	}
}

func postWinMsgChecked(hwnd uintptr, msg uint32, wParam, lParam uintptr) error {
	ret, _, err := pPostMessageW.Call(hwnd, uintptr(msg), wParam, lParam)
	if ret == 0 {
		return fmt.Errorf("PostMessageW(0x%X) 被目标窗口拒绝或权限不足(UIPI): %v", msg, err)
	}
	return nil
}

func (d *windowsFocuslessDispatcher) Dispatch(req FocuslessDispatchReq, backend OSBackend) (FocuslessDispatchResult, error) {
	if req.Action == "click_control" {
		if strings.TrimSpace(req.ControlName) == "" {
			return FocuslessDispatchResult{}, fmt.Errorf("click_control 需要提供 controlName")
		}
		if backend == nil {
			return FocuslessDispatchResult{}, fmt.Errorf("桌面后端不可用")
		}
		hwnd, rootHwnd, title, rc, err := resolveWinTargetHwnd(req, backend)
		if err != nil {
			return FocuslessDispatchResult{}, err
		}
		treeRes, err := backend.UITree(map[string]any{
			"windowTitle": title,
			"query":       req.ControlName,
			"maxNodes":    60,
		})
		if err != nil {
			return FocuslessDispatchResult{}, err
		}
		nodes := extractUINodesFromMap(treeRes)
		q := strings.ToLower(strings.TrimSpace(req.ControlName))
		var hit *UINode
		for i := range nodes {
			n := &nodes[i]
			// Ensure matched control center actually lies inside the resolved target window rect!
			if strings.Contains(strings.ToLower(n.Name), q) &&
				int32(n.CX) >= rc.Left && int32(n.CX) <= rc.Right &&
				int32(n.CY) >= rc.Top && int32(n.CY) <= rc.Bottom {
				hit = n
				break
			}
		}
		if hit == nil {
			return FocuslessDispatchResult{}, fmt.Errorf("未在目标窗口 %s 边界内找到控件: %s", title, req.ControlName)
		}
		req.Action = "click"
		req.Hwnd = strconv.FormatUint(uint64(hwnd), 10)
		req.WindowTitle = title
		req.X = hit.CX
		req.Y = hit.CY
		req.HasCoords = true
		req.Relative = false
		res, err := d.Dispatch(req, backend)
		if err == nil {
			res.Mode = "win32_uia_postmessage"
			res.RootKey = fmt.Sprintf("hwnd:%d", uint64(rootHwnd))
			res.Detail = map[string]any{"control": hit.Name, "controlType": hit.ControlType}
		}
		return res, err
	}

	hwnd, rootHwnd, title, rc, err := resolveWinTargetHwnd(req, backend)
	if err != nil {
		return FocuslessDispatchResult{}, err
	}

	var screenX, screenY int
	if req.Relative {
		sPt := winPoint{X: int32(req.X), Y: int32(req.Y)}
		pClientToScreen.Call(hwnd, uintptr(unsafe.Pointer(&sPt)))
		screenX, screenY = int(sPt.X), int(sPt.Y)
	} else if !req.HasCoords {
		screenX = int((rc.Left + rc.Right) / 2)
		screenY = int((rc.Top + rc.Bottom) / 2)
	} else {
		screenX, screenY = req.X, req.Y
	}

	targetHwnd, pt := descendDeepestChildHwnd(hwnd, screenX, screenY)
	lParam := makeWinLParam(pt.X, pt.Y)

	switch req.Action {
	case "click", "double_click", "right_click":
		if err := postWinMsgChecked(targetHwnd, mcWmMouseMove, 0, lParam); err != nil {
			return FocuslessDispatchResult{}, err
		}
		if strings.EqualFold(req.Button, "right") || req.Action == "right_click" {
			if err := postWinMsgChecked(targetHwnd, mcWmRButtonDown, mcMkRButton, lParam); err != nil {
				return FocuslessDispatchResult{}, err
			}
			_ = postWinMsgChecked(targetHwnd, mcWmRButtonUp, 0, lParam)
		} else {
			if err := postWinMsgChecked(targetHwnd, mcWmLButtonDown, mcMkLButton, lParam); err != nil {
				return FocuslessDispatchResult{}, err
			}
			_ = postWinMsgChecked(targetHwnd, mcWmLButtonUp, 0, lParam)
			if req.DoubleClick || req.Action == "double_click" {
				_ = postWinMsgChecked(targetHwnd, mcWmLButtonDblClk, mcMkLButton, lParam)
				_ = postWinMsgChecked(targetHwnd, mcWmLButtonUp, 0, lParam)
			}
		}
	case "type":
		normText := strings.ReplaceAll(strings.ReplaceAll(req.Text, "\r\n", "\r"), "\n", "\r")
		for _, r := range utf16.Encode([]rune(normText)) {
			if err := postWinMsgChecked(targetHwnd, mcWmChar, uintptr(r), 1); err != nil {
				return FocuslessDispatchResult{}, err
			}
		}
	case "key":
		vk, ext := winVkForKeyName(req.Key)
		if vk == 0 {
			return FocuslessDispatchResult{}, fmt.Errorf("不支持的无焦点按键: %s", req.Key)
		}
		scan, _, _ := pMapVirtualKeyW.Call(vk, 0)
		downLParam := uintptr(1) | ((scan & 0xFF) << 16)
		if ext {
			downLParam |= 1 << 24
		}
		upLParam := downLParam | (1 << 30) | (1 << 31)
		if err := postWinMsgChecked(targetHwnd, mcWmKeyDown, vk, downLParam); err != nil {
			return FocuslessDispatchResult{}, err
		}
		_ = postWinMsgChecked(targetHwnd, mcWmKeyUp, vk, upLParam)
	case "scroll":
		delta := req.DeltaY
		if delta > 24 {
			delta = 24
		}
		if delta < -24 {
			delta = -24
		}
		wheelDelta := int16(delta * 120)
		wParam := uintptr(uint32(uint16(wheelDelta)) << 16)
		screenLParam := makeWinLParam(int32(screenX), int32(screenY))
		if err := postWinMsgChecked(targetHwnd, mcWmMouseWheel, wParam, screenLParam); err != nil {
			return FocuslessDispatchResult{}, err
		}
	default:
		return FocuslessDispatchResult{}, fmt.Errorf("Windows 无焦点分发不支持动作: %s", req.Action)
	}

	return FocuslessDispatchResult{
		OK:          true,
		Mode:        "win32_postmessage",
		FocusStolen: false,
		ScreenX:     screenX,
		ScreenY:     screenY,
		RootKey:     fmt.Sprintf("hwnd:%d", uint64(rootHwnd)),
		Hwnd:        strconv.FormatUint(uint64(targetHwnd), 10),
		WindowTitle: title,
	}, nil
}
