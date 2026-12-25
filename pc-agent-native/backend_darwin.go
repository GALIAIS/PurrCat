//go:build darwin

package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"image"
	"image/draw"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Embedded zero-dependency Swift CoreGraphics + Accessibility persistent worker compiled on target Mac via swiftc -O.
const macSwiftHelperSource = `
import Foundation
import CoreGraphics
import AppKit
import ApplicationServices
import Carbon

func postMouse(_ type: CGEventType, _ x: Double, _ y: Double, _ btn: CGMouseButton, _ clicks: Int64 = 1) {
    let pt = CGPoint(x: x, y: y)
    if let ev = CGEvent(mouseEventSource: nil, mouseType: type, mouseCursorPosition: pt, mouseButton: btn) {
        ev.setIntegerValueField(.mouseEventClickState, value: clicks)
        ev.post(tap: .cghidEventTap)
    }
}

func numVal(_ req: [String: Any], _ key: String, _ def: Double) -> Double {
    if let d = req[key] as? Double { return d }
    if let i = req[key] as? Int { return Double(i) }
    return def
}

func currentMonitors() -> [[String: Any]] {
    let screens = NSScreen.screens
    if screens.isEmpty { return [] }
    let primaryH = screens[0].frame.height
    var list: [[String: Any]] = []
    for (idx, s) in screens.enumerated() {
        let f = s.frame
        let cgX = Int(f.origin.x)
        let cgY = Int(primaryH - (f.origin.y + f.height))
        var nm = "Display \(idx + 1)"
        if #available(macOS 10.15, *) {
            if !s.localizedName.isEmpty { nm = s.localizedName }
        }
        list.append([
            "index": idx,
            "name": nm,
            "primary": idx == 0,
            "x": cgX,
            "y": cgY,
            "width": Int(f.width),
            "height": Int(f.height)
        ])
    }
    return list
}

func resolveCoords(_ req: [String: Any], _ rawX: Double, _ rawY: Double) -> (Double, Double) {
    let normalized = (req["normalized"] as? Bool) ?? false
    if !normalized { return (rawX, rawY) }
    let screens = NSScreen.screens
    if screens.isEmpty { return (rawX, rawY) }
    let primaryH = screens[0].frame.height
    let reqIdx = Int(numVal(req, "monitor", 0))
    let idx = (reqIdx >= 0 && reqIdx < screens.count) ? reqIdx : 0
    let f = screens[idx].frame
    let cgOriginX = Double(f.origin.x)
    let cgOriginY = Double(primaryH - (f.origin.y + f.height))
    let nx = max(0.0, min(1000.0, rawX))
    let ny = max(0.0, min(1000.0, rawY))
    return (cgOriginX + nx * Double(f.width) / 1000.0, cgOriginY + ny * Double(f.height) / 1000.0)
}

func mouseButtonTuple(_ name: String) -> (CGEventType, CGEventType, CGEventType, CGMouseButton) {
    switch name.lowercased() {
    case "right": return (.rightMouseDown, .rightMouseUp, .rightMouseDragged, .right)
    case "middle": return (.otherMouseDown, .otherMouseUp, .otherMouseDragged, .center)
    default: return (.leftMouseDown, .leftMouseUp, .leftMouseDragged, .left)
    }
}

func smoothMove(_ toX: Double, _ toY: Double, _ durMs: Int, _ dragType: CGEventType? = nil, _ btn: CGMouseButton = .left) {
    let cur = CGEvent(source: nil)?.location ?? CGPoint(x: toX, y: toY)
    let sx = Double(cur.x), sy = Double(cur.y)
    let clamped = max(20, min(2000, durMs))
    let steps = max(6, clamped / 16)
    let sleepUs = useconds_t(max(4000, (clamped * 1000) / steps))
    let evType = dragType ?? .mouseMoved
    for i in 1...steps {
        let t = Double(i) / Double(steps)
        let ease = t * t * (3.0 - 2.0 * t)
        let ix = sx + (toX - sx) * ease
        let iy = sy + (toY - sy) * ease
        postMouse(evType, ix, iy, btn)
        usleep(sleepUs)
    }
    postMouse(evType, toX, toY, btn)
}

func macKeyCode(_ raw: String) -> CGKeyCode? {
    let map: [String: CGKeyCode] = [
        "a": 0, "s": 1, "d": 2, "f": 3, "h": 4, "g": 5, "z": 6, "x": 7, "c": 8, "v": 9,
        "b": 11, "q": 12, "w": 13, "e": 14, "r": 15, "y": 16, "t": 17,
        "1": 18, "2": 19, "3": 20, "4": 21, "6": 22, "5": 23, "=": 24, "equal": 24, "equals": 24,
        "9": 25, "7": 26, "-": 27, "minus": 27, "8": 28, "0": 29,
        "]": 30, "right_bracket": 30, "o": 31, "u": 32, "[": 33, "left_bracket": 33,
        "i": 34, "p": 35, "enter": 36, "return": 36, "l": 37, "j": 38,
        "'": 39, "apostrophe": 39, "quote": 39, "k": 40, ";": 41, "semicolon": 41,
        "\\": 42, "backslash": 42, ",": 43, "comma": 43, "/": 44, "slash": 44,
        "n": 45, "m": 46, ".": 47, "period": 47, "tab": 48, "space": 49, "\u{60}": 50, "grave": 50,
        "backspace": 51, "escape": 53, "esc": 53, "cmd": 55, "command": 55, "meta": 55, "super": 55, "win": 55,
        "shift": 56, "capslock": 57, "option": 58, "alt": 58, "ctrl": 59, "control": 59,
        "f1": 122, "f2": 120, "f3": 99, "f4": 118, "f5": 96, "f6": 97, "f7": 98, "f8": 100,
        "f9": 101, "f10": 109, "f11": 103, "f12": 111,
        "home": 115, "pageup": 116, "pgup": 116, "delete": 117, "del": 117,
        "end": 119, "pagedown": 121, "pgdn": 121,
        "left": 123, "right": 124, "down": 125, "up": 126
    ]
    return map[raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()]
}

func handle(_ req: [String: Any]) -> [String: Any] {
    let op = (req["op"] as? String) ?? ""
    if op == "monitors" {
        return ["ok": true, "monitors": currentMonitors()]
    }
    if op == "cursor_pos" {
        let loc = CGEvent(source: nil)?.location ?? CGPoint.zero
        return ["ok": true, "x": Int(loc.x), "y": Int(loc.y), "monitors": currentMonitors()]
    }
    if op == "active_window" {
        let app = NSWorkspace.shared.frontmostApplication
        let appName = app?.localizedName ?? ""
        var title = appName
        if let pid = app?.processIdentifier, AXIsProcessTrusted() {
            let axApp = AXUIElementCreateApplication(pid)
            var win: CFTypeRef?
            if AXUIElementCopyAttributeValue(axApp, kAXFocusedWindowAttribute as CFString, &win) == .success, let w = win {
                var tRef: CFTypeRef?
                if AXUIElementCopyAttributeValue(w as! AXUIElement, kAXTitleAttribute as CFString, &tRef) == .success, let t = tRef as? String, !t.isEmpty {
                    title = "\(appName) - \(t)"
                }
            }
        }
        return ["ok": true, "title": title, "app": appName]
    }
    if op == "security" {
        guard AXIsProcessTrusted() else { return ["ok": false, "error": "请授予辅助功能权限以核实安全输入状态"] }
        let system = AXUIElementCreateSystemWide()
        var focused: CFTypeRef?
        guard AXUIElementCopyAttributeValue(system, kAXFocusedUIElementAttribute as CFString, &focused) == .success,
              let value = focused, CFGetTypeID(value) == AXUIElementGetTypeID() else {
            return ["ok": false, "error": "无法读取当前焦点控件"]
        }
        let element = unsafeBitCast(value, to: AXUIElement.self)
        var subrole: CFTypeRef?
        let status = AXUIElementCopyAttributeValue(element, kAXSubroleAttribute as CFString, &subrole)
        guard status == .success || status == .attributeUnsupported || status == .noValue else {
            return ["ok": false, "error": "无法核实焦点控件类型"]
        }
        let names = NSWorkspace.shared.runningApplications.filter { !$0.isHidden && $0.activationPolicy == .regular }
            .flatMap { [$0.localizedName ?? "", $0.bundleIdentifier ?? ""] }.joined(separator: " ")
        return ["ok": true, "appName": names, "secureInput": IsSecureEventInputEnabled() || (subrole as? String) == "AXSecureTextField"]
    }
    if (op == "mouse" || op == "type" || op == "key" || op == "key_down" || op == "key_up" || op == "hotkey") && !AXIsProcessTrusted() {
        return ["ok": false, "error": "macOS 辅助功能未授权，请在 系统设置 → 隐私与安全性 → 辅助功能 中授权 galiais-desktop"]
    }
    if op == "mouse" {
        let act = ((req["action"] as? String) ?? "click").lowercased()
        if act == "cursor_pos" {
            let loc = CGEvent(source: nil)?.location ?? CGPoint.zero
            return ["ok": true, "action": act, "x": Int(loc.x), "y": Int(loc.y), "monitors": currentMonitors()]
        }
        let rawX = numVal(req, "x", 0)
        let rawY = numVal(req, "y", 0)
        let (x, y) = resolveCoords(req, rawX, rawY)
        let (downEv, upEv, dragEv, btn) = mouseButtonTuple((req["button"] as? String) ?? "left")
        if act == "move" { postMouse(.mouseMoved, x, y, .left) }
        else if act == "move_smooth" { smoothMove(x, y, Int(numVal(req, "durationMs", 220))) }
        else if act == "click" {
            let cnt = max(1, min(5, Int(numVal(req, "count", 1))))
            for i in 1...cnt {
                postMouse(downEv, x, y, btn, Int64(i)); usleep(15000); postMouse(upEv, x, y, btn, Int64(i))
                if i < cnt { usleep(35000) }
            }
        } else if act == "double_click" {
            postMouse(downEv, x, y, btn, 1); usleep(15000); postMouse(upEv, x, y, btn, 1); usleep(35000)
            postMouse(downEv, x, y, btn, 2); usleep(15000); postMouse(upEv, x, y, btn, 2)
        } else if act == "triple_click" {
            for i in 1...3 {
                postMouse(downEv, x, y, btn, Int64(i)); usleep(15000); postMouse(upEv, x, y, btn, Int64(i))
                if i < 3 { usleep(35000) }
            }
        } else if act == "right_click" { postMouse(.rightMouseDown, x, y, .right); postMouse(.rightMouseUp, x, y, .right) }
        else if act == "middle_click" { postMouse(.otherMouseDown, x, y, .center); postMouse(.otherMouseUp, x, y, .center) }
        else if act == "down" { postMouse(downEv, x, y, btn) }
        else if act == "up" { postMouse(upEv, x, y, btn) }
        else if act == "drag" {
            let (tx, ty) = resolveCoords(req, numVal(req, "toX", rawX), numVal(req, "toY", rawY))
            let dur = Int(numVal(req, "durationMs", 220))
            postMouse(.mouseMoved, x, y, btn); usleep(15000)
            postMouse(downEv, x, y, btn); usleep(15000)
            smoothMove(tx, ty, dur, dragEv, btn)
            usleep(15000); postMouse(upEv, tx, ty, btn)
            return ["ok": true, "action": act, "x": Int(tx), "y": Int(ty)]
        } else if act == "drag_path" {
            guard let rawPts = req["points"] as? [Any], rawPts.count >= 2 else {
                return ["ok": false, "error": "drag_path 至少需要 2 个坐标点"]
            }
            var pts: [(Double, Double)] = []
            for item in rawPts {
                if let m = item as? [String: Any] {
                    pts.append(resolveCoords(req, numVal(m, "x", 0), numVal(m, "y", 0)))
                } else if let a = item as? [Any], a.count >= 2 {
                    let rx = (a[0] as? Double) ?? Double((a[0] as? Int) ?? 0)
                    let ry = (a[1] as? Double) ?? Double((a[1] as? Int) ?? 0)
                    pts.append(resolveCoords(req, rx, ry))
                }
            }
            if pts.count < 2 { return ["ok": false, "error": "drag_path 坐标点无效"] }
            let totalDur = max(60, Int(numVal(req, "durationMs", 360)))
            let segDur = max(35, totalDur / (pts.count - 1))
            postMouse(.mouseMoved, pts[0].0, pts[0].1, btn); usleep(15000)
            postMouse(downEv, pts[0].0, pts[0].1, btn); usleep(15000)
            for i in 1..<pts.count { smoothMove(pts[i].0, pts[i].1, segDur, dragEv, btn) }
            usleep(15000); postMouse(upEv, pts.last!.0, pts.last!.1, btn)
            return ["ok": true, "action": act, "x": Int(pts.last!.0), "y": Int(pts.last!.1)]
        } else if act == "scroll" {
            if req["x"] != nil { postMouse(.mouseMoved, x, y, .left) }
            let rawDy = numVal(req, "deltaY", 0.0)
            let rawDx = numVal(req, "deltaX", 0.0)
            var dy = Int32(rawDy / 40.0)
            var dx = Int32(rawDx / 40.0)
            if rawDy != 0 && dy == 0 { dy = rawDy > 0 ? 1 : -1 }
            if rawDx != 0 && dx == 0 { dx = rawDx > 0 ? 1 : -1 }
            if dy == 0 && dx == 0 { dy = -3 }
            if let ev = CGEvent(scrollWheelEvent2Source: nil, units: .line, wheelCount: 2, wheel1: dy, wheel2: dx, wheel3: 0) {
                ev.post(tap: .cghidEventTap)
            }
        } else {
            return ["ok": false, "error": "未知鼠标动作: \(act)"]
        }
        return ["ok": true, "action": act, "x": Int(x), "y": Int(y)]
    }
    if op == "key_down" || op == "key_up" {
        let keyName = (req["key"] as? String) ?? ""
        guard let code = macKeyCode(keyName) else { return ["ok": false, "error": "未识别的 macOS 键名: \(keyName)"] }
        if let ev = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: op == "key_down") {
            ev.post(tap: .cghidEventTap)
        }
        return ["ok": true, "action": op, "key": keyName]
    }
    if op == "key" {
        let keyName = (req["key"] as? String) ?? "enter"
        guard let code = macKeyCode(keyName) else { return ["ok": false, "error": "未识别的 macOS 键名: \(keyName)"] }
        let cnt = max(1, min(20, Int(numVal(req, "count", 1))))
        let holdUs = useconds_t(max(0, min(3000, Int(numVal(req, "holdMs", 15)))) * 1000)
        for i in 0..<cnt {
            if let d = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: true) { d.post(tap: .cghidEventTap) }
            if holdUs > 0 { usleep(holdUs) }
            if let u = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: false) { u.post(tap: .cghidEventTap) }
            if i + 1 < cnt { usleep(25000) }
        }
        return ["ok": true, "action": "key", "key": keyName, "count": cnt]
    }
    if op == "hotkey" {
        guard let keys = req["keys"] as? [String], !keys.isEmpty else { return ["ok": false, "error": "hotkey 需提供 keys 数组"] }
        var flags: CGEventFlags = []
        var modCodes: [CGKeyCode] = []
        var mainCode: CGKeyCode? = nil
        for raw in keys {
            let k = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            switch k {
            case "cmd", "command", "meta", "super", "win": flags.insert(.maskCommand); modCodes.append(55)
            case "ctrl", "control": flags.insert(.maskControl); modCodes.append(59)
            case "alt", "option": flags.insert(.maskAlternate); modCodes.append(58)
            case "shift": flags.insert(.maskShift); modCodes.append(56)
            default:
                if let c = macKeyCode(k) { mainCode = c }
            }
        }
        for mc in modCodes {
            if let d = CGEvent(keyboardEventSource: nil, virtualKey: mc, keyDown: true) { d.flags = flags; d.post(tap: .cghidEventTap) }
        }
        if let mc = mainCode {
            if let d = CGEvent(keyboardEventSource: nil, virtualKey: mc, keyDown: true) { d.flags = flags; d.post(tap: .cghidEventTap) }
            usleep(20000)
            if let u = CGEvent(keyboardEventSource: nil, virtualKey: mc, keyDown: false) { u.flags = flags; u.post(tap: .cghidEventTap) }
        } else {
            usleep(20000)
        }
        for mc in modCodes.reversed() {
            if let u = CGEvent(keyboardEventSource: nil, virtualKey: mc, keyDown: false) { u.post(tap: .cghidEventTap) }
        }
        return ["ok": true, "action": "hotkey", "keys": keys]
    }
    if op == "type" {
        let text = (req["text"] as? String) ?? ""
        let chars = Array(text.utf16)
        for u in chars {
            var ch = u
            if let d = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: true) {
                d.keyboardSetUnicodeString(stringLength: 1, unicodeString: &ch); d.post(tap: .cghidEventTap)
            }
            if let up = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: false) {
                up.keyboardSetUnicodeString(stringLength: 1, unicodeString: &ch); up.post(tap: .cghidEventTap)
            }
        }
        return ["ok": true, "length": text.count]
    }
    return ["ok": false, "error": "unknown op"]
}

while let line = readLine() {
    let res: [String: Any]
    if let data = line.data(using: .utf8),
       let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
        res = handle(obj)
    } else {
        res = ["ok": false, "error": "invalid json"]
    }
    if let out = try? JSONSerialization.data(withJSONObject: res), let s = String(data: out, encoding: .utf8) {
        print(s); fflush(stdout)
    } else {
        print("{\"ok\":false,\"error\":\"encode failed\"}"); fflush(stdout)
    }
}
`

