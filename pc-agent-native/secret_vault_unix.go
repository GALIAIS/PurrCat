//go:build !windows

package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"syscall"
)

func statDirIdentity(dir string) (uint64, uint64, error) {
	info, err := os.Lstat(dir)
	if err != nil {
		return 0, 0, err
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return 0, 0, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, dir)
	}
	st, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return 0, 0, nil
	}
	return uint64(st.Dev), uint64(st.Ino), nil
}

func readVaultKeyFileSafe(keyPath string) (string, []byte, bool, error) {
	dir := filepath.Dir(keyPath)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", nil, false, err
	}
	devBefore, inoBefore, err := statDirIdentity(dir)
	if err != nil {
		return "", nil, false, err
	}
	fd, err := syscall.Open(keyPath, syscall.O_RDONLY|syscall.O_NOFOLLOW|syscall.O_NONBLOCK, 0)
	if err != nil {
		if errors.Is(err, syscall.ENOENT) {
			return "", nil, false, nil
		}
		if errors.Is(err, syscall.ELOOP) {
			return "", nil, false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, keyPath)
		}
		return "", nil, false, err
	}
	f := os.NewFile(uintptr(fd), keyPath)
	defer f.Close()

	fi, err := f.Stat()
	if err != nil {
		return "", nil, false, err
	}
	if !fi.Mode().IsRegular() {
		return "", nil, false, fmt.Errorf("主密钥不是常规文件: %s", keyPath)
	}
	if fi.Mode().Perm()&0o077 != 0 {
		_ = f.Chmod(0o600)
	}
	devAfter, inoAfter, err := statDirIdentity(dir)
	if err != nil {
		return "", nil, false, err
	}
	if devBefore != devAfter || inoBefore != inoAfter {
		return "", nil, false, ErrVaultTOCTOUDetected
	}
	raw, err := io.ReadAll(io.LimitReader(f, 64*1024))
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

// writeVaultKeyFileSafe atomically writes keyPath. When allowOverwrite is false, it uses
// atomic os.Link to prevent concurrent startup races from clobbering an existing vault.key.
func writeVaultKeyFileSafe(keyPath string, raw []byte, allowOverwrite bool) (bool, error) {
	dir := filepath.Dir(keyPath)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return false, err
	}
	devBefore, inoBefore, err := statDirIdentity(dir)
	if err != nil {
		return false, err
	}
	if existing, err := os.Lstat(keyPath); err == nil {
		if existing.Mode()&os.ModeSymlink != 0 || !existing.Mode().IsRegular() {
			return false, fmt.Errorf("%w: %s", ErrVaultSymlinkRejected, keyPath)
		}
		if !allowOverwrite {
			return false, nil
		}
	}
	tmpPath := filepath.Join(dir, ".vault.key.tmp."+randomHex(6))
	fd, err := syscall.Open(tmpPath, syscall.O_WRONLY|syscall.O_CREAT|syscall.O_EXCL|syscall.O_NOFOLLOW, 0o600)
	if err != nil {
		return false, err
	}
	f := os.NewFile(uintptr(fd), tmpPath)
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
	devAfter, inoAfter, err := statDirIdentity(dir)
	if err != nil || devBefore != devAfter || inoBefore != inoAfter {
		_ = os.Remove(tmpPath)
		if err != nil {
			return false, err
		}
		return false, ErrVaultTOCTOUDetected
	}
	if !allowOverwrite {
		err = os.Link(tmpPath, keyPath)
		_ = os.Remove(tmpPath)
		if errors.Is(err, os.ErrExist) {
			return false, nil
		}
		if err != nil {
			return false, err
		}
		return true, nil
	}
	if err := os.Rename(tmpPath, keyPath); err != nil {
		_ = os.Remove(tmpPath)
		return false, err
	}
	return true, nil
}
