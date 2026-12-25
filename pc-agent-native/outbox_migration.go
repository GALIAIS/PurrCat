package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"path"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

const outboxMaxPendingItems = 4096

var restoreSensitiveFiles = map[string]bool{
	"stop":           true,
	"config.json":    true,
	"vault.key":      true,
	"server.key":     true,
	"server.crt":     true,
	"tls/server.key": true,
	"tls/server.crt": true,
	"ui.url":         true,
	"audit.jsonl":    true,
	"agent.pid":      true,
	"agent.log":      true,
}

type OutboxItem struct {
	Key        string `json:"key"`
	Seq        int64  `json:"seq"`
	Op         string `json:"op"`
	Bytes      int    `json:"bytes"`
	SHA256     string `json:"sha256"`
	DataBase64 string `json:"dataBase64,omitempty"`
}

type OutboxChunk struct {
	ChunkID       string       `json:"chunkId"`
	CheckpointSeq int64        `json:"checkpointSeq"`
	TotalBytes    int          `json:"totalBytes"`
	Items         []OutboxItem `json:"items"`
}

type OutboxStats struct {
	Pending        int   `json:"pending"`
	AckedSeq       int64 `json:"ackedSeq"`
	LatestSeq      int64 `json:"latestSeq"`
	EnqueueCount   int64 `json:"enqueueCount"`
	FoldedCount    int64 `json:"foldedCount"`
	UploadedChunks int64 `json:"uploadedChunks"`
}

type outboxPending struct {
	key     string
	seq     int64
	op      string
	payload []byte
	sha256  string
}

// OutboxBackupStream implements single-chunk backpressured incremental outbox backup.
type OutboxBackupStream struct {
	mu             sync.Mutex
	maxChunkBytes  int
	seq            int64
	ackedSeq       int64
	pending        map[string]*outboxPending
	inFlight       *OutboxChunk
	enqueueCount   int64
	foldedCount    int64
	uploadedChunks int64
}

func NewOutboxBackupStream(maxChunkBytes int) *OutboxBackupStream {
	if maxChunkBytes < 4096 {
		maxChunkBytes = 256 * 1024
	}
	return &OutboxBackupStream{
		maxChunkBytes: maxChunkBytes,
		pending:       make(map[string]*outboxPending),
	}
}

func (o *OutboxBackupStream) Stats() OutboxStats {
	o.mu.Lock()
	defer o.mu.Unlock()
	return OutboxStats{
		Pending:        len(o.pending),
		AckedSeq:       o.ackedSeq,
		LatestSeq:      o.seq,
		EnqueueCount:   o.enqueueCount,
		FoldedCount:    o.foldedCount,
		UploadedChunks: o.uploadedChunks,
	}
}

func (o *OutboxBackupStream) Enqueue(key string, payload []byte, op string) (int64, error) {
	k := strings.TrimSpace(key)
	if k == "" {
		return 0, fmt.Errorf("outbox key 不能为空")
	}
	if op != "delete" {
		op = "put"
	} else {
		payload = nil
	}
	if len(payload) > o.maxChunkBytes*4 {
		return 0, fmt.Errorf("outbox 单项体积超出上限 (%d B)", o.maxChunkBytes*4)
	}
	sum := sha256.Sum256(payload)
	cp := make([]byte, len(payload))
	copy(cp, payload)

	o.mu.Lock()
	defer o.mu.Unlock()
	_, exists := o.pending[k]
	if !exists && len(o.pending) >= outboxMaxPendingItems {
		return 0, fmt.Errorf("outbox 待传队列已满 (%d)", outboxMaxPendingItems)
	}
	o.enqueueCount++
	o.seq++
	if exists {
		o.foldedCount++
	}
	o.pending[k] = &outboxPending{
		key:     k,
		seq:     o.seq,
		op:      op,
		payload: cp,
		sha256:  hex.EncodeToString(sum[:]),
	}
	return o.seq, nil
}

func (o *OutboxBackupStream) NextChunk() *OutboxChunk {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.inFlight != nil || len(o.pending) == 0 {
		return nil
	}
	list := make([]*outboxPending, 0, len(o.pending))
	for _, item := range o.pending {
		list = append(list, item)
	}
	sort.Slice(list, func(i, j int) bool { return list[i].seq < list[j].seq })

	items := make([]OutboxItem, 0, len(list))
	totalBytes := 0
	maxSeq := o.ackedSeq
	for _, it := range list {
		// Account for base64 wire overhead (~4/3) + per-item metadata budget so deletes also count.
		wireBytes := ((len(it.payload) + 2) / 3 * 4) + 128
		if len(items) > 0 && totalBytes+wireBytes > o.maxChunkBytes {
			break
		}
		items = append(items, OutboxItem{
			Key:        it.key,
			Seq:        it.seq,
			Op:         it.op,
			Bytes:      len(it.payload),
			SHA256:     it.sha256,
			DataBase64: base64.StdEncoding.EncodeToString(it.payload),
		})
		totalBytes += wireBytes
		if it.seq > maxSeq {
			maxSeq = it.seq
		}
	}
	if len(items) == 0 {
		return nil
	}
	chunk := &OutboxChunk{
		ChunkID:       fmt.Sprintf("chk-%d-%s", maxSeq, randomHex(4)),
		CheckpointSeq: maxSeq,
		TotalBytes:    totalBytes,
		Items:         items,
	}
	o.inFlight = chunk

	// Return a defensive copy so caller mutation cannot race with Ack().
	outCopy := *chunk
	outCopy.Items = append([]OutboxItem(nil), chunk.Items...)
	return &outCopy
}

