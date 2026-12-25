package main

import (
	"fmt"
	"os"
	"path/filepath"
)

const previousName = "solbraid"
const previousDesktop = "." + previousName + "-pc-agent"
const desktopDir = ".galiais-pc-agent"

// Import the old pairing only once. Never move an installed executable, lock or audit log.
func importDesktopState(home string) error {
	old, current := filepath.Join(home, previousDesktop), filepath.Join(home, desktopDir)
	info, err := os.Lstat(old)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if !info.IsDir() {
		return fmt.Errorf("旧电脑端配置目录无效")
	}
	if err := os.MkdirAll(current, 0700); err != nil {
		return err
	}
	if info, err := os.Lstat(current); err != nil || !info.IsDir() {
		return fmt.Errorf("电脑端配置目录无效")
	}
	if _, err := os.Lstat(filepath.Join(current, "config.json")); !os.IsNotExist(err) {
		return err
	}
	// Create STOP first. A partial upgrade must never expose an active desktop.
	for _, name := range []string{"STOP", "tls", "config.json"} {
		source := filepath.Join(old, name)
		info, err := os.Lstat(source)
		if os.IsNotExist(err) {
			continue
		}
		if err != nil {
			return err
		}
		if name == "tls" {
			if !info.IsDir() {
				return fmt.Errorf("旧证书目录无效")
			}
			dst := filepath.Join(current, name)
			if err := os.MkdirAll(dst, 0700); err != nil {
				return err
			}
			if info, err := os.Lstat(dst); err != nil || !info.IsDir() {
				return fmt.Errorf("证书目录无效")
			}
			for _, file := range []string{"server.key", "server.crt"} {
				if err := copyDesktopSetting(filepath.Join(source, file), filepath.Join(dst, file)); err != nil {
					return err
				}
			}
		} else if err := copyDesktopSetting(source, filepath.Join(current, name)); err != nil {
			return err
		}
	}
	return nil
}

func copyDesktopSetting(source, target string) error {
	info, err := os.Lstat(source)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() || info.Size() > 4<<20 {
		return fmt.Errorf("电脑端配置文件无效")
	}
	data, err := os.ReadFile(source)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(target), ".upgrade-*")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, writeErr := tmp.Write(data)
	if err := tmp.Close(); err != nil {
		return err
	}
	if writeErr != nil {
		return writeErr
	}
	if err := os.Link(tmp.Name(), target); !os.IsExist(err) {
		return err
	}
	return nil
}

// assertNoSymlinkSegments ensures targetDir and every intermediate segment under it is symlink-free.
func assertNoSymlinkSegments(baseDir, relPath string) error {
	baseInfo, err := os.Lstat(baseDir)
	if err != nil {
		return err
	}
	if baseInfo.Mode()&os.ModeSymlink != 0 || !baseInfo.IsDir() {
		return fmt.Errorf("恢复目标目录拒绝符号链接: %s", baseDir)
	}
	cur := baseDir
	for _, part := range splitRelSegments(relPath) {
		cur = filepath.Join(cur, part)
		if info, err := os.Lstat(cur); err == nil {
			if info.Mode()&os.ModeSymlink != 0 {
				return fmt.Errorf("恢复路径拒绝符号链接目标: %s", cur)
			}
		} else if !os.IsNotExist(err) {
			return err
		}
	}
	return nil
}

func splitRelSegments(cleanRel string) []string {
	var out []string
	for cur := cleanRel; cur != "" && cur != "."; {
		dir, file := filepath.Split(cur)
		if file != "" {
			out = append(out, file)
		}
		dir = filepath.Clean(dir)
		if dir == cur || dir == "." {
			break
		}
		cur = dir
	}
	for i, j := 0, len(out)-1; i < j; i, j = i+1, j-1 {
		out[i], out[j] = out[j], out[i]
	}
	return out
}

// restoreDesktopStateSanitized restores backup config & auxiliary files while stripping
// source device identity/secrets, rejecting symlink traversal, and sealing RestoreCarryOvers via Vault.
func restoreDesktopStateSanitized(targetDir string, rawConfig []byte, files map[string][]byte, carry RestoreCarryOvers) (*SanitizedRestoreResult, error) {
	sanitized, err := SanitizeDesktopRestore(rawConfig, files, carry)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(targetDir, 0o700); err != nil {
		return nil, err
	}
	if err := assertNoSymlinkSegments(targetDir, ""); err != nil {
		return nil, err
	}
	for rel, content := range sanitized.Files {
		cleanRel := filepath.Clean(filepath.FromSlash(rel))
		if cleanRel == "." || filepath.IsAbs(cleanRel) || filepath.VolumeName(cleanRel) != "" || cleanRel == ".." || (len(cleanRel) >= 3 && cleanRel[:3] == ".."+string(filepath.Separator)) {
			continue
		}
		if err := assertNoSymlinkSegments(targetDir, cleanRel); err != nil {
			return nil, err
		}
		dst := filepath.Join(targetDir, cleanRel)
		if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
			return nil, err
		}
		tmp, err := os.CreateTemp(filepath.Dir(dst), ".restore-*")
		if err != nil {
			return nil, err
		}
		tmpName := tmp.Name()
		_, wErr := tmp.Write(content)
		_ = tmp.Sync()
		cErr := tmp.Close()
		if wErr != nil || cErr != nil {
			_ = os.Remove(tmpName)
			if wErr != nil {
				return nil, wErr
			}
			return nil, cErr
		}
		_ = os.Chmod(tmpName, 0o600)
		if err := os.Rename(tmpName, dst); err != nil {
			_ = os.Remove(tmpName)
			return nil, err
		}
	}
	// Write sealed carry-over config LAST so auxiliary files can never overwrite config.json.
	if err := writeAgentConfigSealed(targetDir, &sanitized.Config); err != nil {
		return nil, err
	}
	return sanitized, nil
}
