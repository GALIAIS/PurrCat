package main

import (
	"fmt"
	"math"
	"regexp"
	"strings"
	"sync"
)

var (
	desktopLongURLRe = regexp.MustCompile(`https?://[^\s"'<>()]{49,}`)
	privateTitleTags = []string{
		"inprivate", "incognito", "private browsing", "private window", "tor browser",
		"无痕", "隐私窗口", "隐私浏览", "私密浏览", "秘密模式",
		"シークレット", "プライベート", "시크릿", "navigation privée", "inkognito", "navegación privada",
		"1password", "bitwarden", "keepass", "lastpass", "keychain access", "credential manager",
	}
)

// IsPrivateWindowTitle detects incognito/private browsing windows or credential managers.
func IsPrivateWindowTitle(title string) (bool, string) {
	low := strings.ToLower(strings.TrimSpace(title))
	if low == "" {
		return false, ""
	}
	for _, tok := range privateTitleTags {
		if strings.Contains(low, tok) {
			return true, tok
		}
	}
	return false, ""
}

func shortenDesktopURLs(text string) string {
	if len(text) <= 48 || !strings.Contains(text, "://") {
		return text
	}
	return desktopLongURLRe.ReplaceAllStringFunc(text, func(raw string) string {
		noScheme := raw
		if idx := strings.Index(raw, "://"); idx >= 0 {
			noScheme = raw[idx+3:]
		}
		host := noScheme
		pathPart := ""
		if slash := strings.IndexByte(noScheme, '/'); slash >= 0 {
			host = noScheme[:slash]
			pathPart = noScheme[slash+1:]
		}
		if q := strings.IndexByte(host, '?'); q >= 0 {
			host = host[:q]
		}
		if q := strings.IndexAny(pathPart, "?#"); q >= 0 {
			pathPart = pathPart[:q]
		}
		if pathPart == "" {
			return "https://" + host + "/…"
		}
		room := 36 - len(host)
		if room < 8 {
			room = 8
		}
		if len(pathPart) > room {
			pathPart = pathPart[:room] + "…"
		}
		return "https://" + host + "/" + pathPart
	})
}

func isGenericDesktopRole(role string) bool {
	switch strings.ToLower(strings.TrimSpace(role)) {
	case "", "group", "pane", "custom", "generic", "container", "scrollarea", "panel", "filler", "frame", "unknown", "axgroup", "axscrollarea":
		return true
	}
	return false
}

func isInteractiveDesktopRole(role string) bool {
	low := strings.ToLower(strings.TrimSpace(role))
	for _, tok := range []string{"button", "edit", "text field", "textfield", "combobox", "checkbox", "radio", "menuitem", "tabitem", "hyperlink", "link", "slider", "switch", "toggle", "listitem", "treeitem"} {
		if strings.Contains(low, tok) {
			return true
		}
	}
	return false
}

func isStaticTextDesktopRole(role string) bool {
	switch strings.ToLower(strings.TrimSpace(role)) {
	case "text", "statictext", "label", "axstatictext":
		return true
	}
	return false
}

// UIPruneResult holds the pruned node list, reduction statistics, privacy signal, and compact text outline.
type UIPruneResult struct {
	Nodes                  []UINode `json:"nodes"`
	RawCount               int      `json:"rawCount"`
	PrunedCount            int      `json:"prunedCount"`
	KeptCount              int      `json:"keptCount"`
	ReductionRatio         float64  `json:"reductionRatio"`
	PrivateContextDetected bool     `json:"privateContextDetected"`
	PrivateContextReason   string   `json:"privateContextReason,omitempty"`
	Outline                string   `json:"outline"`
}

func (r UIPruneResult) MetaMap() map[string]any {
	m := map[string]any{
		"rawCount":               r.RawCount,
		"prunedCount":            r.PrunedCount,
		"keptCount":              r.KeptCount,
		"reductionRatio":         r.ReductionRatio,
		"privateContextDetected": r.PrivateContextDetected,
	}
	if r.PrivateContextReason != "" {
		m["privateContextReason"] = r.PrivateContextReason
	}
	return m
}

