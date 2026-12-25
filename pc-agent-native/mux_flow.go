package main

import (
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// Pi `pi-env` 13-byte binary frame header: [type:1][streamId:4][flags:4][length:4]
	MuxFrameHeaderSize     = 13
	MuxMaxPayloadBytes     = 4 * 1024 * 1024
	FlowInitialWindowBytes = 1 * 1024 * 1024 // 1 MiB
	FlowGrantStepBytes     = 256 * 1024      // 256 KiB
)

const (
	MuxFrameData        byte = 1
	MuxFrameCreditGrant byte = 2
	MuxFrameOpen        byte = 3
	MuxFrameClose       byte = 4
	MuxFramePing        byte = 5
	MuxFramePong        byte = 6
	MuxFrameError       byte = 7
	MuxFrameReplaceWait byte = 8
)

var (
	ErrMuxFrameTooLarge = errors.New("mux frame payload exceeds maximum size")
	ErrMuxInvalidFrame  = errors.New("invalid mux frame type")
	ErrFlowClosed       = errors.New("flow control window closed")
)

type MuxFrame struct {
	Type     byte
	StreamID uint32
	Flags    uint32
	Payload  []byte
}

func EncodeMuxFrame(w io.Writer, f MuxFrame) error {
	if f.Type < MuxFrameData || f.Type > MuxFrameReplaceWait {
		return ErrMuxInvalidFrame
	}
	if len(f.Payload) > MuxMaxPayloadBytes {
		return ErrMuxFrameTooLarge
	}
	// Coalesce header + payload into a single Write call to avoid extra syscalls / Nagle stalls.
	buf := make([]byte, MuxFrameHeaderSize+len(f.Payload))
	buf[0] = f.Type
	binary.BigEndian.PutUint32(buf[1:5], f.StreamID)
	binary.BigEndian.PutUint32(buf[5:9], f.Flags)
	binary.BigEndian.PutUint32(buf[9:13], uint32(len(f.Payload)))
	copy(buf[MuxFrameHeaderSize:], f.Payload)
	_, err := w.Write(buf)
	return err
}

func DecodeMuxFrame(r io.Reader) (MuxFrame, error) {
	var hdr [MuxFrameHeaderSize]byte
	if _, err := io.ReadFull(r, hdr[:]); err != nil {
		return MuxFrame{}, err
	}
	ft := hdr[0]
	if ft < MuxFrameData || ft > MuxFrameReplaceWait {
		return MuxFrame{}, ErrMuxInvalidFrame
	}
	streamID := binary.BigEndian.Uint32(hdr[1:5])
	flags := binary.BigEndian.Uint32(hdr[5:9])
	length := binary.BigEndian.Uint32(hdr[9:13])
	if length > MuxMaxPayloadBytes {
		return MuxFrame{}, ErrMuxFrameTooLarge
	}
	var payload []byte
	if length > 0 {
		payload = make([]byte, length)
		if _, err := io.ReadFull(r, payload); err != nil {
			return MuxFrame{}, err
		}
	}
	return MuxFrame{
		Type:     ft,
		StreamID: streamID,
		Flags:    flags,
		Payload:  payload,
	}, nil
}

// CreditFlowWindow implements Pi `pi-env` credit-based flow control (1 MiB window / 256 KiB grant step).
type CreditFlowWindow struct {
	mu           sync.Mutex
	cond         *sync.Cond
	available    int64
	initialWin   int64
	grantStep    int64
	consumedPend int64
	closed       bool
	stalls       atomic.Int64
	grantsSent   atomic.Int64
}

func NewCreditFlowWindow(initialBytes, grantStepBytes int64) *CreditFlowWindow {
	if initialBytes <= 0 {
		initialBytes = FlowInitialWindowBytes
	}
	if grantStepBytes <= 0 || grantStepBytes > initialBytes {
		grantStepBytes = FlowGrantStepBytes
		if grantStepBytes > initialBytes {
			grantStepBytes = initialBytes / 2
		}
		if grantStepBytes < 1 {
			grantStepBytes = 1
		}
	}
	fw := &CreditFlowWindow{
		available:  initialBytes,
		initialWin: initialBytes,
		grantStep:  grantStepBytes,
	}
	fw.cond = sync.NewCond(&fw.mu)
	return fw
}

// Acquire blocks until up to n bytes of send credit are available (chunked streaming).
func (fw *CreditFlowWindow) Acquire(ctx context.Context, n int64) (int64, error) {
	if n <= 0 {
		return 0, nil
	}
	stopWake := context.AfterFunc(ctx, func() {
		fw.mu.Lock()
		fw.cond.Broadcast()
		fw.mu.Unlock()
	})
	defer stopWake()

	fw.mu.Lock()
	defer fw.mu.Unlock()
	for fw.available <= 0 && !fw.closed && ctx.Err() == nil {
		fw.stalls.Add(1)
		fw.cond.Wait()
	}
	if fw.closed {
		return 0, ErrFlowClosed
	}
	if ctx.Err() != nil {
		return 0, ctx.Err()
	}
	take := n
	if take > fw.available {
		take = fw.available
	}
	fw.available -= take
	return take, nil
}

