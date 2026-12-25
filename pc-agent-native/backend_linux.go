//go:build linux

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"image"
	"image/draw"
	_ "image/jpeg"
	_ "image/png"
	"math"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

func (b *linuxBackend) DesktopSecurity() (map[string]any, error) {
	const script = `import json, pyatspi
desktop = pyatspi.Registry.getDesktop(0)
if desktop is None:
 raise RuntimeError("无法连接到 AT-SPI 桌面注册表")
names = []; secure = False; focused = False; count = 0
def walk(node):
 global secure, focused, count
 if node is None: return
 count += 1
 if count > 10000: raise RuntimeError("桌面控件过多，无法完整核实安全输入状态")
 try:
  state = node.getState()
  if state is not None and state.contains(pyatspi.STATE_FOCUSED):
   focused = True
   if node.getRole() == pyatspi.ROLE_PASSWORD_TEXT: secure = True
 except Exception:
  return
 try:
  n = node.childCount
 except Exception:
  return
 for i in range(n):
  try:
   child = node.getChildAtIndex(i)
  except Exception:
   continue
  if child is not None:
   walk(child)
for app in desktop:
 if app is None: continue
 try:
  app_name = app.name or ""
  n_frames = app.childCount
 except Exception:
  continue
 for i in range(n_frames):
  try:
   frame = app.getChildAtIndex(i)
   if frame is None: continue
   state = frame.getState()
  except Exception:
   continue
  if state is not None and state.contains(pyatspi.STATE_SHOWING):
   names.append(app_name)
   walk(frame)
if not focused: raise RuntimeError("无法读取当前焦点控件，请检查辅助功能权限")
print(json.dumps({"appName": " ".join(names), "secureInput": secure}))`
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, "python3", "-I", "-c", script).Output()
	if err != nil {
		return nil, fmt.Errorf("AT-SPI 安全状态读取失败，请检查 python3-pyatspi 与辅助功能权限：%w", err)
	}
	var state map[string]any
	if err := json.Unmarshal(out, &state); err != nil {
		return nil, err
	}
	return state, nil
}

type linuxBackend struct {
	dimMu sync.Mutex
	lastW int
	lastH int
}

var linuxResRe = regexp.MustCompile(`(\d{3,5})x(\d{3,5})`)

func (b *linuxBackend) detectMonitors() []MonitorInfo {
	// 1. Wayland multi-monitor via wlr-randr
	if os.Getenv("WAYLAND_DISPLAY") != "" && hasBin("wlr-randr") {
		if out, err := exec.Command("wlr-randr").Output(); err == nil {
			var list []MonitorInfo
			var cur *MonitorInfo
			for _, line := range strings.Split(string(out), "\n") {
				if line == "" {
					continue
				}
				if line[0] != ' ' && line[0] != '\t' {
					if cur != nil && cur.Width > 0 && cur.Height > 0 {
						list = append(list, *cur)
					}
					name := strings.Fields(line)[0]
					cur = &MonitorInfo{Index: len(list), Name: name, Primary: len(list) == 0}
					continue
				}
				if cur == nil {
					continue
				}
				trim := strings.TrimSpace(line)
				if strings.Contains(trim, "current") {
					if m := linuxResRe.FindStringSubmatch(trim); len(m) == 3 {
						cur.Width, _ = strconv.Atoi(m[1])
						cur.Height, _ = strconv.Atoi(m[2])
					}
				} else if strings.HasPrefix(trim, "Position:") {
					pos := strings.TrimSpace(strings.TrimPrefix(trim, "Position:"))
					xy := strings.Split(pos, ",")
					if len(xy) == 2 {
						cur.X, _ = strconv.Atoi(strings.TrimSpace(xy[0]))
						cur.Y, _ = strconv.Atoi(strings.TrimSpace(xy[1]))
					}
				}
			}
			if cur != nil && cur.Width > 0 && cur.Height > 0 {
				list = append(list, *cur)
			}
			if len(list) > 0 {
				return list
			}
		}
	}
	// 2. X11 multi-monitor via xrandr --listmonitors
	if hasBin("xrandr") && os.Getenv("DISPLAY") != "" {
		if out, err := exec.Command("xrandr", "--listmonitors").Output(); err == nil {
			var list []MonitorInfo
			for _, line := range strings.Split(string(out), "\n") {
				f := strings.Fields(line)
				if len(f) < 4 || !strings.HasSuffix(f[0], ":") {
					continue
				}
				parts := strings.Split(f[2], "+")
				if len(parts) < 3 {
					continue
				}
				wh := strings.Split(parts[0], "x")
				if len(wh) != 2 {
					continue
				}
				w, _ := strconv.Atoi(strings.Split(wh[0], "/")[0])
				h, _ := strconv.Atoi(strings.Split(wh[1], "/")[0])
				x, _ := strconv.Atoi(parts[1])
				y, _ := strconv.Atoi(parts[2])
				if w > 0 && h > 0 {
					list = append(list, MonitorInfo{
						Index:   len(list),
						Name:    f[3],
						Primary: strings.Contains(f[1], "*"),
						X:       x, Y: y, Width: w, Height: h,
					})
				}
			}
			if len(list) > 0 {
				return list
			}
		}
	}
	b.dimMu.Lock()
	w, h := b.lastW, b.lastH
	b.dimMu.Unlock()
	if w > 0 && h > 0 {
		return []MonitorInfo{{Index: 0, Name: "Primary Display", Primary: true, X: 0, Y: 0, Width: w, Height: h}}
	}
	// Fallback query via xrandr --current / xdpyinfo.
	tryParse := func(name string, args ...string) (int, int) {
		if !hasBin(name) {
			return 0, 0
		}
		out, err := exec.Command(name, args...).Output()
		if err != nil {
			return 0, 0
		}
		for _, line := range strings.Split(string(out), "\n") {
			if strings.Contains(line, "*") || strings.Contains(line, "current") || strings.Contains(line, "dimensions:") {
				if m := linuxResRe.FindStringSubmatch(line); len(m) == 3 {
					pw, _ := strconv.Atoi(m[1])
					ph, _ := strconv.Atoi(m[2])
					if pw >= 320 && ph >= 240 {
						return pw, ph
					}
				}
			}
		}
		return 0, 0
	}
	if w == 0 {
		w, h = tryParse("xrandr", "--current")
	}
	if w == 0 {
		w, h = tryParse("xdpyinfo")
	}
	if w > 0 && h > 0 {
		b.dimMu.Lock()
		b.lastW, b.lastH = w, h
		b.dimMu.Unlock()
		return []MonitorInfo{{Index: 0, Name: "Primary Display", Primary: true, X: 0, Y: 0, Width: w, Height: h}}
	}
	return nil
}

