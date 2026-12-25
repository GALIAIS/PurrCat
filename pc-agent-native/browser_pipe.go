package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"sync"
	"sync/atomic"
	"time"
)

// cdpPipeSession 管理零 TCP 端口的 Chrome --remote-debugging-pipe (fd 3/4) NUL 分隔 JSON-RPC 通道，
// 使用私有管道通信，避免向本机任意进程暴露调试端口。
type cdpPipeSession struct {
	mu       sync.Mutex
	cmd      *exec.Cmd
	toApp    *os.File
	fromApp  *os.File
	nextID   atomic.Int64
	pending  map[int64]chan map[string]any
	sessions map[string]string // targetId -> flattened sessionId
	closed   bool
	profile  string
}

var (
	pipeSessionsMu sync.Mutex
	pipeSessions   = map[string]*cdpPipeSession{}
)

func getPipeSession(profile string) *cdpPipeSession {
	pipeSessionsMu.Lock()
	s := pipeSessions[profile]
	pipeSessionsMu.Unlock()
	if s == nil {
		return nil
	}
	s.mu.Lock()
	closed := s.closed
	s.mu.Unlock()
	if closed {
		pipeSessionsMu.Lock()
		if pipeSessions[profile] == s {
			delete(pipeSessions, profile)
		}
		pipeSessionsMu.Unlock()
		return nil
	}
	return s
}

func closeAllCdpPipeSessions() {
	pipeSessionsMu.Lock()
	list := make([]*cdpPipeSession, 0, len(pipeSessions))
	for k, s := range pipeSessions {
		list = append(list, s)
		delete(pipeSessions, k)
	}
	pipeSessionsMu.Unlock()
	for _, s := range list {
		s.Close()
	}
}

func launchCdpPipeBrowser(exe, profile, initialURL string, headless bool) (*cdpPipeSession, error) {
	if runtime.GOOS == "windows" {
		return nil, fmt.Errorf("Windows 平台不支持 fd 3/4 --remote-debugging-pipe，请回退至隔离端口模式")
	}
	if err := os.MkdirAll(profile, 0o700); err != nil {
		return nil, err
	}
	// fd 3 (child read) <- parent write; fd 4 (child write) -> parent read
	childRead, parentWrite, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	parentRead, childWrite, err := os.Pipe()
	if err != nil {
		_ = childRead.Close()
		_ = parentWrite.Close()
		return nil, err
	}
	args := []string{"--remote-debugging-pipe", "--user-data-dir=" + profile, "--no-first-run"}
	if headless {
		args = append(args, "--headless=new", "--disable-background-mode")
	}
	if initialURL != "" {
		args = append(args, initialURL)
	}
	cmd := exec.Command(exe, args...)
	cmd.ExtraFiles = []*os.File{childRead, childWrite}
	if err := cmd.Start(); err != nil {
		_ = childRead.Close()
		_ = parentWrite.Close()
		_ = parentRead.Close()
		_ = childWrite.Close()
		return nil, err
	}
	_ = childRead.Close()
	_ = childWrite.Close()

	sess := &cdpPipeSession{
		cmd:      cmd,
		toApp:    parentWrite,
		fromApp:  parentRead,
		pending:  map[int64]chan map[string]any{},
		sessions: map[string]string{},
		profile:  profile,
	}
	go sess.readLoop()
	go func() {
		_ = cmd.Wait()
		sess.Close()
	}()

	pipeSessionsMu.Lock()
	if old := pipeSessions[profile]; old != nil {
		old.Close()
	}
	pipeSessions[profile] = sess
	pipeSessionsMu.Unlock()
	return sess, nil
}

func (s *cdpPipeSession) readLoop() {
	defer s.Close()
	r := bufio.NewReaderSize(s.fromApp, 256*1024)
	for {
		raw, err := r.ReadBytes(0)
		if len(raw) > 0 {
			trimmed := bytes.TrimSpace(bytes.TrimRight(raw, "\x00"))
			if len(trimmed) > 0 {
				var msg map[string]any
				if json.Unmarshal(trimmed, &msg) == nil {
					if idFloat, ok := msg["id"].(float64); ok {
						id := int64(idFloat)
						s.mu.Lock()
						ch := s.pending[id]
						delete(s.pending, id)
						s.mu.Unlock()
						if ch != nil {
							ch <- msg
						}
					}
				}
			}
		}
		if err != nil {
			return
		}
	}
}

func (s *cdpPipeSession) attachTarget(targetID string) (string, error) {
	s.mu.Lock()
	if sid, ok := s.sessions[targetID]; ok && sid != "" {
		s.mu.Unlock()
		return sid, nil
	}
	s.mu.Unlock()
	res, err := s.Call("Target.attachToTarget", map[string]any{"targetId": targetID, "flatten": true}, "", 8*time.Second)
	if err != nil {
		return "", err
	}
	sid := paramStr(res, "sessionId", "")
	if sid == "" {
		return "", fmt.Errorf("CDP Pipe 附着标签页失败: 缺少 sessionId")
	}
	s.mu.Lock()
	if !s.closed {
		s.sessions[targetID] = sid
	}
	s.mu.Unlock()
	return sid, nil
}

func (s *cdpPipeSession) dropTargetSession(targetID string) {
	s.mu.Lock()
	delete(s.sessions, targetID)
	s.mu.Unlock()
}