// AcquireExact blocks until the full requested credit (capped at initialWin) is available,
// guaranteeing oversized replies stall when remaining window is too small.
func (fw *CreditFlowWindow) AcquireExact(ctx context.Context, n int64) (int64, error) {
	if n <= 0 {
		return 0, nil
	}
	need := n
	if need > fw.initialWin {
		need = fw.initialWin
	}
	stopWake := context.AfterFunc(ctx, func() {
		fw.mu.Lock()
		fw.cond.Broadcast()
		fw.mu.Unlock()
	})
	defer stopWake()

	fw.mu.Lock()
	defer fw.mu.Unlock()
	for fw.available < need && !fw.closed && ctx.Err() == nil {
		fw.stalls.Add(1)
		fw.cond.Wait()
	}
	if fw.closed {
		return 0, ErrFlowClosed
	}
	if ctx.Err() != nil {
		return 0, ctx.Err()
	}
	fw.available -= need
	return need, nil
}

// Grant returns send credit received from the peer (capped strictly at initialWin so window never inflates).
func (fw *CreditFlowWindow) Grant(delta int64) int64 {
	if delta <= 0 {
		return fw.Available()
	}
	fw.mu.Lock()
	fw.available += delta
	if fw.available > fw.initialWin {
		fw.available = fw.initialWin
	}
	avail := fw.available
	fw.cond.Broadcast()
	fw.mu.Unlock()
	return avail
}

// Consume records bytes processed by the receiver and returns credit to grant back once >= grantStep.
func (fw *CreditFlowWindow) Consume(n int64) int64 {
	if n <= 0 {
		return 0
	}
	fw.mu.Lock()
	defer fw.mu.Unlock()
	fw.consumedPend += n
	if fw.consumedPend >= fw.grantStep {
		grant := fw.consumedPend
		fw.consumedPend = 0
		fw.grantsSent.Add(1)
		return grant
	}
	return 0
}

func (fw *CreditFlowWindow) Available() int64 {
	fw.mu.Lock()
	defer fw.mu.Unlock()
	return fw.available
}

func (fw *CreditFlowWindow) Close() {
	fw.mu.Lock()
	fw.closed = true
	fw.cond.Broadcast()
	fw.mu.Unlock()
}

func (fw *CreditFlowWindow) Stats() (available, stalls, grants int64) {
	return fw.Available(), fw.stalls.Load(), fw.grantsSent.Load()
}

// SpeculativeRelayDialer pre-warms TCP (for HTTP) or TCP+TLS (for HTTPS) connections to the relay host.
// HTTP uses DialContext (raw TCP only); HTTPS uses DialTLSContext (cached *tls.Conn or fresh TLS dial)
// so http.Transport NEVER performs a double TLS handshake.
type SpeculativeRelayDialer struct {
	mu       sync.Mutex
	target   string
	useTLS   bool
	hostName string
	warmed   net.Conn
	warmedAt time.Time
	maxAge   time.Duration
	closed   bool
	hits     atomic.Int64
	misses   atomic.Int64
}

func NewSpeculativeRelayDialer(relayBaseURL string) *SpeculativeRelayDialer {
	u, err := url.Parse(relayBaseURL)
	if err != nil || u.Host == "" {
		return nil
	}
	useTLS := u.Scheme == "https" || u.Scheme == "wss"
	hostPort := u.Host
	if _, _, err := net.SplitHostPort(hostPort); err != nil {
		if useTLS {
			hostPort = net.JoinHostPort(hostPort, "443")
		} else {
			hostPort = net.JoinHostPort(hostPort, "80")
		}
	}
	return &SpeculativeRelayDialer{
		target:   hostPort,
		useTLS:   useTLS,
		hostName: u.Hostname(),
		maxAge:   25 * time.Second,
	}
}