func (b *linuxBackend) Monitors() []MonitorInfo { return b.detectMonitors() }

func (b *linuxBackend) CursorPos() (int, int, bool) {
	if !hasBin("xdotool") {
		return 0, 0, false
	}
	out, err := exec.Command("xdotool", "getmouselocation", "--shell").Output()
	if err != nil {
		return 0, 0, false
	}
	var x, y int
	var okX, okY bool
	for _, line := range strings.Split(string(out), "\n") {
		if strings.HasPrefix(line, "X=") {
			if v, e := strconv.Atoi(strings.TrimSpace(line[2:])); e == nil {
				x, okX = v, true
			}
		} else if strings.HasPrefix(line, "Y=") {
			if v, e := strconv.Atoi(strings.TrimSpace(line[2:])); e == nil {
				y, okY = v, true
			}
		}
	}
	return x, y, okX && okY
}

func (b *linuxBackend) ActiveWindowTitle() string {
	if hasBin("xdotool") {
		if out, err := exec.Command("xdotool", "getactivewindow", "getwindowname").Output(); err == nil {
			if t := strings.TrimSpace(string(out)); t != "" {
				return t
			}
		}
	}
	return ""
}

func newOSBackend() OSBackend { return &linuxBackend{} }

func (b *linuxBackend) Name() string {
	if os.Getenv("WAYLAND_DISPLAY") != "" {
		return "linux-native-wayland"
	}
	return "linux-native-x11"
}

func (b *linuxBackend) Close() {}

func hasBin(name string) bool {
	_, err := exec.LookPath(name)
	return err == nil
}

func (b *linuxBackend) CaptureScreen(params map[string]any) (*ScreenCaptureResult, error) {
	tmp := filepath.Join(os.TempDir(), "galiais-lin-"+randomHex(6)+".png")
	defer os.Remove(tmp)

	mons := b.detectMonitors()
	monIdx := paramInt(params, "monitor", 0)
	var targetMon *MonitorInfo
	if monIdx >= 0 && monIdx < len(mons) && len(mons) > 1 {
		targetMon = &mons[monIdx]
	}

	isWayland := os.Getenv("WAYLAND_DISPLAY") != ""
	desktopEnv := strings.ToLower(os.Getenv("XDG_CURRENT_DESKTOP") + " " + os.Getenv("DESKTOP_SESSION"))
	isGNOME := strings.Contains(desktopEnv, "gnome") || strings.Contains(desktopEnv, "ubuntu")
	isKDE := strings.Contains(desktopEnv, "kde") || strings.Contains(desktopEnv, "plasma")
	alreadyCropped := false
	var cmd *exec.Cmd
	switch {
	case isWayland && !isGNOME && !isKDE && hasBin("grim"):
		var args []string
		if reg, ok := params["region"].(map[string]any); ok && paramInt(reg, "width", 0) > 0 {
			args = append(args, "-g", fmt.Sprintf("%d,%d %dx%d", paramInt(reg, "x", 0), paramInt(reg, "y", 0), paramInt(reg, "width", 0), paramInt(reg, "height", 0)))
			alreadyCropped = true
		} else if targetMon != nil && targetMon.Name != "" && targetMon.Name != "Primary Display" {
			args = append(args, "-o", targetMon.Name)
			alreadyCropped = true
		}
		args = append(args, tmp)
		cmd = exec.Command("grim", args...)
	case isWayland && isKDE && hasBin("spectacle"):
		cmd = exec.Command("spectacle", "-b", "-n", "-f", "-o", tmp)
	case isWayland && isGNOME && hasBin("gnome-screenshot"):
		cmd = exec.Command("gnome-screenshot", "-f", tmp)
	case isWayland && hasBin("grim"):
		var args []string
		if reg, ok := params["region"].(map[string]any); ok && paramInt(reg, "width", 0) > 0 {
			args = append(args, "-g", fmt.Sprintf("%d,%d %dx%d", paramInt(reg, "x", 0), paramInt(reg, "y", 0), paramInt(reg, "width", 0), paramInt(reg, "height", 0)))
			alreadyCropped = true
		} else if targetMon != nil && targetMon.Name != "" && targetMon.Name != "Primary Display" {
			args = append(args, "-o", targetMon.Name)
			alreadyCropped = true
		}
		args = append(args, tmp)
		cmd = exec.Command("grim", args...)
	case hasBin("import") && targetMon != nil:
		crop := fmt.Sprintf("%dx%d+%d+%d", targetMon.Width, targetMon.Height, targetMon.X, targetMon.Y)
		cmd = exec.Command("import", "-window", "root", "-crop", crop, tmp)
		alreadyCropped = true
	case hasBin("scrot"):
		cmd = exec.Command("scrot", "-o", tmp)
	case hasBin("import"):
		cmd = exec.Command("import", "-window", "root", tmp)
	default:
		return nil, fmt.Errorf("未找到截屏工具。Wayland 请安装 grim/gnome-screenshot/spectacle，X11 请安装 scrot 或 ImageMagick")
	}
	if out, err := cmd.CombinedOutput(); err != nil {
		return nil, fmt.Errorf("Linux 截屏失败: %s", string(out))
	}
	raw, err := os.ReadFile(tmp)
	if err != nil {
		return nil, err
	}
	img, _, err := image.Decode(bytes.NewReader(raw))
	if err != nil {
		return nil, err
	}
	sb := img.Bounds()
	b.dimMu.Lock()
	if !alreadyCropped {
		b.lastW, b.lastH = sb.Dx(), sb.Dy()
	}
	b.dimMu.Unlock()
	rgba, ok := img.(*image.RGBA)
	if !ok || sb.Min != (image.Point{}) {
		rgba = image.NewRGBA(image.Rect(0, 0, sb.Dx(), sb.Dy()))
		draw.Draw(rgba, rgba.Bounds(), img, sb.Min, draw.Src)
	}
	ox, oy := 0, 0
	if !alreadyCropped && targetMon != nil {
		cropRect := image.Rect(targetMon.X, targetMon.Y, targetMon.X+targetMon.Width, targetMon.Y+targetMon.Height).Intersect(rgba.Bounds())
		if cropRect.Dx() > 0 && cropRect.Dy() > 0 {
			cropped := image.NewRGBA(image.Rect(0, 0, cropRect.Dx(), cropRect.Dy()))
			draw.Draw(cropped, cropped.Bounds(), rgba, cropRect.Min, draw.Src)
			rgba = cropped
			ox, oy = cropRect.Min.X, cropRect.Min.Y
		}
	} else if targetMon != nil {
		ox, oy = targetMon.X, targetMon.Y
	}
	fullW, fullH := rgba.Bounds().Dx(), rgba.Bounds().Dy()
	scaled := resizeRGBA(rgba, paramInt(params, "maxWidth", 1280))
	jpg, err := encodeJPEG(scaled, paramInt(params, "quality", 72))
	if err != nil {
		return nil, err
	}
	return &ScreenCaptureResult{
		JPEG: jpg, Width: scaled.Bounds().Dx(), Height: scaled.Bounds().Dy(),
		ScreenWidth: fullW, ScreenHeight: fullH, OriginX: ox, OriginY: oy, Monitors: mons,
	}, nil
}

