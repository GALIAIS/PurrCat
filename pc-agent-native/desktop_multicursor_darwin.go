//go:build darwin

package main

import (
	"context"
	"fmt"
	"os/exec"
	"strings"
	"time"
)

type darwinFocuslessDispatcher struct{}

func NewPlatformFocuslessDispatcher() FocuslessDispatcher {
	return &darwinFocuslessDispatcher{}
}

func (d *darwinFocuslessDispatcher) SupportedMode() string {
	return "macos_ax_focusless"
}

func resolveDarwinProcessName(ctx context.Context, query string) (string, error) {
	// Use `on run argv` so user input is NEVER interpolated into AppleScript source code (zero injection).
	const probeScript = `on run argv
  set q to item 1 of argv
  tell application "System Events"
    set matched to (every process whose background only is false and (name contains q or title contains q))
    if (count of matched) is 0 then error "target process not found"
    return name of (item 1 of matched)
  end tell
end run`
	out, err := exec.CommandContext(ctx, "osascript", "-e", probeScript, "--", query).CombinedOutput()
	if err != nil {
		return "", fmt.Errorf("未找到匹配的 macOS 目标窗口/进程 %s: %s", query, strings.TrimSpace(string(out)))
	}
	realName := strings.TrimSpace(string(out))
	if isHardDeniedMultiCursorTarget(realName) || isHardDeniedMultiCursorTarget(query) {
		return "", fmt.Errorf("安全策略禁止多光标代理操作敏感应用: %s", realName)
	}
	return realName, nil
}

func (d *darwinFocuslessDispatcher) Dispatch(req FocuslessDispatchReq, backend OSBackend) (FocuslessDispatchResult, error) {
	appQuery := strings.TrimSpace(req.WindowTitle)
	if appQuery == "" {
		return FocuslessDispatchResult{}, fmt.Errorf("macOS 无焦点 AX 分发需要提供 windowTitle（目标应用/窗口名）")
	}
	if isHardDeniedMultiCursorTarget(appQuery) {
		return FocuslessDispatchResult{}, fmt.Errorf("安全策略禁止多光标代理操作敏感窗口: %s", appQuery)
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	realApp, err := resolveDarwinProcessName(ctx, appQuery)
	if err != nil {
		return FocuslessDispatchResult{}, err
	}

	switch req.Action {
	case "click_control":
		ctrl := strings.TrimSpace(req.ControlName)
		if ctrl == "" {
			return FocuslessDispatchResult{}, fmt.Errorf("click_control 需要提供 controlName")
		}
		const clickScript = `on run argv
  set appName to item 1 of argv
  set ctrlName to item 2 of argv
  tell application "System Events"
    tell process appName
      set targetBtns to (every UI element of entire contents of window 1 whose (role is "AXButton" or role is "AXMenuButton") and (name contains ctrlName or description contains ctrlName))
      if (count of targetBtns) is 0 then error "control not found"
      click item 1 of targetBtns
    end tell
  end tell
end run`
		if out, err := exec.CommandContext(ctx, "osascript", "-e", clickScript, "--", realApp, ctrl).CombinedOutput(); err != nil {
			return FocuslessDispatchResult{}, fmt.Errorf("macOS AX 无焦点点击失败: %s (%v)", strings.TrimSpace(string(out)), err)
		}
		return FocuslessDispatchResult{
			OK:          true,
			Mode:        "macos_ax",
			FocusStolen: false,
			ScreenX:     req.X,
			ScreenY:     req.Y,
			RootKey:     "title:" + strings.ToLower(realApp),
			WindowTitle: realApp,
			Detail:      map[string]any{"control": ctrl},
		}, nil
	case "type":
		const typeScript = `on run argv
  set appName to item 1 of argv
  set txt to item 2 of argv
  tell application "System Events"
    tell process appName
      set fields to (every UI element of entire contents of window 1 whose role is "AXTextArea" or role is "AXTextField")
      if (count of fields) is 0 then error "text field not found"
      set tf to item 1 of fields
      set curVal to value of tf
      if curVal is missing value then
        set value of tf to txt
      else
        set value of tf to ((curVal as text) & txt)
      end if
    end tell
  end tell
end run`
		if out, err := exec.CommandContext(ctx, "osascript", "-e", typeScript, "--", realApp, req.Text).CombinedOutput(); err != nil {
			return FocuslessDispatchResult{}, fmt.Errorf("macOS AX 无焦点输入失败: %s (%v)", strings.TrimSpace(string(out)), err)
		}
		return FocuslessDispatchResult{
			OK:          true,
			Mode:        "macos_ax",
			FocusStolen: false,
			ScreenX:     req.X,
			ScreenY:     req.Y,
			RootKey:     "title:" + strings.ToLower(realApp),
			WindowTitle: realApp,
		}, nil
	default:
		return FocuslessDispatchResult{}, fmt.Errorf("macOS 无焦点分发支持 click_control / type 及 browser(CDP) 操作，不支持: %s", req.Action)
	}
}