type darwinBackend struct {
	mu      sync.Mutex
	cmd     *exec.Cmd
	stdin   io.WriteCloser
	stdout  *bufio.Reader
	done    chan struct{}
	noSwift bool
}

func newOSBackend() OSBackend { return &darwinBackend{} }

func (b *darwinBackend) Name() string { return "darwin-native-cg" }

func (b *darwinBackend) closeHelperLocked() {
	if b.stdin != nil {
		_ = b.stdin.Close()
		b.stdin = nil
	}
	if b.cmd != nil && b.cmd.Process != nil {
		_ = b.cmd.Process.Kill()
	}
	b.cmd = nil
	b.stdout = nil
	b.done = nil
}

func (b *darwinBackend) Close() {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.closeHelperLocked()
}

func (b *darwinBackend) DesktopSecurity() (map[string]any, error) {
	return b.callSwiftHelper(map[string]any{"op": "security"})
}

func (b *darwinBackend) callSwiftHelper(payload map[string]any) (map[string]any, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.noSwift {
		return nil, fmt.Errorf("swiftc unavailable")
	}
	if b.cmd != nil && b.done != nil {
		select {
		case <-b.done:
			b.closeHelperLocked()
		default:
		}
	}
	if b.cmd == nil {
		home, _ := os.UserHomeDir()
		binDir := filepath.Join(home, ".galiais-pc-agent", "bin")
		_ = os.MkdirAll(binDir, 0o700)
		sum := sha256.Sum256([]byte(macSwiftHelperSource))
		tag := hex.EncodeToString(sum[:6])
		binPath := filepath.Join(binDir, "galiais-mac-helper-"+tag)
		if _, err := os.Stat(binPath); err != nil {
			swiftc, errLook := exec.LookPath("swiftc")
			if errLook != nil {
				b.noSwift = true
				return nil, fmt.Errorf("swiftc unavailable")
			}
			srcPath := filepath.Join(binDir, "helper.swift")
			_ = os.WriteFile(srcPath, []byte(macSwiftHelperSource), 0o600)
			if out, errC := exec.Command(swiftc, "-O", srcPath, "-o", binPath).CombinedOutput(); errC != nil {
				b.noSwift = true
				return nil, fmt.Errorf("swiftc build failed: %s", string(out))
			}
		}
		cmd := exec.Command(binPath)
		sin, err := cmd.StdinPipe()
		if err != nil {
			return nil, err
		}
		sout, err := cmd.StdoutPipe()
		if err != nil {
			return nil, err
		}
		if err := cmd.Start(); err != nil {
			return nil, err
		}
		done := make(chan struct{})
		go func(c *exec.Cmd, ch chan struct{}) {
			_ = c.Wait()
			close(ch)
		}(cmd, done)
		b.cmd, b.stdin, b.stdout, b.done = cmd, sin, bufio.NewReader(sout), done
	}
	raw, _ := json.Marshal(payload)
	if _, err := b.stdin.Write(append(raw, '\n')); err != nil {
		b.closeHelperLocked()
		return nil, err
	}
	type readRes struct {
		line string
		err  error
	}
	ch := make(chan readRes, 1)
	rd := b.stdout
	go func() {
		l, e := rd.ReadString('\n')
		ch <- readRes{line: l, err: e}
	}()
	var line string
	select {
	case res := <-ch:
		if res.err != nil {
			b.closeHelperLocked()
			return nil, res.err
		}
		line = res.line
	case <-time.After(10 * time.Second):
		b.closeHelperLocked()
		return nil, fmt.Errorf("macOS Swift 辅助进程在 10 秒内未响应")
	}
	var out map[string]any
	if err := json.Unmarshal([]byte(strings.TrimSpace(line)), &out); err != nil {
		return nil, err
	}
	if ok, _ := out["ok"].(bool); !ok {
		return nil, fmt.Errorf("%v", out["error"])
	}
	return out, nil
}