// Ack validates both checkpointSeq and chunkID (preventing stale acks after Nack + re-issue).
func (o *OutboxBackupStream) Ack(chunkID string, checkpointSeq int64) bool {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.inFlight == nil || o.inFlight.CheckpointSeq != checkpointSeq {
		return false
	}
	if chunkID != "" && o.inFlight.ChunkID != chunkID {
		return false
	}
	for _, item := range o.inFlight.Items {
		if cur, ok := o.pending[item.Key]; ok && cur.seq <= item.Seq {
			delete(o.pending, item.Key)
		}
	}
	if checkpointSeq > o.ackedSeq {
		o.ackedSeq = checkpointSeq
	}
	o.inFlight = nil
	o.uploadedChunks++
	return true
}

func (o *OutboxBackupStream) Nack() {
	o.mu.Lock()
	o.inFlight = nil
	o.mu.Unlock()
}

type RestoreCarryOvers struct {
	PairID      string
	Token       string
	RelaySecret string
}

type SanitizedRestoreResult struct {
	Config         AgentConfig
	Files          map[string][]byte
	StrippedFiles  []string
	StrippedFields []string
}

func normalizeAndCheckRestorePath(raw string) (cleanSlash string, safe bool, sensitive bool) {
	if strings.ContainsRune(raw, 0) {
		return "", false, true
	}
	slash := strings.ReplaceAll(strings.TrimSpace(raw), "\\", "/")
	// Reject Windows drive prefixes like C:foo or C:/foo before cleaning.
	if len(slash) >= 2 && ((slash[0] >= 'A' && slash[0] <= 'Z') || (slash[0] >= 'a' && slash[0] <= 'z')) && slash[1] == ':' {
		return "", false, true
	}
	if filepath.VolumeName(raw) != "" || strings.HasPrefix(slash, "/") {
		return "", false, true
	}
	cleaned := path.Clean(slash)
	if cleaned == "." || cleaned == ".." || strings.HasPrefix(cleaned, "../") || strings.HasPrefix(cleaned, "/") {
		return "", false, true
	}
	lower := strings.ToLower(cleaned)
	base := strings.ToLower(path.Base(cleaned))
	if restoreSensitiveFiles[lower] || restoreSensitiveFiles[base] ||
		strings.HasPrefix(base, ".vault.key.tmp.") ||
		strings.HasPrefix(base, "agent.log") ||
		strings.HasSuffix(base, ".key") ||
		strings.HasSuffix(base, ".pem") {
		return cleaned, true, true
	}
	return cleaned, true, false
}

// SanitizeDesktopRestore cleans paths FIRST, strips source device secrets/identity files,
// and applies sealed RestoreCarryOvers so restored machines never collide or fail boot.
func SanitizeDesktopRestore(rawConfig []byte, files map[string][]byte, carry RestoreCarryOvers) (*SanitizedRestoreResult, error) {
	var cfg AgentConfig
	if len(rawConfig) > 0 {
		if err := json.Unmarshal(rawConfig, &cfg); err != nil {
			return nil, err
		}
	}
	var strippedFields []string
	if cfg.Token != "" {
		strippedFields = append(strippedFields, "token")
		cfg.Token = ""
	}
	if cfg.TokenSealed != nil {
		strippedFields = append(strippedFields, "tokenSealed")
		cfg.TokenSealed = nil
	}
	if cfg.RelaySecret != "" {
		strippedFields = append(strippedFields, "relaySecret")
		cfg.RelaySecret = ""
	}
	if cfg.RelaySecretSealed != nil {
		strippedFields = append(strippedFields, "relaySecretSealed")
		cfg.RelaySecretSealed = nil
	}
	if cfg.PairID != "" {
		strippedFields = append(strippedFields, "pairId")
		cfg.PairID = ""
	}
	if cfg.CertFile != "" {
		strippedFields = append(strippedFields, "certFile")
		cfg.CertFile = ""
	}
	if cfg.KeyFile != "" {
		strippedFields = append(strippedFields, "keyFile")
		cfg.KeyFile = ""
	}
	if cfg.RelayURL != "" && strings.TrimSpace(carry.RelaySecret) == "" {
		// Prevent boot failure from relayUrl without relaySecret
		strippedFields = append(strippedFields, "relayUrl")
		cfg.RelayURL = ""
	}
	if carry.PairID != "" {
		cfg.PairID = carry.PairID
	}
	if carry.Token != "" {
		cfg.Token = carry.Token
	}
	if carry.RelaySecret != "" {
		cfg.RelaySecret = carry.RelaySecret
	}

	outFiles := make(map[string][]byte, len(files))
	var strippedFiles []string
	for rel, data := range files {
		cleaned, ok, isSensitive := normalizeAndCheckRestorePath(rel)
		if !ok || isSensitive {
			strippedFiles = append(strippedFiles, rel)
			continue
		}
		cp := make([]byte, len(data))
		copy(cp, data)
		outFiles[cleaned] = cp
	}
	sort.Strings(strippedFiles)
	sort.Strings(strippedFields)
	return &SanitizedRestoreResult{
		Config:         cfg,
		Files:          outFiles,
		StrippedFiles:  strippedFiles,
		StrippedFields: strippedFields,
	}, nil
}