func (b *linuxBackend) UITree(params map[string]any) (map[string]any, error) {
	maxN := paramInt(params, "maxNodes", 100)
	py := fmt.Sprintf(`import json
try:
 import pyatspi
except Exception as e:
 print(json.dumps({"ok":False,"error":"需要安装 python3-pyatspi: "+str(e)})); raise SystemExit(0)
desktop = pyatspi.Registry.getDesktop(0); nodes = []
def walk(a, d):
 if d > 5 or len(nodes) >= %d: return
 try:
  nm = a.name or ""; rl = a.getRoleName() or ""
  if nm:
   e = a.queryComponent().getExtents(pyatspi.DESKTOP_COORDS)
   if e.width > 0 and e.height > 0:
    nodes.append({"id":f"at-{len(nodes)}","name":nm,"controlType":rl,"x":e.x,"y":e.y,"width":e.width,"height":e.height,"cx":e.x+e.width//2,"cy":e.y+e.height//2})
 except Exception: pass
 try:
  for i in range(min(a.childCount, 40)): walk(a.getChildAtIndex(i), d+1)
 except Exception: pass
for app in desktop: walk(app, 0)
print(json.dumps({"ok":True,"nodes":nodes}))`, maxN)
	out, err := exec.Command("python3", "-c", py).Output()
	if err != nil {
		return nil, err
	}
	var parsed map[string]any
	if err := json.Unmarshal(bytes.TrimSpace(out), &parsed); err != nil {
		return nil, err
	}
	if ok, _ := parsed["ok"].(bool); !ok {
		return nil, fmt.Errorf("%v", parsed["error"])
	}
	q := strings.ToLower(strings.TrimSpace(paramStr(params, "query", "")))
	clickName := strings.TrimSpace(paramStr(params, "clickName", ""))
	if rawNodes, ok := parsed["nodes"].([]any); ok {
		if q != "" {
			filtered := make([]any, 0, len(rawNodes))
			for _, item := range rawNodes {
				if n, ok := item.(map[string]any); ok {
					nm := strings.ToLower(paramStr(n, "name", ""))
					ct := strings.ToLower(paramStr(n, "controlType", ""))
					if strings.Contains(nm, q) || strings.Contains(ct, q) {
						filtered = append(filtered, n)
					}
				}
			}
			rawNodes = filtered
			parsed["nodes"] = rawNodes
		}
		if clickName != "" {
			cl := strings.ToLower(clickName)
			for _, item := range rawNodes {
				if n, ok := item.(map[string]any); ok {
					if strings.Contains(strings.ToLower(paramStr(n, "name", "")), cl) {
						cx, cy := paramInt(n, "cx", 0), paramInt(n, "cy", 0)
						if _, err := b.MouseAction(map[string]any{"action": "click", "x": cx, "y": cy}); err != nil {
							return nil, err
						}
						parsed["clicked"] = n
						break
					}
				}
			}
		}
	}
	return parsed, nil
}

func detectActiveX11WindowID() string {
	if !hasBin("xprop") {
		return ""
	}
	out, err := exec.Command("xprop", "-root", "_NET_ACTIVE_WINDOW").Output()
	if err != nil {
		return ""
	}
	parts := strings.Fields(string(out))
	for i := len(parts) - 1; i >= 0; i-- {
		tok := strings.TrimRight(parts[i], ",")
		if strings.HasPrefix(tok, "0x") {
			if v, err := strconv.ParseUint(strings.TrimPrefix(tok, "0x"), 16, 64); err == nil && v > 0 {
				return fmt.Sprintf("0x%x", v)
			}
		}
	}
	return ""
}