func (b *darwinBackend) Monitors() []MonitorInfo {
	if res, err := b.callSwiftHelper(map[string]any{"op": "monitors"}); err == nil {
		if raw, ok := res["monitors"].([]any); ok && len(raw) > 0 {
			out := make([]MonitorInfo, 0, len(raw))
			for i, item := range raw {
				if m, ok := item.(map[string]any); ok {
					out = append(out, MonitorInfo{
						Index:   paramInt(m, "index", i),
						Name:    paramStr(m, "name", fmt.Sprintf("Display %d", i+1)),
						Primary: paramBool(m, "primary", i == 0),
						X:       paramInt(m, "x", 0),
						Y:       paramInt(m, "y", 0),
						Width:   paramInt(m, "width", 0),
						Height:  paramInt(m, "height", 0),
					})
				}
			}
			if len(out) > 0 {
				return out
			}
		}
	}
	if out, err := exec.Command("osascript", "-e", `tell application "Finder" to get bounds of window of desktop`).Output(); err == nil {
		parts := strings.Split(strings.TrimSpace(string(out)), ",")
		if len(parts) == 4 {
			w, _ := strconv.Atoi(strings.TrimSpace(parts[2]))
			h, _ := strconv.Atoi(strings.TrimSpace(parts[3]))
			if w > 0 && h > 0 {
				return []MonitorInfo{{Index: 0, Name: "Main Display", Primary: true, Width: w, Height: h}}
			}
		}
	}
	return []MonitorInfo{{Index: 0, Name: "Main Display", Primary: true, Width: 1440, Height: 900}}
}

