package main

import (
	"encoding/base64"
	"fmt"
	"io"
	"math"
	"os/exec"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	keptPtyDefaultRingBytes = 512 * 1024
	keptPtyMaxRingBytes     = 4 * 1024 * 1024
	keptPtyMaxSessions      = 16
	keptPtyMaxReadChunk     = 256 * 1024
)

var allowedUnixShells = map[string]string{
	"":          "/bin/sh",
	"sh":        "/bin/sh",
	"/bin/sh":   "/bin/sh",
	"bash":      "/bin/bash",
	"/bin/bash": "/bin/bash",
	"zsh":       "/bin/zsh",
	"/bin/zsh":  "/bin/zsh",
	"ash":       "/bin/ash",
	"/bin/ash":  "/bin/ash",
}

func resolveAllowedShell(pref string) (string, []string, error) {
	p := strings.TrimSpace(pref)
	if runtime.GOOS == "windows" {
		switch strings.ToLower(p) {
		case "", "powershell", "powershell.exe":
			return "powershell.exe", []string{"-NoLogo", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-"}, nil
		case "pwsh", "pwsh.exe":
			return "pwsh.exe", []string{"-NoLogo", "-NoProfile", "-Command", "-"}, nil
		case "cmd", "cmd.exe":
			return "cmd.exe", []string{"/Q"}, nil
		default:
			return "", nil, fmt.Errorf("不支持的 Windows Shell：%s（仅允许 powershell / pwsh / cmd）", p)
		}
	}
	resolved, ok := allowedUnixShells[p]
	if !ok {
		base := filepath.Base(p)
		if alt, ok2 := allowedUnixShells[base]; ok2 && (strings.HasPrefix(p, "/bin/") || strings.HasPrefix(p, "/usr/bin/")) {
			resolved = alt
		} else {
			return "", nil, fmt.Errorf("拒绝非白名单 Shell：%s（仅允许 sh / bash / zsh / ash）", p)
		}
	}
	return resolved, nil, nil
}

// ByteOffsetRing implements Pi `keptPty` monotonic byte-offset replay with condition-variable wakeup.
type ByteOffsetRing struct {
	mu           sync.Mutex
	cond         *sync.Cond
	buf          []byte
	cap          int
	start        int
	length       int
	baseOffset   int64
	totalWritten int64
	closed       bool
}

func NewByteOffsetRing(capacity int) *ByteOffsetRing {
	if capacity < 4096 {
		capacity = 4096
	}
	if capacity > keptPtyMaxRingBytes {
		capacity = keptPtyMaxRingBytes
	}
	r := &ByteOffsetRing{
		buf: make([]byte, capacity),
		cap: capacity,
	}
	r.cond = sync.NewCond(&r.mu)
	return r
}

func (r *ByteOffsetRing) Append(p []byte) int64 {
	if len(p) == 0 {
		r.mu.Lock()
		off := r.totalWritten
		r.mu.Unlock()
		return off
	}
	r.mu.Lock()
	defer r.mu.Unlock()

	r.totalWritten += int64(len(p))
	if len(p) >= r.cap {
		copy(r.buf, p[len(p)-r.cap:])
		r.start = 0
		r.length = r.cap
		r.baseOffset = r.totalWritten - int64(r.cap)
		r.cond.Broadcast()
		return r.totalWritten
	}

	overflow := (r.length + len(p)) - r.cap
	if overflow > 0 {
		r.start = (r.start + overflow) % r.cap
		r.length -= overflow
		r.baseOffset += int64(overflow)
	}
	writePos := (r.start + r.length) % r.cap
	first := r.cap - writePos
	if first > len(p) {
		first = len(p)
	}
	copy(r.buf[writePos:writePos+first], p[:first])
	if first < len(p) {
		copy(r.buf[:len(p)-first], p[first:])
	}
	r.length += len(p)
	r.cond.Broadcast()
	return r.totalWritten
}

func (r *ByteOffsetRing) NotifyDone() {
	r.mu.Lock()
	r.closed = true
	r.cond.Broadcast()
	r.mu.Unlock()
}

type PtyReadSlice struct {
	Data       []byte
	FromOffset int64
	NextOffset int64
	BaseOffset int64
	Gap        bool
	GapBytes   int64
	HasMore    bool
}

func (r *ByteOffsetRing) readFromLocked(fromOffset int64, maxBytes int) PtyReadSlice {
	if fromOffset < 0 {
		fromOffset = 0
	}
	if maxBytes <= 0 || maxBytes > keptPtyMaxReadChunk {
		maxBytes = keptPtyMaxReadChunk
	}
	res := PtyReadSlice{
		FromOffset: fromOffset,
		BaseOffset: r.baseOffset,
	}
	if fromOffset < r.baseOffset {
		res.Gap = true
		res.GapBytes = r.baseOffset - fromOffset
		fromOffset = r.baseOffset
		res.FromOffset = fromOffset
	}
	if fromOffset >= r.totalWritten {
		// Clamp future offsets cleanly so FromOffset never exceeds NextOffset.
		res.FromOffset = r.totalWritten
		res.NextOffset = r.totalWritten
		return res
	}
	avail := r.totalWritten - fromOffset
	count := int64(maxBytes)
	if count > avail {
		count = avail
	}
	out := make([]byte, int(count))
	relStart := int(fromOffset - r.baseOffset)
	ringPos := (r.start + relStart) % r.cap
	first := r.cap - ringPos
	if first > int(count) {
		first = int(count)
	}
	copy(out[:first], r.buf[ringPos:ringPos+first])
	if first < int(count) {
		copy(out[first:], r.buf[:int(count)-first])
	}
	res.Data = out
	res.NextOffset = fromOffset + count
	res.HasMore = res.NextOffset < r.totalWritten
	return res
}

func (r *ByteOffsetRing) ReadFrom(fromOffset int64, maxBytes int) PtyReadSlice {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.readFromLocked(fromOffset, maxBytes)
}

// WaitAndRead waits via sync.Cond (zero busy-polling) until bytes beyond fromOffset arrive,
// the session exits/closes, or waitMs elapses; reads trailing bytes AFTER exit notification.
func (r *ByteOffsetRing) WaitAndRead(fromOffset int64, maxBytes int, waitMs int) PtyReadSlice {
	r.mu.Lock()
	defer r.mu.Unlock()
	if waitMs > 0 && fromOffset >= r.totalWritten && !r.closed {
		done := make(chan struct{})
		timer := time.AfterFunc(time.Duration(waitMs)*time.Millisecond, func() {
			r.mu.Lock()
			close(done)
			r.cond.Broadcast()
			r.mu.Unlock()
		})
		defer timer.Stop()
		for fromOffset >= r.totalWritten && !r.closed {
			select {
			case <-done:
				return r.readFromLocked(fromOffset, maxBytes)
			default:
			}
			r.cond.Wait()
		}
	}
	return r.readFromLocked(fromOffset, maxBytes)
}

func (r *ByteOffsetRing) Offsets() (base int64, next int64, buffered int) {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.baseOffset, r.totalWritten, r.length
}

func parseSafeInt64Param(params map[string]any, key string) (int64, error) {
	raw, exists := params[key]
	if !exists || raw == nil {
		return 0, nil
	}
	switch v := raw.(type) {
	case int:
		if v < 0 {
			return 0, fmt.Errorf("%s 不能为负数", key)
		}
		return int64(v), nil
	case int64:
		if v < 0 {
			return 0, fmt.Errorf("%s 不能为负数", key)
		}
		return v, nil
	case float64:
		if math.IsNaN(v) || math.IsInf(v, 0) || v < 0 || v > float64(math.MaxInt64-1024) {
			return 0, fmt.Errorf("%s 数值超出安全范围", key)
		}
		return int64(v), nil
	default:
		return 0, fmt.Errorf("%s 类型无效", key)
	}
}

type keptPtySession struct {
	id        string
	shell     string
	cwd       string
	createdAt int64
	cmd       *exec.Cmd
	stdin     io.WriteCloser
	stdinMu   sync.Mutex
	ring      *ByteOffsetRing

	mu          sync.Mutex
	lastActive  int64
	exited      bool
	exitCode    int
	closed      bool
	starting    bool
	highRiskBuf string // rolling line tail to catch split-write high-risk command evasion
}

type KeptPtyManager struct {
	mu       sync.Mutex
	sessions map[string]*keptPtySession
}

func NewKeptPtyManager() *KeptPtyManager {
	return &KeptPtyManager{
		sessions: make(map[string]*keptPtySession),
	}
}

func (m *KeptPtyManager) Open(params map[string]any) (map[string]any, error) {
	sessionID := strings.TrimSpace(paramStr(params, "sessionId", ""))
	if sessionID == "" {
		sessionID = "pty-" + randomHex(8)
	}
	ringBytes := paramInt(params, "ringBytes", keptPtyDefaultRingBytes)
	cwd := expandPath(paramStr(params, "cwd", ""))
	resolvedShell, shellArgs, err := resolveAllowedShell(paramStr(params, "shell", ""))
	if err != nil {
		return nil, err
	}

	// Atomically check or reserve the session slot under m.mu to eliminate Open TOCTOU.
	m.mu.Lock()
	if existing, ok := m.sessions[sessionID]; ok {
		existing.mu.Lock()
		starting := existing.starting
		exited := existing.exited
		exitCode := existing.exitCode
		existing.lastActive = time.Now().UnixMilli()
		existing.mu.Unlock()
		if starting {
			m.mu.Unlock()
			return nil, fmt.Errorf("持久终端会话正在初始化中: %s", sessionID)
		}
		base, next, buffered := existing.ring.Offsets()
		m.mu.Unlock()
		return map[string]any{
			"ok":            true,
			"reused":        true,
			"sessionId":     sessionID,
			"shell":         existing.shell,
			"cwd":           existing.cwd,
			"baseOffset":    base,
			"nextOffset":    next,
			"bufferedBytes": buffered,
			"exited":        exited,
			"exitCode":      exitCode,
		}, nil
	}
	if len(m.sessions) >= keptPtyMaxSessions {
		var victim string
		var oldest int64 = 1<<62 - 1
		for id, s := range m.sessions {
			s.mu.Lock()
			if s.exited && !s.starting && s.lastActive < oldest {
				oldest = s.lastActive
				victim = id
			}
			s.mu.Unlock()
		}
		if victim != "" {
			if old := m.sessions[victim]; old != nil && old.stdin != nil {
				_ = old.stdin.Close()
			}
			delete(m.sessions, victim)
		} else {
			m.mu.Unlock()
			return nil, fmt.Errorf("持久终端会话数量已达上限 (%d)", keptPtyMaxSessions)
		}
	}
	now := time.Now().UnixMilli()
	sess := &keptPtySession{
		id:         sessionID,
		shell:      resolvedShell,
		cwd:        cwd,
		createdAt:  now,
		lastActive: now,
		ring:       NewByteOffsetRing(ringBytes),
		starting:   true,
	}
	m.sessions[sessionID] = sess
	m.mu.Unlock()

	releasePlaceholder := func() {
		m.mu.Lock()
		if m.sessions[sessionID] == sess {
			delete(m.sessions, sessionID)
		}
		m.mu.Unlock()
	}

	cmd := exec.Command(resolvedShell, shellArgs...)
	configureKeptPtyCmd(cmd)
	if cwd != "" {
		cmd.Dir = cwd
	}
	stdin, err := cmd.StdinPipe()
	if err != nil {
		releasePlaceholder()
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		releasePlaceholder()
		return nil, err
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		_ = stdin.Close()
		releasePlaceholder()
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		releasePlaceholder()
		return nil, err
	}

	sess.mu.Lock()
	sess.cmd = cmd
	sess.stdin = stdin
	sess.starting = false
	sess.mu.Unlock()

	pump := func(rc io.ReadCloser) {
		buf := make([]byte, 16*1024)
		for {
			n, rErr := rc.Read(buf)
			if n > 0 {
				sess.ring.Append(buf[:n])
				sess.mu.Lock()
				sess.lastActive = time.Now().UnixMilli()
				sess.mu.Unlock()
			}
			if rErr != nil {
				return
			}
		}
	}
	var wg sync.WaitGroup
	wg.Add(2)
	go func() { defer wg.Done(); pump(stdout) }()
	go func() { defer wg.Done(); pump(stderr) }()
	go func() {
		wg.Wait()
		waitErr := cmd.Wait()
		code := 0
		if waitErr != nil {
			if ee, ok := waitErr.(*exec.ExitError); ok {
				code = ee.ExitCode()
			} else {
				code = -1
			}
		}
		sess.stdinMu.Lock()
		if sess.stdin != nil {
			_ = sess.stdin.Close()
		}
		sess.stdinMu.Unlock()
		sess.mu.Lock()
		sess.exited = true
		sess.exitCode = code
		sess.lastActive = time.Now().UnixMilli()
		sess.mu.Unlock()
		sess.ring.NotifyDone()
	}()

	return map[string]any{
		"ok":            true,
		"reused":        false,
		"sessionId":     sessionID,
		"shell":         resolvedShell,
		"cwd":           cwd,
		"baseOffset":    int64(0),
		"nextOffset":    int64(0),
		"bufferedBytes": 0,
		"exited":        false,
	}, nil
}

func (m *KeptPtyManager) Write(params map[string]any) (map[string]any, error) {
	sessionID := strings.TrimSpace(paramStr(params, "sessionId", ""))
	if sessionID == "" {
		return nil, fmt.Errorf("缺少 sessionId")
	}
	m.mu.Lock()
	sess := m.sessions[sessionID]
	m.mu.Unlock()
	if sess == nil {
		return nil, fmt.Errorf("持久终端会话不存在: %s", sessionID)
	}
	var payload []byte
	if b64 := paramStr(params, "inputBase64", ""); b64 != "" {
		dec, err := base64.StdEncoding.DecodeString(b64)
		if err != nil {
			return nil, fmt.Errorf("无效 inputBase64: %w", err)
		}
		payload = dec
	} else {
		payload = []byte(paramStr(params, "input", ""))
	}
	if len(payload) == 0 {
		return map[string]any{"ok": true, "sessionId": sessionID, "written": 0}, nil
	}

	sess.stdinMu.Lock()
	defer sess.stdinMu.Unlock()

	sess.mu.Lock()
	if sess.starting || sess.exited || sess.closed || sess.stdin == nil {
		sess.mu.Unlock()
		return nil, fmt.Errorf("持久终端会话不可写入: %s", sessionID)
	}
	// Cross-chunk high-risk shell guard prevents split-write evasion across consecutive pty_write calls.
	combined := sess.highRiskBuf + string(payload)
	if !paramBool(params, "confirmHighRisk", false) && highRiskShellRe.MatchString(combined) {
		sess.mu.Unlock()
		return nil, fmt.Errorf("电脑端拒绝未确认的高危终端输入（含跨分片拼接检测）")
	}
	if idx := strings.LastIndexAny(combined, "\r\n"); idx >= 0 {
		sess.highRiskBuf = combined[idx+1:]
	} else {
		sess.highRiskBuf = combined
	}
	if len(sess.highRiskBuf) > 512 {
		sess.highRiskBuf = sess.highRiskBuf[len(sess.highRiskBuf)-512:]
	}
	sess.lastActive = time.Now().UnixMilli()
	stdin := sess.stdin
	sess.mu.Unlock()

	n, err := stdin.Write(payload)
	if err != nil {
		return nil, err
	}
	_, next, _ := sess.ring.Offsets()
	return map[string]any{
		"ok":         true,
		"sessionId":  sessionID,
		"written":    n,
		"nextOffset": next,
	}, nil
}

func (m *KeptPtyManager) Read(params map[string]any) (map[string]any, error) {
	sessionID := strings.TrimSpace(paramStr(params, "sessionId", ""))
	if sessionID == "" {
		return nil, fmt.Errorf("缺少 sessionId")
	}
	m.mu.Lock()
	sess := m.sessions[sessionID]
	m.mu.Unlock()
	if sess == nil {
		return nil, fmt.Errorf("持久终端会话不存在: %s", sessionID)
	}
	fromOffset, err := parseSafeInt64Param(params, "fromOffset")
	if err != nil {
		return nil, err
	}
	maxBytes := paramInt(params, "maxBytes", keptPtyMaxReadChunk)
	waitMs := paramInt(params, "waitMs", 0)
	if waitMs < 0 {
		waitMs = 0
	}
	if waitMs > 5000 {
		waitMs = 5000
	}
	slice := sess.ring.WaitAndRead(fromOffset, maxBytes, waitMs)
	sess.mu.Lock()
	sess.lastActive = time.Now().UnixMilli()
	exited := sess.exited
	exitCode := sess.exitCode
	sess.mu.Unlock()
	// Re-read once after observing exited so trailing bytes written before exit are never dropped.
	if exited && len(slice.Data) == 0 {
		slice = sess.ring.ReadFrom(fromOffset, maxBytes)
	}

	return map[string]any{
		"ok":         true,
		"sessionId":  sessionID,
		"data":       string(slice.Data),
		"dataBase64": base64.StdEncoding.EncodeToString(slice.Data),
		"bytes":      len(slice.Data),
		"fromOffset": slice.FromOffset,
		"nextOffset": slice.NextOffset,
		"baseOffset": slice.BaseOffset,
		"gap":        slice.Gap,
		"gapBytes":   slice.GapBytes,
		"hasMore":    slice.HasMore,
		"exited":     exited,
		"exitCode":   exitCode,
	}, nil
}

func closeSingleKeptPty(sess *keptPtySession) {
	if sess == nil {
		return
	}
	sess.mu.Lock()
	sess.closed = true
	cmd := sess.cmd
	sess.mu.Unlock()
	sess.ring.NotifyDone()
	sess.stdinMu.Lock()
	if sess.stdin != nil {
		_ = sess.stdin.Close()
	}
	sess.stdinMu.Unlock()
	killKeptPtyProcessTree(cmd)
}

func (m *KeptPtyManager) CloseSession(params map[string]any) (map[string]any, error) {
	sessionID := strings.TrimSpace(paramStr(params, "sessionId", ""))
	if sessionID == "" {
		return nil, fmt.Errorf("缺少 sessionId")
	}
	m.mu.Lock()
	sess := m.sessions[sessionID]
	delete(m.sessions, sessionID)
	m.mu.Unlock()
	if sess == nil {
		return map[string]any{"ok": true, "sessionId": sessionID, "closed": false}, nil
	}
	closeSingleKeptPty(sess)
	return map[string]any{"ok": true, "sessionId": sessionID, "closed": true}, nil
}

func (m *KeptPtyManager) List() map[string]any {
	m.mu.Lock()
	defer m.mu.Unlock()
	ids := make([]string, 0, len(m.sessions))
	for id := range m.sessions {
		ids = append(ids, id)
	}
	sort.Strings(ids)
	items := make([]map[string]any, 0, len(ids))
	for _, id := range ids {
		s := m.sessions[id]
		s.mu.Lock()
		exited := s.exited
		exitCode := s.exitCode
		lastActive := s.lastActive
		s.mu.Unlock()
		base, next, buffered := s.ring.Offsets()
		items = append(items, map[string]any{
			"sessionId":     s.id,
			"shell":         s.shell,
			"cwd":           s.cwd,
			"createdAt":     s.createdAt,
			"lastActive":    lastActive,
			"baseOffset":    base,
			"nextOffset":    next,
			"bufferedBytes": buffered,
			"exited":        exited,
			"exitCode":      exitCode,
		})
	}
	return map[string]any{"ok": true, "sessions": items}
}

func (m *KeptPtyManager) CloseAll() {
	m.mu.Lock()
	all := make([]*keptPtySession, 0, len(m.sessions))
	for k, s := range m.sessions {
		all = append(all, s)
		delete(m.sessions, k)
	}
	m.mu.Unlock()
	for _, s := range all {
		closeSingleKeptPty(s)
	}
}