func (b *linuxBackend) WindowAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "list")))
	if !hasBin("wmctrl") {
		return nil, fmt.Errorf("窗口管理需要 wmctrl，可运行 sudo apt install wmctrl 安装")
	}
	if act == "list" || act == "active" {
		out, err := exec.Command("wmctrl", "-lGp").Output()
		if err != nil {
			return nil, err
		}
		activeHex := detectActiveX11WindowID()
		var wins []WindowItem
		var activeWin *WindowItem
		for _, line := range strings.Split(strings.TrimSpace(string(out)), "\n") {
			f := strings.Fields(line)
			if len(f) < 9 {
				continue
			}
			pid, _ := strconv.Atoi(f[2])
			x, _ := strconv.Atoi(f[3])
			y, _ := strconv.Atoi(f[4])
			w, _ := strconv.Atoi(f[5])
			h, _ := strconv.Atoi(f[6])
			isAct := false
			if activeHex != "" {
				if v, err := strconv.ParseUint(strings.TrimPrefix(strings.ToLower(f[0]), "0x"), 16, 64); err == nil {
					isAct = fmt.Sprintf("0x%x", v) == activeHex
				}
			}
			item := WindowItem{Hwnd: f[0], PID: pid, X: x, Y: y, Width: w, Height: h, Active: isAct, Title: strings.Join(f[8:], " ")}
			wins = append(wins, item)
			if isAct && activeWin == nil {
				cp := item
				activeWin = &cp
			}
		}
		if act == "active" {
			return map[string]any{"ok": true, "window": activeWin}, nil
		}
		return map[string]any{"ok": true, "windows": wins}, nil
	}
	target := paramStr(params, "hwnd", "")
	byID := target != ""
	if target == "" {
		target = paramStr(params, "title", "")
	}
	if target == "" {
		return nil, fmt.Errorf("需提供 hwnd 或 title")
	}
	prefix := func(args ...string) []string {
		if byID {
			return append([]string{"-i"}, args...)
		}
		return args
	}
	switch act {
	case "focus":
		return map[string]any{"ok": true, "action": act}, exec.Command("wmctrl", prefix("-a", target)...).Run()
	case "close":
		return map[string]any{"ok": true, "action": act}, exec.Command("wmctrl", prefix("-c", target)...).Run()
	case "maximize":
		return map[string]any{"ok": true, "action": act}, exec.Command("wmctrl", prefix("-r", target, "-b", "add,maximized_vert,maximized_horz")...).Run()
	case "restore":
		return map[string]any{"ok": true, "action": act}, exec.Command("wmctrl", prefix("-r", target, "-b", "remove,maximized_vert,maximized_horz")...).Run()
	default:
		return map[string]any{"ok": true, "action": act}, nil
	}
}

func linuxMouseBtnCode(button string) (xdotoolBtn string, ydoDown, ydoUp, ydoClick string) {
	switch strings.ToLower(strings.TrimSpace(button)) {
	case "right":
		return "3", "0x41", "0x81", "0xC1"
	case "middle":
		return "2", "0x42", "0x82", "0xC2"
	default:
		return "1", "0x40", "0x80", "0xC0"
	}
}

func (b *linuxBackend) moveSmoothLinux(tx, ty, durationMs int, useYdo bool) error {
	if durationMs <= 25 {
		if useYdo {
			return exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(tx), "-y", strconv.Itoa(ty)).Run()
		}
		return exec.Command("xdotool", "mousemove", "--", strconv.Itoa(tx), strconv.Itoa(ty)).Run()
	}
	sx, sy, ok := b.CursorPos()
	if !ok {
		if useYdo {
			return exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(tx), "-y", strconv.Itoa(ty)).Run()
		}
		return exec.Command("xdotool", "mousemove", "--", strconv.Itoa(tx), strconv.Itoa(ty)).Run()
	}
	if durationMs > 2000 {
		durationMs = 2000
	}
	steps := maxInt(5, minInt(20, durationMs/25))
	sleepDur := time.Duration(durationMs/steps) * time.Millisecond
	for i := 1; i <= steps; i++ {
		t := float64(i) / float64(steps)
		ease := t * t * (3 - 2*t)
		ix := sx + int(math.Round(float64(tx-sx)*ease))
		iy := sy + int(math.Round(float64(ty-sy)*ease))
		if useYdo {
			_ = exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(ix), "-y", strconv.Itoa(iy)).Run()
		} else {
			_ = exec.Command("xdotool", "mousemove", "--", strconv.Itoa(ix), strconv.Itoa(iy)).Run()
		}
		time.Sleep(sleepDur)
	}
	if useYdo {
		return exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(tx), "-y", strconv.Itoa(ty)).Run()
	}
	return exec.Command("xdotool", "mousemove", "--", strconv.Itoa(tx), strconv.Itoa(ty)).Run()
}