func (b *darwinBackend) CursorPos() (int, int, bool) {
	if res, err := b.callSwiftHelper(map[string]any{"op": "cursor_pos"}); err == nil {
		return paramInt(res, "x", 0), paramInt(res, "y", 0), true
	}
	return 0, 0, false
}

func (b *darwinBackend) ActiveWindowTitle() string {
	if res, err := b.callSwiftHelper(map[string]any{"op": "active_window"}); err == nil {
		if t := strings.TrimSpace(paramStr(res, "title", "")); t != "" {
			return t
		}
	}
	out, err := exec.Command("osascript", "-e", `tell application "System Events" to get name of first application process whose frontmost is true`).Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

func (b *darwinBackend) CaptureScreen(params map[string]any) (*ScreenCaptureResult, error) {
	mons := b.Monitors()
	monIdx := paramInt(params, "monitor", 0)
	tmp := filepath.Join(os.TempDir(), "galiais-mac-"+randomHex(6)+".jpg")
	defer os.Remove(tmp)
	args := []string{"-x", "-t", "jpg"}
	if m := paramInt(params, "monitor", -2); m >= 0 {
		args = append(args, "-D", strconv.Itoa(m+1))
	}
	if reg, ok := params["region"].(map[string]any); ok && paramInt(reg, "width", 0) > 0 {
		args = append(args, "-R", fmt.Sprintf("%d,%d,%d,%d", paramInt(reg, "x", 0), paramInt(reg, "y", 0), paramInt(reg, "width", 0), paramInt(reg, "height", 0)))
	}
	args = append(args, tmp)
	if out, err := exec.Command("screencapture", args...).CombinedOutput(); err != nil {
		return nil, fmt.Errorf("截屏失败，请在系统设置的「隐私与安全性」中授权录屏。%s", string(out))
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
	rgba, ok := img.(*image.RGBA)
	if !ok || sb.Min != (image.Point{}) {
		rgba = image.NewRGBA(image.Rect(0, 0, sb.Dx(), sb.Dy()))
		draw.Draw(rgba, rgba.Bounds(), img, sb.Min, draw.Src)
	}
	scaled := resizeRGBA(rgba, paramInt(params, "maxWidth", 1280))
	jpg, err := encodeJPEG(scaled, paramInt(params, "quality", 72))
	if err != nil {
		return nil, err
	}
	sw, sh, ox, oy := sb.Dx(), sb.Dy(), 0, 0
	if monIdx >= 0 && monIdx < len(mons) && mons[monIdx].Width > 0 {
		sw, sh, ox, oy = mons[monIdx].Width, mons[monIdx].Height, mons[monIdx].X, mons[monIdx].Y
	}
	return &ScreenCaptureResult{
		JPEG: jpg, Width: scaled.Bounds().Dx(), Height: scaled.Bounds().Dy(),
		ScreenWidth: sw, ScreenHeight: sh, OriginX: ox, OriginY: oy, Monitors: mons,
	}, nil
}

func (b *darwinBackend) MouseAction(params map[string]any) (map[string]any, error) {
	req := map[string]any{"op": "mouse"}
	for k, v := range params {
		req[k] = v
	}
	res, err := b.callSwiftHelper(req)
	if err != nil {
		return nil, fmt.Errorf("鼠标操控失败，请安装 Xcode Command Line Tools 并授予辅助功能权限。%w", err)
	}
	return res, nil
}

func runOsascript(script string) error {
	if out, err := exec.Command("osascript", "-e", script).CombinedOutput(); err != nil {
		msg := strings.TrimSpace(string(out))
		if msg == "" {
			msg = err.Error()
		}
		return fmt.Errorf("osascript 失败: %s", msg)
	}
	return nil
}

func (b *darwinBackend) KeyboardAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "type")))
	if act == "type" {
		if res, err := b.callSwiftHelper(map[string]any{"op": "type", "text": paramStr(params, "text", "")}); err == nil {
			if paramBool(params, "pressEnter", false) {
				if err := runOsascript(`tell application "System Events" to key code 36`); err != nil {
					return nil, err
				}
			}
			return res, nil
		}
		// Fallback via pbcopy + Cmd+V
		c := exec.Command("pbcopy")
		c.Stdin = strings.NewReader(paramStr(params, "text", ""))
		if err := c.Run(); err != nil {
			return nil, fmt.Errorf("pbcopy 失败: %w", err)
		}
		if err := runOsascript(`tell application "System Events" to keystroke "v" using command down`); err != nil {
			return nil, err
		}
		if paramBool(params, "pressEnter", false) {
			if err := runOsascript(`tell application "System Events" to key code 36`); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "action": "type"}, nil
	}
	if act == "key_down" || act == "key_up" {
		res, err := b.callSwiftHelper(map[string]any{"op": act, "key": paramStr(params, "key", "")})
		if err != nil {
			return nil, fmt.Errorf("macOS %s 失败（需 Xcode CLT 与辅助功能权限）: %w", act, err)
		}
		return res, nil
	}
	if act == "key" {
		req := map[string]any{"op": "key", "key": paramStr(params, "key", "enter")}
		if c := paramInt(params, "count", 1); c > 1 {
			req["count"] = c
		}
		if hm := paramInt(params, "holdMs", 15); hm != 15 {
			req["holdMs"] = hm
		}
		if res, err := b.callSwiftHelper(req); err == nil {
			return res, nil
		}
		codeMap := map[string]int{"enter": 36, "return": 36, "tab": 48, "space": 49, "backspace": 51, "escape": 53, "esc": 53, "left": 123, "right": 124, "down": 125, "up": 126}
		k := strings.ToLower(paramStr(params, "key", "enter"))
		if code, ok := codeMap[k]; ok {
			if err := runOsascript(fmt.Sprintf(`tell application "System Events" to key code %d`, code)); err != nil {
				return nil, err
			}
		} else {
			if err := runOsascript(fmt.Sprintf(`tell application "System Events" to keystroke %q`, k)); err != nil {
				return nil, err
			}
		}
		return map[string]any{"ok": true, "action": "key"}, nil
	}
	if act == "hotkey" {
		keys := paramStrSlice(params, "keys")
		if res, err := b.callSwiftHelper(map[string]any{"op": "hotkey", "keys": keys}); err == nil {
			return res, nil
		}
		var mods []string
		mainKey := ""
		for _, raw := range keys {
			k := strings.ToLower(raw)
			switch k {
			case "cmd", "command", "meta", "win":
				mods = append(mods, "command down")
			case "ctrl", "control":
				mods = append(mods, "control down")
			case "alt", "option":
				mods = append(mods, "option down")
			case "shift":
				mods = append(mods, "shift down")
			default:
				mainKey = k
			}
		}
		using := ""
		if len(mods) > 0 {
			using = " using {" + strings.Join(mods, ", ") + "}"
		}
		if err := runOsascript(fmt.Sprintf(`tell application "System Events" to keystroke %q%s`, mainKey, using)); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "action": "hotkey", "keys": keys}, nil
	}
	return nil, fmt.Errorf("未知键盘动作: %s", act)
}

