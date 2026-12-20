// Package chart renders numeric series as ASCII line charts and sparklines
// for the terminal. It holds no recording knowledge: callers hand it plain
// (time, value) points.
package chart

import (
	"fmt"
	"math"
	"strings"
)

// Point is one sample of a series.
type Point struct {
	T int64 // microseconds; only ordering and spacing matter
	V float64
}

// Series is one plottable line.
type Series struct {
	Label  string
	Points []Point // NaN/Inf values are ignored
}

// Symbols are the glyphs assigned to series in order.
var Symbols = []rune{'*', 'o', 'X', '+', '#', '@', '%', '=', ':', ';', '!', '?'}

// Options controls Render.
type Options struct {
	Title     string
	Width     int  // plot columns; <=0 means 100
	Height    int  // plot rows; <=0 means 18
	Normalize bool // scale each series by its own min/max
	// XMin/XMax bound the plot in Point.T units; zero values mean auto
	// (series extent). Distinguish "unset" by treating 0/<0 as auto unless
	// AutoX is false together with a UseXMin/UseXMax flag -- callers use
	// XMinSet/XMaxSet.
	XMin    int64
	XMax    int64
	XMinSet bool
	XMaxSet bool
	YMin    float64
	YMax    float64
	YMinSet bool
	YMaxSet bool
	// XLabel formats a time value (seconds since the axis origin).
	XLabel func(sec float64) string
}

func (o *Options) defaults() {
	if o.Width <= 0 {
		o.Width = 100
	}
	if o.Height <= 0 {
		o.Height = 18
	}
	if o.XLabel == nil {
		o.XLabel = func(sec float64) string { return fmt.Sprintf("%.1fs", sec) }
	}
}

// Render draws all series overlaid on one axis. It returns a string with no
// trailing newline. An empty result (no finite points) yields a short note.
func Render(series []Series, o Options) string {
	o.defaults()
	clean := make([]Series, len(series))
	anyPoints := false
	xMin, xMax := int64(math.MaxInt64), int64(math.MinInt64)
	for i, s := range series {
		pts := make([]Point, 0, len(s.Points))
		for _, p := range s.Points {
			if math.IsNaN(p.V) || math.IsInf(p.V, 0) {
				continue
			}
			pts = append(pts, p)
			if p.T < xMin {
				xMin = p.T
			}
			if p.T > xMax {
				xMax = p.T
			}
		}
		clean[i] = Series{Label: s.Label, Points: pts}
		if len(pts) > 0 {
			anyPoints = true
		}
	}
	title := o.Title
	if title == "" {
		title = "chart"
	}
	if !anyPoints {
		return title + " (no numeric samples)"
	}
	if o.XMinSet {
		xMin = o.XMin
	}
	if o.XMaxSet {
		xMax = o.XMax
	}
	if xMax <= xMin {
		xMax = xMin + 1
	}

	// Per-series min/max, and the shared (or normalized) y extent.
	type mm struct{ min, max float64 }
	ranges := make([]mm, len(clean))
	yMin, yMax := math.Inf(1), math.Inf(-1)
	for i, s := range clean {
		if len(s.Points) == 0 {
			continue
		}
		mn, mx := s.Points[0].V, s.Points[0].V
		for _, p := range s.Points[1:] {
			if p.V < mn {
				mn = p.V
			}
			if p.V > mx {
				mx = p.V
			}
		}
		ranges[i] = mm{mn, mx}
		if o.Normalize {
			if mx > mn {
				yMin, yMax = 0, 1
			}
		} else {
			if mn < yMin {
				yMin = mn
			}
			if mx > yMax {
				yMax = mx
			}
		}
	}
	if o.YMinSet {
		yMin = o.YMin
	}
	if o.YMaxSet {
		yMax = o.YMax
	}
	if yMax <= yMin {
		yMax = yMin + 1
	}

	w, h := o.Width, o.Height
	grid := make([][]rune, h)
	for i := range grid {
		grid[i] = make([]rune, w)
		for j := range grid[i] {
			grid[i][j] = ' '
		}
	}
	rowOf := func(v float64) int {
		r := int(math.Round(float64(h-1) * (yMax - v) / (yMax - yMin)))
		if r < 0 {
			r = 0
		}
		if r > h-1 {
			r = h - 1
		}
		return r
	}
	for si, s := range clean {
		if len(s.Points) == 0 {
			continue
		}
		ch := Symbols[si%len(Symbols)]
		norm := func(v float64) float64 {
			if o.Normalize {
				r := ranges[si]
				if r.max > r.min {
					return (v - r.min) / (r.max - r.min)
				}
				return 0.5
			}
			return v
		}
		// Bucket points into columns, tracking min/max per column so dense
		// series show their envelope instead of aliasing to one glyph.
		type colMM struct {
			lo, hi float64
			seen   bool
		}
		cols := make([]colMM, w)
		for _, p := range s.Points {
			if p.T < xMin || p.T > xMax {
				continue
			}
			c := int(float64(p.T-xMin) / float64(xMax-xMin) * float64(w))
			if c >= w {
				c = w - 1
			}
			v := norm(p.V)
			if !cols[c].seen || v < cols[c].lo {
				cols[c].lo = v
			}
			if !cols[c].seen || v > cols[c].hi {
				cols[c].hi = v
			}
			cols[c].seen = true
		}
		// Draw each bucket's envelope, then interpolate ('·') only between
		// consecutive seen columns -- never before the first or after the
		// last sample, so a shorter recording does not smear onward.
		var prevCol int
		var prevVal float64
		havePrev := false
		for c := 0; c < w; c++ {
			if !cols[c].seen {
				continue
			}
			mid := (cols[c].lo + cols[c].hi) / 2
			if havePrev && c > prevCol+1 {
				for gc := prevCol + 1; gc < c; gc++ {
					frac := float64(gc-prevCol) / float64(c-prevCol)
					r := rowOf(prevVal + (mid-prevVal)*frac)
					if grid[r][gc] == ' ' {
						grid[r][gc] = '·'
					}
				}
			}
			rLo, rHi := rowOf(cols[c].hi), rowOf(cols[c].lo)
			for r := rLo; r <= rHi; r++ {
				g := grid[r][c]
				if r == rLo || r == rHi || rLo == rHi {
					// First series wins a contested cell so overlapping
					// traces do not erase each other entirely.
					if g == ' ' || g == '·' || g == '┆' || g == ch {
						grid[r][c] = ch
					}
				} else if g == ' ' {
					grid[r][c] = '┆'
				}
			}
			prevCol, prevVal, havePrev = c, mid, true
		}
	}

	// Assemble with y-axis labels.
	labelW := 12
	var b strings.Builder
	b.WriteString(title + "\n")
	ylabel := func(v float64) string {
		s := fmt.Sprintf("%g", v)
		if len(s) > labelW-1 {
			s = fmt.Sprintf("%.3g", v)
		}
		return s
	}
	for r := 0; r < h; r++ {
		var lab string
		switch r {
		case 0:
			lab = ylabel(yMax)
		case h - 1:
			lab = ylabel(yMin)
		default:
			hasMid := h > 2 && r == h/2
			if hasMid {
				lab = ylabel((yMax + yMin) / 2)
			}
		}
		fmt.Fprintf(&b, "%*s %s", labelW, lab, string(grid[r]))
		if r < h-1 {
			b.WriteByte('\n')
		}
	}
	// x axis labels: start (left) and end (right), in seconds.
	left := o.XLabel(float64(xMin) / 1e6)
	right := o.XLabel(float64(xMax) / 1e6)
	axisPad := strings.Repeat(" ", labelW+1)
	gap := w - len([]rune(left)) - len([]rune(right))
	if gap < 1 {
		gap = 1
	}
	b.WriteString("\n" + axisPad + left + strings.Repeat(" ", gap) + right)
	// Legend with per-series range.
	b.WriteString("\n" + axisPad)
	var legend []string
	for i, s := range clean {
		if len(s.Points) == 0 {
			continue
		}
		ch := string(Symbols[i%len(Symbols)])
		r := ranges[i]
		legend = append(legend, fmt.Sprintf("%s %s [%.4g..%.4g]", ch, s.Label, r.min, r.max))
	}
	b.WriteString(strings.Join(legend, "  "))
	if o.Normalize {
		b.WriteString("  (normalized per-series)")
	}
	return b.String()
}