func (d *SpeculativeRelayDialer) Prewarm(ctx context.Context) {
	if d == nil {
		return
	}
	d.mu.Lock()
	if d.closed {
		d.mu.Unlock()
		return
	}
	if d.warmed != nil && time.Since(d.warmedAt) < d.maxAge {
		d.mu.Unlock()
		return
	}
	if d.warmed != nil {
		_ = d.warmed.Close()
		d.warmed = nil
	}
	d.mu.Unlock()

	dialer := &net.Dialer{Timeout: 4 * time.Second, KeepAlive: 20 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", d.target)
	if err != nil {
		return
	}
	if d.useTLS {
		tlsConn := tls.Client(conn, &tls.Config{ServerName: d.hostName, MinVersion: tls.VersionTLS12})
		if err := tlsConn.HandshakeContext(ctx); err != nil {
			_ = conn.Close()
			return
		}
		conn = tlsConn
	}
	d.mu.Lock()
	if d.closed || d.warmed != nil {
		_ = conn.Close()
	} else {
		d.warmed = conn
		d.warmedAt = time.Now()
	}
	d.mu.Unlock()
}

func (d *SpeculativeRelayDialer) takeWarmed(addr string, expectTLS bool) net.Conn {
	if d == nil || d.useTLS != expectTLS || addr != d.target {
		return nil
	}
	d.mu.Lock()
	c := d.warmed
	age := time.Since(d.warmedAt)
	d.warmed = nil
	closed := d.closed
	d.mu.Unlock()
	if c != nil && !closed && age < d.maxAge {
		d.hits.Add(1)
		return c
	}
	if c != nil {
		_ = c.Close()
	}
	d.misses.Add(1)
	return nil
}

// DialContext serves plaintext HTTP connections only (never returns a *tls.Conn).
func (d *SpeculativeRelayDialer) DialContext(ctx context.Context, network, addr string) (net.Conn, error) {
	if c := d.takeWarmed(addr, false); c != nil {
		return c, nil
	}
	base := &net.Dialer{Timeout: 8 * time.Second, KeepAlive: 20 * time.Second}
	return base.DialContext(ctx, network, addr)
}

// DialTLSContext serves HTTPS connections: returns prewarmed *tls.Conn on hit, fresh TLS dial on miss.
func (d *SpeculativeRelayDialer) DialTLSContext(ctx context.Context, network, addr string) (net.Conn, error) {
	if c := d.takeWarmed(addr, true); c != nil {
		return c, nil
	}
	base := &net.Dialer{Timeout: 8 * time.Second, KeepAlive: 20 * time.Second}
	rawConn, err := base.DialContext(ctx, network, addr)
	if err != nil {
		return nil, err
	}
	host, _, splitErr := net.SplitHostPort(addr)
	if splitErr != nil {
		host = d.hostName
	}
	tlsConn := tls.Client(rawConn, &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12})
	if err := tlsConn.HandshakeContext(ctx); err != nil {
		_ = rawConn.Close()
		return nil, err
	}
	return tlsConn, nil
}

func (d *SpeculativeRelayDialer) Close() {
	if d == nil {
		return
	}
	d.mu.Lock()
	d.closed = true
	if d.warmed != nil {
		_ = d.warmed.Close()
		d.warmed = nil
	}
	d.mu.Unlock()
}

type activeRelayEpoch struct {
	done   chan struct{}
	cancel func()
}

// RelayTakeoverCoordinator implements Pi Radius `replace=1 -> wait` seamless epoch takeover.
// Re-checks active epochs in a loop and invokes cancelPrev() so replacement never deadlocks or overlaps.
type RelayTakeoverCoordinator struct {
	mu     sync.Mutex
	epoch  int64
	active map[int64]*activeRelayEpoch
}

func NewRelayTakeoverCoordinator() *RelayTakeoverCoordinator {
	return &RelayTakeoverCoordinator{
		active: make(map[int64]*activeRelayEpoch),
	}
}

func (tc *RelayTakeoverCoordinator) Acquire(ctx context.Context, replace bool) (int64, func(), error) {
	return tc.AcquireWithCancel(ctx, replace, nil)
}

func (tc *RelayTakeoverCoordinator) AcquireWithCancel(ctx context.Context, replace bool, onSuperseded func()) (int64, func(), error) {
	for {
		tc.mu.Lock()
		if len(tc.active) == 0 {
			tc.epoch++
			ep := tc.epoch
			entry := &activeRelayEpoch{done: make(chan struct{}), cancel: onSuperseded}
			tc.active[ep] = entry
			tc.mu.Unlock()

			var once sync.Once
			release := func() {
				once.Do(func() {
					tc.mu.Lock()
					if cur, ok := tc.active[ep]; ok {
						delete(tc.active, ep)
						close(cur.done)
					}
					tc.mu.Unlock()
				})
			}
			return ep, release, nil
		}
		if !replace {
			tc.mu.Unlock()
			return 0, nil, fmt.Errorf("中继会话已存在且未指定 replace=1")
		}
		waitChans := make([]chan struct{}, 0, len(tc.active))
		cancels := make([]func(), 0, len(tc.active))
		for _, entry := range tc.active {
			waitChans = append(waitChans, entry.done)
			if entry.cancel != nil {
				cancels = append(cancels, entry.cancel)
			}
		}
		tc.mu.Unlock()

		for _, cancelFn := range cancels {
			cancelFn()
		}
		for _, ch := range waitChans {
			select {
			case <-ch:
			case <-ctx.Done():
				return 0, nil, ctx.Err()
			}
		}
	}
}