func (b *linuxBackend) MouseAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "click")))
	if act == "cursor_pos" {
		cx, cy, ok := b.CursorPos()
		return map[string]any{"ok": ok, "action": act, "x": cx, "y": cy, "monitors": b.detectMonitors()}, nil
	}
	var mons []MonitorInfo
	if paramBool(params, "normalized", false) {
		mons = b.detectMonitors()
	}
	rawX := paramFloat(params, "x", 0)
	rawY := paramFloat(params, "y", 0)
	x, y := resolveMonitorCoords(params, mons, rawX, rawY)
	btnX, ydoDown, ydoUp, ydoClick := linuxMouseBtnCode(paramStr(params, "button", "left"))
	if os.Getenv("WAYLAND_DISPLAY") != "" && hasBin("ydotool") {
		if _, hasX := params["x"]; hasX && act != "move_smooth" && act != "drag_path" {
			if err := exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(x), "-y", strconv.Itoa(y)).Run(); err != nil {
				return nil, fmt.Errorf("ydotool mousemove 失败: %w", err)
			}
		}
		switch act {
		case "move":
		case "move_smooth":
			if err := b.moveSmoothLinux(x, y, paramInt(params, "durationMs", 220), true); err != nil {
				return nil, err
			}
		case "click":
			cnt := maxInt(1, minInt(5, paramInt(params, "count", 1)))
			for i := 0; i < cnt; i++ {
				if err := exec.Command("ydotool", "click", ydoClick).Run(); err != nil {
					return nil, err
				}
				if i+1 < cnt {
					time.Sleep(40 * time.Millisecond)
				}
			}
		case "right_click":
			if err := exec.Command("ydotool", "click", "0xC1").Run(); err != nil {
				return nil, err
			}
		case "middle_click":
			if err := exec.Command("ydotool", "click", "0xC2").Run(); err != nil {
				return nil, err
			}
		case "double_click":
			for i := 0; i < 2; i++ {
				if err := exec.Command("ydotool", "click", ydoClick).Run(); err != nil {
					return nil, err
				}
				if i == 0 {
					time.Sleep(40 * time.Millisecond)
				}
			}
		case "triple_click":
			for i := 0; i < 3; i++ {
				if err := exec.Command("ydotool", "click", ydoClick).Run(); err != nil {
					return nil, err
				}
				if i < 2 {
					time.Sleep(40 * time.Millisecond)
				}
			}
		case "down":
			if err := exec.Command("ydotool", "click", ydoDown).Run(); err != nil {
				return nil, err
			}
		case "up":
			if err := exec.Command("ydotool", "click", ydoUp).Run(); err != nil {
				return nil, err
			}
		case "drag":
			tx, ty := resolveMonitorCoords(params, mons, paramFloat(params, "toX", rawX), paramFloat(params, "toY", rawY))
			if err := exec.Command("ydotool", "click", ydoDown).Run(); err != nil {
				return nil, err
			}
			moveErr := b.moveSmoothLinux(tx, ty, paramInt(params, "durationMs", 220), true)
			upErr := exec.Command("ydotool", "click", ydoUp).Run()
			if moveErr != nil {
				return nil, moveErr
			}
			if upErr != nil {
				return nil, upErr
			}
			x, y = tx, ty
		case "drag_path":
			pts := parseCoordPoints(params, mons)
			if len(pts) < 2 {
				return nil, fmt.Errorf("drag_path 至少需要 2 个坐标点")
			}
			_ = exec.Command("ydotool", "mousemove", "-a", "-x", strconv.Itoa(pts[0][0]), "-y", strconv.Itoa(pts[0][1])).Run()
			if err := exec.Command("ydotool", "click", ydoDown).Run(); err != nil {
				return nil, err
			}
			segDur := maxInt(35, paramInt(params, "durationMs", 360)/(len(pts)-1))
			for i := 1; i < len(pts); i++ {
				_ = b.moveSmoothLinux(pts[i][0], pts[i][1], segDur, true)
			}
			if err := exec.Command("ydotool", "click", ydoUp).Run(); err != nil {
				return nil, err
			}
			x, y = pts[len(pts)-1][0], pts[len(pts)-1][1]
		case "scroll":
			dy := paramInt(params, "deltaY", 0)
			dx := paramInt(params, "deltaX", 0)
			if dy == 0 && dx == 0 {
				dy = -120
			}
			stepY, stepX := dy/40, dx/40
			if dy != 0 && stepY == 0 {
				if dy > 0 {
					stepY = 1
				} else {
					stepY = -1
				}
			}
			if dx != 0 && stepX == 0 {
				if dx > 0 {
					stepX = 1
				} else {
					stepX = -1
				}
			}
			if err := exec.Command("ydotool", "mousemove", "-w", "--", strconv.Itoa(stepX), strconv.Itoa(stepY)).Run(); err != nil {
				return nil, err
			}
		default:
			return nil, fmt.Errorf("未知鼠标动作: %s", act)
		}
		return map[string]any{"ok": true, "backend": "ydotool", "action": act, "x": x, "y": y}, nil
	}
	if !hasBin("xdotool") {
		return nil, fmt.Errorf("操控鼠标需要额外工具。X11 请安装 xdotool，Wayland 请安装 ydotool")
	}
	xs, ys := strconv.Itoa(x), strconv.Itoa(y)
	switch act {
	case "move":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys).Run()
	case "move_smooth":
		return map[string]any{"ok": true, "action": act, "x": x, "y": y}, b.moveSmoothLinux(x, y, paramInt(params, "durationMs", 220), false)
	case "click":
		cnt := maxInt(1, minInt(5, paramInt(params, "count", 1)))
		return map[string]any{"ok": true, "x": x, "y": y, "count": cnt}, exec.Command("xdotool", "mousemove", "--", xs, ys, "click", "--repeat", strconv.Itoa(cnt), btnX).Run()
	case "double_click":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "click", "--repeat", "2", btnX).Run()
	case "triple_click":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "click", "--repeat", "3", btnX).Run()
	case "right_click":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "click", "3").Run()
	case "middle_click":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "click", "2").Run()
	case "down":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "mousedown", btnX).Run()
	case "up":
		return map[string]any{"ok": true, "x": x, "y": y}, exec.Command("xdotool", "mousemove", "--", xs, ys, "mouseup", btnX).Run()
	case "drag":
		tx, ty := resolveMonitorCoords(params, mons, paramFloat(params, "toX", rawX), paramFloat(params, "toY", rawY))
		if err := exec.Command("xdotool", "mousemove", "--", xs, ys, "mousedown", btnX).Run(); err != nil {
			return nil, err
		}
		moveErr := b.moveSmoothLinux(tx, ty, paramInt(params, "durationMs", 220), false)
		upErr := exec.Command("xdotool", "mouseup", btnX).Run()
		if moveErr != nil {
			return nil, moveErr
		}
		return map[string]any{"ok": true, "action": act, "x": tx, "y": ty}, upErr
	case "drag_path":
		pts := parseCoordPoints(params, mons)
		if len(pts) < 2 {
			return nil, fmt.Errorf("drag_path 至少需要 2 个坐标点")
		}
		if err := exec.Command("xdotool", "mousemove", "--", strconv.Itoa(pts[0][0]), strconv.Itoa(pts[0][1]), "mousedown", btnX).Run(); err != nil {
			return nil, err
		}
		segDur := maxInt(35, paramInt(params, "durationMs", 360)/(len(pts)-1))
		for i := 1; i < len(pts); i++ {
			_ = b.moveSmoothLinux(pts[i][0], pts[i][1], segDur, false)
		}
		err := exec.Command("xdotool", "mouseup", btnX).Run()
		return map[string]any{"ok": true, "action": act, "x": pts[len(pts)-1][0], "y": pts[len(pts)-1][1]}, err
	case "scroll":
		dy := paramInt(params, "deltaY", 0)
		dx := paramInt(params, "deltaX", 0)
		if dy == 0 && dx == 0 {
			dy = -120
		}
		if _, hasX := params["x"]; hasX {
			_ = exec.Command("xdotool", "mousemove", "--", xs, ys).Run()
		}
		if dy != 0 {
			btn := "5"
			if dy > 0 {
				btn = "4"
			}
			rep := maxInt(1, minInt(15, absInt(dy)/40))
			if err := exec.Command("xdotool", "click", "--repeat", strconv.Itoa(rep), btn).Run(); err != nil {
				return nil, err
			}
		}
		if dx != 0 {
			btn := "7"
			if dx < 0 {
				btn = "6"
			}
			rep := maxInt(1, minInt(15, absInt(dx)/40))
			if err := exec.Command("xdotool", "click", "--repeat", strconv.Itoa(rep), btn).Run(); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "action": "scroll", "x": x, "y": y}, nil
	default:
		return nil, fmt.Errorf("未知鼠标动作: %s", act)
	}
}