// Sparkline renders one series in a single line using block glyphs.
// width <= 0 keeps one glyph per point (capped at 200 by binning).
func Sparkline(points []Point, width int) string {
	pts := make([]Point, 0, len(points))
	for _, p := range points {
		if math.IsNaN(p.V) || math.IsInf(p.V, 0) {
			continue
		}
		pts = append(pts, p)
	}
	if len(pts) == 0 {
		return ""
	}
	if width <= 0 {
		width = len(pts)
		if width > 200 {
			width = 200
		}
	}
	mn, mx := pts[0].V, pts[0].V
	for _, p := range pts[1:] {
		if p.V < mn {
			mn = p.V
		}
		if p.V > mx {
			mx = p.V
		}
	}
	blocks := []rune("▁▂▃▄▅▆▇█")
	var b strings.Builder
	for c := 0; c < width; c++ {
		// Mean of the bucket's points (last point if bucketing is 1:1).
		lo := c * len(pts) / width
		hi := (c + 1) * len(pts) / width
		if hi <= lo {
			hi = lo + 1
		}
		if lo >= len(pts) {
			break
		}
		if hi > len(pts) {
			hi = len(pts)
		}
		sum := 0.0
		for _, p := range pts[lo:hi] {
			sum += p.V
		}
		v := sum / float64(hi-lo)
		if mx == mn {
			b.WriteRune(blocks[3])
			continue
		}
		idx := int(math.Round(float64(len(blocks)-1) * (v - mn) / (mx - mn)))
		b.WriteRune(blocks[idx])
	}
	return b.String()
}

// RateSparkline renders publish counts per equal time bucket as bars; it is
// the ASCII stand-in for a series with no numeric values. times are the
// sample timestamps.
func RateSparkline(times []int64, width int) string {
	if len(times) == 0 {
		return ""
	}
	if width <= 0 {
		width = 60
	}
	lo, hi := times[0], times[len(times)-1]
	for _, t := range times {
		if t < lo {
			lo = t
		}
		if t > hi {
			hi = t
		}
	}
	if hi == lo {
		hi = lo + 1
	}
	counts := make([]int, width)
	for _, t := range times {
		c := int(float64(t-lo) / float64(hi-lo) * float64(width))
		if c >= width {
			c = width - 1
		}
		counts[c]++
	}
	maxC := 0
	for _, c := range counts {
		if c > maxC {
			maxC = c
		}
	}
	blocks := []rune("▁▂▃▄▅▆▇█")
	var b strings.Builder
	for _, c := range counts {
		if c == 0 || maxC == 0 {
			b.WriteRune(blocks[0])
			continue
		}
		idx := int(math.Round(float64(len(blocks)-1) * float64(c) / float64(maxC)))
		if idx < 1 {
			idx = 1
		}
		b.WriteRune(blocks[idx])
	}
	return b.String()
}
