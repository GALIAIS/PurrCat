package main

import (
	"bytes"
	"image"
	"image/color"
	"image/draw"
	"image/jpeg"
)

// PeekTile maps a composited secondary-monitor thumbnail box back to its physical MonitorIndex.
type PeekTile struct {
	MonitorIndex int    `json:"monitorIndex"`
	Name         string `json:"name,omitempty"`
	X            int    `json:"x"`
	Y            int    `json:"y"`
	Width        int    `json:"width"`
	Height       int    `json:"height"`
}

// FindPeekTile checks whether active-monitor physical coordinates fall inside a secondary monitor Peek thumbnail.
func FindPeekTile(tiles []PeekTile, x, y int) (int, bool) {
	for _, t := range tiles {
		if x >= t.X && x <= t.X+t.Width && y >= t.Y && y <= t.Y+t.Height {
			return t.MonitorIndex, true
		}
	}
	return -1, false
}

// ComposeMultiScreenPeek composites crisp thumbnails of secondary monitors into the bottom-right strip
// of the primary captured frame, returning hit-testable PeekTile rectangles.
func ComposeMultiScreenPeek(
	base *ScreenCaptureResult,
	activeIdx int,
	captureMonitor func(monitorIdx int) (*ScreenCaptureResult, error),
) (*ScreenCaptureResult, []PeekTile) {
	if base == nil || len(base.Monitors) <= 1 || len(base.JPEG) == 0 || captureMonitor == nil {
		return base, nil
	}
	mainImg, _, err := image.Decode(bytes.NewReader(base.JPEG))
	if err != nil {
		return base, nil
	}
	mb := mainImg.Bounds()
	mw, mh := mb.Dx(), mb.Dy()
	if mw < 320 || mh < 200 {
		return base, nil
	}

	canvas := image.NewRGBA(image.Rect(0, 0, mw, mh))
	draw.Draw(canvas, canvas.Bounds(), mainImg, mb.Min, draw.Src)

	thumbW := maxInt(96, mw/6)
	thumbH := maxInt(54, (thumbW*9)/16)
	pad := 8
	curX := mw - pad - thumbW
	curY := mh - pad - thumbH

	var tiles []PeekTile
	for _, mon := range base.Monitors {
		if mon.Index == activeIdx || curX < pad {
			continue
		}
		secShot, err := captureMonitor(mon.Index)
		if err != nil || secShot == nil || len(secShot.JPEG) == 0 {
			continue
		}
		secImg, _, err := image.Decode(bytes.NewReader(secShot.JPEG))
		if err != nil {
			continue
		}
		sb := secImg.Bounds()
		sw, sh := sb.Dx(), sb.Dy()
		if sw <= 0 || sh <= 0 {
			continue
		}
		// Draw crisp terracotta frame border around secondary display thumbnail
		borderCol := color.RGBA{R: 224, G: 109, B: 68, A: 255}
		for by := curY - 2; by < curY+thumbH+2; by++ {
			for bx := curX - 2; bx < curX+thumbW+2; bx++ {
				if bx >= 0 && bx < mw && by >= 0 && by < mh {
					canvas.SetRGBA(bx, by, borderCol)
				}
			}
		}
		for ty := 0; ty < thumbH; ty++ {
			sy := sb.Min.Y + (ty*sh)/thumbH
			for tx := 0; tx < thumbW; tx++ {
				sx := sb.Min.X + (tx*sw)/thumbW
				canvas.Set(curX+tx, curY+ty, secImg.At(sx, sy))
			}
		}
		scaleX := float64(base.ScreenWidth) / float64(mw)
		scaleY := float64(base.ScreenHeight) / float64(mh)
		tiles = append(tiles, PeekTile{
			MonitorIndex: mon.Index,
			Name:         mon.Name,
			X:            base.OriginX + int(float64(curX)*scaleX),
			Y:            base.OriginY + int(float64(curY)*scaleY),
			Width:        int(float64(thumbW) * scaleX),
			Height:       int(float64(thumbH) * scaleY),
		})
		curX -= thumbW + pad + 4
	}
	if len(tiles) == 0 {
		return base, nil
	}
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, canvas, &jpeg.Options{Quality: 78}); err != nil {
		return base, nil
	}
	out := *base
	out.JPEG = buf.Bytes()
	out.PeekTiles = tiles
	return &out, tiles
}