func linuxKeySym(k string) string {
	switch strings.ToLower(strings.TrimSpace(k)) {
	case "enter", "return":
		return "Return"
	case "esc", "escape":
		return "Escape"
	case "backspace":
		return "BackSpace"
	case "tab":
		return "Tab"
	case "space":
		return "space"
	case "ctrl", "control":
		return "ctrl"
	case "cmd", "command", "meta", "super", "win", "windows", "lwin":
		return "Super_L"
	case "alt", "option":
		return "Alt_L"
	case "shift":
		return "Shift_L"
	case "up":
		return "Up"
	case "down":
		return "Down"
	case "left":
		return "Left"
	case "right":
		return "Right"
	case "home":
		return "Home"
	case "end":
		return "End"
	case "pageup", "pgup":
		return "Page_Up"
	case "pagedown", "pgdn":
		return "Page_Down"
	case "delete", "del":
		return "Delete"
	case "insert", "ins":
		return "Insert"
	case "-", "minus":
		return "minus"
	case "=", "equal", "equals":
		return "equal"
	case "[", "left_bracket":
		return "bracketleft"
	case "]", "right_bracket":
		return "bracketright"
	case "\\", "backslash":
		return "backslash"
	case ";", "semicolon":
		return "semicolon"
	case "'", "apostrophe", "quote":
		return "apostrophe"
	case ",", "comma":
		return "comma"
	case ".", "period":
		return "period"
	case "/", "slash":
		return "slash"
	case "`", "grave":
		return "grave"
	default:
		return strings.TrimSpace(k)
	}
}

func linuxEvdevKeyCode(k string) (int, bool) {
	ev := map[string]int{
		"esc": 1, "escape": 1, "1": 2, "2": 3, "3": 4, "4": 5, "5": 6, "6": 7, "7": 8, "8": 9, "9": 10, "0": 11,
		"-": 12, "minus": 12, "=": 13, "equal": 13, "backspace": 14, "tab": 15,
		"q": 16, "w": 17, "e": 18, "r": 19, "t": 20, "y": 21, "u": 22, "i": 23, "o": 24, "p": 25,
		"[": 26, "left_bracket": 26, "]": 27, "right_bracket": 27, "enter": 28, "return": 28,
		"ctrl": 29, "control": 29, "a": 30, "s": 31, "d": 32, "f": 33, "g": 34, "h": 35, "j": 36, "k": 37, "l": 38,
		";": 39, "semicolon": 39, "'": 40, "apostrophe": 40, "`": 41, "grave": 41,
		"shift": 42, "\\": 43, "backslash": 43, "z": 44, "x": 45, "c": 46, "v": 47, "b": 48, "n": 49, "m": 50,
		",": 51, "comma": 51, ".": 52, "period": 52, "/": 53, "slash": 53,
		"alt": 56, "option": 56, "space": 57, "capslock": 58,
		"f1": 59, "f2": 60, "f3": 61, "f4": 62, "f5": 63, "f6": 64, "f7": 65, "f8": 66, "f9": 67, "f10": 68,
		"f11": 87, "f12": 88, "home": 102, "up": 103, "pageup": 104, "left": 105, "right": 106,
		"end": 107, "down": 108, "pagedown": 109, "insert": 110, "delete": 111, "del": 111,
		"win": 125, "super": 125, "meta": 125, "cmd": 125,
	}
	c, ok := ev[strings.ToLower(strings.TrimSpace(k))]
	return c, ok
}