func (s *cdpPipeSession) Call(method string, params map[string]any, sessionID string, timeout time.Duration) (map[string]any, error) {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil, fmt.Errorf("CDP Pipe 会话已关闭")
	}
	id := s.nextID.Add(1)
	ch := make(chan map[string]any, 1)
	s.pending[id] = ch
	req := map[string]any{"id": id, "method": method, "params": params}
	if sessionID != "" {
		req["sessionId"] = sessionID
	}
	payload, err := json.Marshal(req)
	if err != nil {
		delete(s.pending, id)
		s.mu.Unlock()
		return nil, err
	}
	payload = append(payload, 0)
	_, err = s.toApp.Write(payload)
	s.mu.Unlock()
	if err != nil {
		s.mu.Lock()
		delete(s.pending, id)
		s.mu.Unlock()
		return nil, err
	}
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	select {
	case msg, ok := <-ch:
		if !ok || msg == nil {
			return nil, fmt.Errorf("CDP Pipe 会话已关闭")
		}
		if errObj, ok := msg["error"].(map[string]any); ok {
			return nil, fmt.Errorf("CDP Pipe 错误: %v", errObj["message"])
		}
		if res, ok := msg["result"].(map[string]any); ok {
			return res, nil
		}
		return map[string]any{}, nil
	case <-timer.C:
		s.mu.Lock()
		delete(s.pending, id)
		s.mu.Unlock()
		return nil, fmt.Errorf("CDP Pipe 命令超时：%s", method)
	}
}

func (s *cdpPipeSession) Close() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	for id, ch := range s.pending {
		close(ch)
		delete(s.pending, id)
	}
	s.sessions = map[string]string{}
	s.mu.Unlock()
	pipeSessionsMu.Lock()
	if pipeSessions[s.profile] == s {
		delete(pipeSessions, s.profile)
	}
	pipeSessionsMu.Unlock()
	_ = s.toApp.Close()
	_ = s.fromApp.Close()
	if s.cmd != nil && s.cmd.Process != nil {
		_ = s.cmd.Process.Kill()
	}
}

// webMcpDiscoverJS 在页面内探测声明式与编程式 WebMCP 工具。
const webMcpDiscoverJS = `(() => {
  const tools = [];
  const seen = new Set();
  const push = (t, source) => {
    if (!t || typeof t !== "object" || !t.name || seen.has(t.name)) return;
    seen.add(t.name);
    tools.push({
      name: String(t.name),
      description: String(t.description || ""),
      inputSchema: t.inputSchema || t.parameters || {type: "object", properties: {}},
      source,
    });
  };
  try {
    const mc = navigator.modelContext;
    if (mc && typeof mc.listTools === "function") {
      const list = mc.listTools();
      if (Array.isArray(list)) list.forEach(t => push(t, "navigator.modelContext"));
    } else if (mc && Array.isArray(mc.tools)) {
      mc.tools.forEach(t => push(t, "navigator.modelContext"));
    }
  } catch {}
  try {
    const w = window.__webmcp || window.webmcp;
    if (w && Array.isArray(w.tools)) w.tools.forEach(t => push(t, "window.__webmcp"));
  } catch {}
  try {
    document.querySelectorAll('script[type="application/webmcp+json"]').forEach(el => {
      try {
        const parsed = JSON.parse(el.textContent || "null");
        const arr = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.tools) ? parsed.tools : [parsed]);
        arr.forEach(t => push(t, "script/webmcp+json"));
      } catch {}
    });
  } catch {}
  try {
    document.querySelectorAll("[data-webmcp-tool]").forEach(el => {
      push({
        name: el.getAttribute("data-webmcp-tool"),
        description: el.getAttribute("data-webmcp-description") || el.textContent?.trim()?.slice(0, 120) || "",
      }, "dom-attribute");
    });
  } catch {}
  return {ok: true, url: location.href, title: document.title, tools};
})()`

func buildWebMcpCallJS(toolName string, args map[string]any) string {
	nameJSON, _ := json.Marshal(toolName)
	argsJSON, _ := json.Marshal(args)
	return fmt.Sprintf(`(async () => {
  const name = %s;
  const args = %s || {};
  try {
    const mc = navigator.modelContext;
    if (mc && typeof mc.callTool === "function") {
      const res = await mc.callTool(name, args);
      return {ok: true, source: "navigator.modelContext", result: res};
    }
    if (mc && Array.isArray(mc.tools)) {
      const found = mc.tools.find(t => t && t.name === name && typeof t.execute === "function");
      if (found) return {ok: true, source: "navigator.modelContext", result: await found.execute(args)};
    }
  } catch (e) { return {ok: false, error: String(e?.message || e)}; }
  try {
    const w = window.__webmcp || window.webmcp;
    if (w && typeof w.callTool === "function") {
      return {ok: true, source: "window.__webmcp", result: await w.callTool(name, args)};
    }
    if (w && Array.isArray(w.tools)) {
      const found = w.tools.find(t => t && t.name === name && typeof t.execute === "function");
      if (found) return {ok: true, source: "window.__webmcp", result: await found.execute(args)};
    }
  } catch (e) { return {ok: false, error: String(e?.message || e)}; }
  const el = document.querySelector('[data-webmcp-tool="' + CSS.escape(name) + '"]');
  if (el) { el.click(); return {ok: true, source: "dom-attribute", clicked: true}; }
  return {ok: false, error: "页面未注册 WebMCP 工具: " + name};
})()`, string(nameJSON), string(argsJSON))
}
