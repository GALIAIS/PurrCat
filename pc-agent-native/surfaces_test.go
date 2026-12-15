package main

import (
	"net/http/httptest"
	"os"
	"strings"
	"testing"
)

func TestPairSurface(t *testing.T) {
	cfg := &AgentConfig{Host: "127.0.0.1", Port: 29840, Token: "<sample&token>"}
	a := newDesktopAgent(cfg, t.TempDir(), true, &fakeBackend{})
	page := func(remote, key, site string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		r := httptest.NewRequest("GET", "/pair?k="+key, nil)
		r.RemoteAddr = remote
		r.Header.Set("Sec-Fetch-Site", site)
		a.handlePairUI(w, r)
		return w
	}
	for _, w := range []*httptest.ResponseRecorder{
		page("127.0.0.1:4040", "stale", ""),
		page("192.0.2.10:4040", a.uiSecret, ""),
		page("127.0.0.1:4040", a.uiSecret, "cross-site"),
	} {
		if w.Code != 403 || strings.Contains(w.Body.String(), "sample") {
			t.Fatal("access boundary")
		}
	}
	w := page("127.0.0.1:4040", a.uiSecret, "")
	body := w.Body.String()
	if w.Code != 200 || w.Header().Get("cache-control") != "no-store" || strings.Contains(body, cfg.Token) || strings.Contains(body, "%!") {
		t.Fatal("unsafe page")
	}
	if file := os.Getenv("SOL_PAIR_FIXTURE"); file != "" {
		if err := os.WriteFile(file, []byte(body), 0600); err != nil {
			t.Fatal(err)
		}
	}
	for _, part := range []string{"&lt;sample&amp;token&gt;", "aria-live", ":focus-visible", "--sol-accent", "data-copy", "手动复制", "prefers-color-scheme", "forced-colors"} {
		if !strings.Contains(body, part) {
			t.Errorf("missing %s", part)
		}
	}
}
