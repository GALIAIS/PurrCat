package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

type relayJob struct {
	ReqID   string            `json:"reqId"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body"`
}

func addRelayAuthHeaders(req *http.Request, secret, pairID, endpoint string) {
	if secret == "" {
		return
	}
	ts := strconv.FormatInt(time.Now().UnixMilli(), 10)
	nonce := randomHex(12)
	sig := computeHMAC(secret, fmt.Sprintf("%s.%s.%s.%s", ts, nonce, pairID, endpoint))
	req.Header.Set("x-galiais-relay-ts", ts)
	req.Header.Set("x-galiais-relay-nonce", nonce)
	req.Header.Set("x-galiais-relay-auth", sig)
}

func sleepWithCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func (a *DesktopAgent) runRelayLoop(parentCtx context.Context) {
	if a.cfg.RelayURL == "" {
		return
	}
	ctx, cancel := context.WithCancel(parentCtx)
	defer cancel()

	if a.relayTakeover != nil {
		_, releaseEpoch, epErr := a.relayTakeover.AcquireWithCancel(ctx, true, cancel)
		if epErr != nil {
			return
		}
		defer releaseEpoch()
	}

	base := strings.TrimRight(a.cfg.RelayURL, "/")
	pairEnc := url.PathEscape(a.cfg.PairID)
	pollClient := &http.Client{Timeout: 32 * time.Second}
	replyClient := &http.Client{Timeout: 15 * time.Second}

	// Pi Radius 风格投机预连接池：HTTP 走 DialContext、HTTPS 走 DialTLSContext，避免双重 TLS 握手并保留系统代理
	specDialer := NewSpeculativeRelayDialer(base)
	if specDialer != nil {
		defer specDialer.Close()
		transport := &http.Transport{
			Proxy:               http.ProxyFromEnvironment,
			DialContext:         specDialer.DialContext,
			DialTLSContext:      specDialer.DialTLSContext,
			MaxIdleConns:        8,
			IdleConnTimeout:     45 * time.Second,
			TLSHandshakeTimeout: 6 * time.Second,
		}
		pollClient.Transport = transport
		replyClient.Transport = transport
		go specDialer.Prewarm(ctx)
	}

	flowWin := NewCreditFlowWindow(FlowInitialWindowBytes, FlowGrantStepBytes)
	defer flowWin.Close()
	sem := make(chan struct{}, 6)
	needReplace := true

	for {
		select {
		case <-ctx.Done():
			return
		default:
		}
		pollURL := fmt.Sprintf("%s/relay/%s/poll", base, pairEnc)
		if needReplace {
			pollURL += "?replace=1"
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, pollURL, nil)
		if err != nil {
			if !sleepWithCtx(ctx, 2*time.Second) {
				return
			}
			continue
		}
		addRelayAuthHeaders(req, a.cfg.RelaySecret, a.cfg.PairID, "poll")
		req.Header.Set("x-galiais-relay-flow", fmt.Sprintf("win=%d;grant=%d", FlowInitialWindowBytes, FlowGrantStepBytes))
		resp, err := pollClient.Do(req)
		if err != nil {
			needReplace = true
			if specDialer != nil {
				go specDialer.Prewarm(ctx)
			}
			if !sleepWithCtx(ctx, 2*time.Second) {
				return
			}
			continue
		}
		if resp.StatusCode == http.StatusNoContent {
			needReplace = false
			_ = resp.Body.Close()
			continue
		}
		if resp.StatusCode != http.StatusOK {
			needReplace = true
			_ = resp.Body.Close()
			if !sleepWithCtx(ctx, 2*time.Second) {
				return
			}
			continue
		}
		needReplace = false
		var job relayJob
		decErr := json.NewDecoder(resp.Body).Decode(&job)
		_ = resp.Body.Close()
		if decErr != nil || job.ReqID == "" {
			continue
		}

		// 并发派发（上限 6），立即恢复长轮询防止耗时命令阻塞中继心跳导致 35s 误报离线
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
			return
		}
		go func(j relayJob) {
			defer func() { <-sem }()
			status, body := a.handleSignedRPC(j.Headers, []byte(j.Body))
			replyBytes, _ := json.Marshal(map[string]any{
				"reqId":  j.ReqID,
				"status": status,
				"body":   string(body),
			})
			// 严格精确信用窗口背压：获取完整信用，完成后单次归还（零双倍授信膨胀）
			acquired, acqErr := flowWin.AcquireExact(ctx, int64(len(replyBytes)))
			if acqErr != nil {
				return
			}
			defer flowWin.Grant(acquired)

			rReq, err := http.NewRequestWithContext(ctx, http.MethodPost, fmt.Sprintf("%s/relay/%s/reply", base, pairEnc), bytes.NewReader(replyBytes))
			if err != nil {
				return
			}
			rReq.Header.Set("content-type", "application/json")
			addRelayAuthHeaders(rReq, a.cfg.RelaySecret, a.cfg.PairID, "reply")
			if rResp, err := replyClient.Do(rReq); err == nil {
				_ = rResp.Body.Close()
			}
		}(job)
	}
}