func (b *darwinBackend) UITree(params map[string]any) (map[string]any, error) {
	maxN := paramInt(params, "maxNodes", 80)
	script := fmt.Sprintf(`tell application "System Events"
  set frontProc to first application process whose frontmost is true
  set outList to {}
  try
    set win to front window of frontProc
    repeat with e in (entire contents of win)
      if (count of outList) >= %d then exit repeat
      try
        set pos to position of e
        set sz to size of e
        set end of outList to (role of e as string) & "||" & (name of e as string) & "||" & (item 1 of pos) & "," & (item 2 of pos) & "," & (item 1 of sz) & "," & (item 2 of sz)
      end try
    end repeat
  end try
  set AppleScript's text item delimiters to linefeed
  return outList as text
end tell`, maxN)
	out, err := exec.Command("osascript", "-e", script).Output()
	if err != nil {
		return nil, fmt.Errorf("读取 macOS 辅助功能树失败: %w", err)
	}
	q := strings.ToLower(paramStr(params, "query", ""))
	var nodes []UINode
	for i, part := range strings.Split(strings.TrimSpace(string(out)), "\n") {
		part = strings.TrimSpace(part)
		if part == "" {
			continue
		}
		segs := strings.Split(part, "||")
		if len(segs) < 3 {
			continue
		}
		nums := strings.Split(segs[2], ",")
		if len(nums) < 4 {
			continue
		}
		x, _ := strconv.Atoi(strings.TrimSpace(nums[0]))
		y, _ := strconv.Atoi(strings.TrimSpace(nums[1]))
		w, _ := strconv.Atoi(strings.TrimSpace(nums[2]))
		h, _ := strconv.Atoi(strings.TrimSpace(nums[3]))
		if q != "" && !strings.Contains(strings.ToLower(segs[1]), q) && !strings.Contains(strings.ToLower(segs[0]), q) {
			continue
		}
		nodes = append(nodes, UINode{ID: fmt.Sprintf("ax-%d", i), ControlType: segs[0], Name: segs[1], X: x, Y: y, Width: w, Height: h, CX: x + w/2, CY: y + h/2})
	}
	res := map[string]any{"ok": true, "nodes": nodes}
	if clickName := strings.TrimSpace(paramStr(params, "clickName", "")); clickName != "" {
		cl := strings.ToLower(clickName)
		for _, n := range nodes {
			if strings.Contains(strings.ToLower(n.Name), cl) {
				if _, err := b.MouseAction(map[string]any{"action": "click", "x": n.CX, "y": n.CY}); err != nil {
					return nil, err
				}
				res["clicked"] = n
				break
			}
		}
	}
	return res, nil
}