// PruneUINodes applies 9-stage semantic desktop UI tree pruning:
// 1. Strip zero/tiny non-visible nodes
// 2. Strip unlabeled generic containers
// 3. Shorten overly long URLs to save tokens
// 4. Fold contained static text labels into interactive parent containers
// 5. Associate adjacent left-hand labels with unlabeled interactive controls
// 6. Deduplicate near-identical overlapping bounds (<= 6px)
// 7. Collapse consecutive repetitive static labels
// 8. Merge adjacent inline static text siblings on the same row
// 9. Detect private/incognito window context and generate compact outline
func PruneUINodes(raw []UINode, activeWindow string, maxNodes int) UIPruneResult {
	if maxNodes <= 0 {
		maxNodes = 120
	}
	privHit, privTok := IsPrivateWindowTitle(activeWindow)
	privReason := ""
	if privHit {
		privReason = "检测到隐私窗口或凭据界面：" + privTok
	}
	if len(raw) == 0 {
		return UIPruneResult{
			Nodes:                  []UINode{},
			PrivateContextDetected: privHit,
			PrivateContextReason:   privReason,
		}
	}

	// Pass 1-3: visibility, unlabeled generic stripping, URL shortening, private-node scan
	stage1 := make([]UINode, 0, len(raw))
	for _, n := range raw {
		if n.Width <= 1 || n.Height <= 1 {
			continue
		}
		name := shortenDesktopURLs(strings.TrimSpace(n.Name))
		if !privHit {
			if hit, tok := IsPrivateWindowTitle(name); hit {
				privHit = true
				privReason = "检测到隐私界面文本：" + tok
			}
		}
		if name == "" && isGenericDesktopRole(n.ControlType) {
			continue
		}
		n.Name = name
		if n.CX == 0 && n.CY == 0 {
			n.CX = n.X + n.Width/2
			n.CY = n.Y + n.Height/2
		}
		stage1 = append(stage1, n)
	}

	// Pass 4-5: fold contained static text into interactive parents; bind left-hand label to unlabeled controls
	consumed := make([]bool, len(stage1))
	stage2 := make([]UINode, 0, len(stage1))
	for i := range stage1 {
		if consumed[i] {
			continue
		}
		cur := stage1[i]
		if isInteractiveDesktopRole(cur.ControlType) {
			var parts []string
			seen := map[string]bool{}
			if cur.Name != "" {
				parts = append(parts, cur.Name)
				seen[cur.Name] = true
			}
			for j := range stage1 {
				if i == j || consumed[j] {
					continue
				}
				cand := stage1[j]
				if isInteractiveDesktopRole(cand.ControlType) {
					continue
				}
				contained := cand.X >= cur.X-8 && cand.Y >= cur.Y-8 &&
					cand.X+cand.Width <= cur.X+cur.Width+8 &&
					cand.Y+cand.Height <= cur.Y+cur.Height+8
				if contained {
					if cand.Name != "" && !seen[cand.Name] {
						parts = append(parts, cand.Name)
						seen[cand.Name] = true
					}
					consumed[j] = true
				}
			}
			if len(parts) > 0 {
				merged := strings.Join(parts, " · ")
				if len(merged) > 180 {
					merged = merged[:180]
				}
				cur.Name = merged
			} else {
				// Associate nearest left-side static label on same row
				bestIdx := -1
				bestDist := math.MaxInt32
				for j := range stage1 {
					if i == j || consumed[j] {
						continue
					}
					cand := stage1[j]
					if isInteractiveDesktopRole(cand.ControlType) || cand.Name == "" {
						continue
					}
					rowTol := cur.Height
					if cand.Height > rowTol {
						rowTol = cand.Height
					}
					if rowTol < 32 {
						rowTol = 32
					}
					if absInt(cand.CY-cur.CY) <= rowTol && cand.X+cand.Width <= cur.X+48 && cand.X < cur.X {
						dist := absInt(cur.X - (cand.X + cand.Width))
						if dist < bestDist {
							bestDist = dist
							bestIdx = j
						}
					}
				}
				if bestIdx >= 0 {
					cur.Name = stage1[bestIdx].Name
				}
			}
		}
		stage2 = append(stage2, cur)
	}

	// Pass 6-8: overlapping dedupe, collapse consecutive repetitive static text, merge inline static siblings
	stage3 := make([]UINode, 0, len(stage2))
	lastStatic := ""
	for _, n := range stage2 {
		if len(stage3) >= maxNodes {
			break
		}
		dup := false
		for _, prev := range stage3 {
			if absInt(prev.X-n.X) <= 6 && absInt(prev.Y-n.Y) <= 6 &&
				absInt(prev.Width-n.Width) <= 6 && absInt(prev.Height-n.Height) <= 6 &&
				prev.Name == n.Name &&
				(isInteractiveDesktopRole(prev.ControlType) || !isInteractiveDesktopRole(n.ControlType)) {
				dup = true
				break
			}
		}
		if dup {
			continue
		}
		if isStaticTextDesktopRole(n.ControlType) && n.Name != "" {
			if n.Name == lastStatic {
				continue
			}
			lastStatic = n.Name
			if len(stage3) > 0 {
				prev := &stage3[len(stage3)-1]
				if isStaticTextDesktopRole(prev.ControlType) && prev.Name != "" &&
					absInt(prev.CY-n.CY) <= 18 &&
					n.X >= prev.X+prev.Width-8 && n.X-(prev.X+prev.Width) <= 64 &&
					len(prev.Name)+len(n.Name) <= 160 {
					prev.Name = prev.Name + " " + n.Name
					right := maxInt(prev.X+prev.Width, n.X+n.Width)
					bottom := maxInt(prev.Y+prev.Height, n.Y+n.Height)
					prev.X = minInt(prev.X, n.X)
					prev.Y = minInt(prev.Y, n.Y)
					prev.Width = right - prev.X
					prev.Height = bottom - prev.Y
					prev.CX = prev.X + prev.Width/2
					prev.CY = prev.Y + prev.Height/2
					continue
				}
			}
		} else {
			lastStatic = ""
		}
		stage3 = append(stage3, n)
	}

	pruned := len(raw) - len(stage3)
	if pruned < 0 {
		pruned = 0
	}
	ratio := 0.0
	if len(raw) > 0 {
		ratio = math.Round(float64(pruned)*1000.0/float64(len(raw))) / 1000.0
	}
	return UIPruneResult{
		Nodes:                  stage3,
		RawCount:               len(raw),
		PrunedCount:            pruned,
		KeptCount:              len(stage3),
		ReductionRatio:         ratio,
		PrivateContextDetected: privHit,
		PrivateContextReason:   privReason,
		Outline:                RenderDesktopUINodesOutline(stage3, 80),
	}
}