func (b *linuxBackend) KeyboardAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "type")))
	if os.Getenv("WAYLAND_DISPLAY") != "" && hasBin("wtype") {
		switch act {
		case "type":
			if err := exec.Command("wtype", "--", paramStr(params, "text", "")).Run(); err != nil {
				return nil, err
			}
			if paramBool(params, "pressEnter", false) {
				if err := exec.Command("wtype", "-k", "Return").Run(); err != nil {
					return nil, err
				}
			}
			return map[string]any{"ok": true, "backend": "wtype", "action": "type"}, nil
		case "key":
			k := linuxKeySym(paramStr(params, "key", "Return"))
			cnt := maxInt(1, minInt(20, paramInt(params, "count", 1)))
			for i := 0; i < cnt; i++ {
				if err := exec.Command("wtype", "-k", k).Run(); err != nil {
					return nil, err
				}
			}
			return map[string]any{"ok": true, "backend": "wtype", "action": "key", "count": cnt}, nil
		case "key_down":
			k := linuxKeySym(paramStr(params, "key", ""))
			return map[string]any{"ok": true, "backend": "wtype", "action": act}, exec.Command("wtype", "-P", k).Run()
		case "key_up":
			k := linuxKeySym(paramStr(params, "key", ""))
			return map[string]any{"ok": true, "backend": "wtype", "action": act}, exec.Command("wtype", "-p", k).Run()
		case "hotkey":
			keys := paramStrSlice(params, "keys")
			if len(keys) == 0 {
				return nil, fmt.Errorf("hotkey 需提供 keys 数组")
			}
			var mods []string
			var args []string
			mainKey := ""
			for _, raw := range keys {
				switch strings.ToLower(raw) {
				case "ctrl", "control":
					mods = append(mods, "ctrl")
				case "alt", "option":
					mods = append(mods, "alt")
				case "shift":
					mods = append(mods, "shift")
				case "win", "super", "meta", "logo", "cmd":
					mods = append(mods, "logo")
				default:
					mainKey = linuxKeySym(raw)
				}
			}
			for _, m := range mods {
				args = append(args, "-M", m)
			}
			if mainKey != "" {
				args = append(args, "-k", mainKey)
			}
			for i := len(mods) - 1; i >= 0; i-- {
				args = append(args, "-m", mods[i])
			}
			return map[string]any{"ok": true, "backend": "wtype", "action": "hotkey"}, exec.Command("wtype", args...).Run()
		default:
			return nil, fmt.Errorf("未知键盘动作: %s", act)
		}
	}
	if os.Getenv("WAYLAND_DISPLAY") != "" && hasBin("ydotool") {
		switch act {
		case "type":
			if err := exec.Command("ydotool", "type", "--", paramStr(params, "text", "")).Run(); err != nil {
				return nil, err
			}
			if paramBool(params, "pressEnter", false) {
				if err := exec.Command("ydotool", "key", "28:1", "28:0").Run(); err != nil {
					return nil, err
				}
			}
			return map[string]any{"ok": true, "backend": "ydotool", "action": "type"}, nil
		case "key_down", "key_up":
			if code, ok := linuxEvdevKeyCode(paramStr(params, "key", "")); ok {
				state := "1"
				if act == "key_up" {
					state = "0"
				}
				return map[string]any{"ok": true, "backend": "ydotool", "action": act}, exec.Command("ydotool", "key", fmt.Sprintf("%d:%s", code, state)).Run()
			}
		case "key":
			if code, ok := linuxEvdevKeyCode(paramStr(params, "key", "enter")); ok {
				cnt := maxInt(1, minInt(20, paramInt(params, "count", 1)))
				for i := 0; i < cnt; i++ {
					if err := exec.Command("ydotool", "key", fmt.Sprintf("%d:1", code), fmt.Sprintf("%d:0", code)).Run(); err != nil {
						return nil, err
					}
				}
				return map[string]any{"ok": true, "backend": "ydotool", "action": "key", "count": cnt}, nil
			}
		case "hotkey":
			keys := paramStrSlice(params, "keys")
			var seq []string
			var codes []int
			for _, k := range keys {
				if c, ok := linuxEvdevKeyCode(k); ok {
					codes = append(codes, c)
					seq = append(seq, fmt.Sprintf("%d:1", c))
				}
			}
			for i := len(codes) - 1; i >= 0; i-- {
				seq = append(seq, fmt.Sprintf("%d:0", codes[i]))
			}
			if len(seq) > 0 {
				return map[string]any{"ok": true, "backend": "ydotool", "action": "hotkey"}, exec.Command("ydotool", append([]string{"key"}, seq...)...).Run()
			}
		}
	}
	if !hasBin("xdotool") {
		return nil, fmt.Errorf("键盘输入需要额外工具。X11 请安装 xdotool，Wayland 请安装 wtype 或 ydotool")
	}
	switch act {
	case "type":
		if err := exec.Command("xdotool", "type", "--clearmodifiers", "--delay", "6", "--", paramStr(params, "text", "")).Run(); err != nil {
			return nil, err
		}
		if paramBool(params, "pressEnter", false) {
			if err := exec.Command("xdotool", "key", "Return").Run(); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "action": "type"}, nil
	case "key":
		k := linuxKeySym(paramStr(params, "key", "Return"))
		cnt := maxInt(1, minInt(20, paramInt(params, "count", 1)))
		holdMs := paramInt(params, "holdMs", 0)
		for i := 0; i < cnt; i++ {
			if holdMs > 20 {
				_ = exec.Command("xdotool", "keydown", "--", k).Run()
				time.Sleep(time.Duration(minInt(3000, holdMs)) * time.Millisecond)
				if err := exec.Command("xdotool", "keyup", "--", k).Run(); err != nil {
					return nil, err
				}
			} else if err := exec.Command("xdotool", "key", "--", k).Run(); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "action": "key", "count": cnt}, nil
	case "key_down":
		k := linuxKeySym(paramStr(params, "key", ""))
		return map[string]any{"ok": true, "action": act, "key": k}, exec.Command("xdotool", "keydown", "--", k).Run()
	case "key_up":
		k := linuxKeySym(paramStr(params, "key", ""))
		return map[string]any{"ok": true, "action": act, "key": k}, exec.Command("xdotool", "keyup", "--", k).Run()
	case "hotkey":
		keys := paramStrSlice(params, "keys")
		mapped := make([]string, 0, len(keys))
		for _, k := range keys {
			mapped = append(mapped, linuxKeySym(k))
		}
		return map[string]any{"ok": true, "action": "hotkey"}, exec.Command("xdotool", "key", "--", strings.Join(mapped, "+")).Run()
	default:
		return nil, fmt.Errorf("未知键盘动作: %s", act)
	}
}