func (b *darwinBackend) WindowAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "list")))
	if act == "list" || act == "active" {
		out, err := exec.Command("osascript", "-e", `tell application "System Events"
  set rows to {}
  repeat with p in (every application process whose background only is false)
    repeat with w in (windows of p)
      try
        set pos to position of w
        set sz to size of w
        set end of rows to (name of p) & "||" & (name of w) & "||" & (frontmost of p) & "||" & (item 1 of pos) & "," & (item 2 of pos) & "," & (item 1 of sz) & "," & (item 2 of sz)
      end try
    end repeat
  end repeat
  set AppleScript's text item delimiters to linefeed
  return rows as text
end tell`).Output()
		if err != nil {
			return nil, err
		}
		var wins []WindowItem
		for _, r := range strings.Split(strings.TrimSpace(string(out)), "\n") {
			r = strings.TrimSpace(r)
			if r == "" {
				continue
			}
			p := strings.Split(r, "||")
			if len(p) < 4 {
				continue
			}
			nums := strings.Split(p[3], ",")
			if len(nums) < 4 {
				continue
			}
			x, _ := strconv.Atoi(strings.TrimSpace(nums[0]))
			y, _ := strconv.Atoi(strings.TrimSpace(nums[1]))
			w, _ := strconv.Atoi(strings.TrimSpace(nums[2]))
			h, _ := strconv.Atoi(strings.TrimSpace(nums[3]))
			item := WindowItem{Process: p[0], Title: p[1], Active: p[2] == "true", X: x, Y: y, Width: w, Height: h}
			if act == "list" || item.Active {
				wins = append(wins, item)
			}
		}
		return map[string]any{"ok": true, "windows": wins}, nil
	}
	title := paramStr(params, "title", "")
	if act == "focus" && title != "" {
		if err := runOsascript(fmt.Sprintf(`tell application %q to activate`, title)); err != nil {
			return nil, err
		}
	} else if act == "close" && title != "" {
		if err := runOsascript(fmt.Sprintf(`tell application "System Events" to click button 1 of front window of (first process whose name contains %q)`, title)); err != nil {
			return nil, err
		}
	}
	return map[string]any{"ok": true, "action": act, "title": title}, nil
}