// RenderDesktopUINodesOutline renders a token-compact text outline of pruned UI nodes.
func RenderDesktopUINodesOutline(nodes []UINode, maxLines int) string {
	if maxLines <= 0 {
		maxLines = 80
	}
	limit := len(nodes)
	if limit > maxLines {
		limit = maxLines
	}
	lines := make([]string, 0, limit)
	for i := 0; i < limit; i++ {
		n := nodes[i]
		lines = append(lines, fmt.Sprintf("[%s] %q (%d,%d,%dx%d) center=(%d,%d)", n.ControlType, n.Name, n.X, n.Y, n.Width, n.Height, n.CX, n.CY))
	}
	return strings.Join(lines, "\n")
}

// DesktopUITreeDiffStore caches the latest rendered outline per window scope to compute +Added / -Removed diffs.
type DesktopUITreeDiffStore struct {
	mu   sync.Mutex
	prev map[string]string
}

func NewDesktopUITreeDiffStore() *DesktopUITreeDiffStore {
	return &DesktopUITreeDiffStore{prev: make(map[string]string)}
}

func (s *DesktopUITreeDiffStore) Compute(scope, currentOutline string, forceFull bool) map[string]any {
	s.mu.Lock()
	defer s.mu.Unlock()
	if scope == "" {
		scope = "default"
	}
	old, hasOld := s.prev[scope]
	s.prev[scope] = currentOutline
	if len(s.prev) > 32 {
		clear(s.prev)
		s.prev[scope] = currentOutline
	}
	if forceFull || !hasOld || old == "" {
		return map[string]any{
			"mode":    "full",
			"outline": currentOutline,
		}
	}
	prevLines := strings.Split(old, "\n")
	currLines := strings.Split(currentOutline, "\n")
	prevSet := make(map[string]bool, len(prevLines))
	for _, l := range prevLines {
		if k := strings.TrimSpace(l); k != "" {
			prevSet[k] = true
		}
	}
	currSet := make(map[string]bool, len(currLines))
	for _, l := range currLines {
		if k := strings.TrimSpace(l); k != "" {
			currSet[k] = true
		}
	}
	var added, removed []string
	for _, l := range currLines {
		if k := strings.TrimSpace(l); k != "" && !prevSet[k] {
			added = append(added, "+ "+k)
		}
	}
	for _, l := range prevLines {
		if k := strings.TrimSpace(l); k != "" && !currSet[k] {
			removed = append(removed, "- "+k)
		}
	}
	diffLines := append(append([]string(nil), added...), removed...)
	diffText := "(UI tree unchanged)"
	if len(diffLines) > 0 {
		diffText = strings.Join(diffLines, "\n")
	}
	return map[string]any{
		"mode":         "diff",
		"changed":      len(diffLines) > 0,
		"addedCount":   len(added),
		"removedCount": len(removed),
		"diff":         diffText,
	}
}

func minInt(a, b int) int {
	if a < b {
		return a
	}
	return b
}

// extractUINodesFromMap normalizes []UINode or []any returned by OS backends into []UINode.
func extractUINodesFromMap(res map[string]any) []UINode {
	if res == nil {
		return nil
	}
	raw, ok := res["nodes"]
	if !ok || raw == nil {
		return nil
	}
	if typed, ok := raw.([]UINode); ok {
		return typed
	}
	arr, ok := raw.([]any)
	if !ok {
		return nil
	}
	out := make([]UINode, 0, len(arr))
	for i, item := range arr {
		m, ok := item.(map[string]any)
		if !ok {
			continue
		}
		x := paramInt(m, "x", 0)
		y := paramInt(m, "y", 0)
		w := paramInt(m, "width", 0)
		h := paramInt(m, "height", 0)
		cx := paramInt(m, "cx", x+w/2)
		cy := paramInt(m, "cy", y+h/2)
		out = append(out, UINode{
			ID:          paramStr(m, "id", fmt.Sprintf("ui-%d", i)),
			Name:        paramStr(m, "name", ""),
			ControlType: paramStr(m, "controlType", ""),
			X:           x, Y: y, Width: w, Height: h, CX: cx, CY: cy,
		})
	}
	return out
}
