//go:build windows

package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
)

func readVaultKeyFileSafe(keyPath string) (string, []byte, bool, error) {
	dir := filepath.Dir(keyPath)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", nil, false, err
	}
	if info, err := os.Lstat(dir); err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return "", nil, false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, dir)
	}
	info, err := os.Lstat(keyPath)
	if os.IsNotExist(err) {
		return "", nil, false, nil
	}
	if err != nil {
		return "", nil, false, err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return "", nil, false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, keyPath)
	}
	raw, err := os.ReadFile(keyPath)
	if err != nil {
		return "", nil, false, err
	}
	defer zeroBytes(raw)
	if len(raw) == 0 {
		return "", nil, false, nil
	}
	vid, key, err := parseMasterFileBytes(raw)
	if err != nil {
		return "", nil, false, err
	}
	return vid, key, true, nil
}

func writeVaultKeyFileSafe(keyPath string, raw []byte, allowOverwrite bool) (bool, error) {
	dir := filepath.Dir(keyPath)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return false, err
	}
	if info, err := os.Lstat(dir); err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, dir)
	}
	if existing, err := os.Lstat(keyPath); err == nil {
		if existing.Mode()&os.ModeSymlink != 0 || !existing.Mode().IsRegular() {
			return false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, keyPath)
		}
		if !allowOverwrite {
			return false, nil
		}
	}
	if !allowOverwrite {
		f, err := os.OpenFile(keyPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if errors.Is(err, os.ErrExist) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		_, wErr := f.Write(raw)
		_ = f.Sync()
		cErr := f.Close()
		if wErr != nil {
			_ = os.Remove(keyPath)
			return false, wErr
		}
		if cErr != nil {
			_ = os.Remove(keyPath)
			return false, cErr
		}
		return true, nil
	}
	tmpPath := filepath.Join(dir, ".vault.key.tmp."+randomHex(6))
	f, err := os.OpenFile(tmpPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return false, err
	}
	if _, err := f.Write(raw); err != nil {
		_ = f.Close()
		_ = os.Remove(tmpPath)
		return false, err
	}
	_ = f.Sync()
	if err := f.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return false, err
	}
	if err := os.Rename(tmpPath, keyPath); err != nil {
		_ = os.Remove(tmpPath)
		return false, err
	}
	return true, nil
}