func (b *darwinBackend) ProcessAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "list")))
	switch act {
	case "list":
		out, err := exec.Command("ps", "-axo", "pid,pcpu,pmem,comm").Output()
		if err != nil {
			return nil, err
		}
		q := strings.ToLower(paramStr(params, "query", ""))
		limit := paramInt(params, "limit", 50)
		var list []ProcessItem
		for i, l := range strings.Split(strings.TrimSpace(string(out)), "\n") {
			if i == 0 {
				continue
			}
			f := strings.Fields(l)
			if len(f) < 4 {
				continue
			}
			pid, _ := strconv.Atoi(f[0])
			cpu, _ := strconv.ParseFloat(f[1], 64)
			mem, _ := strconv.ParseFloat(f[2], 64)
			name := filepath.Base(strings.Join(f[3:], " "))
			if q != "" && !strings.Contains(strings.ToLower(name), q) {
				continue
			}
			list = append(list, ProcessItem{PID: pid, CPU: cpu, MemPct: mem, Name: name})
			if len(list) >= limit {
				break
			}
		}
		return map[string]any{"ok": true, "processes": list}, nil
	case "launch":
		target := paramStr(params, "target", "")
		cmd := exec.Command("open", "-a", target)
		if err := cmd.Start(); err != nil {
			return nil, err
		}
		go func() { _ = cmd.Wait() }()
		return map[string]any{"ok": true, "launched": target}, nil
	case "kill":
		if pid := paramInt(params, "pid", 0); pid > 0 {
			if pid == os.Getpid() {
				return nil, fmt.Errorf("拒绝结束当前代理自身进程")
			}
			return map[string]any{"ok": true, "killed": pid}, exec.Command("kill", "-9", strconv.Itoa(pid)).Run()
		}
		if name := paramStr(params, "name", ""); name != "" {
			return map[string]any{"ok": true, "killed": name}, exec.Command("pkill", "-f", "--", name).Run()
		}
		return nil, fmt.Errorf("kill 需提供 pid 或 name")
	default:
		return nil, fmt.Errorf("未知进程动作: %s", act)
	}
}

