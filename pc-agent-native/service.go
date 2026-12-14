package main

import (
	"bytes"
	"encoding/xml"
	"fmt"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"
	"unicode/utf16"
)

var (
	autostartCacheMu   sync.Mutex
	autostartCachedVal bool
	autostartCachedAt  time.Time
)

func setAutostartCache(val bool) {
	autostartCacheMu.Lock()
	autostartCachedVal = val
	autostartCachedAt = time.Now()
	autostartCacheMu.Unlock()
}

const (
	winTaskName         = "GaliaisDesktopAgent"
	winRunRegKey        = `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
	winRunRegValueName  = "GaliaisDesktopAgent"
	macLaunchAgentLabel = "com.galiais.desktop"
	linuxServiceName    = "galiais-desktop.service"
	linuxDesktopFile    = "galiais-desktop.desktop"
)

func xmlEscape(s string) string {
	var b bytes.Buffer
	_ = xml.EscapeText(&b, []byte(s))
	return b.String()
}

// buildAutostartArgs constructs non-secret CLI arguments for login autostart services.
// Secrets (token, relaySecret) are ALWAYS loaded from 0600 config.json and never placed on command lines.
func buildAutostartArgs(cfg *AgentConfig, targetOS string) []string {
	args := []string{
		"--host", cfg.Host,
		"--port", fmt.Sprintf("%d", cfg.Port),
		"--permission", cfg.PermissionLevel,
	}
	if targetOS == "windows" {
		args = append(args, "--tray")
	}
	if cfg.AutoTLS || cfg.TLS {
		args = append(args, "--auto-tls")
	}
	if cfg.RelayURL != "" {
		args = append(args, "--relay", cfg.RelayURL, "--pair-id", cfg.PairID)
	}
	if cfg.DisableDiscover {
		args = append(args, "--no-discovery")
	}
	if cfg.DisableUsbWatch {
		args = append(args, "--no-usb-watch")
	}
	return args
}

func quoteWindowsArg(a string) string {
	if a == "" {
		return `""`
	}
	if !strings.ContainsAny(a, " \t\"") {
		return a
	}
	return `"` + strings.ReplaceAll(a, `"`, `\"`) + `"`
}

func encodeUTF16LEWithBOM(s string) []byte {
	u16 := utf16.Encode([]rune(s))
	buf := make([]byte, 2+len(u16)*2)
	buf[0] = 0xFF
	buf[1] = 0xFE
	for i, v := range u16 {
		buf[2+i*2] = byte(v)
		buf[2+i*2+1] = byte(v >> 8)
	}
	return buf
}

func buildWindowsTaskXML(exe string, args []string) string {
	argParts := make([]string, 0, len(args))
	for _, a := range args {
		argParts = append(argParts, quoteWindowsArg(a))
	}
	argLine := strings.Join(argParts, " ")
	workDir := filepath.Dir(exe)
	userIDTag := ""
	if u, err := user.Current(); err == nil {
		id := strings.TrimSpace(u.Uid)
		if id == "" {
			id = strings.TrimSpace(u.Username)
		}
		if id != "" {
			userIDTag = fmt.Sprintf("\n      <UserId>%s</UserId>", xmlEscape(id))
		}
	}
	return fmt.Sprintf(`<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>PurrCat Native Desktop Computer Use Agent (Background Tray + Auto USB Recognition)</Description>
  </RegistrationInfo>
  <Triggers>
    <LogonTrigger>
      <Enabled>true</Enabled>%s
    </LogonTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">%s
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>true</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>7</Priority>
    <RestartOnFailure>
      <Interval>PT1M</Interval>
      <Count>3</Count>
    </RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>%s</Command>
      <Arguments>%s</Arguments>
      <WorkingDirectory>%s</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
`, userIDTag, userIDTag, xmlEscape(exe), xmlEscape(argLine), xmlEscape(workDir))
}

// isAutostartInstalled reports whether login autostart is currently enabled on this OS.
// Cached in memory for 60s so hot endpoints (/health, agent/ping) never spawn schtasks.exe per request.
func isAutostartInstalled() bool {
	autostartCacheMu.Lock()
	if !autostartCachedAt.IsZero() && time.Since(autostartCachedAt) < 60*time.Second {
		val := autostartCachedVal
		autostartCacheMu.Unlock()
		return val
	}
	autostartCacheMu.Unlock()

	val := probeAutostartInstalled()
	setAutostartCache(val)
	return val
}

func probeAutostartInstalled() bool {
	switch runtime.GOOS {
	case "windows":
		cmd := exec.Command("schtasks.exe", "/Query", "/TN", winTaskName)
		configureHiddenCmd(cmd)
		if cmd.Run() == nil {
			return true
		}
		reg := exec.Command("reg.exe", "query", winRunRegKey, "/v", winRunRegValueName)
		configureHiddenCmd(reg)
		return reg.Run() == nil

	case "darwin":
		home, _ := os.UserHomeDir()
		plist := filepath.Join(home, "Library", "LaunchAgents", macLaunchAgentLabel+".plist")
		_, err := os.Stat(plist)
		return err == nil

	default:
		home, _ := os.UserHomeDir()
		unit := filepath.Join(home, ".config", "systemd", "user", linuxServiceName)
		if _, err := os.Stat(unit); err == nil {
			return true
		}
		desktop := filepath.Join(home, ".config", "autostart", linuxDesktopFile)
		_, err := os.Stat(desktop)
		return err == nil
	}
}

// manageAutostartService installs or removes OS-native login autostart for galiais-desktop.
func manageAutostartService(action string, cfg *AgentConfig) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	exe, _ = filepath.Abs(exe)
	args := buildAutostartArgs(cfg, runtime.GOOS)

	switch runtime.GOOS {
	case "windows":
		if action == "uninstall" {
			delTask := exec.Command("schtasks.exe", "/Delete", "/TN", winTaskName, "/F")
			configureHiddenCmd(delTask)
			errTask := delTask.Run()

			delReg := exec.Command("reg.exe", "delete", winRunRegKey, "/v", winRunRegValueName, "/f")
			configureHiddenCmd(delReg)
			errReg := delReg.Run()

			if errTask != nil && errReg != nil {
				return fmt.Errorf("未找到已注册的 Windows 开机自启项")
			}
			setAutostartCache(false)
			fmt.Println("已卸载 Windows 开机自启任务")
			return nil
		}

		// Preferred: Scheduled Task XML (hidden window, runs on battery, auto-restarts on failure, no UAC prompt).
		tmpXML := filepath.Join(os.TempDir(), "galiais-desktop-task.xml")
		xmlContent := buildWindowsTaskXML(exe, args)
		taskErr := os.WriteFile(tmpXML, encodeUTF16LEWithBOM(xmlContent), 0o600)
		if taskErr == nil {
			defer os.Remove(tmpXML)
			createCmd := exec.Command("schtasks.exe", "/Create", "/TN", winTaskName, "/XML", tmpXML, "/F")
			configureHiddenCmd(createCmd)
			taskErr = createCmd.Run()
		}
		quoted := make([]string, 0, len(args)+1)
		quoted = append(quoted, quoteWindowsArg(exe))
		for _, a := range args {
			quoted = append(quoted, quoteWindowsArg(a))
		}
		fullCmdLine := strings.Join(quoted, " ")
		if taskErr != nil {
			// Second choice: standard non-elevated per-user ONLOGON scheduled task via /TR.
			onLogonCmd := exec.Command("schtasks.exe", "/Create", "/TN", winTaskName, "/TR", fullCmdLine, "/SC", "ONLOGON", "/F")
			configureHiddenCmd(onLogonCmd)
			taskErr = onLogonCmd.Run()
		}
		if taskErr != nil {
			// Fallback: HKCU Run registry key (works even if Task Scheduler service is restricted).
			regCmd := exec.Command("reg.exe", "add", winRunRegKey, "/v", winRunRegValueName, "/t", "REG_SZ", "/d", fullCmdLine, "/f")
			configureHiddenCmd(regCmd)
			if regErr := regCmd.Run(); regErr != nil {
				return fmt.Errorf("注册 Windows 自启失败。schtasks 返回 %v，reg 返回 %v", taskErr, regErr)
			}
			setAutostartCache(true)
			fmt.Printf("已通过注册表安装 Windows 开机自启项: %s\n", winRunRegValueName)
			return nil
		}
		// Remove legacy HKCU Run duplicate if Scheduled Task succeeded cleanly.
		cleanReg := exec.Command("reg.exe", "delete", winRunRegKey, "/v", winRunRegValueName, "/f")
		configureHiddenCmd(cleanReg)
		_ = cleanReg.Run()
		setAutostartCache(true)
		fmt.Printf("已设置 Windows 登录后自动在托盘运行 · %s\n", winTaskName)
		return nil

	case "darwin":
		home, _ := os.UserHomeDir()
		plistDir := filepath.Join(home, "Library", "LaunchAgents")
		plist := filepath.Join(plistDir, macLaunchAgentLabel+".plist")
		logPath := filepath.Join(home, ".galiais-pc-agent", "agent.log")
		if action == "uninstall" {
			_ = exec.Command("launchctl", "unload", plist).Run()
			_ = os.Remove(plist)
			fmt.Println("已卸载 macOS LaunchAgent")
			return nil
		}
		_ = os.MkdirAll(plistDir, 0o755)
		_ = os.MkdirAll(filepath.Dir(logPath), 0o700)
		var xmlArgs strings.Builder
		xmlArgs.WriteString(fmt.Sprintf("    <string>%s</string>\n", xmlEscape(exe)))
		for _, a := range args {
			xmlArgs.WriteString(fmt.Sprintf("    <string>%s</string>\n", xmlEscape(a)))
		}
		content := fmt.Sprintf(`<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>Label</key><string>%s</string>
  <key>ProgramArguments</key><array>
%s  </array>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>ProcessType</key><string>Background</string>
  <key>StandardOutPath</key><string>%s</string>
  <key>StandardErrorPath</key><string>%s</string>
</dict></plist>
`, macLaunchAgentLabel, xmlArgs.String(), xmlEscape(logPath), xmlEscape(logPath))
		if err := os.WriteFile(plist, []byte(content), 0o600); err != nil {
			return err
		}
		_ = exec.Command("launchctl", "unload", plist).Run()
		if err := exec.Command("launchctl", "load", "-w", plist).Run(); err != nil {
			return err
		}
		fmt.Printf("已安装并启动 macOS LaunchAgent: %s\n", plist)
		return nil

	default:
		home, _ := os.UserHomeDir()
		unitDir := filepath.Join(home, ".config", "systemd", "user")
		unit := filepath.Join(unitDir, linuxServiceName)
		autostartDir := filepath.Join(home, ".config", "autostart")
		desktopPath := filepath.Join(autostartDir, linuxDesktopFile)
		if action == "uninstall" {
			_ = exec.Command("systemctl", "--user", "disable", "--now", linuxServiceName).Run()
			_ = os.Remove(unit)
			_ = os.Remove(desktopPath)
			_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
			fmt.Println("已卸载 Linux 开机自启服务")
			return nil
		}
		execLine := fmt.Sprintf(`"%s"`, exe)
		for _, a := range args {
			execLine += fmt.Sprintf(` "%s"`, a)
		}

		// Install systemd user service when available; always fall back to XDG desktop autostart otherwise.
		_ = os.MkdirAll(unitDir, 0o755)
		unitText := fmt.Sprintf(`[Unit]
Description=PurrCat Native Desktop Computer Use Agent
After=graphical-session.target

[Service]
ExecStart=%s
Restart=always
RestartSec=3

[Install]
WantedBy=default.target
`, execLine)
		if err := os.WriteFile(unit, []byte(unitText), 0o600); err != nil {
			return err
		}
		_ = exec.Command("systemctl", "--user", "daemon-reload").Run()
		if err := exec.Command("systemctl", "--user", "enable", "--now", linuxServiceName).Run(); err == nil {
			fmt.Printf("已安装并启动 Linux systemd 服务: %s\n", unit)
			return nil
		}

		// XDG Desktop Autostart fallback (e.g., WSL / non-systemd desktop sessions).
		_ = os.MkdirAll(autostartDir, 0o755)
		desktopText := fmt.Sprintf(`[Desktop Entry]
Type=Application
Name=PurrCat Desktop Agent
Comment=PurrCat Computer Use Background Agent
Exec=%s
Terminal=false
Hidden=false
NoDisplay=true
X-GNOME-Autostart-enabled=true
`, execLine)
		if err := os.WriteFile(desktopPath, []byte(desktopText), 0o600); err != nil {
			return err
		}
		fmt.Printf("已写入 XDG 登录自启配置: %s\n", desktopPath)
		return nil
	}
}
