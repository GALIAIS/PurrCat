//go:build !windows

package main

import (
	"os/exec"
	"syscall"
	"time"
)

func configureKeptPtyCmd(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
}

func killKeptPtyProcessTree(cmd *exec.Cmd) {
	if cmd == nil || cmd.Process == nil {
		return
	}
	pid := cmd.Process.Pid
	if pid <= 0 {
		return
	}
	// Terminate entire process group so grandchildren never keep stdout/stderr pipes open.
	_ = syscall.Kill(-pid, syscall.SIGTERM)
	go func(p int) {
		time.Sleep(150 * time.Millisecond)
		_ = syscall.Kill(-p, syscall.SIGKILL)
	}(pid)
}