func (b *darwinBackend) SystemAction(params map[string]any) (map[string]any, error) {
	act := strings.ToLower(strings.TrimSpace(paramStr(params, "action", "info")))
	switch act {
	case "info":
		m := collectSystemInfo()
		m["ok"] = true
		m["monitors"] = b.Monitors()
		return m, nil
	case "monitors":
		return map[string]any{"ok": true, "monitors": b.Monitors()}, nil
	case "volume":
		lvl := paramInt(params, "level", 50)
		if lvl < 0 {
			lvl = 0
		}
		if lvl > 100 {
			lvl = 100
		}
		if err := runOsascript(fmt.Sprintf("set volume output volume %d", lvl)); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "level": lvl}, nil
	case "mute":
		muted := paramBool(params, "muted", true)
		if err := runOsascript(fmt.Sprintf("set volume output muted %v", muted)); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "muted": muted}, nil
	case "lock":
		if err := exec.Command("pmset", "displaysleepnow").Run(); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil
	case "sleep":
		if err := exec.Command("pmset", "sleepnow").Run(); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil
	case "restart":
		if err := runOsascript(`tell application "System Events" to restart`); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil
	case "shutdown":
		if err := runOsascript(`tell application "System Events" to shut down`); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true}, nil
	default:
		return nil, fmt.Errorf("未知系统动作: %s", act)
	}
}

func (b *darwinBackend) ClipboardAction(params map[string]any) (map[string]any, error) {
	if strings.ToLower(paramStr(params, "action", "get")) == "set" {
		txt := paramStr(params, "text", "")
		c := exec.Command("pbcopy")
		c.Stdin = strings.NewReader(txt)
		if err := c.Run(); err != nil {
			return nil, err
		}
		return map[string]any{"ok": true, "action": "set", "length": len([]rune(txt))}, nil
	}
	out, err := exec.Command("pbpaste").Output()
	if err != nil {
		return nil, err
	}
	return map[string]any{"ok": true, "text": string(out)}, nil
}
