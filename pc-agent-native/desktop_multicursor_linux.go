//go:build linux

package main

import (
	"context"
	"fmt"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type linuxFocuslessDispatcher struct{}

func NewPlatformFocuslessDispatcher() FocuslessDispatcher {
	return &linuxFocuslessDispatcher{}
}

func (d *linuxFocuslessDispatcher) SupportedMode() string {
	return "linux_x11_window_dispatch"
}

var (
	safeLinuxWidRe = regexp.MustCompile(`^[0-9]+$`)
	safeX11KeyRe   = regexp.MustCompile(`^[A-Za-z0-9_+-]{1,40}$`)
)

func resolveLinuxWindowVerified(ctx context.Context, req FocuslessDispatchReq) (string, string, error) {
	if _, err := exec.LookPath("xdotool"); err != nil {
		return "", "", fmt.Errorf("Linux 无焦点窗口分发需要安装 xdotool")
	}
	wid := strings.TrimSpace(req.Hwnd)
	if wid != "" {
		if n, ok := parseUintAuto(wid); ok && n > 0 {
			wid = strconv.FormatUint(n, 10)
		}
		if !safeLinuxWidRe.MatchString(wid) {
			return "", "", fmt.Errorf("无效 Linux X11 窗口 ID: %s", wid)
		}
	} else {
		q := strings.TrimSpace(req.WindowTitle)
		if q == "" {
			return "", "", fmt.Errorf("Linux 无焦点分发需要提供 hwnd(X11 window id) 或 windowTitle")
		}
		if isHardDeniedMultiCursorTarget(q) {
			return "", "", fmt.Errorf("安全策略禁止多光标代理操作敏感窗口: %s", q)
		}
		// Escape regex metacharacters + pass `--` to prevent option/regex wildcard injection
		escaped := regexp.QuoteMeta(q)
		out, err := exec.CommandContext(ctx, "xdotool", "search", "--onlyvisible", "--name", "--", escaped).Output()
		if err != nil {
			return "", "", fmt.Errorf("未找到匹配 X11 窗口: %s", q)
		}
		lines := strings.Fields(strings.TrimSpace(string(out)))
		if len(lines) == 0 || !safeLinuxWidRe.MatchString(lines[0]) {
			return "", "", fmt.Errorf("未找到匹配 X11 窗口: %s", q)
		}
		wid = lines[0]
	}
	// Always verify real X11 window title & PID against hard-deny policy
	nameOut, err := exec.CommandContext(ctx, "xdotool", "getwindowname", wid).Output()
	if err != nil {
		return "", "", fmt.Errorf("目标 X11 窗口无效或已关闭: %s", wid)
	}
	realTitle := strings.TrimSpace(string(nameOut))
	if isHardDeniedMultiCursorTarget(realTitle) {
		return "", "", fmt.Errorf("安全策略禁止多光标代理操作敏感窗口: %s", realTitle)
	}
	return wid, realTitle, nil
}

func (d *linuxFocuslessDispatcher) Dispatch(req FocuslessDispatchReq, backend OSBackend) (FocuslessDispatchResult, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	wid, realTitle, err := resolveLinuxWindowVerified(ctx, req)
	if err != nil {
		return FocuslessDispatchResult{}, err
	}

	var args []string
	switch req.Action {
	case "click", "double_click", "right_click", "click_control":
		btn := "1"
		if strings.EqualFold(req.Button, "right") || req.Action == "right_click" {
			btn = "3"
		}
		args = []string{"click", "--window", wid}
		if req.DoubleClick || req.Action == "double_click" {
			args = append(args, "--repeat", "2", "--delay", "50")
		}
		args = append(args, "--", btn)
	case "type":
		args = []string{"type", "--window", wid, "--delay", "0", "--", req.Text}
	case "key":
		k := strings.TrimSpace(req.Key)
		if strings.EqualFold(k, "enter") {
			k = "Return"
		}
		if !safeX11KeyRe.MatchString(k) {
			return FocuslessDispatchResult{}, fmt.Errorf("拒绝非法 X11 按键名: %s", k)
		}
		args = []string{"key", "--window", wid, "--", k}
	case "scroll":
		btn := "5"
		if req.DeltaY > 0 {
			btn = "4"
		}
		steps := req.DeltaY
		if steps < 0 {
			steps = -steps
		}
		if steps < 1 {
			steps = 1
		}
		if steps > 24 {
			steps = 24
		}
		args = []string{"click", "--window", wid, "--repeat", strconv.Itoa(steps), "--", btn}
	default:
		return FocuslessDispatchResult{}, fmt.Errorf("Linux 无焦点分发不支持动作: %s", req.Action)
	}

	if out, err := exec.CommandContext(ctx, "xdotool", args...).CombinedOutput(); err != nil {
		return FocuslessDispatchResult{}, fmt.Errorf("xdotool 无焦点投递失败: %s (%v)", strings.TrimSpace(string(out)), err)
	}
	return FocuslessDispatchResult{
		OK:          true,
		Mode:        "linux_x11_window_dispatch",
		FocusStolen: false,
		ScreenX:     req.X,
		ScreenY:     req.Y,
		RootKey:     "hwnd:" + wid,
		Hwnd:        wid,
		WindowTitle: realTitle,
	}, nil
}