// ProcessAction reads /proc natively in pure Go without forking ps.
func (b *linuxBackend) ProcessAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "list")))
	switch act {
	case "list":
		entries, err := os.ReadDir("/proc")
		if err != nil {
			return nil, err
		}
		q := strings.ToLower(paramStr(params, "query", ""))
		limit := paramInt(params, "limit", 60)
		var list []ProcessItem
		for _, e := range entries {
			if !e.IsDir() {
				continue
			}
			pid, err := strconv.Atoi(e.Name())
			if err != nil {
				continue
			}
			comm, err := os.ReadFile(filepath.Join("/proc", e.Name(), "comm"))
			if err != nil {
				continue
			}
			name := strings.TrimSpace(string(comm))
			if q != "" && !strings.Contains(strings.ToLower(name), q) {
				continue
			}
			list = append(list, ProcessItem{PID: pid, Name: name})
			if len(list) >= limit {
				break
			}
		}
		return map[string]any{"ok": true, "processes": list}, nil
	case "launch":
		target := paramStr(params, "target", "")
		cmd := exec.Command(target, paramStrSlice(params, "args")...)
		if err := cmd.Start(); err != nil {
			return nil, err
		}
		go func() { _ = cmd.Wait() }()
		return map[string]any{"ok": true, "launched": target, "pid": cmd.Process.Pid}, nil
	case "kill":
		if pid := paramInt(params, "pid", 0); pid > 0 {
			if pid == os.Getpid() {
				return nil, fmt.Errorf("拒绝结束当前代理自身进程")
			}
			return map[string]any{"ok": true, "killed": pid}, syscall.Kill(pid, syscall.SIGKILL)
		}
		if name := paramStr(params, "name", ""); name != "" {
			return map[string]any{"ok": true, "killed": name}, exec.Command("pkill", "-f", "--", name).Run()
		}
		return nil, fmt.Errorf("kill 需提供 pid 或 name")
	default:
		return nil, fmt.Errorf("未知进程动作: %s", act)
	}
}

func (b *linuxBackend) SystemAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "info")))
	switch act {
	case "info":
		m := collectSystemInfo()
		m["ok"] = true
		m["monitors"] = b.detectMonitors()
		return m, nil
	case "monitors":
		return map[string]any{"ok": true, "monitors": b.detectMonitors()}, nil
	case "volume":
		lvl := paramInt(params, "level", 50)
		if hasBin("pactl") {
			return map[string]any{"ok": true, "level": lvl}, exec.Command("pactl", "set-sink-volume", "@DEFAULT_SINK@", fmt.Sprintf("%d%%", lvl)).Run()
		}
		return map[string]any{"ok": true, "level": lvl}, exec.Command("amixer", "sset", "Master", fmt.Sprintf("%d%%", lvl)).Run()
	case "mute":
		flag := "1"
		if !paramBool(params, "muted", true) {
			flag = "0"
		}
		if hasBin("pactl") {
			return map[string]any{"ok": true}, exec.Command("pactl", "set-sink-mute", "@DEFAULT_SINK@", flag).Run()
		}
		return map[string]any{"ok": true}, exec.Command("amixer", "sset", "Master", "toggle").Run()
	case "lock":
		return map[string]any{"ok": true}, exec.Command("loginctl", "lock-session").Run()
	case "sleep":
		return map[string]any{"ok": true}, exec.Command("systemctl", "suspend").Run()
	case "restart":
		return map[string]any{"ok": true}, exec.Command("systemctl", "reboot").Run()
	case "shutdown":
		return map[string]any{"ok": true}, exec.Command("systemctl", "poweroff").Run()
	default:
		return nil, fmt.Errorf("未知系统动作: %s", act)
	}
}

func (b *linuxBackend) ClipboardAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(paramStr(params, "action", "get"))
	isWayland := os.Getenv("WAYLAND_DISPLAY") != ""
	if act == "set" {
		txt := paramStr(params, "text", "")
		var cmd *exec.Cmd
		if isWayland && hasBin("wl-copy") {
			cmd = exec.Command("wl-copy")
		} else if hasBin("xclip") {
			cmd = exec.Command("xclip", "-selection", "clipboard")
		} else {
			return nil, fmt.Errorf("请安装 wl-clipboard 或 xclip")
		}
		cmd.Stdin = strings.NewReader(txt)
		if err := cmd.Run(); err != nil {
			return nil, fmt.Errorf("剪贴板写入失败: %w", err)
		}
		return map[string]any{"ok": true, "action": "set", "length": len([]rune(txt))}, nil
	}
	var cmd *exec.Cmd
	if isWayland && hasBin("wl-paste") {
		cmd = exec.Command("wl-paste", "-n")
	} else if hasBin("xclip") {
		cmd = exec.Command("xclip", "-o", "-selection", "clipboard")
	} else {
		return nil, fmt.Errorf("请安装 wl-clipboard 或 xclip")
	}
	out, err := cmd.Output()
	if err != nil {
		return nil, err
	}
	return map[string]any{"ok": true, "text": string(out)}, nil
}
